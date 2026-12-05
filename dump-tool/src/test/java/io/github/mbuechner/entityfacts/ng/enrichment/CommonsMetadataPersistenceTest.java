/*
 * SPDX-License-Identifier: Apache-2.0
 * Project contact: Michael Büchner, Deutsche Digitale Bibliothek (https://github.com/mbuechner)
 * Project development assisted by OpenAI Codex (GPT-6).
 */
package io.github.mbuechner.entityfacts.ng.enrichment;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Exercises SQLite migrations, cache expiry and concurrent refreshes using temporary databases
 * and a local Commons endpoint.
 */
class CommonsMetadataPersistenceTest {
    private static final Duration HIT_TTL = Duration.ofDays(30);
    private static final Duration MISSING_TTL = Duration.ofDays(1);
    private static final String OLD_IMAGE_INFO = "[{\"extmetadata\":{\"Artist\":{\"value\":\"old artist\"}}}]";
    private static final String NEW_IMAGE_INFO = "[{\"extmetadata\":{\"Artist\":{\"value\":\"new artist\"}}}]";

    @TempDir Path directory;
    private final HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    private final URI endpoint = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/api");
    private final EnrichmentStatistics statistics = new EnrichmentStatistics();

    CommonsMetadataPersistenceTest() throws IOException {}

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    @Test
    void removesHitsAndMissesAtTheirOwnExpiryAndKeepsNewerAnswersAcrossRestart() throws Exception {
        Path database = directory.resolve("commons.sqlite");
        Instant now = Instant.parse("2026-03-01T12:00:00.123456789Z");
        Instant hitCutoff = now.minus(HIT_TTL);
        Instant missingCutoff = now.minus(MISSING_TTL);
        var freshHit = new SqliteCommonsMetadataCache.Entry(NEW_IMAGE_INFO, hitCutoff.plusNanos(1));
        var freshMiss = new SqliteCommonsMetadataCache.Entry(null, missingCutoff.plusNanos(1));
        var entries = Map.of(
                "File:Expired.jpg", new SqliteCommonsMetadataCache.Entry(OLD_IMAGE_INFO, hitCutoff),
                "File:Expired missing.jpg", new SqliteCommonsMetadataCache.Entry(null, missingCutoff),
                "File:Fresh.jpg", freshHit,
                "File:Fresh missing.jpg", freshMiss);
        try (var cache = new SqliteCommonsMetadataCache(database)) {
            cache.putAll(entries);
            assertEquals(2, cache.removeExpired(now, HIT_TTL, MISSING_TTL));
            assertEquals(0, cache.removeExpired(now, HIT_TTL, MISSING_TTL));
        }
        try (var reopened = new SqliteCommonsMetadataCache(database)) {
            assertEquals(Map.of("File:Fresh.jpg", freshHit, "File:Fresh missing.jpg", freshMiss),
                    reopened.getAll(entries.keySet()));
        }
    }

    @Test
    void spreadsColdCacheAcrossTwoCyclesAndRefreshesAnAliasWithItsTarget() throws Exception {
        Path database = directory.resolve("commons.sqlite");
        Duration ttl = Duration.ofDays(3);
        Instant firstMidnight = Instant.parse("2026-05-01T00:00:00Z");
        var clock = new AtomicReference<>(firstMidnight.plus(Duration.ofHours(18)));
        var settings = new CommonsImages.Settings(50, 0, 5, 0, 1, 1);
        var images = List.of("C.jpg", "Alias.jpg", "A.jpg");
        var requests = new CopyOnWriteArrayList<String>();
        server.createContext("/api", exchange -> {
            requests.add(titles(exchange));
            answer(exchange, 200, """
                    {"query":{"redirects":[{"from":"File:Alias.jpg","to":"File:Original.jpg"}],"pages":{
                      "1":{"title":"File:C.jpg","imageinfo":%1$s},"2":{"title":"File:Original.jpg","imageinfo":%1$s},
                      "3":{"title":"File:A.jpg","imageinfo":%1$s}}}}
                    """.formatted(NEW_IMAGE_INFO));
        });
        server.start();
        try (var cache = new SqliteCommonsMetadataCache(database);
             var commons = new CommonsImages(endpoint, settings, cache, ttl, MISSING_TTL, statistics, clock::get)) {
            assertEquals(3, commons.find(images).size());
        }
        assertEquals(List.of("File:C.jpg|File:Alias.jpg|File:A.jpg"), requests);

        // The three canonical names have different CRC32 slots. The alias alone would share A.jpg's slot.
        var dailyRequests = List.of("File:C.jpg", "File:Alias.jpg", "File:A.jpg");
        for (int day = 1; day <= 6; day++) {
            Instant midnight = firstMidnight.plus(day, ChronoUnit.DAYS);
            String expected = dailyRequests.get((day - 1) % dailyRequests.size());
            try (var cache = new SqliteCommonsMetadataCache(database);
                 var commons = new CommonsImages(endpoint, settings, cache, ttl, MISSING_TTL, statistics, clock::get)) {
                clock.set(midnight.minusNanos(1));
                assertEquals(0, cache.removeExpired(clock.get(), ttl, MISSING_TTL));
                assertEquals(3, commons.find(images).size());
                assertEquals(day, requests.size());
                clock.set(midnight);
                // Day one crosses midnight after maintenance. The read itself must catch expiry.
                if (day > 1) {
                    int dueRows = expected.equals("File:Alias.jpg") ? 2 : 1;
                    assertEquals(dueRows, cache.removeExpired(midnight, ttl, MISSING_TTL));
                }
                assertEquals(3, commons.find(images).size());
                assertEquals(expected, requests.getLast());
                assertEquals(0, cache.removeExpired(midnight, ttl, MISSING_TTL));
                assertEquals(4, commons.find(List.of("C.jpg", "Alias.jpg", "Original.jpg", "A.jpg")).size());
                assertEquals(day + 1, requests.size());
            }
        }
    }

    @Test
    void oneDayLifetimeKeepsHitsAndConfirmedMissesForTwentyFourHours() throws Exception {
        Instant fetched = Instant.parse("2026-03-01T22:17:23.123456789Z");
        var clock = new AtomicReference<>(fetched);
        var settings = new CommonsImages.Settings(50, 0, 5, 0, 1, 1);
        var requests = new CopyOnWriteArrayList<String>();
        server.createContext("/api", exchange -> {
            requests.add(titles(exchange));
            answer(exchange, 200, """
                    {"query":{"pages":{"1":{"title":"File:A.jpg","imageinfo":%s},
                       "-1":{"title":"File:Missing.jpg","missing":""}}}}
                    """.formatted(NEW_IMAGE_INFO));
        });
        server.start();
        Duration ttl = Duration.ofDays(1);
        var titles = List.of("A.jpg", "Missing.jpg");
        try (var cache = new SqliteCommonsMetadataCache(directory.resolve("commons.sqlite"));
             var commons = new CommonsImages(endpoint, settings, cache, ttl, ttl, statistics, clock::get)) {
            var original = commons.find(titles);
            assertEquals(1, original.size());
            clock.set(fetched.plus(ttl).minusNanos(1));
            assertEquals(0, cache.removeExpired(clock.get(), ttl, ttl));
            assertEquals(original, commons.find(titles));
            assertEquals(1, requests.size());
            clock.set(fetched.plus(ttl));
            assertEquals(2, cache.removeExpired(clock.get(), ttl, ttl));
            assertEquals(original, commons.find(titles));
        }
        assertEquals(List.of("File:A.jpg|File:Missing.jpg", "File:A.jpg|File:Missing.jpg"), requests);
    }

    @Test
    void shorteningTheTtlLimitsAnAlreadyScheduledAnswerToItsExactNewLifetime() throws Exception {
        Instant fetched = Instant.parse("2026-03-01T20:00:00.123456789Z");
        Duration shorterTtl = Duration.ofDays(1);
        Instant cutoff = fetched.plus(shorterTtl);
        var earlySlot = new SqliteCommonsMetadataCache.Entry(NEW_IMAGE_INFO, fetched, LocalDate.of(2026, 3, 2).toEpochDay());
        var lateSlot = new SqliteCommonsMetadataCache.Entry(NEW_IMAGE_INFO, fetched, LocalDate.of(2026, 3, 11).toEpochDay());
        var entries = Map.of("File:Early.jpg", earlySlot, "File:Late.jpg", lateSlot);
        try (var cache = new SqliteCommonsMetadataCache(directory.resolve("commons.sqlite"))) {
            cache.putAll(entries);
            for (var stored : cache.getAll(entries.keySet()).values()) {
                assertTrue(stored.isFresh(cutoff.minusNanos(1), shorterTtl, MISSING_TTL));
                assertFalse(stored.isFresh(cutoff, shorterTtl, MISSING_TTL));
            }
            assertEquals(0, cache.removeExpired(cutoff.minusNanos(1), shorterTtl, MISSING_TTL));
            assertEquals(2, cache.removeExpired(cutoff, shorterTtl, MISSING_TTL));
        }
    }

    @Test
    void refreshesLegacyRowsByTheirOwnTtlAndReusesAliasesAfterRestart() throws Exception {
        Path database = directory.resolve("commons.sqlite");
        long now = System.currentTimeMillis();
        long twoDaysAgo = now - Duration.ofDays(2).toMillis();
        try (var db = DriverManager.getConnection("jdbc:sqlite:" + database);
             var sql = db.createStatement()) {
            // Write the older tool's schema and imageinfo payload independently of the current writer.
            sql.execute("CREATE TABLE commons_metadata (title TEXT PRIMARY KEY NOT NULL, image_info_json TEXT, fetched_at_ms INTEGER NOT NULL) WITHOUT ROWID");
            try (var insert = db.prepareStatement("INSERT INTO commons_metadata VALUES (?, ?, ?)")) {
                insertRow(insert, "File:Fresh.jpg", OLD_IMAGE_INFO, twoDaysAgo);
                insertRow(insert, "File:Expired.jpg", OLD_IMAGE_INFO, now - Duration.ofDays(31).toMillis());
                insertRow(insert, "File:Alias.jpg", null, twoDaysAgo);
                insertRow(insert, "File:Missing.jpg", null, now);
            }
        }

        var requests = new CopyOnWriteArrayList<String>();
        server.createContext("/api", exchange -> {
            requests.add(titles(exchange));
            answer(exchange, 200, """
                    {"query":{"redirects":[{"from":"File:Alias.jpg","to":"File:Restored image.jpg"}],"pages":{
                        "10":{"title":"File:Restored image.jpg","imageinfo":%s},
                        "-1":{"title":"File:Expired.jpg","missing":""}}}}
                    """.formatted(NEW_IMAGE_INFO));
        });
        server.start();
        var titles = List.of("Fresh.jpg", "Expired.jpg", "Alias.jpg", "Missing.jpg");
        try (var cache = new SqliteCommonsMetadataCache(database); var commons = client(cache, 50)) {
            var freshTitle = "File:Fresh.jpg";
            assertEquals(new SqliteCommonsMetadataCache.Entry(OLD_IMAGE_INFO, Instant.ofEpochMilli(twoDaysAgo)),
                    cache.getAll(List.of(freshTitle)).get(freshTitle));
            var result = commons.find(titles);
            assertEquals(2, result.size());
            assertEquals("old artist", result.get("Fresh.jpg").get("Artist"));
            assertEquals("new artist", result.get("Alias.jpg").get("Artist"));
            var counts = statistics.snapshot();
            assertEquals(1, counts.cacheHits());
            assertEquals(1, counts.cacheNegativeHits());
            assertEquals(2, counts.cacheMisses());
            assertEquals(2, counts.metadataFound());
            assertEquals(2, counts.metadataMissing());
        }

        String upload = "https://upload.wikimedia.org/wikipedia/commons/a/ab/Restored_image.jpg";
        try (var cache = new SqliteCommonsMetadataCache(database); var commons = client(cache, 50)) {
            var result = commons.find(List.of(upload, "Alias.jpg", "Expired.jpg", "Missing.jpg"));
            assertEquals(2, result.size());
            assertEquals("new artist", result.get(upload).get("Artist"));
            assertEquals(result.get(upload), result.get("Alias.jpg"));
        }
        assertEquals(List.of("File:Expired.jpg|File:Alias.jpg"), requests);
        assertEquals(1, statistics.snapshot().commonsAttempts());
        assertEquals(2, statistics.snapshot().cacheMisses());
    }

    @Test
    void allowsTwoJobsToOpenAndMigrateTheSameLegacyCache() throws Exception {
        Path database = directory.resolve("commons.sqlite");
        try (var db = DriverManager.getConnection("jdbc:sqlite:" + database); var schema = db.createStatement()) {
            schema.execute("CREATE TABLE commons_metadata (title TEXT PRIMARY KEY NOT NULL, image_info_json TEXT, fetched_at_ms INTEGER NOT NULL) WITHOUT ROWID");
        }
        var start = new CyclicBarrier(2);
        Callable<Void> open = () -> {
            start.await(5, TimeUnit.SECONDS);
            try (var cache = new SqliteCommonsMetadataCache(database)) {
                assertTrue(cache.getAll(List.of("File:Unknown.jpg")).isEmpty());
            }
            return null;
        };
        var jobs = Executors.newFixedThreadPool(2, Thread.ofVirtual().factory());
        try {
            var first = jobs.submit(open);
            var second = jobs.submit(open);
            first.get(10, TimeUnit.SECONDS);
            second.get(10, TimeUnit.SECONDS);
        } finally {
            jobs.shutdownNow();
            assertTrue(jobs.awaitTermination(5, TimeUnit.SECONDS), "Cache migration workers did not stop");
        }
    }

    @Test
    void canReuseTheCacheAfterACommitIsBlockedByAnotherReader() throws Exception {
        Path database = directory.resolve("locked-cache.sqlite");
        String title = "File:Locked.jpg";
        var entry = new SqliteCommonsMetadataCache.Entry(NEW_IMAGE_INFO, Instant.now());
        try (var cache = new SqliteCommonsMetadataCache(database)) {
            // These PRAGMAs must run on the cache connection before a second connection is opened.
            // Change only the test database, leaving the public cache API and its WAL default intact.
            var field = SqliteCommonsMetadataCache.class.getDeclaredField("connection");
            field.setAccessible(true);
            try (var configure = ((Connection) field.get(cache)).createStatement()) {
                configure.execute("PRAGMA journal_mode=DELETE");
                configure.execute("PRAGMA busy_timeout=100");
            }
            try (var reader = DriverManager.getConnection("jdbc:sqlite:" + database);
                 var sql = reader.createStatement()) {
                reader.setAutoCommit(false);
                try (var rows = sql.executeQuery("SELECT title FROM commons_metadata")) {
                    assertFalse(rows.next());
                }
                // This read transaction allows writes in rollback-journal mode but holds up their COMMIT.
                var failure = assertThrows(IOException.class, () -> cache.putAll(Map.of(title, entry)));
                assertEquals(5, ((SQLException) failure.getCause()).getErrorCode() & 0xff); // SQLITE_BUSY
                reader.rollback();
                assertTrue(cache.getAll(List.of(title)).isEmpty());
                cache.putAll(Map.of(title, entry));
                assertEquals(Map.of(title, entry), cache.getAll(List.of(title)));
            }
        }
    }

    @Test
    void keepsCompletedBatchesAndOnlyCachesDefinitiveAnswers() throws Exception {
        Path database = directory.resolve("nested/commons.sqlite");
        var requests = new CopyOnWriteArrayList<String>();
        server.createContext("/api", exchange -> {
            String title = titles(exchange);
            requests.add(title);
            switch (requests.size()) {
                case 2 -> answer(exchange, 503, "");
                case 3 -> answer(exchange, 200, "{\"query\":{\"pages\":{}}}");
                case 4 -> answer(exchange, 200, """
                        {"query":{"pages":{"-1":{"title":"File:Retry.jpg","invalid":"","missing":""}}}}
                        """);
                default -> answer(exchange, 200, """
                        {"query":{"pages":{"1":{"title":"%s","imageinfo":%s}}}}
                        """.formatted(title, NEW_IMAGE_INFO));
            }
        });
        server.start();
        var images = List.of("Kept.jpg", "Retry.jpg");
        var stale = new SqliteCommonsMetadataCache.Entry(OLD_IMAGE_INFO,
                Instant.ofEpochMilli(System.currentTimeMillis() - Duration.ofDays(31).toMillis()));
        try (var cache = new SqliteCommonsMetadataCache(database); var commons = client(cache, 1)) {
            cache.putAll(Map.of("File:Retry.jpg", stale));
            assertThrows(IOException.class, () -> commons.find(images));
        }
        try (var cache = new SqliteCommonsMetadataCache(database); var commons = client(cache, 1)) {
            // A partial response and an invalid title must neither expose expired metadata nor renew it.
            assertFalse(commons.find(images).containsKey("Retry.jpg"));
            assertFalse(commons.find(images).containsKey("Retry.jpg"));
            assertEquals(stale, cache.getAll(List.of("File:Retry.jpg")).get("File:Retry.jpg"));
            var refreshed = commons.find(images);
            assertEquals("new artist", refreshed.get("Retry.jpg").get("Artist"));
            assertEquals(refreshed, commons.find(images));
        }
        assertEquals(List.of("File:Kept.jpg", "File:Retry.jpg", "File:Retry.jpg", "File:Retry.jpg", "File:Retry.jpg"), requests);
    }

    @Test
    void continuationPreservesEachAnswersFetchTimeDuringAConcurrentRefresh() throws Exception {
        Path database = directory.resolve("commons.sqlite");
        Instant firstPage = Instant.parse("2026-01-01T10:00:00Z");
        var intervening = new SqliteCommonsMetadataCache.Entry(NEW_IMAGE_INFO, firstPage.plusNanos(5));
        Instant lastPage = firstPage.plusNanos(10);
        var clock = new AtomicReference<>(firstPage);
        var settings = new CommonsImages.Settings(50, 0, 5, 0, 1, 1);
        try (var cache = new SqliteCommonsMetadataCache(database);
             var concurrent = new SqliteCommonsMetadataCache(database);
             var commons = new CommonsImages(endpoint, settings, cache, HIT_TTL, MISSING_TTL, statistics, clock::get)) {
            server.createContext("/api", exchange -> {
                if (!exchange.getRequestURI().getRawQuery().contains("&iicontinue=")) {
                    answer(exchange, 200, """
                            {"continue":{"continue":"||","iicontinue":"next"},"query":{"pages":{
                              "1":{"title":"File:First.jpg","imageinfo":%s},
                              "-1":{"title":"File:Missing.jpg","missing":""}}}}
                            """.formatted(OLD_IMAGE_INFO));
                    return;
                }
                // This other writer commits after the client receives page one, before it receives page two.
                concurrent.putAll(Map.of("File:First.jpg", intervening, "File:Missing.jpg", intervening));
                clock.set(lastPage);
                answer(exchange, 200, """
                        {"query":{"redirects":[{"from":"File:Alias.jpg","to":"File:First.jpg"},
                           {"from":"File:Alias missing.jpg","to":"File:Missing.jpg"}],
                           "pages":{"3":{"title":"File:Last.jpg","imageinfo":%s}}}}
                        """.formatted(NEW_IMAGE_INFO));
            });
            server.start();
            commons.find(List.of("Alias.jpg", "Alias missing.jpg", "Last.jpg"));
            var stored = cache.getAll(List.of("File:Alias.jpg", "File:First.jpg", "File:Alias missing.jpg",
                    "File:Missing.jpg", "File:Last.jpg"));
            assertEquals(OLD_IMAGE_INFO, stored.get("File:Alias.jpg").imageInfoJson());
            assertEquals(firstPage, stored.get("File:Alias.jpg").fetchedAt());
            assertEquals(new SqliteCommonsMetadataCache.Entry(null, firstPage), stored.get("File:Alias missing.jpg"));
            assertEquals(intervening, stored.get("File:First.jpg"));
            assertEquals(intervening, stored.get("File:Missing.jpg"));
            assertEquals(NEW_IMAGE_INFO, stored.get("File:Last.jpg").imageInfoJson());
            assertEquals(lastPage, stored.get("File:Last.jpg").fetchedAt());
        }
    }

    @Test
    void rollsBackInvalidBatchesAndPreservesConcurrentNewerAnswers() throws Exception {
        Path database = directory.resolve("commons.sqlite");
        String title = "File:Example.jpg";
        // Two responses before the epoch, differing by just one nanosecond in the same millisecond.
        var old = new SqliteCommonsMetadataCache.Entry(OLD_IMAGE_INFO, Instant.ofEpochMilli(-1).plusNanos(12));
        var fresh = new SqliteCommonsMetadataCache.Entry(null, old.fetchedAt().plusNanos(1));
        try (var first = new SqliteCommonsMetadataCache(database); var second = new SqliteCommonsMetadataCache(database)) {
            var invalid = new LinkedHashMap<String, SqliteCommonsMetadataCache.Entry>();
            invalid.put(title, old);
            invalid.put(null, old);
            assertThrows(IOException.class, () -> first.putAll(invalid));
            assertTrue(second.getAll(List.of(title)).isEmpty());

            first.putAll(Map.of(title, old));
            second.putAll(Map.of(title, fresh));
            assertEquals(Map.of(title, fresh), first.getAll(List.of(title)));
            first.putAll(Map.of(title, old));
            assertEquals(Map.of(title, fresh), first.getAll(List.of(title)));
        }
        try (var reopened = new SqliteCommonsMetadataCache(database)) {
            assertEquals(Map.of(title, fresh), reopened.getAll(List.of(title)));
        }
    }

    private CommonsImages client(SqliteCommonsMetadataCache cache, int batchSize) {
        var settings = new CommonsImages.Settings(batchSize, 0, 5, 0, 1, 1);
        return new CommonsImages(endpoint, settings, cache, HIT_TTL, MISSING_TTL, statistics);
    }

    private static void insertRow(PreparedStatement insert, String title, String info, long fetchedAt) throws SQLException {
        insert.setString(1, title);
        insert.setString(2, info);
        insert.setLong(3, fetchedAt);
        insert.executeUpdate();
    }

    private static String titles(HttpExchange exchange) {
        return Arrays.stream(exchange.getRequestURI().getRawQuery().split("&"))
                .filter(pair -> pair.startsWith("titles="))
                .map(pair -> URLDecoder.decode(pair.substring("titles=".length()), UTF_8))
                .findFirst().orElseThrow();
    }

    private static void answer(HttpExchange exchange, int status, String json) throws IOException {
        byte[] bytes = json.getBytes(UTF_8);
        try (exchange) {
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
        }
    }
}
