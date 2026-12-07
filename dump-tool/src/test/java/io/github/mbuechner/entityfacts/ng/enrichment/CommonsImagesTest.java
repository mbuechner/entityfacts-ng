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
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Uses a loopback MediaWiki API to test title normalization, continuation pages, retry budgets
 * and metadata associated with redirects.
 */
class CommonsImagesTest {
    private final HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    private final URI endpoint = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/api");
    private final EnrichmentStatistics statistics = new EnrichmentStatistics();

    CommonsImagesTest() throws IOException {}

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    @Test
    void batchesDistinctTitlesAndAppliesNormalizedAndRedirectedMetadataToOriginalUrls() throws Exception {
        var queries = new CopyOnWriteArrayList<String>();
        server.createContext("/api", exchange -> {
            queries.add(queryParameters(exchange).get("titles"));
            answer(exchange, 200, """
                    {"query":{"normalized":[{"from":"File:a_+_file.jpg","to":"File:A_+_file.jpg"}],
                       "redirects":[{"from":"File:A + file.jpg","to":"File:Original image.jpg"}],
                       "pages":{"10":{"title":"File:Original_image.jpg","imageinfo":[{"extmetadata":{
                        "Artist":{"value":"<b>Artist</b>"},"License":{"value":"pd"}}}]},
                        "-1":{"title":"File:1.jpg","missing":""}}}}
                    """);
        });
        server.start();
        String page = "https://commons.wikimedia.org/wiki/Special:FilePath/a_+_file.jpg";
        String thumbnail = "https://upload.wikimedia.org/wikipedia/commons/thumb/a/ab/a_%2B_file.jpg/180px-a.jpg";
        var images = new ArrayList<>(List.of(page, thumbnail, "https://example.org/not-commons.jpg"));
        IntStream.rangeClosed(1, 50).forEach(i -> images.add(i + ".jpg"));
        try (var commons = new CommonsImages(endpoint)) {
            var result = commons.find(images);
            assertEquals(2, result.size());
            assertEquals(result.get(page), result.get(thumbnail));
            assertEquals("<b>Artist</b>", result.get(page).get("Artist"));
        }
        assertEquals(2, queries.size());
        assertTrue(queries.getFirst().startsWith("File:a + file.jpg|File:1.jpg|"));
        assertTrue(queries.getFirst().endsWith("|File:49.jpg"));
        assertEquals("File:50.jpg", queries.getLast());
    }

    @Test
    void followsContinuationWithoutLosingCurrentMetadataAndCachesResolvedTitles(@TempDir Path directory)
            throws Exception {
        var requests = new CopyOnWriteArrayList<Map<String, String>>();
        server.createContext("/api", exchange -> {
            requests.add(queryParameters(exchange));
            switch (requests.size()) {
                case 1 -> answer(exchange, 200, """
                        {"continue":{"continue":"||","iicontinue":"10|a+b & x=1%","iistart":"2026-12-01T12:34:56Z"},
                         "query":{"redirects":[{"from":"File:Alias.jpg","to":"File:Canonical.jpg"}],
                           "pages":{"10":{"title":"File:Versioned.jpg",
                             "imageinfo":[{"extmetadata":{"Artist":{"value":"Current"}}}]}}}}
                        """);
                case 2 -> answer(exchange, 200, """
                        {"continue":{"continue":"||","iicontinue":"more-archived-versions"},"query":{"pages":{
                          "10":{"title":"File:Versioned.jpg","imageinfo":[{"extmetadata":{"Artist":{"value":"Old"}}}]},
                          "20":{"title":"File:Canonical.jpg","imageinfo":[{"extmetadata":{"Credit":{"value":"Archive"}}}]}
                        }}}
                        """);
                default -> answer(exchange, 400, "unexpected continuation");
            }
        });
        server.start();
        var settings = new CommonsImages.Settings(50, 0, 3, 0, 1, 1);
        try (var cache = new SqliteCommonsMetadataCache(directory.resolve("commons.sqlite"));
             var commons = new CommonsImages(endpoint, settings, cache, Duration.ofDays(30), Duration.ofDays(1), statistics)) {
            var result = commons.find(List.of("Versioned.jpg", "Alias.jpg"));
            assertEquals(Set.of("Versioned.jpg", "Alias.jpg"), result.keySet());
            assertEquals("Current", result.get("Versioned.jpg").get("Artist"));
            assertEquals("Archive", result.get("Alias.jpg").get("Credit"));
            var cached = commons.find(List.of("Versioned.jpg", "Alias.jpg", "Canonical.jpg"));
            assertEquals(result.get("Versioned.jpg"), cached.get("Versioned.jpg"));
            assertEquals(result.get("Alias.jpg"), cached.get("Alias.jpg"));
            assertEquals(result.get("Alias.jpg"), cached.get("Canonical.jpg"));
        }
        assertEquals(2, requests.size());
        var second = requests.get(1);
        assertEquals("||", second.get("continue"));
        assertEquals("10|a+b & x=1%", second.get("iicontinue"));
        assertEquals("2026-12-01T12:34:56Z", second.get("iistart"));
        assertEquals("File:Versioned.jpg|File:Alias.jpg", second.get("titles"));
        assertTrue(second.entrySet().containsAll(requests.getFirst().entrySet()));
        assertEquals(2, statistics.snapshot().commonsAttempts());
        assertEquals(0, statistics.snapshot().commonsRetries());
        assertEquals(3, statistics.snapshot().cacheHits());
    }

    @Test
    void rejectsARepeatedContinuationWithoutCachingAPartialGroup(@TempDir Path directory) throws Exception {
        var requests = new AtomicInteger();
        server.createContext("/api", exchange -> {
            int attempt = requests.incrementAndGet();
            if (attempt > 2) {
                answer(exchange, 400, "unexpected continuation");
                return;
            }
            String tokens = attempt == 1 ? "\"continue\":\"||\",\"iicontinue\":\"same\""
                    : "\"iicontinue\":\"same\",\"continue\":\"||\"";
            answer(exchange, 200, """
                    {"continue":{%s},
                     "query":{"pages":{"1":{"title":"File:A.jpg",
                       "imageinfo":[{"extmetadata":{"Artist":{"value":"First"}}}]}}}}
                    """.formatted(tokens));
        });
        server.start();
        var settings = new CommonsImages.Settings(50, 0, 3, 0, 1, 1);
        try (var cache = new SqliteCommonsMetadataCache(directory.resolve("commons.sqlite"));
             var commons = new CommonsImages(endpoint, settings, cache, Duration.ofDays(30), Duration.ofDays(1), statistics)) {
            var failure = assertThrows(IOException.class, () -> commons.find(List.of("A.jpg", "B.jpg")));
            assertTrue(failure.getMessage().contains("continuation"), failure.getMessage());
            assertTrue(cache.getAll(List.of("File:A.jpg", "File:B.jpg")).isEmpty());
        }
        assertEquals(2, requests.get());
        assertEquals(1, statistics.snapshot().commonsFailedAttempts());
        assertEquals(1, statistics.snapshot().commonsFailedBatches());
    }

    @Test
    void archivedUploadsAndThumbnailsNeverReceiveCreditsFromTheCurrentVersion(@TempDir Path directory)
            throws Exception {
        var queries = new CopyOnWriteArrayList<String>();
        server.createContext("/api", exchange -> {
            queries.add(queryParameters(exchange).get("titles"));
            answer(exchange, 200, """
                    {"query":{"pages":{"1":{"title":"File:!Map+ overlay.svg",
                      "imageinfo":[{"extmetadata":{"Credit":{"value":"Credit for the current version"}}}]}}}}
                    """);
        });
        server.start();
        String upload = "https://upload.wikimedia.org/wikipedia/commons/";
        String archiveName = "20241231134510%21%21Map%2B_overlay.svg";
        String current = upload + "a/ab/%21Map%2B_overlay.svg";
        var historical = List.of(upload + "archive/a/ab/" + archiveName,
                upload + "thumb/archive/a/ab/" + archiveName + "/120px-thumbnail.png",
                upload + "thumb/archive/a/ab/20241231134510!Sheet_music.pdf/page2-250px-Sheet_music.pdf.jpg",
                "https://commons.wikimedia.org/w/thumb.php?f=" + archiveName + "&width=120&archived=1");
        try (var cache = new SqliteCommonsMetadataCache(directory.resolve("commons.sqlite"));
             var commons = new CommonsImages(endpoint, CommonsImages.Settings.DEFAULTS, cache,
                     Duration.ofDays(30), Duration.ofDays(1), statistics)) {
            var fresh = commons.find(List.of(current, upload + "a/ab/20241231134510!Current!.svg",
                    upload + "thumb/a/ab/20241231134510!Current!.svg/120px-thumbnail.png",
                    "https://commons.wikimedia.org/wiki/File:20241231134510!Current!.svg",
                    upload + "archive/a/ab/12345!Short.svg"));
            assertEquals("Credit for the current version", fresh.get(current).get("Credit"));
            var mixed = new ArrayList<>(historical);
            mixed.add(current);
            assertEquals(Map.of(current, fresh.get(current)), commons.find(mixed));
            assertTrue(commons.find(historical).isEmpty());
            assertEquals(1, statistics.snapshot().cacheHits());
        }
        assertEquals(1, queries.size());
        assertEquals("File:!Map+ overlay.svg|File:20241231134510!Current!.svg|File:12345!Short.svg", queries.getFirst());
    }

    @Test
    void looksUpCommonsScriptsByTheDecodedFileTitleOrThumbnailFilename(@TempDir Path directory) throws Exception {
        var queries = new CopyOnWriteArrayList<String>();
        server.createContext("/api", exchange -> {
            queries.add(queryParameters(exchange).get("titles"));
            answer(exchange, 200, """
                    {"query":{"pages":{"1":{"title":"File:A+ 100% & Z=x.jpg",
                        "imageinfo":[{"extmetadata":{"Artist":{"value":"Photographer"}}}]}}}}
                    """);
        });
        server.start();
        String script = "https://commons.wikimedia.org/w/index.php";
        String page = script + "?oldid=123&ti%74le=Image%3AA%2B+100%25+%26+Z%3Dx.jpg&action=view#metadata";
        String wiki = "https://commons.wikimedia.org/wiki/File:A+_100%25_%26_Z=x.jpg";
        String filePath = "https://commons.wikimedia.org/wiki/Special:FilePath/A+_100%25_%26_Z=x.jpg?width=270";
        String redirect = script + "?title=Special%3ARedirect%2Ffile%2FA%2B+100%25+%26+Z%3Dx.jpg";
        String thumbnail = "https://commons.wikimedia.org/w/thumb.php";
        String rendered = thumbnail + "?width=120&f=A%2B+100%25+%26+Z%3Dx.jpg";
        try (var cache = new SqliteCommonsMetadataCache(directory.resolve("commons.sqlite"));
             var commons = new CommonsImages(endpoint, CommonsImages.Settings.DEFAULTS, cache,
                     Duration.ofDays(30), Duration.ofDays(1), statistics)) {
            var result = commons.find(List.of(page, rendered, redirect, script, script + "?action=view",
                    thumbnail + "?width=120", thumbnail + "?f=", thumbnail + "?f=Bad%7CTitle.jpg",
                    "https://example.org/w/thumb.php?f=Unrelated.jpg",
                    "https://commons.wikimedia.org/wiki/User:Gallery/A+_100%25_%26_Z=x.jpg",
                    "https://commons.wikimedia.org/wiki/A+_100%25_%26_Z=x.jpg",
                    filePath,
                    script + "?title=", script + "?title=File%3A", script + "?title=Category%3AX",
                    script + "?title=File%3AX%7CY", script + "?title=File%3A%GG", script + "?title=File%3A%FF"));
            assertEquals(Set.of(page, rendered, redirect, filePath), result.keySet());
            assertEquals(result.get(page), result.get(rendered));
            assertEquals(result.get(page), result.get(redirect));
            assertEquals("Photographer", result.get(page).get("Artist"));
            assertEquals(result.get(page), commons.find(List.of(wiki)).get(wiki));
            assertEquals(1, statistics.snapshot().cacheHits());
        }
        assertEquals(1, queries.size());
        assertEquals("File:A+ 100% & Z=x.jpg", queries.getFirst());
    }

    @Test
    void appliesConfiguredBatchSizeAndMinimumInterval() throws Exception {
        var settings = new CommonsImages.Settings(1, 500, 3, 2, 1, 2);
        var arrivals = new CopyOnWriteArrayList<Long>();
        server.createContext("/api", exchange -> {
            arrivals.add(System.nanoTime());
            answer(exchange, 200, "{\"query\":{\"pages\":{}}}");
        });
        server.start();
        try (var commons = new CommonsImages(endpoint, settings)) {
            commons.find(List.of("Warmup.jpg")); // Establish the loopback connection before measuring request gaps.
            commons.find(List.of("A.jpg", "B.jpg"));
        }
        assertEquals(3, arrivals.size());
        long gapMs = TimeUnit.NANOSECONDS.toMillis(arrivals.get(2) - arrivals.get(1));
        // The server timestamps receipt. Leave room for loopback delivery and scheduler jitter.
        assertTrue(gapMs >= 450, "Only " + gapMs + " ms between requests for a 500 ms interval");
    }

    @Test
    void timesOutWhileReadingABodyAndHonorsZeroRetries() throws Exception {
        var settings = new CommonsImages.Settings(50, 350, 1, 0, 5, 20);
        var attempts = new AtomicInteger();
        var release = new CountDownLatch(1);
        server.createContext("/api", exchange -> {
            byte[] body = "{\"query\":{\"pages\":{}}}".getBytes(StandardCharsets.UTF_8);
            try (exchange) {
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body[0]);
                exchange.getResponseBody().flush();
                if (attempts.incrementAndGet() == 1) {
                    try {
                        release.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                }
                exchange.getResponseBody().write(body, 1, body.length - 1);
            }
        });
        server.start();
        try (var commons = observedClient(settings)) {
            assertThrows(IOException.class, () -> commons.find(List.of("A.jpg")));
            assertEquals(1, attempts.get());
            var counts = statistics.snapshot();
            assertEquals(1, counts.commonsAttempts());
            assertEquals(0, counts.commonsRetries());
            assertEquals(1, counts.commonsFailedAttempts());
            assertEquals(1, counts.commonsFailedBatches());
        } finally {
            release.countDown();
        }
    }

    @Test
    void honorsRetryAfterAndRetriesApiErrorsReturnedWithHttp200() throws Exception {
        var attempts = new CopyOnWriteArrayList<Long>();
        server.createContext("/api", exchange -> {
            attempts.add(System.nanoTime());
            switch (attempts.size()) {
                case 1 -> {
                    exchange.getResponseHeaders().set("Retry-After", "1");
                    answer(exchange, 429, "");
                }
                case 2 -> {
                    exchange.getResponseHeaders().set("Retry-After", "0");
                    answer(exchange, 200, "{\"error\":{\"code\":\"maxlag\"}}");
                }
                default -> answer(exchange, 200, "{\"query\":{\"pages\":{}}}");
            }
        });
        server.start();
        try (var commons = observedClient(CommonsImages.Settings.DEFAULTS)) {
            assertTrue(commons.find(List.of("A.jpg")).isEmpty());
        }
        assertEquals(3, attempts.size());
        assertTrue(attempts.get(1) - attempts.get(0) >= 1_000_000_000L);
        var counts = statistics.snapshot();
        assertEquals(3, counts.commonsAttempts());
        assertEquals(2, counts.commonsRetries());
        assertEquals(2, counts.commonsFailedAttempts());
        assertEquals(0, counts.commonsFailedBatches());
        assertEquals(0, counts.cacheMisses());
        assertEquals(1, counts.metadataMissing());
    }

    @Test
    @Timeout(10)
    void continuationPagesShareTheRetryWaitBudget() throws Exception {
        var requests = new AtomicInteger();
        server.createContext("/api", exchange -> {
            switch (requests.incrementAndGet()) {
                case 1 -> {
                    exchange.getResponseHeaders().set("Retry-After", "1");
                    answer(exchange, 429, "");
                }
                case 2 -> answer(exchange, 200, """
                        {"continue":{"continue":"next","iicontinue":"next"},"query":{"pages":{}}}
                        """);
                default -> {
                    exchange.getResponseHeaders().set("Retry-After", "2");
                    answer(exchange, 503, "");
                }
            }
        });
        server.start();
        try (var commons = observedClient(new CommonsImages.Settings(50, 0, 3, 2, 1, 1))) {
            var failure = assertThrows(IOException.class, () -> commons.find(List.of("A.jpg")));
            assertTrue(failure.getMessage().contains("exceeds the remaining retry budget"), failure::getMessage);
            assertEquals(3, requests.get());
            assertEquals(2, statistics.snapshot().commonsFailedAttempts());
            assertEquals(1, statistics.snapshot().commonsFailedBatches());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"99999999999999999999999", "Tue, 1 Jan 2104 00:00:00 GMT"})
    @Timeout(10)
    void failsWithoutRetryingWhenRetryAfterExceedsTheWholeBudget(String retryAfter) throws Exception {
        var requests = new AtomicInteger();
        server.createContext("/api", exchange -> {
            requests.incrementAndGet();
            exchange.getResponseHeaders().set("Retry-After", retryAfter);
            answer(exchange, 503, "");
        });
        server.start();
        try (var commons = observedClient(CommonsImages.Settings.DEFAULTS)) {
            var failure = assertThrows(IOException.class, () -> commons.find(List.of("A.jpg")));
            assertTrue(failure.getMessage().contains("exceeds the remaining retry budget"), failure::getMessage);
            assertEquals(1, requests.get());
        }
    }

    @Test
    void terminalApiErrorsFailTheDump() throws Exception {
        server.createContext("/api", exchange -> answer(exchange, 200, "{\"error\":{\"code\":\"badvalue\"}}"));
        server.start();
        try (var commons = new CommonsImages(endpoint)) {
            IOException error = assertThrows(IOException.class, () -> commons.find(List.of("A.jpg")));
            assertTrue(error.getMessage().contains("badvalue"));
        }
    }

    @Test
    void countsAnUnusableResponseAsAFailedAttemptAndBatch() throws Exception {
        server.createContext("/api", exchange -> answer(exchange, 200, "{bad json"));
        server.start();
        try (var commons = observedClient(CommonsImages.Settings.DEFAULTS)) {
            assertThrows(IOException.class, () -> commons.find(List.of("A.jpg")));
            var counts = statistics.snapshot();
            assertEquals(1, counts.commonsAttempts());
            assertEquals(1, counts.commonsFailedAttempts());
            assertEquals(1, counts.commonsFailedBatches());
            assertEquals(0, counts.metadataMissing());
        }
    }

    private CommonsImages observedClient(CommonsImages.Settings settings) {
        return new CommonsImages(endpoint, settings, null, Duration.ZERO, Duration.ZERO, statistics);
    }

    private static Map<String, String> queryParameters(HttpExchange exchange) {
        return Arrays.stream(exchange.getRequestURI().getRawQuery().split("&"))
                .map(pair -> pair.split("=", 2))
                .collect(Collectors.toMap(pair -> URLDecoder.decode(pair[0], StandardCharsets.UTF_8),
                        pair -> URLDecoder.decode(pair[1], StandardCharsets.UTF_8)));
    }

    private static void answer(HttpExchange exchange, int status, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        try (exchange) {
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
        }
    }
}
