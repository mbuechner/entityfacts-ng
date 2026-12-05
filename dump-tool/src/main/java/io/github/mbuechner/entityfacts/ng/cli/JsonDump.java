/*
 * SPDX-License-Identifier: Apache-2.0
 * Project contact: Michael Büchner, Deutsche Digitale Bibliothek (https://github.com/mbuechner)
 * Project development assisted by OpenAI Codex (GPT-6).
 */
package io.github.mbuechner.entityfacts.ng.cli;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.zip.GZIPOutputStream;

import org.apache.commons.cli.CommandLine;
import io.github.mbuechner.entityfacts.ng.dump.DumpWriter;
import io.github.mbuechner.entityfacts.ng.enrichment.BatchEnrichment;
import io.github.mbuechner.entityfacts.ng.enrichment.CommonsImages;
import io.github.mbuechner.entityfacts.ng.enrichment.MysqlLinks;
import io.github.mbuechner.entityfacts.ng.index.NdjsonIndexer;
import io.github.mbuechner.entityfacts.ng.index.SparkeySnapshot;
import io.github.mbuechner.entityfacts.ng.io.DumpPermissions;
import io.github.mbuechner.entityfacts.ng.io.FileLocations;
import io.github.mbuechner.entityfacts.ng.pica.PicaSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Executable JAR entry point. Opens the resources for one export and publishes completed file
 * output. Record selection, batching and serialization are handled by {@link DumpWriter}.
 */
public final class JsonDump {
    private static final int GZIP_BUFFER_SIZE = 64 * 1024;

    private JsonDump() {}

    private static Logger logger() {
        // The logger captures the timestamp locale when first requested.
        return LoggerFactory.getLogger(JsonDump.class);
    }

    /**
     * Runs the command, or prints a diagnostic to stderr and exits with status 1 on failure.
     *
     * @param args command-line options, optionally overriding the process environment and .env
     */
    public static void main(String[] args) {
        // Libraries use the JVM locale for diagnostics. LANGUAGE controls the mapping output separately.
        Locale.setDefault(Locale.ENGLISH);
        long started = System.nanoTime();
        Logger log = logger();
        int exitCode = 0;
        try {
            CommandLine command = DumpCli.parse(args);
            if (command.hasOption("help")) {
                System.out.print(DumpCli.help());
                return;
            }
            var options = DumpOptions.from(command);
            DumpConfigurationReport.print(options, log::info);
            try (var progress = new DumpProgress(options, started)) {
                if (options.usesExternalEnrichment()) options.validateDatabaseSettings();
                run(options, progress);
                progress.complete();
            }
        } catch (Exception e) {
            ("Dump aborted: " + e.getMessage()).lines().forEach(log::error);
            exitCode = 1;
        }
        Duration elapsed = Duration.ofNanos(System.nanoTime() - started);
        log.info(String.format(Locale.ROOT, "Total elapsed time: %02d:%02d:%02d.%03d",
                elapsed.toHours(), elapsed.toMinutesPart(), elapsed.toSecondsPart(), elapsed.toMillisPart()));
        if (exitCode != 0) System.exit(exitCode);
    }

    private static void run(DumpOptions options, DumpProgress progress) throws Exception {
        Path input = options.input();
        if (input != null && Files.notExists(input)) {
            throw new IOException("Input file does not exist (INPUT from " + options.settings().origin("INPUT")
                    + "): " + input.toAbsolutePath() + ". Check this setting or pass --input.");
        }
        if (options.output() == null) {
            var stdout = new StandardOutput();
            writeTo(stdout, options, progress);
            stdout.flush();
            return;
        }
        Path target = FileLocations.entry(options.output());
        if (options.export().format() == DumpWriter.Format.SPARKEY) {
            try (var snapshot = SparkeySnapshot.create(target, options.sparkeySnappy())) {
                NdjsonIndexer.write(options.input(), snapshot::put, options.export(), progress.output);
                logger().info("Building the Sparkey hash index for the completed snapshot.");
                snapshot.publish();
            }
            return;
        }
        options.cache().requireSeparateFile(target);
        if (Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS)) throw new IOException("The output path is a directory: " + target);
        if (options.input() != null && Files.exists(target) && Files.isSameFile(FileLocations.physical(options.input()), target)) {
            throw new IOException("Input and output refer to the same file");
        }
        // Keep the staging file on the target filesystem. Closing the writer finishes gzip before publication.
        Path temporary = Files.createTempFile(target.getParent(), ".entityfacts-", ".part");
        try (AutoCloseable cleanup = () -> Files.deleteIfExists(temporary)) {
            try (var stream = Files.newOutputStream(temporary)) {
                writeTo(stream, options, progress);
            }
            DumpPermissions.copyFromExisting(target, temporary);
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static void writeTo(OutputStream stream, DumpOptions options, DumpProgress progress) throws Exception {
        try (var source = options.openSource(progress.transfer)) {
            if (!options.usesExternalEnrichment()) {
                writePicaSource(stream, options, progress, source, new BatchEnrichment(ids -> List.of(), urls -> Map.of()));
                return;
            }
            options.cache().requireSeparateFile(options.input());
            logger().info("Starting enrichment with LOD links from MySQL and image metadata from Wikimedia Commons.");
            try (var db = openDatabase(options.settings());
                 var cache = options.cache().open();
                 var commons = new CommonsImages(options.commonsHttp(), cache, options.cache().hitTtl(),
                         options.cache().missingTtl(), progress.enrichment)) {
                if (cache != null) {
                    progress.cacheOpened();
                    int removed = cache.removeExpired(Instant.now(), options.cache().hitTtl(), options.cache().missingTtl());
                    logger().info("Commons cache maintenance removed {} expired entries.", removed);
                }
                var enrichment = new BatchEnrichment(new MysqlLinks(db, progress.enrichment), commons);
                try {
                    writePicaSource(stream, options, progress, source, enrichment);
                } catch (Exception | Error failure) {
                    // A speculative JDBC read may ignore interruption and hold the connection lock.
                    // Abort its socket before normal resource close attempts to take that lock.
                    try {
                        db.abort(Runnable::run);
                    } catch (SQLException | RuntimeException abortFailure) {
                        failure.addSuppressed(abortFailure);
                    }
                    throw failure;
                }
            }
        }
    }

    private static void writePicaSource(OutputStream stream, DumpOptions options, DumpProgress progress,
                                        PicaSource source, BatchEnrichment enrichment) throws Exception {
        var payload = options.gzip() ? new GzipOutput(stream, options.gzipLevel()) : stream;
        try (var writer = new BufferedWriter(new OutputStreamWriter(payload, StandardCharsets.UTF_8))) {
            DumpWriter.write(source, writer, options.export(), enrichment, progress.output);
        }
    }

    /** Turns stdout's error flag into an I/O failure so a broken pipe also stops input and enrichment. */
    private static final class StandardOutput extends OutputStream {
        @Override
        public void write(int value) throws IOException {
            System.out.write(value);
            flush();
        }

        @Override
        public void write(byte[] bytes, int offset, int length) throws IOException {
            System.out.write(bytes, offset, length);
            flush();
        }

        @Override
        public void flush() throws IOException {
            // checkError also flushes the PrintStream.
            if (System.out.checkError()) throw new IOException("Failed to write to standard output");
        }
    }

    /** Applies the selected deflate level before the writer submits its first block. */
    private static final class GzipOutput extends GZIPOutputStream {
        private GzipOutput(OutputStream stream, int level) throws IOException {
            super(stream, GZIP_BUFFER_SIZE);
            def.setLevel(level);
        }
    }

    private static Connection openDatabase(DumpSettings settings) throws SQLException {
        try {
            return DriverManager.getConnection(settings.required("DATABASE_URL"),
                    settings.required("DATABASE_USERNAME"), settings.required("DATABASE_PASSWORD"));
        } catch (SQLException e) {
            // Some drivers repeat the JDBC URL, including its private connection parameters.
            String state = e.getSQLState();
            String reason = state != null && state.matches("[A-Z0-9]{5}") ? " (SQLState " + state + ")" : "";
            throw new SQLException("Failed to connect to MySQL for enrichment" + reason, state, e);
        }
    }
}
