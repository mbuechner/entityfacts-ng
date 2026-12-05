/*
 * SPDX-License-Identifier: Apache-2.0
 * Project contact: Michael Büchner, Deutsche Digitale Bibliothek (https://github.com/mbuechner)
 * Project development assisted by OpenAI Codex (GPT-6).
 */
package io.github.mbuechner.entityfacts.ng.cli;

import com.spotify.sparkey.Sparkey;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.GZIPInputStream;

import static java.nio.charset.StandardCharsets.UTF_8;
import static io.github.mbuechner.entityfacts.ng.cli.DumpLogAssertions.assertTimestampedRun;
import static io.github.mbuechner.entityfacts.ng.testing.DumpFixtures.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Exercises all three job profiles with the packaged CLI and a loopback CATMIR server. Failed
 * transfers must leave the published selection intact.
 */
class CatmirDumpIT {
    private static final Path JAR = Path.of("target/entityfacts-ng-dump-tool.jar").toAbsolutePath();
    private final HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    private final String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    @TempDir Path directory;

    CatmirDumpIT() throws IOException {}

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    @Test
    void downloadsOnceAndIndexesExactlyTheGzippedDumpProducedByTheJsonLdJob() throws Exception {
        for (String name : List.of("download", "jsonld", "sparkey")) {
            Path job = Path.of("jobs", name);
            Files.createDirectories(directory.resolve(job));
            Files.copy(Path.of("..").resolve(job).resolve(".env.example"), directory.resolve(job).resolve(".env"));
        }
        // Local fixtures start with a field separator. CATMIR starts directly with a field tag.
        String organisation = record(ORGANISATION).substring(1) + "050G \u001fbBücherei\nLesesaal\u001e";
        String place = record(PLACE).substring(1);
        String redirect = record(FAMILY).substring(1) + "008@ \u001fazu\u001e";
        String deletion = record(EVENT).substring(1) + "008@ \u001fazd\u001e";
        byte[] response = (String.join("\n", EXCLUDED.substring(1), redirect, organisation, deletion, place)
                + '\n').getBytes(UTF_8);
        var requests = new AtomicInteger();
        var request = new AtomicReference<String>();
        server.createContext("/records", exchange -> {
            requests.incrementAndGet();
            request.set(exchange.getRequestMethod() + " " + exchange.getRequestURI());
            answer(exchange, 200, response, 0); // Chunked HTTP, as for a stream of unknown size.
        });
        server.start();

        Path data = Files.createDirectory(directory.resolve("data"));
        Path selection = data.resolve("gnd-auswahl.pica.gz");
        Files.writeString(selection, "previous selection");
        var download = runIn(directory.resolve("jobs/download"), "--catmir-url", baseUrl + "/records");
        assertEquals(0, download.exit(), download.log());
        assertEquals("GET /records?expansion=offline", request.get());
        assertTrue(download.log().contains("Written 2 | PICA 5 read"), download.log());
        assertTrue(download.log().contains("CATMIR identity (" + response.length + " HTTP bytes)"), download.log());
        var gzipSetting = Files.readAllLines(directory.resolve("jobs/download/.env"), UTF_8).stream()
                .filter(line -> line.startsWith("GZIP_LEVEL=")).findFirst().orElseThrow();
        assertTrue(download.log().contains(gzipSetting + " (.env)"), download.log());
        try (var gzip = new GZIPInputStream(Files.newInputStream(selection))) {
            assertArrayEquals((organisation + '\u001d' + place + '\u001d').getBytes(UTF_8), gzip.readAllBytes());
        }
        var json = runIn(directory.resolve("jobs/jsonld"), "--offline");
        assertEquals(0, json.exit(), json.log());
        Path dump = data.resolve("entityfacts.ndjson.gz");
        List<String> dumpedLines;
        try (var gzip = new GZIPInputStream(Files.newInputStream(dump))) {
            dumpedLines = new String(gzip.readAllBytes(), UTF_8).lines().toList();
            var objects = dumpedLines.stream().map(JSON::readTree).toList();
            assertEquals(List.of("organisation", "place"), objects.stream()
                    .map(node -> node.required("@type").asString()).toList());
            assertEquals("https://d-nb.info/gnd/4018118-2",
                    objects.getFirst().required("placeOfBusiness").get(0).required("@id").asString());
        }

        // A separate index job only has the published NDJSON available.
        Files.delete(selection);
        var savedDump = Files.readAllBytes(dump);
        var sparkey = runIn(directory.resolve("jobs/sparkey"));
        assertEquals(0, sparkey.exit(), sparkey.log());
        try (var reader = Sparkey.open(data.resolve("entityfacts.sparkey/records.spi").toFile())) {
            assertEquals(dumpedLines.getFirst(), reader.getAsString(ORGANISATION));
            assertEquals(dumpedLines.getLast(), reader.getAsString(PLACE));
            assertNull(reader.getAsString("123"));
            assertNull(reader.getAsString(FAMILY));
            assertNull(reader.getAsString(EVENT));
        }
        assertEquals(1, requests.get());
        assertArrayEquals(savedDump, Files.readAllBytes(dump));
    }

    @Test
    void excludesThePendingRedirectWithTwoPreferredNamesFromDownloadAndDirectJsonLdExport() throws Exception {
        // Reduced PICA from the 2026-12-05 failure, before the GND change service shortened the redirect.
        String redirect = """
                002@ $0Tp3
                003@ $01198704225
                007K $agnd$01198704225
                008@ $au
                028A $PLy Thi Hai Tran
                028A $dLy Thi Hai$aTran
                039I $01137329416
                """.replace('$', '\u001f').replace('\n', '\u001e');
        String target = """
                002@ $0Tp3
                003@ $01137329416
                003U $ahttp://d-nb.info/gnd/1137329416
                007K $agnd$01137329416
                028A $dThi Hai Ly$aTran
                """.replace('$', '\u001f').replace('\n', '\u001e');
        byte[] response = (redirect + '\n' + target + '\n').getBytes(UTF_8);
        server.createContext("/records", exchange -> answer(exchange, 200, response, response.length));
        server.start();

        var download = run("--catmir-url", baseUrl + "/records", "--format", "pica", "--output", "-");
        assertEquals(0, download.exit(), download.log());
        assertTrue(download.log().contains("PICA_EXCLUDE_STATUS=u,d,zu,zd (default)"), download.log());
        assertEquals(target + '\u001d', Files.readString(download.stdout()));

        // An explicitly empty status list keeps the redirect in PICA. JSON-LD still skips it.
        Files.writeString(directory.resolve(".env"), "PICA_EXCLUDE_STATUS=\n");
        var unfiltered = run("--catmir-url", baseUrl + "/records", "--format", "pica", "--output", "pair.pica");
        assertEquals(0, unfiltered.exit(), unfiltered.log());
        assertEquals(redirect + '\u001d' + target + '\u001d', Files.readString(directory.resolve("pair.pica")));
        var mapped = run("--input", "pair.pica", "--offline", "--strict-json-validation=true", "--output", "-");
        assertEquals(0, mapped.exit(), mapped.log());
        assertFalse(mapped.log().contains("PICA_EXCLUDE_STATUS="), mapped.log());
        var lines = Files.readAllLines(mapped.stdout());
        assertEquals(1, lines.size());
        var person = JSON.readTree(lines.getFirst());
        assertEquals("https://d-nb.info/gnd/1137329416", person.required("@id").asString());
        assertEquals("Thi Hai Ly Tran", person.required("preferredName").asString());
    }

    @Test
    void rejectsCatmirWithMappedOutputsBeforeRequestingDataOrOpeningTheTarget() throws Exception {
        var requests = new AtomicInteger();
        server.createContext("/records", exchange -> {
            requests.incrementAndGet();
            answer(exchange, 200, new byte[0], -1);
        });
        server.start();

        for (String format : List.of("ndjson", "array", "sparkey")) {
            Path target = directory.resolve("result-" + format);
            var run = run("--catmir-url", baseUrl + "/records", "--format", format, "--offline",
                    "--output", target.toString());
            assertNotEquals(0, run.exit(), format);
            assertTrue(run.log().contains("FORMAT=pica"), run.log());
            assertTrue(run.log().contains("INPUT"), run.log());
            assertEquals(0, requests.get(), format);
            assertFalse(Files.exists(target), format);
            assertEquals(0, Files.size(run.stdout()));
        }
    }

    @Test
    void reportsProgressWhileWaitingForCatmirAndWritesOnlyPicaToStdout() throws Exception {
        String place = record(PLACE).substring(1);
        byte[] response = (place + '\n').getBytes(UTF_8);
        server.createContext("/records", exchange -> {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
            while (System.nanoTime() < deadline && !Files.readString(directory.resolve("cli.log"),
                    java.nio.charset.StandardCharsets.ISO_8859_1).contains("Dump progress")) {
                try {
                    Thread.sleep(25);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IOException(interrupted);
                }
            }
            answer(exchange, 200, response, response.length);
        });
        server.start();
        var run = run("--catmir-url", baseUrl + "/records", "--format", "pica", "--output", "-",
                "--dump-progress-interval-seconds", "1");
        assertEquals(0, run.exit(), run.log());
        assertTimestampedRun(run.log());
        assertTrue(run.log().contains("Dump progress | Written 0 | PICA 0 read"), run.log());
        assertTrue(run.log().contains("CATMIR pending (0 HTTP bytes) | interval: 0.0 PICA/s, 0.0 written/s, 0.00 MiB/s"), run.log());
        assertTrue(run.log().contains("Dump complete | Written 1 | PICA 1 read"), run.log());
        assertTrue(run.log().contains("CATMIR identity (" + response.length + " HTTP bytes) | average:"), run.log());
        // The server waits for the first scheduled report, at least one second into the job.
        assertFalse(run.log().contains("Total elapsed time: 00:00:00."), run.log());
        assertArrayEquals((place + '\u001d').getBytes(UTF_8), Files.readAllBytes(run.stdout()));
    }

    @Test
    void failedResponsesKeepThePublishedSelection() throws Exception {
        String first = record(ORGANISATION).substring(1) + '\n';
        byte[] complete = first.getBytes(UTF_8);
        byte[] incomplete = (first + "002@ \u001f0Tp").getBytes(UTF_8);
        server.createContext("/unavailable", exchange -> answer(exchange, 503, complete, complete.length));
        server.createContext("/incomplete-record", exchange -> answer(exchange, 200, incomplete, incomplete.length));
        server.createContext("/interrupted-transfer", exchange -> {
            // Disconnect after a complete PICA record but before the advertised HTTP body is complete.
            exchange.getResponseHeaders().set("Connection", "close");
            answer(exchange, 200, complete, complete.length + 100);
        });
        server.start();

        Path selection = directory.resolve("selection.pica.gz");
        byte[] previous = "previous selection".getBytes(UTF_8);
        Files.write(selection, previous);
        for (String path : List.of("/unavailable", "/incomplete-record", "/interrupted-transfer")) {
            var result = run("--catmir-url", baseUrl + path, "--catmir-prefetch", "--format", "pica",
                    "--output", selection.toString());
            assertNotEquals(0, result.exit(), path);
            assertTrue(result.log().contains("Dump stopped"), result.log());
            assertFalse(result.log().contains("Dump complete"), result.log());
            assertArrayEquals(previous, Files.readAllBytes(selection), path);
            try (var partial = Files.newDirectoryStream(directory, "*.part")) {
                assertFalse(partial.iterator().hasNext(), path);
            }
        }
    }

    @Test
    void reportsTheCatmirSourceWithoutUrlCredentialsOrQuerySecrets() throws Exception {
        byte[] response = (record(PLACE).substring(1) + '\n').getBytes(UTF_8);
        server.createContext("/records", exchange -> answer(exchange, 200, response, response.length));
        server.start();
        String endpoint = "http://private-user:private-password@127.0.0.1:" + server.getAddress().getPort()
                + "/records?token=private-query-value";
        var result = run("--catmir-url", endpoint, "--format", "pica", "--offline", "--output", "selection.pica");
        assertEquals(0, result.exit(), result.log());
        assertTrue(result.log().contains("CATMIR_URL="), result.log());
        var invalid = run("--catmir-url", endpoint + " invalid", "--format", "pica", "--output", "selection.pica");
        assertNotEquals(0, invalid.exit());
        assertTrue(invalid.log().contains("Invalid URI in CATMIR_URL"), invalid.log());
        for (String secret : List.of("private-user", "private-password", "private-query-value")) {
            assertFalse(result.log().contains(secret));
            assertFalse(invalid.log().contains(secret));
        }
    }

    @Test
    void downloadRequiresExpandedPicaAsTheCatmirInputFormat() throws IOException {
        String expanded = baseUrl + "/records?json=false&expansion=offline";
        assertEquals(expanded, parse("--catmir-url", expanded, "--format", "pica").catmirUrl().toString());
        for (String query : List.of("json=true", "expansion=none")) {
            assertThrows(IllegalArgumentException.class, () -> parse("--catmir-url", baseUrl + "/records?" + query, "--format", "pica"));
        }
    }

    @Test
    void enablesReadAheadOnlyForCatmirAndHonorsCliOverrides() throws IOException {
        var env = Map.of("CATMIR_URL", baseUrl + "/records", "FORMAT", "pica", "CATMIR_PREFETCH", "true");
        Path config = directory.resolve(".env");
        assertTrue(DumpOptions.from(DumpCli.parse(), env, config).catmirPrefetch());
        assertFalse(DumpOptions.from(DumpCli.parse("--catmir-prefetch=false"), env, config).catmirPrefetch());
        assertFalse(DumpOptions.from(DumpCli.parse("--input", "local.pica"), env, config).catmirPrefetch());
    }

    @Test
    void rejectsSpecifyingBothInputSources() {
        assertThrows(IllegalArgumentException.class, () -> parse(
                "--input", "input.pica", "--catmir-url", baseUrl + "/records", "--format", "pica"));
        assertThrows(IllegalArgumentException.class, () -> DumpOptions.from(DumpCli.parse(),
                Map.of("INPUT", "input.pica", "CATMIR_URL", baseUrl + "/records"), directory.resolve(".env")));
    }

    private DumpOptions parse(String... args) throws IOException {
        return DumpOptions.from(DumpCli.parse(args), Map.of(), directory.resolve(".env"));
    }

    private static void answer(HttpExchange exchange, int status, byte[] payload, long declaredLength)
            throws IOException {
        try (exchange) {
            exchange.getResponseHeaders().set("Content-Type", "text/plain;charset=utf-8");
            exchange.sendResponseHeaders(status, declaredLength);
            exchange.getResponseBody().write(payload);
        }
    }

    private Result run(String... args) throws Exception {
        return runIn(directory, args);
    }

    private Result runIn(Path workingDirectory, String... args) throws Exception {
        boolean windows = System.getProperty("os.name").startsWith("Windows");
        var java = Path.of(System.getProperty("java.home"), "bin", windows ? "java.exe" : "java");
        var command = new ArrayList<>(List.of(java.toString(), "-Dstderr.encoding=UTF-8",
                "-jar", JAR.toString()));
        command.addAll(List.of(args));
        Path log = directory.resolve("cli.log");
        Path stdout = directory.resolve("cli.stdout");
        var builder = new ProcessBuilder(command).directory(workingDirectory.toFile())
                .redirectError(log.toFile()).redirectOutput(stdout.toFile());
        clearDumpEnvironment(builder);
        var process = builder.start();
        try {
            assertTrue(process.waitFor(30, TimeUnit.SECONDS), "CLI timed out");
            return new Result(process.exitValue(), Files.readString(log), stdout);
        } finally {
            process.destroyForcibly();
        }
    }

    /**
     * Captured result of one packaged job against the loopback server.
     * @param exit process exit status
     * @param log decoded stderr with progress and diagnostics
     * @param stdout file containing the raw output, which may be compressed
     */
    private record Result(int exit, String log, Path stdout) {}
}
