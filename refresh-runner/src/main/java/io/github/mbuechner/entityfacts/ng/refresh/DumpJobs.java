/*
 * SPDX-License-Identifier: Apache-2.0
 * Project contact: Michael Büchner, Deutsche Digitale Bibliothek (https://github.com/mbuechner)
 * Project development assisted by OpenAI Codex (GPT-6).
 */
package io.github.mbuechner.entityfacts.ng.refresh;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/** Runs the packaged dump tool in the working directory of each mounted profile. */
final class DumpJobs {
    private static final Path WORK = Path.of("/work");
    private static final Path JAR = Path.of("/opt/entityfacts-ng/entityfacts-ng-dump-tool.jar");
    private static final String INFO = " INFO ";
    private static final Pattern COUNTS = Pattern.compile(
            "Dump (progress|complete|stopped) \\| Written (\\d+) \\| (?:PICA|NDJSON) (\\d+) read \\|");

    /** Each profile counts different records on either side of the transformation. */
    private enum Step {
        DOWNLOAD("download", "GND PICA+ selection into gnd-auswahl.pica.gz",
                "PICA records read", "selected PICA records written"),
        JSONLD("jsonld", "JSON-LD export from gnd-auswahl.pica.gz to entityfacts.ndjson.gz",
                "selected PICA records read", "JSON-LD records written"),
        SPARKEY("sparkey", "Sparkey index build from entityfacts.ndjson.gz for lookup by GND ID",
                "JSON-LD records read", "JSON-LD rows indexed");

        final String profile;
        final String operation;
        final String inputCount;
        final String outputCount;

        Step(String profile, String operation, String inputCount, String outputCount) {
            this.profile = profile;
            this.operation = operation;
            this.inputCount = inputCount;
            this.outputCount = outputCount;
        }

        String report(String status, Counts counts, long started) {
            String totals = counts == null ? "no counters reported"
                    : inputCount + "=" + counts.read() + " | " + outputCount + "=" + counts.written();
            return profile + ": " + status + " | " + totals + " | elapsed="
                    + TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - started) + "s";
        }

        /** Translates known configuration keys and fixed milestones without exposing their raw values. */
        void describe(String message) {
            switch (this) {
                case DOWNLOAD -> {
                    if (message.startsWith("  CATMIR_URL=")) {
                        System.out.println("download: Reading GND records from the CATMIR PICA+ stream (offline expansion)");
                    } else if (message.startsWith("  INPUT=")) {
                        System.out.println("download: Reading GND records from the configured PICA+ file");
                    }
                }
                case JSONLD -> {
                    if (message.equals("  Enrichment=MySQL and Wikimedia Commons")) {
                        System.out.println("jsonld: Enrichment enabled for LOD links from MySQL and image metadata from Wikimedia Commons");
                    } else if (message.equals("  Enrichment=off")) {
                        System.out.println("jsonld: External enrichment is disabled for this export");
                    }
                }
                case SPARKEY -> {
                    if (message.equals("Building the Sparkey hash index for the completed snapshot.")) {
                        System.out.println("sparkey: Building the hash index for the completed record log");
                    }
                }
            }
        }
    }

    /** Cumulative input and output totals reported by the child JVM. */
    private record Counts(long read, long written) {}

    private DumpJobs() {}

    static void generate(Path dump, Path snapshot) throws IOException, InterruptedException {
        generate(dump, snapshot, WORK, JAR);
    }

    static void generate(Path dump, Path snapshot, Path work, Path jar) throws IOException, InterruptedException {
        if (!dump.isAbsolute() || !snapshot.isAbsolute() || !work.isAbsolute() || !jar.isAbsolute()) {
            throw new IllegalArgumentException("Expected absolute work, JAR and release paths");
        }
        if (Files.exists(dump) || Files.exists(snapshot)) throw new IOException("Release paths must be fresh");
        Path jobs = work.resolve("jobs");
        for (Step step : Step.values()) {
            if (!Files.isRegularFile(jobs.resolve(step.profile).resolve(".env"))) {
                throw new IOException(step.profile + ": missing .env mount");
            }
        }
        Path selection = work.resolve("data/gnd-auswahl.pica.gz");
        run(Step.DOWNLOAD, jobs, jar, "--format", "pica", "--output", selection.toString(), "--gzip=true");
        Counts exported = run(Step.JSONLD, jobs, jar, "--format", "ndjson", "--input", selection.toString(),
                "--output", dump.toString(), "--gzip=true", "--commons-cache-path", "../../data/.entityfacts-cache/commons.sqlite");
        // The index reads the finished dump. Release the download's temporary disk space first.
        Files.delete(selection);
        System.out.println("jsonld: Removed the temporary PICA+ selection to free space for the index");
        Counts indexed = run(Step.SPARKEY, jobs, jar, "--format", "sparkey", "--input", dump.toString(),
                "--output", snapshot.toString());
        if (indexed.read() != exported.written() || indexed.written() != exported.written()) {
            throw new IOException("sparkey: Record count mismatch | JSON-LD records exported=" + exported.written()
                    + " | JSON-LD records read=" + indexed.read() + " | JSON-LD rows indexed=" + indexed.written());
        }
        System.out.println("sparkey: Verified that every exported JSON-LD row was indexed | rows=" + indexed.written());
    }

    private static Counts run(Step step, Path jobs, Path jar, String... options) throws IOException, InterruptedException {
        long started = System.nanoTime();
        System.out.println(step.profile + ": Starting " + step.operation);
        var java = Path.of(System.getProperty("java.home"), "bin", "java");
        var command = new ArrayList<>(List.of(java.toString(), "-jar", jar.toString()));
        command.addAll(List.of(options));
        Process process = new ProcessBuilder(command).directory(jobs.resolve(step.profile).toFile())
                .redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        Counts latest = null;
        boolean completed = false;
        // The configuration report and third-party errors can contain values from the private profile.
        // Translate only known events and numeric counters. Never copy a child log line to the Pod.
        try (var messages = process.errorReader(StandardCharsets.UTF_8)) {
            process.getOutputStream().close();
            String line;
            while ((line = messages.readLine()) != null) {
                int timestampEnd = line.indexOf(' ');
                if (timestampEnd < 0 || !line.startsWith(INFO, timestampEnd)) continue;
                String message = line.substring(timestampEnd + INFO.length());
                var match = COUNTS.matcher(message);
                if (match.lookingAt()) {
                    latest = new Counts(Long.parseLong(match.group(3)), Long.parseLong(match.group(2)));
                    completed = "complete".equals(match.group(1));
                    if ("progress".equals(match.group(1))) {
                        System.out.println(step.report("In progress", latest, started));
                    }
                } else {
                    step.describe(message);
                }
            }
            int status = process.waitFor();
            if (status != 0) throw new IOException(step.report("Failed (exit code " + status + ")", latest, started));
            if (!completed) {
                throw new IOException(step.report("Failed (exit code 0 without a completion report)", latest, started));
            }
            System.out.println(step.report("Completed", latest, started));
            return latest;
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
    }
}
