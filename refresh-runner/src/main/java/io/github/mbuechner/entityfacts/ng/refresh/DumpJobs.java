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
import java.util.regex.Pattern;

/** Runs the packaged dump tool in the working directory of each mounted profile. */
final class DumpJobs {
    private static final Path WORK = Path.of("/work");
    private static final Path JAR = Path.of("/opt/entityfacts-ng/entityfacts-ng-dump-tool.jar");
    private static final Pattern COMPLETION = Pattern.compile(
            "\\S+ INFO Dump complete \\| Written (?<written>\\d+) \\| (?:PICA|NDJSON) (?<read>\\d+) read \\|");

    /** Identifies the mounted profile and the operation announced at the start of the subprocess. */
    private enum Step {
        DOWNLOAD("download", "GND PICA+ selection into gnd-auswahl.pica.gz"),
        JSONLD("jsonld", "JSON-LD export from gnd-auswahl.pica.gz to entityfacts.ndjson.gz"),
        SPARKEY("sparkey", "Sparkey index build from entityfacts.ndjson.gz for lookup by GND ID");

        final String profile;
        final String operation;

        Step(String profile, String operation) {
            this.profile = profile;
            this.operation = operation;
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
        System.out.println(step.profile + ": Starting " + step.operation);
        var java = Path.of(System.getProperty("java.home"), "bin", "java");
        var command = new ArrayList<>(List.of(java.toString(), "-jar", jar.toString()));
        command.addAll(List.of(options));
        Process process = new ProcessBuilder(command).directory(jobs.resolve(step.profile).toFile())
                .redirectOutput(ProcessBuilder.Redirect.INHERIT).start();
        Counts completed = null;
        try (var messages = process.errorReader(StandardCharsets.UTF_8)) {
            process.getOutputStream().close();
            String line;
            while ((line = messages.readLine()) != null) {
                // Forward every diagnostic immediately. The final row counts also verify the index.
                System.err.println(line);
                var match = COMPLETION.matcher(line);
                if (match.lookingAt()) {
                    completed = new Counts(Long.parseLong(match.group("read")), Long.parseLong(match.group("written")));
                }
            }
            int status = process.waitFor();
            if (status != 0) throw new IOException(step.profile + ": Failed (exit code " + status + ")");
            if (completed == null) {
                throw new IOException(step.profile + ": Failed (exit code 0 without a completion report)");
            }
            return completed;
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
    }
}
