/*
 * SPDX-License-Identifier: Apache-2.0
 * Project contact: Michael Büchner, Deutsche Digitale Bibliothek (https://github.com/mbuechner)
 * Project development assisted by OpenAI Codex (GPT-6).
 */
package io.github.mbuechner.entityfacts.ng.cli;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import org.apache.commons.cli.CommandLine;
import io.github.mbuechner.entityfacts.ng.dump.DumpWriter;
import io.github.mbuechner.entityfacts.ng.dump.DumpWriter.Format;
import io.github.mbuechner.entityfacts.ng.enrichment.CommonsImages;
import io.github.mbuechner.entityfacts.ng.mapping.DocumentUris;
import io.github.mbuechner.entityfacts.ng.pica.Catmir;
import io.github.mbuechner.entityfacts.ng.pica.PicaFileSource;
import io.github.mbuechner.entityfacts.ng.pica.PicaSource;
import io.github.mbuechner.entityfacts.ng.pica.RecordDecoder;

/**
 * Resolves the source and destination for a single job. Only a PICA download may read CATMIR.
 * JSON-LD mapping reads saved PICA records. Sparkey indexes a completed NDJSON dump.
 *
 * @param input local input file when reading a saved dump
 * @param catmirUrl expanded records endpoint when acquiring a new dump
 * @param catmirPrefetch whether to read and decompress the CATMIR stream on a separate thread
 * @param output file or snapshot directory, or {@code null} for stdout
 * @param gzip whether to compress the serialized result
 * @param gzipLevel deflate level for compressed output, from 0 (store) to 9
 * @param sparkeySnappy whether to use Snappy block compression for the Sparkey data file
 * @param export options passed to the streaming writer
 * @param offline whether to run mappings with empty enrichment responses
 * @param progressIntervalSeconds time between progress messages, or zero for the final summary only
 * @param settings resolved values used to configure external lookups on demand
 * @param cache SQLite location and lifetimes, or {@code null} for the NDJSON indexer
 * @param commonsHttp validated request settings for external enrichment, or {@code null} if unused
 */
record DumpOptions(Path input, URI catmirUrl, boolean catmirPrefetch, Path output, boolean gzip, int gzipLevel,
                   boolean sparkeySnappy, DumpWriter.Settings export, boolean offline, int progressIntervalSeconds, DumpSettings settings,
                   CommonsCacheSettings cache, CommonsImages.Settings commonsHttp) {
    /**
     * Opens the CATMIR stream or local PICA file for a download or mapping job.
     *
     * @param transfer counters used by the CATMIR progress report
     * @return the selected input, to be closed by the caller
     * @throws IOException if the file or HTTP stream cannot be opened
     */
    PicaSource openSource(Catmir.Transfer transfer) throws IOException {
        return catmirUrl == null ? new PicaFileSource(input) : Catmir.open(catmirUrl, transfer, catmirPrefetch);
    }

    /**
     * Raw exports, offline mappings and zero-record runs can skip external lookups.
     *
     * @return whether the run needs to open database, image cache and HTTP resources
     */
    boolean usesExternalEnrichment() {
        return commonsHttp != null;
    }

    /**
     * Checks that the requested enrichment can be configured before opening input and output.
     * @throws IllegalArgumentException if a required database setting is missing
     */
    void validateDatabaseSettings() {
        settings.required("DATABASE_URL");
        settings.required("DATABASE_USERNAME");
        settings.required("DATABASE_PASSWORD");
    }

    /**
     * Loads the configuration from the current process and its working directory.
     *
     * @param command parsed CLI options
     * @return the settings for a run in the current process and working directory
     * @throws IOException if the working directory's configuration file cannot be read or parsed
     */
    static DumpOptions from(CommandLine command) throws IOException {
        return from(command, System.getenv(), Path.of(".env"));
    }

    /**
     * Chooses the input and serialization after resolving all configuration layers.
     *
     * @param command parsed CLI options
     * @param environment process variables used to override file values
     * @param defaultFile optional configuration file in the working directory
     * @return a validated source, destination and export configuration
     * @throws IOException if the configuration file cannot be read or parsed
     * @throws IllegalArgumentException if the resolved settings describe an invalid run
     */
    static DumpOptions from(CommandLine command, Map<String, String> environment, Path defaultFile) throws IOException {
        var settings = DumpSettings.load(command, environment, defaultFile);
        String inputFile = settings.get("INPUT", null);
        String recordsUrl = settings.get("CATMIR_URL", null);
        if ((inputFile == null) == (recordsUrl == null)) {
            throw new IllegalArgumentException("Select exactly one source: INPUT (--input) or CATMIR_URL (--catmir-url)");
        }
        Path input = inputFile == null ? null : Path.of(inputFile);
        Format format = Format.valueOf(settings.required("FORMAT").toUpperCase(Locale.ROOT));
        if (recordsUrl != null && format != Format.PICA) {
            throw new IllegalArgumentException("CATMIR_URL requires FORMAT=pica for downloads. "
                    + "Set INPUT to the downloaded PICA file for JSON-LD or to the completed NDJSON dump for Sparkey.");
        }
        URI catmirUrl = recordsUrl == null ? null : Catmir.recordsUri(recordsUrl);
        long limit = Long.parseLong(settings.required("NUM_RECORDS"));
        boolean indexDump = format == Format.SPARKEY;
        int batchSize = indexDump ? 1 : settings.integer("BATCH_SIZE", 1024, 1, 65535);

        Set<String> ids = parseList(settings.get("IDS", null), "GND ID");
        String target = settings.required("OUTPUT");
        Path output = target.equals("-") ? null : Path.of(target);
        boolean gzip = settings.flag("GZIP") || target.toLowerCase(Locale.ROOT).endsWith(".gz");
        if (indexDump && (output == null || gzip)) {
            throw new IllegalArgumentException("Sparkey requires an output directory (--output) for direct access to "
                    + "the index and data files. Specify a directory without a .gz extension and set GZIP=false. Writing to stdout is unsupported.");
        }
        Set<String> excludedStatuses = Set.copyOf(RecordDecoder.DEFAULT_EXCLUDED_STATUSES);
        if (format == Format.PICA) {
            String codes = settings.required("PICA_EXCLUDE_STATUS");
            excludedStatuses = codes.isBlank() ? Set.of() : parseList(codes, "PICA_EXCLUDE_STATUS entry");
        }
        var export = new DumpWriter.Settings(format, settings.get("LANGUAGE", "de"), limit, ids, batchSize,
                settings.flag("STRICT_JSON_VALIDATION"), new DocumentUris(settings.required("BASE_URL")), excludedStatuses);
        boolean offline = !indexDump && settings.flag("OFFLINE");
        var commonsHttp = !indexDump && format != Format.PICA && !offline && export.limit() > 0 ? settings.commonsHttp() : null;
        int progressInterval = settings.integer("DUMP_PROGRESS_INTERVAL_SECONDS", 30, 0, Integer.MAX_VALUE);
        int gzipLevel = gzip ? settings.integer("GZIP_LEVEL", 6, 0, 9) : 0;
        boolean prefetch = catmirUrl != null && settings.flag("CATMIR_PREFETCH");
        boolean sparkeySnappy = indexDump && settings.flag("SPARKEY_SNAPPY");
        return new DumpOptions(input, catmirUrl, prefetch, output, gzip, gzipLevel, sparkeySnappy, export, offline, progressInterval, settings,
                indexDump ? null : CommonsCacheSettings.from(settings), commonsHttp);
    }

    private static Set<String> parseList(String csv, String itemName) {
        if (csv == null) return Set.of();
        var values = new HashSet<String>();
        for (String part : csv.split(",", -1)) {
            String value = part.strip();
            if (value.isEmpty()) throw new IllegalArgumentException(itemName + " must not be empty");
            values.add(value);
        }
        return values;
    }
}
