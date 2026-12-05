/*
 * SPDX-License-Identifier: Apache-2.0
 * Project contact: Michael Büchner, Deutsche Digitale Bibliothek (https://github.com/mbuechner)
 * Project development assisted by OpenAI Codex (GPT-6).
 */
package io.github.mbuechner.entityfacts.ng.cli;

import java.io.File;
import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Driver;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.ServiceLoader;
import java.util.concurrent.TimeUnit;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

import com.spotify.sparkey.CompressionType;
import com.spotify.sparkey.Sparkey;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static java.nio.charset.StandardCharsets.UTF_8;
import static io.github.mbuechner.entityfacts.ng.cli.DumpLogAssertions.assertTimestampedRun;
import static io.github.mbuechner.entityfacts.ng.testing.DumpFixtures.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Launches the shaded JAR in an isolated working directory to test resource discovery, exit
 * codes, stdout and atomic publication.
 */
class ExecutableJarIT {
    private static final Path JAR = Path.of("target/entityfacts-ng-dump-tool.jar").toAbsolutePath();
    @TempDir Path directory;

    @Test
    void mapsTheSelectionUsingOnlyDotenv() throws Exception {
        writeInput(List.of(record(PLACE), record(PERSON), record(EVENT)));
        Files.writeString(directory.resolve(".env"), """
                # All settings are relative to the process working directory.
                INPUT=input.pica
                OUTPUT="selected records.json"
                FORMAT=array
                GZIP=true
                IDS=%s,%s
                NUM_RECORDS=1
                BATCH_SIZE=2
                LANGUAGE=en
                OFFLINE=true
                """.formatted(PERSON, EVENT));
        Result result = run(Map.of());
        assertEquals(0, result.exit(), result.errors());
        assertFalse(Files.exists(directory.resolve(".entityfacts-cache")));
        try (var gzip = new GZIPInputStream(Files.newInputStream(directory.resolve("selected records.json")))) {
            var array = JSON.readTree(gzip.readAllBytes());
            assertTrue(array.isArray());
            assertEquals(1, array.size());
            assertEquals("https://d-nb.info/gnd/" + PERSON, array.get(0).required("@id").asString());
            assertTrue(array.get(0).required("dateOfBirth").asString().contains("June"));
        }
    }

    @Test
    void reportsTheMissingInputFromTheEnvironmentAndReadsTheProfileWhenItIsCleared() throws Exception {
        writeInput(List.of(record(PLACE)));
        Files.writeString(directory.resolve(".env"), """
                INPUT=input.pica
                OUTPUT=-
                OFFLINE=true
                """);

        var failed = run(Map.of("INPUT", "missing.pica"));
        assertNotEquals(0, failed.exit());
        String missingPath = directory.resolve("missing.pica").toAbsolutePath().normalize().toString();
        assertTrue(failed.errors().lines().anyMatch(line ->
                line.contains("INPUT from environment") && line.contains(missingPath)), failed.errors());

        var recovered = run(Map.of());
        assertEquals(0, recovered.exit(), recovered.errors());
        assertEquals("https://d-nb.info/gnd/" + PLACE,
                JSON.readTree(Files.readAllBytes(recovered.stdout())).required("@id").asString());
    }

    @Test
    void indexesCustomDocumentUrlsOfActiveRecordsInAnIndependentJob() throws Exception {
        String base = "https://records.example:8443/catalog/facts";
        String withoutEntityUri = "\u001e002@ \u001f0Tp\u001e003@ \u001f0123\u001e007K \u001fagnd\u001f0123\u001e";
        String redirect = record(FAMILY) + "008@ \u001fazu\u001e";
        String deletion = record(EVENT) + "008@ \u001fazd\u001e";
        writeInput(List.of(redirect, record(ORGANISATION), deletion, withoutEntityUri));
        var mapped = run("--offline", "--base-url", base, "--output", "records.ndjson",
                "--ids", String.join(",", FAMILY, ORGANISATION, EVENT, "123"), "--num-records", "2");
        assertEquals(0, mapped.exit(), mapped.errors());
        var lines = Files.readAllLines(directory.resolve("records.ndjson"));
        assertEquals(2, lines.size());
        var first = JSON.readTree(lines.get(0));
        assertEquals("https://d-nb.info/gnd/" + ORGANISATION, first.required("@id").asString());
        assertEquals("https://creativecommons.org/publicdomain/zero/1.0/", first.at("/describedBy/license").asString());
        assertEquals(base + "/" + ORGANISATION, first.at("/describedBy/@id").asString());
        assertEquals(base + "/context/v1/entityfacts.jsonld", first.required("@context").asString());
        assertFalse(JSON.readTree(lines.get(1)).has("@id"));
        assertEquals(base + "/123", JSON.readTree(lines.get(1)).at("/describedBy/@id").asString());

        var indexed = run(Map.of(), "--input", "records.ndjson", "--format", "sparkey", "--output", "snapshot");
        assertEquals(0, indexed.exit(), indexed.errors());
        try (var index = Sparkey.open(directory.resolve("snapshot/records.spi").toFile())) {
            assertEquals(lines.get(0), index.getAsString(ORGANISATION));
            assertEquals(lines.get(1), index.getAsString("123"));
        }
    }

    @Test
    void cliOverridesDirectEnvironmentThenAliasesThenDotenv() throws Exception {
        writeInput(List.of(record(PERSON), record(EVENT), record(PLACE)));
        Files.writeString(directory.resolve(".env"), """
                CATMIR_URL=http://127.0.0.1:1/records
                FORMAT=pica
                GZIP=true
                IDS=%s
                NUM_RECORDS=0
                OUTPUT=from-file.pica
                """.formatted(PERSON));
        var overrides = Map.of("INPUT", "input.pica", "ENTITYFACTS_CATMIR_URL", "http://127.0.0.1:2/records",
                "IDS", EVENT, "ENTITYFACTS_IDS", PLACE, "ENTITYFACTS_NUM_RECORDS", "1",
                "OUTPUT", "from-environment.pica");
        Result result = run(overrides, "-o", "from-cli.pica", "--gzip=false");
        assertEquals(0, result.exit(), result.errors());
        assertEquals(record(EVENT) + '\u001d', Files.readString(directory.resolve("from-cli.pica")));
        assertFalse(Files.exists(directory.resolve("from-file.pica")));
        assertFalse(Files.exists(directory.resolve("from-environment.pica")));
    }

    @Test
    void replacesThePicaStatusExclusionsFromDotenvEnvironmentAndCommandLine() throws Exception {
        String redirect = record(FAMILY) + "008@ \u001fau\u001e";
        String split = record(PLACE) + "008@/01 \u001fas\u001e";
        String partialSplit = record(EVENT) + "008@ \u001fag\u001e";
        String uppercase = record(PERSON) + "008@ \u001faS\u001e";
        writeInput(List.of(redirect, split, partialSplit, uppercase));
        Files.writeString(directory.resolve(".env"), "INPUT=input.pica\nFORMAT=pica\nOUTPUT=-\nPICA_EXCLUDE_STATUS=s, g\n");

        var profile = run(Map.of());
        assertEquals(0, profile.exit(), profile.errors());
        assertEquals(redirect + '\u001d' + uppercase + '\u001d', Files.readString(profile.stdout()));

        var override = Map.of("PICA_EXCLUDE_STATUS", "u");
        var environment = run(override);
        assertEquals(0, environment.exit(), environment.errors());
        assertEquals(split + '\u001d' + partialSplit + '\u001d' + uppercase + '\u001d', Files.readString(environment.stdout()));

        var cli = run(override, "--pica-exclude-status=g,u");
        assertEquals(0, cli.exit(), cli.errors());
        assertEquals(split + '\u001d' + uppercase + '\u001d', Files.readString(cli.stdout()));
    }

    @Test
    void runsFromProcessVariablesAloneWhenDotenvIsAbsent() throws Exception {
        writeInput(List.of(record(PERSON), record(EVENT)));
        var result = run(Map.of("INPUT", "input.pica", "FORMAT", "array", "OUTPUT", "-", "OFFLINE", "true", "IDS", EVENT));
        assertEquals(0, result.exit(), result.errors());
        var array = JSON.readTree(Files.readAllBytes(result.stdout()));
        assertTrue(array.isArray());
        assertEquals(1, array.size());
        assertEquals("https://d-nb.info/gnd/" + EVENT, array.get(0).required("@id").asString());
    }

    @Test
    void convertsTheDefaultLocalDumpWithNoCommandLineOrDotenv() throws Exception {
        try (var gzip = new GZIPOutputStream(Files.newOutputStream(directory.resolve("gnd-auswahl.pica.gz")))) {
            gzip.write((record(PERSON) + '\u001d' + record(EVENT) + '\u001d').getBytes(UTF_8));
        }
        var result = run(Map.of("OFFLINE", "true"));
        assertEquals(0, result.exit(), result.errors());
        assertEquals(0, Files.size(result.stdout()));
        assertTrue(result.errors().contains("INPUT=gnd-auswahl.pica.gz (default)"), result.errors());
        try (var gzip = new GZIPInputStream(Files.newInputStream(directory.resolve("gnd-auswahl.ndjson.gz")))) {
            var records = new String(gzip.readAllBytes(), UTF_8).lines().map(JSON::readTree).toList();
            assertEquals(List.of("person", "event"), records.stream().map(row -> row.required("@type").asString()).toList());
            assertEquals("6. Juni 1875", records.getFirst().required("dateOfBirth").asString());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"DATABASE_URL", "DATABASE_USERNAME", "DATABASE_PASSWORD"})
    void requiresEachDatabaseSettingBeforeOpeningTheDatabaseForAConversion(String missing) throws Exception {
        writeInput(List.of(record(PLACE)));
        var env = new HashMap<>(Map.of("INPUT", "input.pica", "DATABASE_URL", "jdbc:sqlite:unused.sqlite",
                "DATABASE_USERNAME", "test-user", "DATABASE_PASSWORD", "test-password"));
        env.remove(missing);
        var result = run(env);
        assertNotEquals(0, result.exit());
        assertTrue(result.errors().contains(missing + " is missing"), result.errors());
        assertTimestampedRun(result.errors());
        assertFalse(Files.exists(directory.resolve("unused.sqlite")));
        assertFalse(Files.exists(directory.resolve("gnd-auswahl.ndjson.gz")));
    }

    @Test
    void reportsEffectiveSettingsOnStderrAndWritesOnlyRecordsToStdout() throws Exception {
        writeInput(List.of(record(PLACE), record(PERSON), record(EVENT)));
        Files.writeString(directory.resolve(".env"), """
                INPUT=input.pica
                OUTPUT=from-file.ndjson
                NUM_RECORDS=1
                DATABASE_URL=jdbc:mysql://localhost/entityfacts?token=database-query-secret
                DATABASE_USERNAME=private-database-user
                DATABASE_PASSWORD=private-database-password
                """);
        var result = run(Map.of("NUM_RECORDS", "3", "OFFLINE", "true", "DUMP_PROGRESS_INTERVAL_SECONDS", "0"),
                "-n", "2", "--output", "-");
        assertEquals(0, result.exit(), result.errors());
        String report = result.errors();
        assertTimestampedRun(report);
        assertTrue(report.contains("Dump configuration"), report);
        assertTrue(report.contains("INPUT=input.pica (.env)"), report);
        assertTrue(report.contains("NUM_RECORDS=2 (command line)"), report);
        assertTrue(report.contains("OUTPUT=- (command line)"), report);
        assertTrue(report.contains("OFFLINE=true (environment)"), report);
        assertTrue(report.contains("FORMAT=ndjson (default)"), report);
        assertFalse(report.contains("Dump progress"), report);
        var summaries = report.lines().filter(line -> line.contains("Dump complete |")).toList();
        assertEquals(1, summaries.size(), report);
        assertTrue(summaries.getFirst().contains("Written 2"), report);
        assertTrue(summaries.getFirst().contains("PICA 2 read"), report);
        for (String secret : List.of("database-query-secret", "private-database-user", "private-database-password")) {
            assertFalse(report.contains(secret));
        }
        var ids = Files.readAllLines(result.stdout()).stream()
                .map(line -> JSON.readTree(line).required("@id").asString()).toList();
        assertEquals(List.of("https://d-nb.info/gnd/" + PLACE, "https://d-nb.info/gnd/" + PERSON), ids);
        assertFalse(Files.exists(directory.resolve("from-file.ndjson")));
    }

    @Test
    void invalidConfigurationPreservesOutputAndDoesNotEchoSecrets() throws Exception {
        writeInput(List.of(record(PERSON)));
        String secret = "test-password=#sensitive";
        Files.writeString(directory.resolve(".env"), """
                INPUT=input.pica
                OUTPUT=previous.json
                OFFLINE=invalid
                DATABASE_PASSWORD='%s'
                """.formatted(secret));
        Path output = directory.resolve("previous.json");
        Files.writeString(output, "previous output");
        var result = run(Map.of());
        assertNotEquals(0, result.exit());
        assertTrue(result.errors().contains("Dump aborted: OFFLINE must be true or false"), result.errors());
        assertTimestampedRun(result.errors());
        assertFalse(result.errors().contains(secret));
        assertEquals("previous output", Files.readString(output));
        Result help = run(Map.of(), "--preserve-order", "--help");
        assertEquals(0, help.exit(), help.errors());
        String usage = Files.readString(help.stdout(), UTF_8);
        assertTrue(usage.stripLeading().startsWith("Usage:"), usage);
        assertTrue(usage.contains("Show this help"), usage);
        assertTrue(usage.contains("--catmir-url"));
        assertFalse(usage.contains("--env-file"));
        assertFalse(usage.contains("--preserve-order"));
        assertFalse(usage.contains(secret));
        assertFalse(usage.contains("Dump configuration"));
        assertFalse(help.errors().contains("Dump configuration"));
        assertFalse(help.errors().contains("Total elapsed time"));
        assertFalse(usage.contains("Total elapsed time"));
    }

    @Test
    void rejectsPassingAnEnvironmentFileOnTheCommandLine() throws Exception {
        writeInput(List.of(record(PERSON)));
        Files.writeString(directory.resolve("alternate.env"), "OFFLINE=true\n");
        // This locale normally formats the timestamp with non-ASCII digits.
        var result = launch(Map.of(), List.of("-Duser.language=ar", "-Duser.country=EG", "-jar", JAR.toString()),
                "--env-file", "alternate.env");
        assertNotEquals(0, result.exit());
        assertTrue(result.errors().contains("--env-file"), result.errors());
        assertTimestampedRun(result.errors());
    }

    @ParameterizedTest
    @ValueSource(strings = {"ndjson", "array"})
    void strictValidationProtectsTheMappedOutputAndCanBeDisabled(String format) throws Exception {
        // Override only the person mapping so the duplicate-key test is independent of the production rules.
        Path rules = directory.resolve("test-mapping");
        Files.createDirectories(rules.resolve("v1"));
        Files.writeString(rules.resolve("v1/tp2json.xml"), """
                <metamorph version="1" entityMarker="." xmlns="http://www.culturegraph.org/metamorph">
                  <rules>
                    <entity name="relatedPerson[]" flushWith="record">
                      <entity name="" flushWith="007K">
                        <data source="007K.0" name="relationship"><constant value="Rolle-A"/></data>
                        <data source="007K.0" name="relationship"><constant value="Rolle-B"/></data>
                      </entity>
                    </entity>
                  </rules>
                </metamorph>
                """);
        var launcher = List.of("-cp", rules + File.pathSeparator + JAR, JsonDump.class.getName());
        var config = Map.of("INPUT", "input.pica", "FORMAT", format, "OFFLINE", "true", "OUTPUT", "export.json");
        writeInput(List.of(record(EVENT), record(PERSON)));
        Path target = directory.resolve("export.json");
        Files.writeString(target, "previous output");

        var strict = launch(config, launcher);
        assertNotEquals(0, strict.exit());
        assertTrue(strict.errors().contains(PERSON), strict.errors());
        assertTrue(strict.errors().contains("at JSON Pointer /relatedPerson/0/relationship"), strict.errors());
        assertEquals("previous output", Files.readString(target));

        Files.writeString(directory.resolve(".env"), "STRICT_JSON_VALIDATION=true\n");
        var relaxed = launch(config, launcher, "--strict-json-validation=false");
        assertEquals(0, relaxed.exit(), relaxed.errors());
        assertTrue(relaxed.errors().contains("STRICT_JSON_VALIDATION=false (command line)"), relaxed.errors());
        String json = Files.readString(target);
        assertTrue(json.contains("\"Rolle-A\""));
        assertTrue(json.contains("\"Rolle-B\""));
    }

    @Test
    void strictIndexingRejectsDuplicatePayloadKeysUnlessDisabledInDotenv() throws Exception {
        String legacy = "{\"@id\":\"https://d-nb.info/gnd/123\", \"relatedPerson\":[{\"relationship\":\"A\",\"relationship\":\"B\"}]}";
        Files.write(directory.resolve("input.ndjson"), List.of("{\"@id\":\"https://d-nb.info/gnd/456\"}", legacy), UTF_8);
        var options = Map.of("INPUT", "input.ndjson", "FORMAT", "sparkey", "OUTPUT", "snapshot");
        var strict = run(options);
        assertNotEquals(0, strict.exit());
        assertTrue(strict.errors().contains("NDJSON line 2"), strict.errors());
        assertTrue(strict.errors().contains("relationship"), strict.errors());
        assertFalse(Files.exists(directory.resolve("snapshot")));

        Files.writeString(directory.resolve(".env"), "STRICT_JSON_VALIDATION=false\n");
        var relaxed = run(options);
        assertEquals(0, relaxed.exit(), relaxed.errors());
        assertTrue(relaxed.errors().contains("STRICT_JSON_VALIDATION=false (.env)"), relaxed.errors());
        try (var reader = Sparkey.open(directory.resolve("snapshot/records.spi").toFile())) {
            assertArrayEquals(legacy.getBytes(UTF_8), reader.getAsByteArray("123".getBytes(UTF_8)));
        }
    }

    @Test
    void loadsSplitterFourMappingsAndIncludesFromJarInUnrelatedDirectory() throws Exception {
        List<String> ids = List.of(PERSON, PLACE, ORGANISATION, EVENT);
        String dates = "060R $d1875–1955$4datl|060R $a1894$b1955$4datw|"
                .replace('$', '\u001f').replace('|', '\u001e');
        writeInput(List.of(EXCLUDED, record(PERSON) + dates, record(PLACE), record(ORGANISATION), record(EVENT)));
        Result result = run("--offline", "--language", "en", "--batch-size", "2", "--output", "-");
        assertEquals(0, result.exit(), result.errors());
        var objects = Files.readAllLines(result.stdout()).stream().map(JSON::readTree).toList();
        assertEquals(List.of("person", "place", "organisation", "event"),
                objects.stream().map(node -> node.required("@type").asString()).toList());
        assertTrue(objects.getFirst().required("dateOfBirth").asString().contains("June"));
        assertEquals(JSON.readTree("[\"1875–1955\"]"), objects.getFirst().required("dateOfBirthAndDeath"));
        assertEquals(JSON.readTree("[\"1894–1955\"]"), objects.getFirst().required("periodOfActivity"));
        assertEquals(JSON.readTree("""
                [{"type":"Feature","geometry":{"type":"Point","coordinates":["13.416669","52.500000"]}}]
                """), objects.get(1).required("location"));
        for (int i = 0; i < ids.size(); i++) {
            var actual = objects.get(i);
            assertEquals("https://d-nb.info/gnd/" + ids.get(i), actual.required("@id").asString());
            assertTrue(actual.required("preferredName").isString());
            assertTrue(actual.required("associatedCountry").get(0).required("preferredName").isString());
        }
    }

    @Test
    void exportsFilteredOriginalBytesWithoutExternalServices() throws Exception {
        String person = record(PERSON).replace("003@ \u001f0" + PERSON, "003@ \u001f0999")
                .replace("\u001e", "<fe/>").replace("\u001f", "<uf/>");
        String event = record(EVENT);
        writeInput(List.of(EXCLUDED, record(PLACE), person, event, record(ORGANISATION)));
        var result = run("--format", "pica", "--ids", PERSON + "," + EVENT, "--num-records", "1",
                "--output", "filtered.pica.gz");
        assertEquals(0, result.exit(), result.errors());
        assertFalse(Files.exists(directory.resolve(".entityfacts-cache")));
        try (var gzip = new GZIPInputStream(Files.newInputStream(directory.resolve("filtered.pica.gz")))) {
            assertArrayEquals((person + '\u001d').getBytes(UTF_8), gzip.readAllBytes());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void indexesTheCompleteNdjsonDumpVerbatimByBareGndId(boolean snappy) throws Exception {
        String person = "{\"@id\":\"https://d-nb.info/gnd/" + PERSON + "\"}";
        String organisation = "{\"@id\":\"https://d-nb.info/gnd/" + ORGANISATION + "\"}";
        // A shortened redirect record has only its Entity Facts document URI.
        String redirect = "{\"describedBy\":{\"@id\":\"https://hub.culturegraph.org/entityfacts/" + EVENT + "\"}}";
        String revised = "{  \"@id\" : \"https://d-nb.info/gnd/" + PERSON
                + "\", \"preferredName\": \"Geänderte Namensform\", \"describedBy\":"
                + "{\"@id\":\"https://hub.culturegraph.org/entityfacts/" + PERSON + "\",\"valid\":\"2017-06-02T03:04:05Z\"} }";
        // Exceed the PICA conversion's default limit. An unfiltered index must include every line.
        var lines = new ArrayList<>(Collections.nCopies(499, person));
        lines.add(organisation);
        lines.add(redirect);
        lines.add(revised);
        Files.write(directory.resolve("input.ndjson"), lines, UTF_8);

        var options = Map.of("INPUT", "input.ndjson", "FORMAT", "sparkey", "OUTPUT", "snapshot");
        var result = snappy ? run(options) : run(options, "--sparkey-snappy=false");
        assertEquals(0, result.exit(), result.errors());
        assertEquals(0, Files.size(result.stdout()));
        assertTimestampedRun(result.errors());
        assertTrue(result.errors().contains("Dump complete | Written 502 | NDJSON 502 read"), result.errors());
        Path snapshot = directory.resolve("snapshot");
        var header = Sparkey.getLogHeader(snapshot.resolve("records.spl").toFile());
        if (snappy) {
            assertTrue(result.errors().contains("SPARKEY_SNAPPY=true (default)"), result.errors());
            assertEquals(CompressionType.SNAPPY, header.getCompressionType());
            assertEquals(8192, header.getCompressionBlockSize());
        } else {
            assertTrue(result.errors().contains("SPARKEY_SNAPPY=false (command line)"), result.errors());
            assertEquals(CompressionType.NONE, header.getCompressionType());
            assertEquals(0, header.getCompressionBlockSize());
        }
        try (var reader = Sparkey.open(snapshot.resolve("records.spi").toFile())) {
            var digest = MessageDigest.getInstance("SHA-256");
            for (var entry : Map.of(ORGANISATION, organisation, EVENT, redirect, PERSON, revised).entrySet()) {
                String id = entry.getKey();
                String line = entry.getValue();
                assertEquals(line, reader.getAsString(id), id);
                String expectedTag = "\"" + HexFormat.of().formatHex(digest.digest(line.getBytes(UTF_8))) + "\"";
                assertEquals(expectedTag, reader.getAsString("etag:" + id), id);
            }
            assertNull(reader.getAsString(PLACE));
            assertNull(reader.getAsString("etag:" + PLACE));
            assertNull(reader.getAsString("https://d-nb.info/gnd/" + PERSON));
        }
    }

    @Test
    void publishesAnEmptyReadableIndexAndProtectsItsDirectoryOnARepeatExport() throws Exception {
        var input = Map.of("INPUT", "input.ndjson");
        Files.writeString(directory.resolve("input.ndjson"), "{\"@id\":\"https://d-nb.info/gnd/" + EVENT + "\"}\n");
        var empty = run(input, "--format", "sparkey", "-n", "0", "--output", "snapshot");
        assertEquals(0, empty.exit(), empty.errors());
        Path index = directory.resolve("snapshot/records.spi");
        var repeat = run(input, "--format", "sparkey", "--output", "snapshot");
        assertNotEquals(0, repeat.exit());
        try (var reader = Sparkey.open(index.toFile())) {
            assertNull(reader.getAsString(EVENT));
            assertFalse(reader.iterator().hasNext());
        }
    }

    @Test
    void discardsPartialSparkeyOutputAfterALateFailure() throws Exception {
        Files.write(directory.resolve("input.ndjson"), List.of(
                "{\"@id\":\"https://d-nb.info/gnd/" + PERSON + "\"}", "{oops}"), UTF_8);
        var result = run(Map.of("INPUT", "input.ndjson"), "--format", "sparkey", "--output", "snapshot");
        assertNotEquals(0, result.exit());
        assertTrue(result.errors().contains("NDJSON line 2"), result.errors());
        assertFalse(Files.exists(directory.resolve("snapshot")));
        try (var paths = Files.list(directory)) {
            assertEquals(List.of("input.ndjson", "stderr", "stdout"),
                    paths.map(path -> path.getFileName().toString()).sorted().toList());
        }
    }

    @Test
    void skipsDatabaseAndCommonsCacheWhenIndexingWithoutTheOfflineFlag() throws Exception {
        Files.writeString(directory.resolve("input.ndjson"), "{\"@id\":\"https://d-nb.info/gnd/" + EVENT + "\"}\n");
        var result = run(Map.of("INPUT", "input.ndjson", "DATABASE_URL", "jdbc:sqlite:unused.sqlite",
                "DATABASE_USERNAME", "unused", "DATABASE_PASSWORD", "test-only"), "--format", "sparkey", "--output", "snapshot",
                "--commons-cache-path", "snapshot/commons.sqlite");
        assertEquals(0, result.exit(), result.errors());
        assertFalse(result.errors().contains("Starting enrichment"), result.errors());
        assertFalse(Files.exists(directory.resolve("unused.sqlite")));
        try (var files = Files.list(directory.resolve("snapshot"))) {
            assertEquals(List.of("records.spi", "records.spl"),
                    files.map(path -> path.getFileName().toString()).sorted().toList());
        }
    }

    @Test
    void rejectsStdoutGzipAndAnExistingFileForSparkey() throws Exception {
        var input = Map.of("INPUT", "input.ndjson");
        Files.writeString(directory.resolve("input.ndjson"), "");
        Path existing = directory.resolve("existing");
        Files.writeString(existing, "previous output");
        for (String invalidTarget : List.of("-", "snapshot.gz", "existing")) {
            var result = run(input, "--format", "sparkey", "--output", invalidTarget);
            assertNotEquals(0, result.exit(), invalidTarget);
            assertEquals(0, Files.size(result.stdout()));
        }
        var compressed = run(input, "--format", "sparkey", "--gzip", "--output", "snapshot");
        assertNotEquals(0, compressed.exit());
        assertFalse(Files.exists(directory.resolve("snapshot")));
        assertFalse(Files.exists(directory.resolve("snapshot.gz")));
        assertEquals("previous output", Files.readString(existing));
    }

    @Test
    void streamsGzipToStdoutAndStopsReadingAtTheSelectedLimit() throws Exception {
        writeInput(List.of(EXCLUDED, record(EVENT), "invalid PICA record"));
        var result = run("--offline", "--num-records", "1", "--gzip", "--output", "-");
        assertEquals(0, result.exit(), result.errors());
        try (var gzip = new GZIPInputStream(Files.newInputStream(result.stdout()))) {
            var json = JSON.readTree(gzip.readAllBytes());
            assertEquals("event", json.required("@type").asString());
        }
    }

    @Test
    void stopsOnABrokenPipeBeforeReadingTheInvalidLastRecord() throws Exception {
        String valid = record(PLACE) + '\u001d';
        Files.writeString(directory.resolve("input.pica"), valid.repeat(256) + "unterminated last record");
        var builder = cliProcess(List.of("-jar", JAR.toString()), "--input", "input.pica", "--format", "pica",
                "--output", "-", "--gzip=false");
        var process = builder.start();
        try {
            process.getInputStream().close();
            assertTrue(process.waitFor(30, TimeUnit.SECONDS), "CLI timed out after stdout closed");
            assertNotEquals(0, process.exitValue());
            String log = Files.readString(directory.resolve("stderr"));
            assertTrue(log.contains("Failed to write to standard output"), log);
        } finally {
            process.destroyForcibly();
        }
    }

    @Test
    void writesArraysAndKeepsExistingFileOnLateFailure() throws Exception {
        Path target = directory.resolve("result.json");
        writeInput(List.of(EXCLUDED));
        var empty = run("--offline", "--format", "array", "--output", target.toString());
        assertEquals(0, empty.exit(), empty.errors());
        assertEquals(JSON.readTree("[]"), JSON.readTree(Files.readString(target)));
        writeInput(List.of(record(ORGANISATION), record(EVENT)));
        var populated = run("--offline", "--format", "array", "--batch-size", "1", "--output", target.toString());
        assertEquals(0, populated.exit(), populated.errors());
        var array = JSON.readTree(Files.readString(target));
        assertTrue(array.isArray());
        assertEquals(2, array.size());
        assertEquals("organisation", array.get(0).required("@type").asString());
        assertEquals("event", array.get(1).required("@type").asString());
        String previous = Files.readString(target);
        writeInput(List.of(record(ORGANISATION), "invalid PICA record"));
        var invalid = run("--offline", "--format", "array", "--batch-size", "1", "--output", target.toString());
        assertNotEquals(0, invalid.exit());
        assertFalse(invalid.errors().isBlank());
        assertEquals(previous, Files.readString(target));
    }

    @Test
    void opensAndCleansTheConfiguredCommonsCacheInTheOnlineJar() throws Exception {
        // A nonmatching record opens the production resources without issuing MySQL or Commons lookups.
        writeInput(List.of(EXCLUDED));
        Files.writeString(directory.resolve(".env"), """
                INPUT=input.pica
                DATABASE_URL=jdbc:sqlite::memory:
                DATABASE_USERNAME=test
                DATABASE_PASSWORD=
                COMMONS_CACHE_PATH=images/commons.sqlite
                """);
        Result result = run(Map.of());
        assertEquals(0, result.exit(), result.errors());
        Path cache = directory.resolve("images/commons.sqlite");
        assertTimestampedRun(result.errors());
        String summary = result.errors().lines().filter(line -> line.contains("Dump complete |"))
                .findFirst().orElseThrow(() -> new AssertionError(result.errors()));
        assertTrue(summary.contains("MySQL 0 rows (0 queries)"), summary);
        assertTrue(summary.contains("Wikimedia 0 HTTP requests"), summary);
        assertTrue(summary.contains("SQLite active"), summary);
        assertTrue(Files.isRegularFile(cache));
        // The next run must remove expired rows even when the input never references their titles.
        try (var db = java.sql.DriverManager.getConnection("jdbc:sqlite:" + cache);
             var seed = db.createStatement()) {
            seed.executeUpdate("""
                    INSERT INTO commons_metadata (title, image_info_json, fetched_at_ms)
                    VALUES ('File:Unused.jpg', NULL, 0)
                    """);
        }
        var next = run(Map.of());
        assertEquals(0, next.exit(), next.errors());
        assertTrue(next.errors().contains("Wikimedia 0 HTTP requests"), next.errors());
        try (var db = java.sql.DriverManager.getConnection("jdbc:sqlite:" + cache);
             var query = db.createStatement(); var rows = query.executeQuery("SELECT COUNT(*) FROM commons_metadata")) {
            assertTrue(rows.next());
            assertEquals(0, rows.getInt(1));
        }
    }

    @Test
    void preservesTheCacheAndItsSidecarsWhenSelectedAsDumpOutput() throws Exception {
        writeInput(List.of(record(PERSON)));
        Files.writeString(directory.resolve(".env"), "COMMONS_CACHE_PATH=commons.sqlite\n");
        for (String file : List.of("commons.sqlite", "commons.sqlite-wal", "commons.sqlite-shm", "commons.sqlite-journal")) {
            Path reserved = directory.resolve(file);
            Files.writeString(reserved, "existing cache data");
            Result result = run("--offline", "--output", file);
            assertNotEquals(0, result.exit(), file);
            assertTrue(result.errors().contains("SQLite cache"), result.errors());
            assertEquals("existing cache data", Files.readString(reserved));
        }
    }

    @Test
    void discoversMysqlAndOpensSqliteFromTheShadedJar() throws Exception {
        try (var loader = new URLClassLoader(new URL[]{JAR.toUri().toURL()}, ClassLoader.getPlatformClassLoader())) {
            var drivers = ServiceLoader.load(Driver.class, loader).stream().toList();
            Driver mysql = drivers.stream().filter(p -> p.type().getName().equals("com.mysql.cj.jdbc.Driver"))
                    .findFirst().orElseThrow().get();
            assertSame(loader, mysql.getClass().getClassLoader());
            assertTrue(mysql.acceptsURL("jdbc:mysql://localhost/entityfacts"));
            assertEquals("26.10", mysql.getMajorVersion() + "." + mysql.getMinorVersion());

            Driver sqlite = drivers.stream().filter(p -> p.type().getName().equals("org.sqlite.JDBC"))
                    .findFirst().orElseThrow().get();
            try (var db = sqlite.connect("jdbc:sqlite::memory:", new Properties());
                 var query = db.createStatement(); var rows = query.executeQuery("SELECT 1")) {
                assertTrue(rows.next());
                assertEquals(1, rows.getInt(1));
            }
        }
    }

    @Test
    void reportsThePhysicalLineWhenARecordExceedsTheIndexingHeapBudget() throws Exception {
        Path input = directory.resolve("oversize.ndjson");
        try (var file = Files.newOutputStream(input)) {
            file.write("{\"@id\":\"https://d-nb.info/gnd/123\"}\n{".getBytes(UTF_8));
            byte[] spaces = " ".repeat(64 * 1024).getBytes(UTF_8);
            for (int block = 0; block < 128; block++) file.write(spaces);
        }
        var result = launch(Map.of(), List.of("-Xmx64m", "-jar", JAR.toString()),
                "--input", input.toString(), "--format", "sparkey", "--output", "large.index");
        assertEquals(1, result.exit(), result.errors());
        assertTrue(result.errors().contains("NDJSON line 2: JSON-LD record exceeds"), result.errors());
        assertFalse(Files.exists(directory.resolve("large.index")));
    }

    private void writeInput(List<String> records) throws IOException {
        Files.writeString(directory.resolve("input.pica"), String.join("\u001d", records) + '\u001d', UTF_8);
    }

    private Result run(String... args) throws Exception {
        var options = new ArrayList<>(List.of("--input", "input.pica"));
        options.addAll(List.of(args));
        return run(Map.of(), options.toArray(String[]::new));
    }

    private Result run(Map<String, String> environment, String... args) throws Exception {
        return launch(environment, List.of("-jar", JAR.toString()), args);
    }

    private Result launch(Map<String, String> environment, List<String> launcher, String... args) throws Exception {
        Path stdout = directory.resolve("stdout");
        var processBuilder = cliProcess(launcher, args).redirectOutput(stdout.toFile());
        processBuilder.environment().putAll(environment);
        var process = processBuilder.start();
        try {
            assertTrue(process.waitFor(90, TimeUnit.SECONDS), "CLI timed out");
            return new Result(process.exitValue(), stdout, Files.readString(directory.resolve("stderr")));
        } finally {
            process.destroyForcibly();
        }
    }

    private ProcessBuilder cliProcess(List<String> launcher, String... args) {
        boolean windows = System.getProperty("os.name").startsWith("Windows");
        var java = Path.of(System.getProperty("java.home"), "bin", windows ? "java.exe" : "java");
        var command = new ArrayList<>(List.of(java.toString(), "-Dstdout.encoding=UTF-8", "-Dstderr.encoding=UTF-8",
                "-Duser.language=de", "-Duser.country=DE"));
        command.addAll(launcher);
        command.addAll(List.of(args));
        var builder = new ProcessBuilder(command).directory(directory.toFile())
                .redirectError(directory.resolve("stderr").toFile());
        clearDumpEnvironment(builder);
        return builder;
    }

    /**
     * Separates potentially binary output from diagnostics for assertions on the packaged CLI.
     * @param exit process exit status
     * @param stdout file holding the original output bytes
     * @param errors decoded stderr, including configuration and progress messages
     */
    private record Result(int exit, Path stdout, String errors) {}
}
