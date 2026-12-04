/*
 * SPDX-License-Identifier: Apache-2.0
 * Project contact: Michael Büchner, Deutsche Digitale Bibliothek (https://github.com/mbuechner)
 * Project development assisted by OpenAI Codex (GPT-6).
 */
package io.github.mbuechner.entityfacts.ng.cli;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import io.github.mbuechner.entityfacts.ng.dump.DumpWriter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Checks configuration precedence and the reported origin of each value, including input and
 * output defaults for each format.
 */
class DumpSettingsOriginTest {
    @TempDir Path directory;

    @Test
    void defaultsToAMappedLocalFileWithoutBundlingAPassword() throws IOException {
        Path config = directory.resolve(".env");
        var cli = DumpCli.parse();
        assertNull(DumpSettings.load(cli, Map.of(), config).get("DATABASE_PASSWORD", null));
        var options = DumpOptions.from(cli, Map.of("DATABASE_PASSWORD", "test-only"), config);

        assertNull(options.catmirUrl());
        assertEquals(Path.of("gnd-auswahl.pica.gz"), options.input());
        assertEquals(Path.of("gnd-auswahl.ndjson.gz"), options.output());
        assertTrue(options.gzip());
        assertEquals(6, options.gzipLevel());
        assertEquals(DumpWriter.Format.NDJSON, options.export().format());
        assertEquals(500, options.export().limit());
        assertFalse(options.offline());
        assertTrue(options.export().strictJsonValidation());
        assertTrue(options.usesExternalEnrichment());
        assertEquals(500, options.commonsHttp().minIntervalMs());
        for (String key : List.of("INPUT", "OUTPUT", "FORMAT", "NUM_RECORDS", "COMMONS_MIN_INTERVAL_MS")) {
            assertEquals("default", options.settings().origin(key), key);
        }
    }

    @Test
    void resolvesPublicDocumentUrlsFromTheProfileEnvironmentAndCommandLine() throws IOException {
        Path config = directory.resolve(".env");
        Files.writeString(config, "BASE_URL=https://profile.example/records\n");
        var empty = DumpCli.parse();
        assertEquals("https://profile.example/records/", DumpOptions.from(empty, Map.of(), config).export().documents().base());
        var env = Map.of("BASE_URL", "https://env.example/v1/");
        assertEquals("https://env.example/v1/", DumpOptions.from(empty, env, config).export().documents().base());
        var cli = DumpCli.parse("--base-url", "http://localhost:8080/entities");
        assertEquals("http://localhost:8080/entities/context/v1/entityfacts.jsonld",
                DumpOptions.from(cli, env, config).export().documents().context());
        for (String invalid : List.of("relative/path", "file:///local", "https://user:secret@example.org/",
                "https://example.org/?q=1", "https://example.org/#id", "https://example.org:90000/path")) {
            var failure = assertThrows(IllegalArgumentException.class,
                    () -> DumpOptions.from(empty, Map.of("BASE_URL", invalid), config));
            assertTrue(failure.getMessage().contains("BASE_URL"));
            assertFalse(failure.getMessage().contains("secret"));
        }
    }

    @Test
    void acceptsUnlimitedRecordCountsFromAllConfigurationLayers() throws IOException {
        Path config = directory.resolve(".env");
        Files.writeString(config, "NUM_RECORDS=-1\n");
        var unlimited = DumpOptions.from(DumpCli.parse(), Map.of(), config);
        assertEquals(Long.MAX_VALUE, unlimited.export().limit());
        assertTrue(unlimited.usesExternalEnrichment());

        assertEquals(0, DumpOptions.from(DumpCli.parse(), Map.of("NUM_RECORDS", "0"), config).export().limit());
        assertEquals(Long.MAX_VALUE, DumpOptions.from(DumpCli.parse("-n", "-1"), Map.of("NUM_RECORDS", "0"), config).export().limit());
        assertEquals(Long.MAX_VALUE, DumpOptions.from(DumpCli.parse(), Map.of("NUM_RECORDS", Long.toString(Long.MAX_VALUE)), config).export().limit());
        var invalid = assertThrows(IllegalArgumentException.class,
                () -> DumpOptions.from(DumpCli.parse("--num-records=-2"), Map.of(), config));
        assertTrue(invalid.getMessage().contains("NUM_RECORDS"));
    }

    @Test
    void compressedOutputKeepsItsDefaultAndHonorsAnExplicitCompressionLevel() throws IOException {
        Path config = directory.resolve(".env");
        var cli = DumpCli.parse("--format", "pica");
        assertEquals(6, DumpOptions.from(cli, Map.of(), config).gzipLevel());
        Files.writeString(config, "GZIP_LEVEL=8\n");
        assertEquals(8, DumpOptions.from(cli, Map.of(), config).gzipLevel());
        assertEquals(0, DumpOptions.from(DumpCli.parse("--format", "pica", "--gzip-level", "0"),
                Map.of("GZIP_LEVEL", "3"), config).gzipLevel());
        assertThrows(IllegalArgumentException.class, () -> DumpOptions.from(cli, Map.of("GZIP_LEVEL", "10"), config));
    }

    @Test
    void rejectsInvalidStrictJsonValidationFlag() {
        var error = assertThrows(IllegalArgumentException.class, () -> DumpOptions.from(
                DumpCli.parse("--strict-json-validation=typo"), Map.of(), directory.resolve(".env")));
        assertTrue(error.getMessage().contains("STRICT_JSON_VALIDATION"), error.getMessage());
    }

    @Test
    void sparkeySnappyHonorsFileEnvironmentAndCommandLine() throws IOException {
        Path config = directory.resolve(".env");
        Files.writeString(config, "FORMAT=sparkey\nSPARKEY_SNAPPY=false\n");
        var cli = DumpCli.parse();
        assertFalse(DumpOptions.from(cli, Map.of(), config).sparkeySnappy());
        var env = Map.of("SPARKEY_SNAPPY", "true");
        assertTrue(DumpOptions.from(cli, env, config).sparkeySnappy());
        assertFalse(DumpOptions.from(DumpCli.parse("--sparkey-snappy=false"), env, config).sparkeySnappy());
        assertTrue(DumpOptions.from(DumpCli.parse("--sparkey-snappy"), Map.of(), config).sparkeySnappy());
        var error = assertThrows(IllegalArgumentException.class,
                () -> DumpOptions.from(cli, Map.of("SPARKEY_SNAPPY", "typo"), config));
        assertTrue(error.getMessage().contains("SPARKEY_SNAPPY"), error.getMessage());
    }

    @Test
    void sparkeyUsesADirectoryDefaultAndAcceptsAnExplicitDestinationFromAnyLayer() throws IOException {
        Path config = directory.resolve(".env");
        Files.writeString(config, "FORMAT=sparkey\n");
        var defaults = DumpOptions.from(DumpCli.parse(), Map.of(), config);
        assertEquals(DumpWriter.Format.SPARKEY, defaults.export().format());
        assertEquals(Path.of("gnd-auswahl.ndjson.gz"), defaults.input());
        assertEquals(Long.MAX_VALUE, defaults.export().limit());
        assertFalse(defaults.usesExternalEnrichment());
        assertEquals(Path.of("gnd-auswahl.sparkey"), defaults.output());
        assertEquals("default", defaults.settings().origin("OUTPUT"));
        assertFalse(defaults.gzip());

        Files.writeString(config, "FORMAT=sparkey\nOUTPUT=from-file\n");
        assertEquals(Path.of("from-file"), DumpOptions.from(DumpCli.parse(), Map.of(), config).output());
        var env = Map.of("OUTPUT", "from-env");
        assertEquals(Path.of("from-env"), DumpOptions.from(DumpCli.parse(), env, config).output());
        assertEquals(Path.of("from-cli"), DumpOptions.from(DumpCli.parse("--output", "from-cli"), env, config).output());
    }

    @Test
    void localFileOverridesTheDefaultInput() throws IOException {
        Path config = directory.resolve(".env");
        var cli = DumpOptions.from(DumpCli.parse("--input", "from-cli.pica", "--offline"), Map.of(), config);
        assertEquals(Path.of("from-cli.pica"), cli.input());
        assertNull(cli.catmirUrl());
        assertEquals("command line", cli.settings().origin("INPUT"));

        Files.writeString(config, "INPUT=from-file.pica\nOFFLINE=true\n");
        var file = DumpOptions.from(DumpCli.parse(), Map.of(), config);
        assertEquals(Path.of("from-file.pica"), file.input());
        assertNull(file.catmirUrl());
        assertEquals(".env", file.settings().origin("INPUT"));
    }

    @Test
    void reportsTheWinningLayerForEachKey() throws IOException {
        Path config = directory.resolve(".env");
        Files.writeString(config, "NUM_RECORDS=1\nLANGUAGE=de\nBATCH_SIZE=16\nOUTPUT=out.ndjson\n");
        var env = Map.of("ENTITYFACTS_NUM_RECORDS", "2", "NUM_RECORDS", "3",
                "ENTITYFACTS_LANGUAGE", "en", "ENTITYFACTS_NG_LANGUAGE", "de",
                "ENTITYFACTS_BATCH_SIZE", "24", "ENTITYFACTS_NG_BATCH_SIZE", "26", "BATCH_SIZE", "32");
        var settings = DumpSettings.load(DumpCli.parse("-n", "5"), env, config);

        assertEquals("5", settings.required("NUM_RECORDS"));
        assertEquals("command line", settings.origin("NUM_RECORDS"));
        assertEquals("environment", settings.origin("BATCH_SIZE"));
        assertEquals("environment (ENTITYFACTS_NG_)", settings.origin("LANGUAGE"));
        assertEquals("de", settings.required("LANGUAGE"));
        assertEquals(".env", settings.origin("OUTPUT"));
        assertEquals("default", settings.origin("FORMAT"));
    }

    @Test
    void dropsTheReplacedInputTogetherWithItsOrigin() throws IOException {
        Path config = directory.resolve(".env");
        Files.writeString(config, "INPUT=from-file.pica\n");
        var env = Map.of("CATMIR_URL", "https://example.org/records");
        var network = DumpSettings.load(DumpCli.parse(), env, config);
        assertNull(network.get("INPUT", null));
        assertEquals("default", network.origin("INPUT"));
        assertEquals("environment", network.origin("CATMIR_URL"));

        var local = DumpSettings.load(DumpCli.parse("--input", "from-cli.pica"), env, config);
        assertNull(local.get("CATMIR_URL", null));
        assertEquals("default", local.origin("CATMIR_URL"));
        assertEquals("command line", local.origin("INPUT"));
    }
}
