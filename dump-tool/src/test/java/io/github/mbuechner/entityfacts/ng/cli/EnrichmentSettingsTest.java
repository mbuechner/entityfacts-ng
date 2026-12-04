/*
 * SPDX-License-Identifier: Apache-2.0
 * Project contact: Michael Büchner, Deutsche Digitale Bibliothek (https://github.com/mbuechner)
 * Project development assisted by OpenAI Codex (GPT-6).
 */
package io.github.mbuechner.entityfacts.ng.cli;

import io.github.mbuechner.entityfacts.ng.enrichment.CommonsImages;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Checks the bounds and precedence of online enrichment settings and the redaction of
 * connection details in run reports.
 */
class EnrichmentSettingsTest {
    @TempDir Path directory;

    @Test
    void reportsActiveEnrichmentSettingsWithoutConnectionValues() throws Exception {
        var env = Map.of("DATABASE_URL", "jdbc:mysql://test/entityfacts?token=private-token",
                "DATABASE_USERNAME", "private-user", "DATABASE_PASSWORD", "private-password",
                "COMMONS_TIMEOUT_SECONDS", "17");
        var options = DumpOptions.from(DumpCli.parse("--input", "input.pica"), env, directory.resolve(".env"));
        var messages = new ArrayList<String>();
        DumpConfigurationReport.print(options, messages::add);
        String report = String.join("\n", messages);
        for (String key : List.of("DATABASE_URL", "DATABASE_USERNAME", "DATABASE_PASSWORD")) {
            assertTrue(report.contains(key + "=set (environment)"));
        }
        assertFalse(report.contains("private-"));
        assertTrue(report.contains("COMMONS_TIMEOUT_SECONDS=17 (environment)"));
    }

    @Test
    void readsCommonsLimitsFromFileAndAllowsEnvironmentOverrides() throws Exception {
        Path config = directory.resolve(".env");
        Files.writeString(config, """
                COMMONS_BATCH_SIZE=1
                COMMONS_MIN_INTERVAL_MS=500
                COMMONS_TIMEOUT_SECONDS=3
                COMMONS_MAX_RETRIES=2
                COMMONS_RETRY_INITIAL_SECONDS=1
                COMMONS_RETRY_MAX_SECONDS=2
                """);
        var cli = DumpCli.parse();
        assertEquals(new CommonsImages.Settings(1, 500, 3, 2, 1, 2),
                DumpSettings.load(cli, Map.of(), config).commonsHttp());
        var environment = Map.of("COMMONS_TIMEOUT_SECONDS", "1", "COMMONS_MAX_RETRIES", "0");
        assertEquals(new CommonsImages.Settings(1, 500, 1, 0, 1, 2),
                DumpSettings.load(cli, environment, config).commonsHttp());
    }

    @Test
    void checksRetryBoundsWhenOnlyTheInitialDelayIsConfigured() throws Exception {
        var settings = DumpSettings.load(DumpCli.parse(), Map.of("COMMONS_RETRY_INITIAL_SECONDS", "21"),
                directory.resolve(".env"));
        var error = assertThrows(IllegalArgumentException.class, settings::commonsHttp);
        assertTrue(error.getMessage().contains("COMMONS_RETRY_MAX_SECONDS"));
    }

    @Test
    void configuresTheCacheFromDotenvAndAllowsAnEmptyEnvironmentOverride() throws Exception {
        Path envFile = directory.resolve(".env");
        var cli = DumpCli.parse("--input", "input.pica");
        var defaults = DumpOptions.from(cli, Map.of(), envFile).cache();
        assertEquals(new CommonsCacheSettings(Path.of(".entityfacts-cache/commons.sqlite"),
                Duration.ofDays(30), Duration.ofDays(1)), defaults);

        Files.writeString(envFile, "COMMONS_CACHE_PATH=\n");
        assertNull(DumpOptions.from(cli, Map.of(), envFile).cache().path());
        Files.writeString(envFile, "COMMONS_CACHE_PATH=cache.db\nCOMMONS_CACHE_TTL_DAYS=7\nCOMMONS_CACHE_MISSING_TTL_DAYS=2\n");
        var configured = DumpOptions.from(cli, Map.of(), envFile).cache();
        assertEquals(new CommonsCacheSettings(Path.of("cache.db"), Duration.ofDays(7), Duration.ofDays(2)), configured);
        assertNull(DumpOptions.from(cli, Map.of("COMMONS_CACHE_PATH", ""), envFile).cache().open());
        for (String ttl : List.of("COMMONS_CACHE_TTL_DAYS", "COMMONS_CACHE_MISSING_TTL_DAYS")) {
            assertThrows(IllegalArgumentException.class, () -> DumpOptions.from(cli, Map.of(ttl, "0"), envFile));
        }
    }

    @Test
    void resolvesCredentialsFromFileEnvironmentAndCommandLine() throws Exception {
        Path config = directory.resolve(".env");
        Files.writeString(config, """
                INPUT=input.pica
                DATABASE_URL=jdbc:mysql://file/entityfacts
                DATABASE_USERNAME=from-file
                DATABASE_PASSWORD="literal#password=a b"
                """);
        var env = Map.of("DATABASE_URL", "jdbc:mysql://env/entityfacts", "DATABASE_USERNAME", "from-env");
        var settings = DumpOptions.from(DumpCli.parse("--database-username", "from-cli"), env, config).settings();
        assertEquals("jdbc:mysql://env/entityfacts", settings.required("DATABASE_URL"));
        assertEquals("from-cli", settings.required("DATABASE_USERNAME"));
        assertEquals("literal#password=a b", settings.required("DATABASE_PASSWORD"));
    }
}
