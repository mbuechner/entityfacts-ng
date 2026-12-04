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
    private static final Pattern COUNTS = Pattern.compile(
            "\\S+ INFO Dump (progress|complete|stopped) \\| Written (\\d+) \\| (?:PICA|NDJSON) (\\d+) read \\|");

    /** Completed input and output totals used to detect a partial index before the build starts. */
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
        for (String step : List.of("download", "jsonld", "sparkey")) {
            if (!Files.isRegularFile(jobs.resolve(step).resolve(".env"))) {
                throw new IOException(step + ": missing .env mount");
            }
        }
        Path selection = work.resolve("data/gnd-auswahl.pica.gz");
        run(jobs.resolve("download"), jar, "--format", "pica", "--output", selection.toString(), "--gzip=true");
        Counts exported = run(jobs.resolve("jsonld"), jar, "--format", "ndjson", "--input", selection.toString(),
                "--output", dump.toString(), "--gzip=true", "--commons-cache-path", "../../data/.entityfacts-cache/commons.sqlite");
        // The index reads the finished dump. Release the download's temporary disk space first.
        Files.delete(selection);
        Counts indexed = run(jobs.resolve("sparkey"), jar, "--format", "sparkey", "--input", dump.toString(),
                "--output", snapshot.toString());
        if (indexed.read() != exported.written() || indexed.written() != exported.written()) {
            throw new IOException("Sparkey did not index every row of the generated NDJSON dump");
        }
    }

    private static Counts run(Path directory, Path jar, String... options) throws IOException, InterruptedException {
        String step = directory.getFileName().toString();
        System.out.println("Starting " + step);
        var java = Path.of(System.getProperty("java.home"), "bin", "java");
        var command = new ArrayList<>(List.of(java.toString(), "-jar", jar.toString()));
        command.addAll(List.of(options));
        Process process = new ProcessBuilder(command).directory(directory.toFile())
                .redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        Counts completed = null;
        // The configuration report and third-party errors can contain values from the private profile.
        // Only print the step and numeric counters. The CLI emits completion even with periodic logging off.
        try (var messages = process.errorReader(StandardCharsets.UTF_8)) {
            process.getOutputStream().close();
            String line;
            while ((line = messages.readLine()) != null) {
                var match = COUNTS.matcher(line);
                if (match.lookingAt()) {
                    var counts = new Counts(Long.parseLong(match.group(3)), Long.parseLong(match.group(2)));
                    System.out.printf("%s: %d read, %d written%n", step, counts.read(), counts.written());
                    if ("complete".equals(match.group(1))) completed = counts;
                }
            }
            int status = process.waitFor();
            if (status != 0) throw new IOException(step + " exited with status " + status);
            if (completed == null) throw new IOException(step + " did not report completion");
            return completed;
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
    }
}
