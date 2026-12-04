/*
 * SPDX-License-Identifier: Apache-2.0
 * Project contact: Michael Büchner, Deutsche Digitale Bibliothek (https://github.com/mbuechner)
 * Project development assisted by OpenAI Codex (GPT-6).
 */
package io.github.mbuechner.entityfacts.ng.enrichment;

import java.io.Closeable;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;

import io.github.mbuechner.entityfacts.ng.io.FileLocations;

/**
 * Persistent storage for Commons answers shared across dump runs. Each row stores a normalized
 * {@code File:} title, the original {@code imageinfo} JSON array and its fetch time. An additional
 * column holds the nanoseconds within each epoch millisecond, defaulting to zero for legacy rows.
 * SQL {@code NULL}
 * records an explicitly missing page. An absent row means there is no cached answer.
 *
 * <p>An instance owns one SQLite connection. Synchronized access serializes use of that
 * connection. Separate processes can read and write the same file using SQLite's WAL mode.
 */
public final class SqliteCommonsMetadataCache implements Closeable {
    private static final int READ_BATCH_SIZE = 500;
    private static final int SQLITE_BUSY = 5;
    private static final String SCHEMA = """
            CREATE TABLE IF NOT EXISTS commons_metadata (
                title TEXT PRIMARY KEY NOT NULL,
                image_info_json TEXT,
                fetched_at_ms INTEGER NOT NULL,
                fetched_at_subms_ns INTEGER NOT NULL DEFAULT 0
            ) WITHOUT ROWID
            """;
    private static final String UPSERT = """
            INSERT INTO commons_metadata (title, image_info_json, fetched_at_ms, fetched_at_subms_ns)
            VALUES (?, ?, ?, ?)
            ON CONFLICT(title) DO UPDATE SET
                image_info_json = excluded.image_info_json,
                fetched_at_ms = excluded.fetched_at_ms,
                fetched_at_subms_ns = excluded.fetched_at_subms_ns
            WHERE (excluded.fetched_at_ms, excluded.fetched_at_subms_ns)
               >= (commons_metadata.fetched_at_ms, commons_metadata.fetched_at_subms_ns)
            """;

    /**
     * One definitive answer from Commons.
     * @param imageInfoJson original imageinfo array, or null for an explicitly missing page
     * @param fetchedAt instant when the answer was received
     */
    record Entry(String imageInfoJson, Instant fetchedAt) {
        /**
         * Associates an answer with the time used for expiration and conflict resolution.
         * @param imageInfoJson serialized imageinfo array or null
         * @param fetchedAt time of the fetch
         * @throws NullPointerException if the fetch time is absent
         */
        Entry {
            Objects.requireNonNull(fetchedAt);
        }

        /**
         * Tests freshness using the lifetime for this kind of answer.
         * @param now instant at which the entry is read
         * @param hitTtl lifetime of a positive entry
         * @param missingTtl lifetime of a missing-page entry
         * @return true while the expiry instant is strictly in the future
         */
        boolean isFresh(Instant now, Duration hitTtl, Duration missingTtl) {
            return fetchedAt.plus(imageInfoJson == null ? missingTtl : hitTtl).isAfter(now);
        }
    }

    private final Connection connection;

    /**
     * Opens the cache and creates its parent directory and table when necessary.
     * @param database local SQLite file
     * @throws IOException if the path, connection or schema cannot be opened
     */
    public SqliteCommonsMetadataCache(Path database) throws IOException {
        Path path = FileLocations.physical(database);
        if (path.getParent() != null) Files.createDirectories(path.getParent());
        try {
            connection = DriverManager.getConnection("jdbc:sqlite:" + path.toUri().toASCIIString());
            try (var schema = connection.createStatement()) {
                schema.execute("PRAGMA busy_timeout = 5000");
                try {
                    schema.execute("PRAGMA journal_mode = WAL");
                } catch (SQLException failure) {
                    // A concurrent opener can be upgrading a rollback journal to WAL. SQLite
                    // may report BUSY immediately for this pragma. Both modes support the
                    // transaction below, whose BEGIN IMMEDIATE honors the normal busy timeout.
                    if ((failure.getErrorCode() & 0xff) != SQLITE_BUSY) throw failure;
                }
                schema.execute("PRAGMA synchronous = NORMAL");
                // Acquire the write lock before inspecting the schema: two starting exporters
                // must not both attempt to add the same column to a legacy cache.
                schema.execute("BEGIN IMMEDIATE");
                schema.execute(SCHEMA);
                boolean needsMigration;
                try (var column = schema.executeQuery("SELECT 1 FROM pragma_table_info('commons_metadata') "
                        + "WHERE name = 'fetched_at_subms_ns'")) {
                    needsMigration = !column.next();
                }
                if (needsMigration) {
                    schema.execute("ALTER TABLE commons_metadata ADD COLUMN fetched_at_subms_ns INTEGER NOT NULL DEFAULT 0");
                }
                schema.execute("COMMIT");
            } catch (SQLException failure) {
                closeAfterFailure(failure);
                throw failure;
            }
        } catch (SQLException failure) {
            throw new IOException("Failed to open the SQLite cache: " + path, failure);
        }
    }

    /**
     * Reads the requested keys in bounded SQL queries, including expired entries for refresh decisions.
     * @param titles normalized Commons titles, possibly repeated
     * @return entries keyed by title, omitting titles absent from the cache
     * @throws IOException if a batch query fails
     */
    synchronized Map<String, Entry> getAll(Collection<String> titles) throws IOException {
        var keys = new ArrayList<>(new LinkedHashSet<>(titles));
        var entries = new HashMap<String, Entry>();
        for (int start = 0; start < keys.size(); start += READ_BATCH_SIZE) {
            var group = keys.subList(start, Math.min(start + READ_BATCH_SIZE, keys.size()));
            String placeholders = String.join(",", Collections.nCopies(group.size(), "?"));
            String sql = "SELECT title, image_info_json, fetched_at_ms, fetched_at_subms_ns "
                    + "FROM commons_metadata WHERE title IN (" + placeholders + ")";
            try (var query = connection.prepareStatement(sql)) {
                for (int i = 0; i < group.size(); i++) query.setString(i + 1, group.get(i));
                try (var rows = query.executeQuery()) {
                    while (rows.next()) {
                        var fetchedAt = Instant.ofEpochMilli(rows.getLong(3)).plusNanos(rows.getInt(4));
                        entries.put(rows.getString(1), new Entry(rows.getString(2), fetchedAt));
                    }
                }
            } catch (SQLException failure) {
                throw new IOException("Failed to read Commons metadata from the SQLite cache", failure);
            }
        }
        return entries;
    }

    /**
     * Commits one API response, including its aliases, as a transaction. The timestamp
     * condition in the upsert preserves a newer answer committed by a concurrent dump.
     * @param entries fetched answers keyed by normalized or redirected Commons title
     * @throws IOException if SQLite cannot store the response
     */
    synchronized void putAll(Map<String, Entry> entries) throws IOException {
        if (entries.isEmpty()) return;
        try (var write = connection.prepareStatement(UPSERT)) {
            for (var row : entries.entrySet()) {
                Entry entry = row.getValue();
                write.setString(1, row.getKey());
                write.setString(2, entry.imageInfoJson());
                write.setLong(3, entry.fetchedAt().toEpochMilli());
                write.setInt(4, entry.fetchedAt().getNano() % 1_000_000);
                write.addBatch();
            }
            connection.setAutoCommit(false);
            try {
                write.executeBatch();
                // Switching back to auto-commit commits the complete response, including its aliases.
                connection.setAutoCommit(true);
            } catch (SQLException | RuntimeException failure) {
                try {
                    if (connection.getAutoCommit()) {
                        // Xerial changes its JDBC flag before sending COMMIT. A busy COMMIT
                        // leaves the SQLite transaction open, but JDBC rollback() rejects it.
                        try (var recovery = connection.createStatement()) {
                            recovery.execute("ROLLBACK");
                        }
                    } else {
                        connection.rollback();
                        connection.setAutoCommit(true);
                    }
                } catch (SQLException recoveryFailure) {
                    failure.addSuppressed(recoveryFailure);
                    closeAfterFailure(failure);
                }
                throw failure;
            }
        } catch (SQLException failure) {
            throw new IOException("Failed to write Commons metadata to the SQLite cache", failure);
        }
    }

    private void closeAfterFailure(Throwable failure) {
        try {
            connection.close();
        } catch (SQLException closeFailure) {
            failure.addSuppressed(closeFailure);
        }
    }

    /**
     * Releases the SQLite connection. Committed responses remain available to subsequent runs.
     * @throws IOException if the connection cannot be closed
     */
    @Override
    public synchronized void close() throws IOException {
        try {
            connection.close();
        } catch (SQLException failure) {
            throw new IOException("Failed to close the SQLite cache", failure);
        }
    }
}
