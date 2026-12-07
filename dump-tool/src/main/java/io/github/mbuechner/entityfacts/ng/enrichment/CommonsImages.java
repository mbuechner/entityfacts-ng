/*
 * SPDX-License-Identifier: Apache-2.0
 * Project contact: Michael Büchner, Deutsche Digitale Bibliothek (https://github.com/mbuechner)
 * Project development assisted by OpenAI Codex (GPT-6).
 */
package io.github.mbuechner.entityfacts.ng.enrichment;

import java.io.IOException;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Resolves image credits and licenses through the Wikimedia Commons MediaWiki API.
 * The client normalizes file names, Commons page URLs and upload URLs to {@code File:} titles
 * for cache and API lookups. Each original reference remains the key used by the mapping.
 *
 * <p>One instance serves successive batches in a dump. It owns its HTTP client and request
 * schedule. Its optional SQLite cache has a separate lifetime managed by the caller.
 */
public final class CommonsImages implements BatchEnrichment.CommonsLookup, AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(CommonsImages.class);
    private static final String API = "https://commons.wikimedia.org/w/api.php";
    private static final String COMMONS_UPLOAD_PATH = "/wikipedia/commons/";
    private static final Pattern ARCHIVE_TIMESTAMP = Pattern.compile("^[0-9]{14}!");
    private static final long MAX_RESPONSE_BYTES = 8 * 1024 * 1024;
    // At most 50 titles are requested. Bound even a stream of changing cursors that never answers a title.
    private static final int MAX_CONTINUATIONS = 100;
    private static final Set<String> IMAGEINFO_CURSORS = Set.of("continue", "iicontinue", "iistart");
    private static final List<String> FIELDS = List.of("Artist", "Credit", "Copyrighted", "License",
            "LicenseUrl", "LicenseShortName", "UsageTerms", "AttributionRequired", "Restrictions");
    private static final String PARAMETERS = "action=query&format=json&redirects=1&maxlag=5"
            + "&prop=imageinfo&iiprop=extmetadata&iiextmetadatafilter=" + encode(String.join("|", FIELDS));
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build();
    private final URI endpoint;
    private final Settings settings;
    private final SqliteCommonsMetadataCache cache;
    private final Duration hitTtl;
    private final Duration missingTtl;
    private final EnrichmentStatistics statistics;
    private final InstantSource clock;
    private long nextRequestNanos = System.nanoTime();

    /**
     * Limits for one Commons client. The CLI validates these before opening the connection.
     * @param batchSize titles per HTTP request, from 1 to 50
     * @param minIntervalMs minimum time between request starts in milliseconds, including retries
     * @param timeoutSeconds positive timeout for each HTTP attempt, including reading its response body
     * @param maxRetries retries allowed after the initial attempt, zero to stop on the first failure
     * @param retryInitialSeconds first backoff delay in seconds, at least one
     * @param retryMaxSeconds upper limit for the calculated delay, at least the initial delay
     */
    public record Settings(int batchSize, int minIntervalMs, int timeoutSeconds, int maxRetries,
                           int retryInitialSeconds, int retryMaxSeconds) {
        /** Settings used when the caller supplies no overrides. */
        public static final Settings DEFAULTS = new Settings(50, 500, 60, 3, 5, 20);
    }

    /**
     * Creates a client for the public Commons API.
     * @param settings validated request and retry limits
     * @param cache open cache owned by the caller, or null to query Commons directly
     * @param hitTtl period for reusing a positive answer before requesting a refresh
     * @param missingTtl period for reusing an explicitly missing page
     */
    public CommonsImages(Settings settings, SqliteCommonsMetadataCache cache, Duration hitTtl, Duration missingTtl) {
        this(URI.create(API), settings, cache, hitTtl, missingTtl);
    }

    /**
     * Creates a client whose request and cache counts can be reported during the export.
     * @param settings validated request and retry limits
     * @param cache SQLite store owned by the caller, or null to query Commons directly
     * @param hitTtl lifetime of cached metadata
     * @param missingTtl lifetime of a cached missing-page response
     * @param statistics counters shared with the dump reporter
     */
    public CommonsImages(Settings settings, SqliteCommonsMetadataCache cache, Duration hitTtl, Duration missingTtl,
                        EnrichmentStatistics statistics) {
        this(URI.create(API), settings, cache, hitTtl, missingTtl, statistics);
    }

    /**
     * Queries an alternate endpoint directly using the default rate and retry limits.
     * @param endpoint MediaWiki action API URI
     */
    CommonsImages(URI endpoint) {
        this(endpoint, Settings.DEFAULTS);
    }

    /**
     * Queries an alternate endpoint directly with caller-supplied request limits.
     * @param endpoint MediaWiki action API URI
     * @param settings validated request and retry limits
     */
    CommonsImages(URI endpoint, Settings settings) {
        this(endpoint, settings, null, Duration.ZERO, Duration.ZERO);
    }

    /**
     * Resolves image metadata through the given endpoint and optionally caches its answers.
     * @param endpoint MediaWiki action API URI
     * @param settings validated request and retry limits
     * @param cache open cache owned by the caller, or null for direct requests
     * @param hitTtl lifetime of cached image metadata
     * @param missingTtl lifetime of a cached missing-page response
     */
    CommonsImages(URI endpoint, Settings settings, SqliteCommonsMetadataCache cache, Duration hitTtl, Duration missingTtl) {
        this(endpoint, settings, cache, hitTtl, missingTtl, new EnrichmentStatistics());
    }

    /**
     * Uses a selectable endpoint with the same statistics as the public API client.
     * @param endpoint MediaWiki action API URI
     * @param settings validated request and retry limits
     * @param cache SQLite store owned by the caller, or null to query Commons directly
     * @param hitTtl lifetime of cached metadata
     * @param missingTtl lifetime of a cached missing-page response
     * @param statistics counters shared with the dump reporter
     */
    CommonsImages(URI endpoint, Settings settings, SqliteCommonsMetadataCache cache, Duration hitTtl,
                  Duration missingTtl, EnrichmentStatistics statistics) {
        this(endpoint, settings, cache, hitTtl, missingTtl, statistics, InstantSource.system());
    }

    /**
     * Shares one time source between response timestamps and cache freshness checks.
     * @param endpoint MediaWiki action API URI
     * @param settings validated request and retry limits
     * @param cache SQLite store owned by the caller, or null to query Commons directly
     * @param hitTtl lifetime of cached metadata
     * @param missingTtl lifetime of a cached missing-page response
     * @param statistics counters shared with the dump reporter
     * @param clock time source for incoming metadata
     */
    CommonsImages(URI endpoint, Settings settings, SqliteCommonsMetadataCache cache, Duration hitTtl,
                  Duration missingTtl, EnrichmentStatistics statistics, InstantSource clock) {
        this.endpoint = endpoint;
        this.settings = settings;
        this.cache = cache;
        this.hitTtl = hitTtl;
        this.missingTtl = missingTtl;
        this.statistics = statistics;
        this.clock = clock;
    }

    /**
     * Retains the response time of each continuation page so cached entries expire independently.
     * @param data parsed response or imageinfo array, or null for a confirmed missing page
     * @param receivedAt receipt time of the page that supplied the data
     * @param canonicalTitle Commons' resolved file title, or null for the enclosing API response
     */
    private record FetchedJson(JsonNode data, Instant receivedAt, String canonicalTitle) {
        private SqliteCommonsMetadataCache.Entry cacheEntry(Duration hitTtl) {
            if (data == null) return new SqliteCommonsMetadataCache.Entry(null, receivedAt);
            // A redirect and its target refer to the same image and share a refresh date.
            Long refreshDay = SqliteCommonsMetadataCache.nextRefreshDay(canonicalTitle, receivedAt, hitTtl);
            return new SqliteCommonsMetadataCache.Entry(data.toString(), receivedAt, refreshDay);
        }
    }

    @Override
    public Map<String, Map<String, String>> find(List<String> imageUrls) throws IOException, InterruptedException {
        var urlsByTitle = new LinkedHashMap<String, List<String>>();
        for (String url : imageUrls) {
            String title = titleForReference(url);
            if (title != null) {
                urlsByTitle.computeIfAbsent(title, ignored -> new ArrayList<>()).add(url);
            }
        }
        var pending = new LinkedHashSet<>(urlsByTitle.keySet());
        var metadata = new HashMap<String, Map<String, String>>();
        if (cache != null) readCached(pending, metadata);
        while (!pending.isEmpty()) {
            var group = pending.stream().limit(settings.batchSize()).toList();
            Map<String, FetchedJson> refreshed;
            try {
                refreshed = request(group);
            } catch (IOException failure) {
                // Retryable failures are counted before sleeping. This attempt ended the group.
                statistics.commonsAttemptFailed(true);
                throw failure;
            } catch (JacksonException invalidResponse) {
                statistics.commonsAttemptFailed(true);
                throw new IOException("Commons returned invalid JSON", invalidResponse);
            }
            if (cache != null) {
                // Commit each answered group so a later network failure leaves earlier fetches reusable.
                var writes = new HashMap<String, SqliteCommonsMetadataCache.Entry>();
                refreshed.forEach((title, answer) -> writes.put(title, answer.cacheEntry(hitTtl)));
                cache.putAll(writes);
            }
            refreshed.forEach((title, answer) -> {
                if (answer.data() == null) metadata.remove(title);
                else metadata.put(title, fields(answer.data()));
            });
            pending.removeAll(group);
            pending.removeAll(refreshed.keySet()); // A redirect may have answered a later title as well.
        }

        var result = new HashMap<String, Map<String, String>>();
        int found = 0;
        for (var entry : urlsByTitle.entrySet()) {
            var fields = metadata.get(entry.getKey());
            if (fields == null) continue;
            found++;
            entry.getValue().forEach(url -> result.put(url, fields));
        }
        statistics.metadataResolved(found, urlsByTitle.size() - found);
        return result;
    }

    /**
     * Reuses fresh answers. A title can expire after startup maintenance during a long export.
     * Leave it pending so the export uses only metadata confirmed by the new request.
     */
    private void readCached(Set<String> pending, Map<String, Map<String, String>> metadata) throws IOException {
        Instant now = clock.instant();
        int hits = 0;
        int negativeHits = 0;
        for (var row : cache.getAll(pending).entrySet()) {
            var entry = row.getValue();
            if (!entry.isFresh(now, hitTtl, missingTtl)) continue;
            if (entry.imageInfoJson() != null) {
                try {
                    JsonNode data = JSON.readTree(entry.imageInfoJson());
                    if (!hasMetadata(data)) continue;
                    metadata.put(row.getKey(), fields(data));
                } catch (JacksonException invalidData) {
                    continue; // Refetch a damaged row without turning it into a confirmed miss.
                }
                hits++;
            } else {
                negativeHits++;
            }
            pending.remove(row.getKey());
        }
        statistics.cacheRead(hits, negativeHits, pending.size());
    }

    private static boolean hasMetadata(JsonNode imageInfo) {
        return imageInfo != null && imageInfo.isArray() && imageInfo.path(0).path("extmetadata").isObject();
    }

    private static Map<String, String> fields(JsonNode imageInfo) {
        JsonNode metadata = imageInfo.path(0).path("extmetadata");
        var fields = new HashMap<String, String>();
        for (String field : FIELDS) fields.put(field, metadata.path(field).path("value").stringValue(""));
        return fields;
    }

    /** Returns each definitive answer with the receipt time of the page that supplied it. */
    private Map<String, FetchedJson> request(List<String> titles) throws IOException, InterruptedException {
        String baseQuery = PARAMETERS + "&titles=" + encode(String.join("|", titles));
        String query = baseQuery;
        var aliases = new HashMap<String, String>();
        var pagesByTitle = new HashMap<String, FetchedJson>();
        var seen = new HashSet<JsonNode>();
        var retries = new RetryBudget();
        while (true) {
            FetchedJson response = send(buildRequest(query), titles.size(), retries);
            JsonNode cursor = response.data().get("continue");
            collectPage(response, cursor != null, aliases, pagesByTitle);
            var resolved = resolveTitles(titles, aliases, pagesByTitle);
            // Further results may contain older revisions of an already answered file.
            if (resolved.keySet().containsAll(titles) || cursor == null) return resolved;
            if (seen.size() >= MAX_CONTINUATIONS || !seen.add(cursor)) {
                throw new IOException("Commons returned a repeated continuation token or exceeded the page limit");
            }
            query = continuedQuery(baseQuery, cursor);
        }
    }

    private HttpRequest buildRequest(String query) {
        var request = HttpRequest.newBuilder().timeout(Duration.ofSeconds(settings.timeoutSeconds()))
                .header("User-Agent", "entityfacts-ng/6.0 (https://github.com/mbuechner/entityfacts-ng)");
        if (query.length() < 7000) {
            request.uri(URI.create(endpoint + "?" + query)).GET();
        } else {
            // A batch of long file names can exceed the server's maximum request URI length.
            request.uri(endpoint).header("Content-Type", "application/x-www-form-urlencoded")
                    .header("Promise-Non-Write-API-Action", "true").POST(HttpRequest.BodyPublishers.ofString(query));
        }
        return request.build();
    }

    /** Echo opaque cursor values alongside the same titles and properties on every follow-up. */
    private static String continuedQuery(String baseQuery, JsonNode cursor) throws IOException {
        if (!cursor.isObject() || cursor.isEmpty()) throw new IOException("Invalid Commons continuation token");
        var query = new StringBuilder(baseQuery);
        for (var entry : cursor.properties()) {
            String key = entry.getKey();
            JsonNode value = entry.getValue();
            // imageinfo uses iistart or iicontinue in addition to the general continuation parameter.
            if (!IMAGEINFO_CURSORS.contains(key) || !(value.isString() || value.isIntegralNumber())) {
                throw new IOException("Invalid Commons continuation token");
            }
            query.append('&').append(key).append('=').append(encode(value.asString()));
        }
        return query.toString();
    }

    /** Partial responses may carry aliases or placeholders before the matching imageinfo arrives. */
    private static void collectPage(FetchedJson response, boolean continuing, Map<String, String> aliases,
                                    Map<String, FetchedJson> pagesByTitle) throws IOException {
        JsonNode queryResult = response.data().path("query");
        JsonNode pages = queryResult.path("pages");
        if (!pages.isObject() && !(continuing && pages.isMissingNode())) {
            throw new IOException("Commons query response is missing pages");
        }
        for (String key : List.of("normalized", "redirects")) {
            for (JsonNode alias : queryResult.path(key)) {
                String from = normalizeTitle(alias.path("from").stringValue(""));
                String to = normalizeTitle(alias.path("to").stringValue(""));
                if (from != null && to != null && !from.equals(to)) {
                    aliases.put(from, to);
                }
            }
        }
        for (JsonNode page : pages) {
            String title = normalizeTitle(page.path("title").stringValue(""));
            if (title == null || page.has("invalid") || pagesByTitle.containsKey(title)) continue;
            JsonNode data = page.path("imageinfo");
            if (hasMetadata(data)) {
                pagesByTitle.put(title, new FetchedJson(data, response.receivedAt(), title));
            } else if (page.has("missing")) {
                pagesByTitle.put(title, new FetchedJson(null, response.receivedAt(), title));
            }
        }
    }

    private static Map<String, FetchedJson> resolveTitles(List<String> titles, Map<String, String> aliases,
                                                          Map<String, FetchedJson> pagesByTitle) {
        var resolved = new HashMap<String, FetchedJson>();
        for (String title : titles) {
            String canonical = title;
            // MediaWiki may normalize a spelling before redirecting it. Bound traversal even for a cycle.
            for (int hops = 0; hops < aliases.size() && aliases.containsKey(canonical); hops++) {
                canonical = aliases.get(canonical);
            }
            if (pagesByTitle.containsKey(canonical)) {
                resolved.put(title, pagesByTitle.get(canonical));
                resolved.put(canonical, pagesByTitle.get(canonical));
            }
        }
        return resolved;
    }

    /**
     * Retries transport failures, HTTP 429/503 and MediaWiki rate-limit or replication-lag
     * errors (which may arrive with HTTP 200). Retry-After takes precedence over the calculated delay.
     */
    private FetchedJson send(HttpRequest request, int titleCount, RetryBudget retries) throws IOException, InterruptedException {
        long backoffSeconds = settings.retryInitialSeconds();
        for (int attempt = 0; ; attempt++) {
            Duration backoff = Duration.ofSeconds(backoffSeconds);
            backoffSeconds = Math.min(2 * backoffSeconds, settings.retryMaxSeconds());
            HttpResponse<String> response;
            try {
                response = sendOnce(request, attempt > 0);
            } catch (IOException transportFailure) {
                if (attempt == settings.maxRetries()) throw transportFailure;
                retries.waitForRetry(attempt, titleCount, "transport error", backoff);
                continue;
            }
            String error = "HTTP " + response.statusCode();
            boolean retry = response.statusCode() == 429 || response.statusCode() == 503;
            if (response.statusCode() == 200) {
                Instant receivedAt = clock.instant();
                JsonNode root = JSON.readTree(response.body());
                if (root == null || !root.isObject()) {
                    throw new IOException("Expected a JSON object in the Commons response");
                }
                if (!root.has("error")) return new FetchedJson(root, receivedAt, null);
                error = root.path("error").path("code").stringValue("unknown API error");
                retry = error.equals("ratelimited") || error.equals("maxlag");
            }
            if (!retry || attempt == settings.maxRetries()) {
                throw new IOException("Commons query failed: " + error);
            }
            String retryAfter = response.headers().firstValue("Retry-After").orElse("");
            retries.waitForRetry(attempt, titleCount, error, retryDelay(retryAfter, backoff));
        }
    }

    /** Tracks the cumulative retry delay across all continuation pages for one group of file titles. */
    private final class RetryBudget {
        private Duration remaining = Duration.ofSeconds((long) settings.maxRetries() * settings.retryMaxSeconds());

        void waitForRetry(int attempt, int titleCount, String reason, Duration delay) throws IOException, InterruptedException {
            if (delay.compareTo(remaining) > 0) {
                throw new IOException("Commons query failed (" + reason + "): retry delay exceeds the remaining retry budget");
            }
            remaining = remaining.minus(delay);
            statistics.commonsAttemptFailed(false);
            LOG.warn("Wikimedia Commons request failed ({}). Retrying batch of size {} (attempt {} of {}) in {} ms.",
                    reason, titleCount, attempt + 2L, settings.maxRetries() + 1L, TimeUnit.MILLISECONDS.convert(delay));
            Thread.sleep(delay);
        }
    }

    // On JDK 25 HttpRequest.timeout covers the headers. Also bound a stalled response body.
    private HttpResponse<String> sendOnce(HttpRequest request, boolean retry) throws IOException, InterruptedException {
        var body = HttpResponse.BodyHandlers.limiting(HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8),
                MAX_RESPONSE_BYTES);
        Thread.sleep(Duration.ofNanos(nextRequestNanos - System.nanoTime()));
        statistics.commonsAttemptStarted(retry);
        var pending = client.sendAsync(request, body);
        nextRequestNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(settings.minIntervalMs());
        try {
            return pending.get(settings.timeoutSeconds(), TimeUnit.SECONDS);
        } catch (ExecutionException failed) {
            throw new IOException("Commons request failed", failed.getCause());
        } catch (TimeoutException timedOut) {
            throw new IOException("Commons response timed out", timedOut);
        } finally {
            if (!pending.isDone()) pending.cancel(true);
        }
    }

    private Duration retryDelay(String retryAfter, Duration fallback) {
        if (!retryAfter.isEmpty() && retryAfter.chars().allMatch(c -> c >= '0' && c <= '9')) {
            try {
                return Duration.ofSeconds(Long.parseLong(retryAfter));
            } catch (NumberFormatException overflow) {
                return Duration.ofSeconds(Long.MAX_VALUE); // Exceeds every configurable wait budget.
            }
        }
        try {
            Instant deadline = ZonedDateTime.parse(retryAfter, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
            Duration delay = Duration.between(clock.instant(), deadline);
            return delay.isNegative() ? Duration.ZERO : delay;
        } catch (DateTimeParseException ignored) {
            return fallback;
        }
    }

    /** Maps a filename, Commons page or upload URL to the file title shared by the API and cache. */
    private static String titleForReference(String reference) {
        if (!reference.contains("://") && !reference.startsWith("//")) return normalizeTitle(reference);
        try {
            URI uri = URI.create(reference.replace(" ", "%20"));
            String path = uri.getRawPath();
            if ("commons.wikimedia.org".equalsIgnoreCase(uri.getHost())) {
                return switch (path) {
                    case "/w/index.php" -> filePageTitle(queryParameter(uri.getRawQuery(), "title"));
                    case "/w/thumb.php" -> {
                        String archived = queryParameter(uri.getRawQuery(), "archived");
                        yield archived.isEmpty() || archived.equals("0")
                                ? normalizeTitle(queryParameter(uri.getRawQuery(), "f")) : null;
                    }
                    // A gallery or user page may end with the same filename as an unrelated image.
                    default -> path.startsWith("/wiki/") ? filePageTitle(uri.getPath().substring("/wiki/".length())) : null;
                };
            }
            if ("upload.wikimedia.org".equalsIgnoreCase(uri.getHost()) && path.startsWith(COMMONS_UPLOAD_PATH)) {
                return uploadTitle(path.substring(COMMONS_UPLOAD_PATH.length()));
            }
            return null;
        } catch (IllegalArgumentException malformedUrl) {
            return null;
        }
    }

    /** Thumbnail paths carry the filename in the parent directory. Credits from the live file apply only to that version. */
    private static String uploadTitle(String path) {
        if (path.startsWith("thumb/")) {
            path = path.substring("thumb/".length());
            int parent = path.lastIndexOf('/');
            if (parent < 0) return null;
            path = path.substring(0, parent);
        }
        String name = lastPathSegment(path);
        if (path.startsWith("archive/") && ARCHIVE_TIMESTAMP.matcher(name).lookingAt()) return null;
        return normalizeTitle(name);
    }

    private static String lastPathSegment(String path) {
        String segment = path.substring(path.lastIndexOf('/') + 1);
        return URLDecoder.decode(segment.replace("+", "%2B"), StandardCharsets.UTF_8);
    }

    /** Returns the form-decoded value of a MediaWiki script parameter, or an empty string when absent. */
    private static String queryParameter(String query, String key) {
        if (query == null) return "";
        // Split before decoding so escaped ampersands and equals signs remain part of a filename.
        for (String parameter : query.split("&")) {
            int equals = parameter.indexOf('=');
            if (equals < 0 || !URLDecoder.decode(parameter.substring(0, equals), StandardCharsets.UTF_8).equals(key)) {
                continue;
            }
            return URLDecoder.decode(parameter.substring(equals + 1), StandardCharsets.UTF_8).strip();
        }
        return "";
    }

    private static boolean hasFileNamespace(String name) {
        return name.regionMatches(true, 0, "File:", 0, 5) || name.regionMatches(true, 0, "Image:", 0, 6);
    }

    /** Resolves file pages and their MediaWiki redirect aliases from a decoded page title. */
    private static String filePageTitle(String title) {
        if (hasFileNamespace(title)) return normalizeTitle(title);
        for (String prefix : List.of("Special:Redirect/file/", "Special:FilePath/")) {
            if (title.regionMatches(true, 0, prefix, 0, prefix.length())) {
                return normalizeTitle(title.substring(prefix.length()));
            }
        }
        return null;
    }

    private static String normalizeTitle(String value) {
        String name = value.replace('_', ' ').strip();
        if (hasFileNamespace(name)) {
            name = name.substring(name.indexOf(':') + 1).strip();
        }
        return name.isEmpty() || name.contains("|") || name.indexOf('\uFFFD') >= 0 ? null : "File:" + name;
    }

    private static String encode(String text) {
        return URLEncoder.encode(text, StandardCharsets.UTF_8);
    }

    /** Releases the HTTP client's connections after the final batch. */
    @Override
    public void close() {
        client.close();
    }
}
