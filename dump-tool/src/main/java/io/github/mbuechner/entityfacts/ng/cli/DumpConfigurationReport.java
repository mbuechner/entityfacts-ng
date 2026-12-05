/*
 * SPDX-License-Identifier: Apache-2.0
 * Project contact: Michael Büchner, Deutsche Digitale Bibliothek (https://github.com/mbuechner)
 * Project development assisted by OpenAI Codex (GPT-6).
 */
package io.github.mbuechner.entityfacts.ng.cli;

import java.net.URI;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.TreeSet;
import java.util.function.Consumer;
import io.github.mbuechner.entityfacts.ng.dump.DumpWriter;

/**
 * Describes one resolved export before opening its resources. Only the settings named here
 * may reach the diagnostic stream. Database connection values and private URL components
 * can contain credentials and are never included in the report.
 */
final class DumpConfigurationReport {
    private final DumpSettings settings;
    private final Consumer<String> log;

    private DumpConfigurationReport(DumpSettings settings, Consumer<String> log) {
        this.settings = settings;
        this.log = log;
    }

    /**
     * Writes the source, selection, destination and active enrichment settings for one run.
     * @param options validated options used by the dump writer
     * @param log receives one configuration message per call
     */
    static void print(DumpOptions options, Consumer<String> log) {
        new DumpConfigurationReport(options.settings(), log).write(options);
    }

    private void write(DumpOptions options) {
        var export = options.export();
        log.accept("Dump configuration (working directory: " + Path.of("").toAbsolutePath().normalize() + ")");
        if (options.catmirUrl() == null) {
            setting("INPUT", settings.get("INPUT", options.input().toString()));
        } else {
            setting("CATMIR_URL", publicEndpoint(options.catmirUrl()));
            setting("CATMIR_PREFETCH", options.catmirPrefetch());
        }
        setting("OUTPUT", settings.required("OUTPUT"));
        setting("FORMAT", export.format().name().toLowerCase(Locale.ROOT));
        if (export.format() == DumpWriter.Format.PICA) {
            setting("PICA_EXCLUDE_STATUS", export.excludedPicaStatuses().isEmpty() ? "none" : settings.required("PICA_EXCLUDE_STATUS"));
        } else {
            setting("BASE_URL", export.documents().base());
            setting("STRICT_JSON_VALIDATION", export.strictJsonValidation());
        }
        if (options.gzip() && !settings.flag("GZIP")) {
            line("GZIP", true, ".gz file extension");
        } else {
            setting("GZIP", options.gzip());
        }
        if (options.gzip()) setting("GZIP_LEVEL", options.gzipLevel());
        setting("NUM_RECORDS", export.limit() == Long.MAX_VALUE ? "unlimited" : Long.toString(export.limit()));
        var ids = export.ids();
        String selection = "all";
        if (!ids.isEmpty()) {
            selection = ids.size() <= 10 ? String.join(", ", new TreeSet<>(ids)) : ids.size() + " GND IDs";
        }
        setting("IDS", selection);
        setting("DUMP_PROGRESS_INTERVAL_SECONDS", options.progressIntervalSeconds());
        if (export.format() == DumpWriter.Format.SPARKEY) {
            setting("SPARKEY_SNAPPY", options.sparkeySnappy());
            log.accept("  Enrichment=off (indexing the completed NDJSON dump)");
            return;
        }
        setting("LANGUAGE", export.language());
        setting("BATCH_SIZE", export.batchSize());
        setting("OFFLINE", options.offline());
        log.accept("  Enrichment=" + (options.usesExternalEnrichment() ? "MySQL and Wikimedia Commons" : "off"));
        if (options.usesExternalEnrichment()) writeEnrichment(options);
    }

    private void writeEnrichment(DumpOptions options) {
        for (String key : List.of("DATABASE_URL", "DATABASE_USERNAME", "DATABASE_PASSWORD")) {
            setting(key, settings.get(key, null) == null ? "missing" : "set");
        }
        var cache = options.cache();
        setting("COMMONS_CACHE_PATH", cache.path() == null ? "disabled" : cache.path());
        if (cache.path() != null) {
            setting("COMMONS_CACHE_TTL_DAYS", cache.hitTtl().toDays());
            setting("COMMONS_CACHE_MISSING_TTL_DAYS", cache.missingTtl().toDays());
        }
        var http = options.commonsHttp();
        setting("COMMONS_BATCH_SIZE", http.batchSize());
        setting("COMMONS_MIN_INTERVAL_MS", http.minIntervalMs());
        setting("COMMONS_TIMEOUT_SECONDS", http.timeoutSeconds());
        setting("COMMONS_MAX_RETRIES", http.maxRetries());
        setting("COMMONS_RETRY_INITIAL_SECONDS", http.retryInitialSeconds());
        setting("COMMONS_RETRY_MAX_SECONDS", http.retryMaxSeconds());
    }

    private static String publicEndpoint(URI uri) {
        String port = uri.getPort() < 0 ? "" : ":" + uri.getPort();
        // CATMIR always uses offline expansion. Other query values may contain access tokens.
        return uri.getScheme() + "://" + uri.getHost() + port + uri.getRawPath() + "?expansion=offline";
    }

    private void setting(String key, Object value) {
        line(key, value, settings.origin(key));
    }

    private void line(String key, Object value, String origin) {
        String singleLine = value.toString().replace('\r', ' ').replace('\n', ' ');
        log.accept("  " + key + "=" + singleLine + " (" + origin + ")");
    }
}
