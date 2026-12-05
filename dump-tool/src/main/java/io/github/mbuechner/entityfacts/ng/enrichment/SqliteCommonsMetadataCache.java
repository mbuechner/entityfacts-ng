/*
 * SPDX-License-Identifier: Apache-2.0
 * Project contact: Michael Büchner, Deutsche Digitale Bibliothek (https://github.com/mbuechner)
 * Project development assisted by OpenAI Codex (GPT-6).
 */
package io.github.mbuechner.entityfacts.ng.enrichment;

import java.io.Closeable;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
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
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.zip.CRC32;

import io.github.mbuechner.entityfacts.ng.io.FileLocations;

/**
 * Persistent storage for Commons answers shared across dump runs. Each row stores a normalized
 * {@code File:} title, the original {@code imageinfo} JSON array and its fetch time. An additional
 * column holds the nanoseconds within each epoch millisecond, defaulting to zero for legacy rows.
 * A positive answer can also carry its next scheduled UTC refresh day. SQL {@code NULL} metadata
 * records an explicitly missing page. An absent row means there is no cached answer.
 *
 * <p>An instance owns one SQLite connection. Synchronized access serializes use of that
 * connection. Separate processes can read and write the same file using SQLite's WAL mode.
 */
public final class SqliteCommonsMetadataCache implements Closeable {
    private static final long SECONDS_PER_DAY = 86_400L;
    private static final int READ_BATCH_SIZE = 500;
    private static final int SQLITE_BUSY = 5;
    private static final String SCHEMA = """
            CREATE TABLE IF NOT EXISTS commons_metadata (
                title TEXT PRIMARY KEY NOT NULL,
                image_info_json TEXT,
                fetched_at_ms INTEGER NOT NULL,
                fetched_at_subms_ns INTEGER NOT NULL DEFAULT 0,
                refresh_day INTEGER
            ) WITHOUT ROWID
            """;
    private static final String UPSERT = """
            INSERT INTO commons_metadata (title, image_info_json, fetched_at_ms, fetched_at_subms_ns, refresh_day)
            VALUES (?, ?, ?, ?, ?)
            ON CONFLICT(title) DO UPDATE SET
                image_info_json = excluded.image_info_json,
                fetched_at_ms = excluded.fetched_at_ms,
                fetched_at_subms_ns = excluded.fetched_at_subms_ns,
                refresh_day = excluded.refresh_day
            WHERE (excluded.fetched_at_ms, excluded.fetched_at_subms_ns)
               >= (commons_metadata.fetched_at_ms, commons_metadata.fetched_at_subms_ns)
            """;

    /**
     * One definitive answer from Commons.
     * @param imageInfoJson original imageinfo array, or null for an explicitly missing page
     * @param fetchedAt instant when the answer was received
     * @param refreshDay next scheduled UTC epoch day, or null when only the age limit applies
     */
    record Entry(String imageInfoJson, Instant fetchedAt, Long refreshDay) {
        /** Creates an answer subject only to the age limit, such as a confirmed missing page. */
        Entry(String imageInfoJson, Instant fetchedAt) {
            this(imageInfoJson, fetchedAt, null);
        }

        /**
         * Associates an answer with the time used for expiration and conflict resolution.
         * @param imageInfoJson serialized imageinfo array or null
         * @param fetchedAt time of the fetch
         * @param refreshDay optional scheduled UTC epoch day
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
            return (refreshDay == null || !usesRefreshDays(hitTtl) || utcDay(now) < refreshDay)
                    && fetchedAt.plus(imageInfoJson == null ? missingTtl : hitTtl).isAfter(now);
        }
    }

    private static long utcDay(Instant instant) {
        return Math.floorDiv(instant.getEpochSecond(), SECONDS_PER_DAY);
    }

    private static boolean usesRefreshDays(Duration ttl) {
        return ttl.toDays() > 1 && ttl.getNano() == 0 && ttl.getSeconds() % SECONDS_PER_DAY == 0;
    }

    /**
     * Assigns a canonical file title a recurring day in each UTC cycle. Asking for the next
     * occurrence strictly after the fetch day keeps a second run on the same day a cache hit.
     * One-day and fractional-day lifetimes use the precise age limit alone.
     */
    static Long nextRefreshDay(String canonicalTitle, Instant fetchedAt, Duration hitTtl) {
        if (!usesRefreshDays(hitTtl)) return null;
        long days = hitTtl.toDays();
        var hash = new CRC32();
        hash.update(canonicalTitle.getBytes(StandardCharsets.UTF_8));
        long today = utcDay(fetchedAt);
        long daysUntilSlot = days - Math.floorMod(today - hash.getValue(), days);
        return today + daysUntilSlot;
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
                var columns = new HashSet<String>();
                try (var info = schema.executeQuery("SELECT name FROM pragma_table_info('commons_metadata')")) {
                    while (info.next()) columns.add(info.getString(1));
                }
                if (!columns.contains("fetched_at_subms_ns")) {
                    schema.execute("ALTER TABLE commons_metadata ADD COLUMN fetched_at_subms_ns INTEGER NOT NULL DEFAULT 0");
                }
                if (!columns.contains("refresh_day")) {
                    schema.execute("ALTER TABLE commons_metadata ADD COLUMN refresh_day INTEGER");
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
     * Removes answers due by their scheduled UTC day or age limit at the start of an export.
     * @param now reference time shared by both expiry checks
     * @param hitTtl lifetime of image metadata
     * @param missingTtl lifetime of a confirmed absence
     * @return number of deleted entries
     * @throws IOException if SQLite cannot complete the deletion
     */
    public synchronized int removeExpired(Instant now, Duration hitTtl, Duration missingTtl) throws IOException {
        String sql = """
                DELETE FROM commons_metadata
                WHERE (image_info_json IS NOT NULL AND (fetched_at_ms, fetched_at_subms_ns) <= (?, ?))
                   OR (image_info_json IS NULL     AND (fetched_at_ms, fetched_at_subms_ns) <= (?, ?))
                   OR (? AND refresh_day <= ?)
                """;
        Instant hitCutoff = now.minus(hitTtl);
        Instant missingCutoff = now.minus(missingTtl);
        try (var delete = connection.prepareStatement(sql)) {
            delete.setLong(1, hitCutoff.toEpochMilli());
            delete.setInt(2, hitCutoff.getNano() % 1_000_000);
            delete.setLong(3, missingCutoff.toEpochMilli());
            delete.setInt(4, missingCutoff.getNano() % 1_000_000);
            delete.setBoolean(5, usesRefreshDays(hitTtl));
            delete.setLong(6, utcDay(now));
            return delete.executeUpdate();
        } catch (SQLException failure) {
            throw new IOException("Failed to remove expired Commons metadata from the SQLite cache", failure);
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
            String sql = "SELECT title, image_info_json, fetched_at_ms, fetched_at_subms_ns, refresh_day "
                    + "FROM commons_metadata WHERE title IN (" + placeholders + ")";
            try (var query = connection.prepareStatement(sql)) {
                for (int i = 0; i < group.size(); i++) query.setString(i + 1, group.get(i));
                try (var rows = query.executeQuery()) {
                    while (rows.next()) {
                        var fetchedAt = Instant.ofEpochMilli(rows.getLong(3)).plusNanos(rows.getInt(4));
                        long day = rows.getLong(5);
                        Long refreshDay = rows.wasNull() ? null : day;
                        entries.put(rows.getString(1), new Entry(rows.getString(2), fetchedAt, refreshDay));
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
                write.setObject(5, entry.refreshDay());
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
