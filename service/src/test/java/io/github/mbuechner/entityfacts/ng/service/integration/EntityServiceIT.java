/*
 * SPDX-License-Identifier: Apache-2.0
 * Project contact: Michael Büchner, Deutsche Digitale Bibliothek (https://github.com/mbuechner)
 * Project development assisted by OpenAI Codex (GPT-6).
 */
package io.github.mbuechner.entityfacts.ng.service.integration;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

import com.spotify.sparkey.SparkeyReader;
import org.apache.tomcat.util.json.JSONParser;
import io.github.mbuechner.entityfacts.ng.service.EntityFactsNgService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.SpringApplication;

import static java.net.http.HttpResponse.BodyHandlers.ofByteArray;
import static java.nio.charset.StandardCharsets.UTF_8;
import static io.github.mbuechner.entityfacts.ng.service.integration.SnapshotFixture.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Exercises the published HTTP contract with real Sparkey files and a running servlet container.
 * The packaged-JAR cases also verify classpath packaging. The in-process readiness case needs
 * access to the reader to model a storage failure deterministically.
 */
class EntityServiceIT {
    private static final Path JAR = Path.of("target/entityfacts-ng-service.jar").toAbsolutePath();
    private static final String JAVA = ProcessHandle.current().info().command().orElseThrow();
    private static final Pattern PORT = Pattern.compile("Tomcat started on port (\\d+)");
    private static final String HTTP_ETAG = "W/" + ETAG;
    private static final String DUMP_VERSION = "20261206-010203-acde1234ef56";
    private static final String DUMP_TIMESTAMP = "2026-12-06T01:02:03Z";
    @TempDir Path directory;

    @ParameterizedTest
    @ValueSource(strings = {"NONE", "SNAPPY"})
    void servesSnapshotsThroughThePackagedJar(String compression) throws Exception {
        Path snapshot = Files.createDirectory(directory.resolve("snapshot"));
        writeFixture(snapshot, compression);
        Path log = directory.resolve("service.log");
        boolean gzipEnabled = compression.equals("SNAPPY");
        Files.writeString(directory.resolve("sample.ndjson"), "{}\n");
        var process = start(snapshot, log, "--server.compression.enabled=" + gzipEnabled,
                "--entityfacts-ng.dump-version=" + DUMP_VERSION, "--entityfacts-ng.dumps=" + directory);
        try (var client = HttpClient.newHttpClient()) {
            var base = awaitStartup(process, log);
            assertVersionRepresentations(client, base.resolve("/version"));
            for (String path : List.of("/version", "/dumps/", "/dumps/sample.ndjson", "/context/v1/entityfacts.jsonld")) {
                var resource = base.resolve(path);
                var response = client.send(request(resource, "GET", "If-Match", "*", "If-None-Match", "\"other\"",
                        "Origin", "https://catalog.example"), ofByteArray());
                assertEquals(200, response.statusCode(), path);
                assertDumpHeaders(response);
                for (String method : List.of("GET", "HEAD")) {
                    var hit = client.send(request(resource, method, "If-None-Match", "*", "Range", "bytes=9999-"),
                            ofByteArray());
                    assertEquals(304, hit.statusCode(), path);
                    assertEquals(0, hit.body().length);
                    assertTrue(hit.headers().firstValue("Content-Range").isEmpty());
                    assertDumpHeaders(hit);
                }
                assertProblem(client.send(request(resource, "GET", "If-Match", "\"other\"", "If-None-Match", "*"),
                        ofByteArray()), 412, "Precondition Failed");
            }
            assertCorsPreflight(client, base.resolve("/" + ID));
            for (String path : List.of("/health/live", "/health/ready")) {
                var probe = client.send(request(base.resolve(path), "GET", "Origin", "https://monitor.example"), ofByteArray());
                assertEquals(200, probe.statusCode(), path);
                assertDumpHeaders(probe);
                assertEquals(0, probe.body().length, path);
                assertEquals("no-store", header(probe, "Cache-Control"));
                assertPublicCors(probe);
                var head = client.send(request(base.resolve(path), "HEAD"), ofByteArray());
                assertEquals(200, head.statusCode());
                assertEquals(0, head.body().length);
            }
            for (String hidden : List.of("/actuator", "/actuator/health", "/health/readiness", "/actuator/env")) {
                assertProblem(client.send(request(base.resolve(hidden), "GET"), ofByteArray()), 404, "Not Found");
            }
            assertProblem(client.send(request(base.resolve("/missing"), "GET", "Accept", "text/html"),
                    ofByteArray()), 404, "Not Found");
            assertValidationSkipsTheBody(client, base.resolve("/" + TAG_ONLY_ID));
            URI entity = base.resolve("/" + ID);
            var identity = client.send(request(entity, "GET", "Origin", "https://catalog.example"), ofByteArray());
            assertEquals(200, identity.statusCode());
            assertDumpHeaders(identity);
            assertArrayEquals(BODY.getBytes(UTF_8), identity.body());
            assertEquals(HTTP_ETAG, header(identity, "ETag"));
            assertEquals("application/ld+json", header(identity, "Content-Type").split(";")[0]);
            assertTrue(identity.headers().firstValue("Content-Encoding").isEmpty());
            assertTrue(identity.headers().firstValue("Set-Cookie").isEmpty());
            assertCacheHeaders(identity);

            var negotiated = client.send(request(entity, "GET", "Accept-Encoding", "gzip",
                    "Origin", "https://library.example"), ofByteArray());
            assertEquals(200, negotiated.statusCode());
            assertEquals(gzipEnabled ? "gzip" : "identity",
                    negotiated.headers().firstValue("Content-Encoding").orElse("identity"));
            assertArrayEquals(identity.body(), gzipEnabled ? decompress(negotiated.body()) : negotiated.body());
            assertEquals(HTTP_ETAG, header(negotiated, "ETag"));
            assertCacheHeaders(negotiated);

            for (String condition : List.of(HTTP_ETAG, ETAG, "\"old,tag\", " + HTTP_ETAG, "*")) {
                var hit = client.send(request(entity, "GET", "Accept-Encoding", "gzip",
                        "Origin", "https://library.example", "If-None-Match", condition), ofByteArray());
                assertEquals(304, hit.statusCode(), condition);
                assertDumpHeaders(hit);
                assertEquals(HTTP_ETAG, header(hit, "ETag"));
                assertEquals(0, hit.body().length);
                assertCacheHeaders(hit);
            }
            var head = client.send(request(entity, "HEAD", "If-Match", "*", "Origin", "https://catalog.example"), ofByteArray());
            assertEquals(200, head.statusCode());
            assertDumpHeaders(head);
            assertPublicCors(head);
            assertEquals(HTTP_ETAG, header(head, "ETag"));
            assertEquals(0, head.body().length);
            var headHit = client.send(request(entity, "HEAD", "If-None-Match", HTTP_ETAG,
                    "Origin", "https://catalog.example"), ofByteArray());
            assertEquals(304, headHit.statusCode());
            assertEquals(0, headHit.body().length);
            assertCacheHeaders(headHit);
            for (String missing : List.of("0000", "etag:" + ID, ID + "/", ID + "/nested", "entities/" + ID)) {
                var miss = client.send(request(base.resolve("/" + missing), "GET",
                        "If-Match", "*", "If-None-Match", "*"), ofByteArray());
                assertProblem(miss, 404, "Not Found");
            }
            var headError = client.send(request(base.resolve("/0000"), "HEAD"), ofByteArray());
            assertEquals(404, headError.statusCode());
            assertDumpHeaders(headError);
            assertEquals("application/problem+json", header(headError, "Content-Type"));
            assertEquals("en", header(headError, "Content-Language"));
            var getError = client.send(request(base.resolve("/0000"), "GET"), ofByteArray());
            assertEquals(getError.body().length, Long.parseLong(header(headError, "Content-Length")));
            assertPublicCors(headError);
            assertEquals(0, headError.body().length);
            var post = client.send(request(entity, "POST"), ofByteArray());
            assertProblem(post, 405, "Method Not Allowed");
            assertTrue(header(post, "Allow").contains("GET"));
            var unknownMethod = client.send(request(entity, "UNKNOWN"), ofByteArray());
            assertProblem(unknownMethod, 501, "Not Implemented");
            String agent = "CatalogClient/1.0 (\"test\")";
            var connectorError = client.send(request(base.resolve("/%2F?key=private-query-value"), "GET",
                    "Accept-Language", "de", "Origin", "https://library.example", "User-Agent", agent,
                    "Authorization", "Bearer private-auth-value", "Cookie", "session=private-cookie-value",
                    "X-Forwarded-For", "192.0.2.1"), ofByteArray());
            assertDumpHeaders(connectorError);
            assertEquals("The HTTP request is invalid.", assertProblem(connectorError, 400, "Bad Request"));

            var concurrent = new ArrayList<CompletableFuture<HttpResponse<byte[]>>>();
            for (int i = 0; i < 32; i++) {
                URI target = i % 4 < 2 ? entity : base.resolve("/" + SECOND_ID);
                concurrent.add(client.sendAsync(request(target, "GET", "Accept-Encoding",
                        i % 2 == 0 ? "gzip" : "identity"), ofByteArray()));
            }
            for (int i = 0; i < concurrent.size(); i++) {
                var response = concurrent.get(i).get(15, TimeUnit.SECONDS);
                assertEquals(200, response.statusCode());
                assertEquals(i % 4 < 2 ? BODY : SECOND_BODY,
                        new String(gzipEnabled && i % 2 == 0 ? decompress(response.body()) : response.body(), UTF_8));
            }
            assertAccessLog(readLog(log), agent, "127.0.0.1", "/%2F", connectorError);
        } finally {
            stop(process);
        }
    }

    @Test
    void closingTheSnapshotReaderTakesOnlyReadinessDown() throws Exception {
        Path snapshot = Files.createDirectory(directory.resolve("snapshot"));
        writeFixture(snapshot, "NONE");
        try (var context = SpringApplication.run(EntityFactsNgService.class, "--server.address=127.0.0.1",
                "--server.port=0", "--entityfacts-ng.snapshot=" + snapshot, "--logging.level.root=WARN");
             var client = HttpClient.newHttpClient()) {
            URI base = URI.create("http://127.0.0.1:" + context.getEnvironment().getRequiredProperty("local.server.port"));
            URI ready = base.resolve("/health/ready");
            assertEquals(200, client.send(request(ready, "GET"), ofByteArray()).statusCode());
            // Fail the resource shared by requests and readiness while leaving the HTTP server running.
            context.getBean(SparkeyReader.class).close();
            assertProblem(client.send(request(ready, "GET"), ofByteArray()), 503, "Service Unavailable");
            assertEquals(200, client.send(request(base.resolve("/health/live"), "GET"), ofByteArray()).statusCode());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing", "mismatched", "truncated"})
    void startupFailsWithUnreadableSnapshot(String damage) throws Exception {
        Path snapshot = directory.resolve("snapshot");
        if (!damage.equals("missing")) {
            writeFixture(Files.createDirectory(snapshot), "NONE");
        }
        if (damage.equals("mismatched")) {
            Path other = Files.createDirectory(directory.resolve("other"));
            writeFixture(other, "SNAPPY");
            Files.copy(other.resolve("records.spl"), snapshot.resolve("records.spl"), StandardCopyOption.REPLACE_EXISTING);
        } else if (damage.equals("truncated")) {
            try (var log = Files.newByteChannel(snapshot.resolve("records.spl"), StandardOpenOption.WRITE)) {
                log.truncate(log.size() - 1);
            }
        }
        Path log = directory.resolve("failure.log");
        var process = start(snapshot, log);
        try {
            assertTrue(process.waitFor(30, TimeUnit.SECONDS), "Service stayed up with an invalid snapshot");
            assertNotEquals(0, process.exitValue());
            if (damage.equals("missing")) {
                assertTrue(readLog(log).contains("Sparkey snapshot requires readable records.spi and records.spl files"));
            }
        } finally {
            stop(process);
        }
    }

    @Test
    void requiresAnIdAtRootAndPublishesTheJsonLdContext() throws Exception {
        Path snapshot = Files.createDirectory(directory.resolve("snapshot"));
        writeFixture(snapshot, "NONE");
        Path log = directory.resolve("service.log");
        var process = start(snapshot, log, "--entityfacts-ng.dump-version=", "--server.forward-headers-strategy=native",
                "--server.tomcat.remoteip.internal-proxies=127.0.0.1/32");
        try (var client = HttpClient.newHttpClient()) {
            URI root = awaitStartup(process, log).resolve("/");
            var unknownVersion = client.send(request(root.resolve("/version"), "GET"), ofByteArray());
            assertEquals("No dump version was recorded for this snapshot.", assertProblem(unknownVersion, 503, "Service Unavailable"));
            var problem = new JSONParser(new String(unknownVersion.body(), UTF_8)).parseObject();
            assertEquals(3L, ((Number) problem.get("recordCount")).longValue());
            assertTrue(unknownVersion.headers().firstValue("EntityFacts-Dump-Version").isEmpty());
            assertTrue(unknownVersion.headers().firstValue("EntityFacts-Dump-Timestamp").isEmpty());
            var missingId = client.send(request(root, "GET", "Origin", "https://catalog.example"), ofByteArray());
            assertTrue(assertProblem(missingId, 400, "Bad Request").contains("GND identifier (IDN) is missing"));
            var missingHead = client.send(request(root, "HEAD"), ofByteArray());
            assertEquals(400, missingHead.statusCode());
            assertEquals(missingId.body().length, Long.parseLong(header(missingHead, "Content-Length")));
            assertEquals("application/problem+json", header(missingHead, "Content-Type"));
            assertEquals(0, missingHead.body().length);
            assertPublicCors(missingHead);
            assertCorsPreflight(client, root);

            URI context = root.resolve("/context/v1/entityfacts.jsonld");
            String agent = "CatalogClient/2.0";
            URI sessionUrl = root.resolve("/context;jsessionid=private-path-session/v1/entityfacts.jsonld");
            var contextGet = client.send(request(sessionUrl, "GET", "Origin", "https://catalog.example",
                    "User-Agent", agent, "X-Forwarded-For", "192.0.2.2"), ofByteArray());
            assertEquals(200, contextGet.statusCode());
            assertEquals("application/ld+json", header(contextGet, "Content-Type"));
            assertPublicCors(contextGet);
            assertArrayEquals(Files.readAllBytes(Path.of("src/main/resources/context/v1/entityfacts.jsonld")),
                    contextGet.body());
            var contextHead = client.send(request(context, "HEAD", "Origin", "https://catalog.example"), ofByteArray());
            assertEquals(200, contextHead.statusCode());
            assertEquals("application/ld+json", header(contextHead, "Content-Type"));
            assertEquals(contextGet.body().length, Long.parseLong(header(contextHead, "Content-Length")));
            assertEquals(0, contextHead.body().length);
            assertPublicCors(contextHead);
            assertCorsPreflight(client, context);
            assertProblem(client.send(request(root.resolve("/context/v2/entityfacts.jsonld"), "GET"), ofByteArray()),
                    404, "Not Found");

            for (URI readOnly : List.of(root, context)) {
                assertProblem(client.send(request(readOnly, "POST"), ofByteArray()), 405, "Method Not Allowed");
            }
            assertAccessLog(readLog(log), agent, "192.0.2.2", context.getRawPath(), contextGet);
        } finally {
            stop(process);
        }
    }

    @Test
    void listsOnlyPublishedDumpsAndStreamsEachDownloadFromOneFile() throws Exception {
        Path snapshot = Files.createDirectory(directory.resolve("snapshot"));
        writeFixture(snapshot, "NONE");
        Path dumps = directory.resolve("public dumps");
        Path log = directory.resolve("service.log");
        var process = start(snapshot, log, "--entityfacts-ng.dumps=" + dumps);
        try (var client = HttpClient.newHttpClient()) {
            URI root = awaitStartup(process, log).resolve("/");
            URI catalog = root.resolve("/dumps/");
            assertProblem(client.send(request(catalog, "POST"), ofByteArray()), 405, "Method Not Allowed");
            assertCorsPreflight(client, catalog);
            var emptyCatalog = client.send(request(catalog, "GET"), ofByteArray());
            assertEquals("application/ld+json", header(emptyCatalog, "Content-Type"));
            assertEquals(List.of(), new JSONParser(new String(emptyCatalog.body(), UTF_8)).parseObject().get("datasets"));
            var empty = client.send(request(catalog, "GET", "Accept", "text/html"), ofByteArray());
            assertEquals(200, empty.statusCode());
            String emptyHtml = new String(empty.body(), UTF_8);
            assertTrue(emptyHtml.contains("No dumps are available."));
            assertFalse(emptyHtml.contains("<table>"));

            Files.createDirectory(dumps);
            String name = "Müller & Freunde {{name}} #1.ndjson.gz";
            String encoded = "M%C3%BCller%20%26%20Freunde%20%7B%7Bname%7D%7D%20%231.ndjson.gz";
            byte[] zipped = gzip("{\"@id\":\"1\"}\n".getBytes(UTF_8));
            Path file = Files.write(dumps.resolve(name), zipped);
            var fileTime = FileTime.from(Instant.parse("2020-04-03T02:01:00Z"));
            Files.setLastModifiedTime(file, fileTime);
            String publishedName = "authorities-gnd_entityfacts_20261206-070809.ndjson.gz";
            Path published = Files.write(dumps.resolve(publishedName), zipped);
            Files.setLastModifiedTime(published, fileTime);
            Path legacy = Files.write(dumps.resolve("entityfacts.ndjson.gz"), zipped);
            Files.writeString(dumps.resolve("ZZ.jsonld"), "{}");
            Files.writeString(dumps.resolve("two.jsonld"), "[\n{\"@id\": \"#a\"},\n{\"@id\": \"#a\"}\n]");
            try (var damaged = Files.newOutputStream(dumps.resolve("damaged.ndjson.gz"))) {
                damaged.write(zipped);
                damaged.write(0x1f); // A second gzip member starts, but its header is incomplete.
            }
            Files.writeString(dumps.resolve("a.ndjson"), "{}\n");
            Files.write(dumps.resolve("z.jsonld.gz"), zipped);
            for (String other : List.of("pending.json", ".private.ndjson", ".publish.tmp", "private.pica.gz")) {
                Files.writeString(dumps.resolve(other), "private");
            }
            Files.writeString(Files.createDirectory(dumps.resolve("archive")).resolve("archive.ndjson"), "private");
            boolean symlinkCreated = true;
            try {
                Files.createSymbolicLink(dumps.resolve("link.ndjson"), dumps.resolve("pending.json"));
            } catch (UnsupportedOperationException | IOException denied) {
                symlinkCreated = false;
            }
            for (String accept : List.of("*/*", "application/ld+json", "text/html;q=0, */*",
                    "text/html;charset=iso-8859-1, */*;q=0.1",
                    "text/html;q=0.1, application/ld+json;q=0.8")) {
                var response = client.send(request(catalog, "GET", "Accept", accept), ofByteArray());
                assertEquals(200, response.statusCode(), accept);
                assertEquals("application/ld+json", header(response, "Content-Type"), accept);
                assertTrue(tokens(response, "Vary").contains("accept"));
            }
            var unacceptable = client.send(request(catalog, "GET", "Accept", "text/*", "If-None-Match", "*"), ofByteArray());
            assertTrue(tokens(unacceptable, "Vary").contains("accept"));
            assertProblem(unacceptable, 406, "Not Acceptable");
            assertProblem(client.send(request(catalog, "GET", "Accept", "application/ld+json;q=0, */*"),
                    ofByteArray()), 406, "Not Acceptable");
            for (URI listingUrl : List.of(catalog, root.resolve("/dumps"))) {
                var response = client.send(request(listingUrl, "GET"), ofByteArray());
                var document = new JSONParser(new String(response.body(), UTF_8)).parseObject();
                assertEquals("dcat:Catalog", document.get("@type"));
                assertEquals(catalog, listingUrl.resolve((String) document.get("@id")));
                var context = (Map<?, ?>) document.get("@context");
                assertEquals(Set.of("dcat", "dct", "hydra", "xsd", "datasets", "distribution", "name",
                        "downloadURL", "byteSize", "created", "modified", "recordCount"), context.keySet());
                assertEquals("dcat:dataset", ((Map<?, ?>) context.get("datasets")).get("@id"));
                assertEquals("hydra:totalItems", ((Map<?, ?>) context.get("recordCount")).get("@id"));
                var datasets = (List<?>) document.get("datasets");
                assertEquals(8, datasets.size());
                for (Object entry : datasets) {
                    var dataset = (Map<?, ?>) entry;
                    assertEquals(List.of("dcat:Dataset", "hydra:Collection"), dataset.get("@type"));
                    var distribution = (Map<?, ?>) dataset.get("distribution");
                    assertEquals("dcat:Distribution", distribution.get("@type"));
                    String fileName = (String) distribution.get("name");
                    assertEquals(Files.size(dumps.resolve(fileName)), ((Number) distribution.get("byteSize")).longValue());
                    assertEquals("/dumps/" + fileName, listingUrl.resolve((String) distribution.get("downloadURL")).getPath());
                    if (fileName.equals("damaged.ndjson.gz")) assertFalse(dataset.containsKey("recordCount"));
                    else assertEquals(fileName.equals("two.jsonld") ? 2 : 1, ((Number) dataset.get("recordCount")).intValue());
                    if (fileName.equals(publishedName)) assertEquals("2026-12-06T07:08:09Z", distribution.get("created"));
                    if (fileName.equals(name)) assertEquals("2020-04-03T02:01:00Z", distribution.get("modified"));
                }
                var head = client.send(request(listingUrl, "HEAD"), ofByteArray());
                assertEquals(response.body().length, Long.parseLong(header(head, "Content-Length")));
                assertEquals(0, head.body().length);
            }
            var listing = client.send(request(catalog, "GET", "Origin", "https://catalog.example",
                    "Accept", "text/html, application/xhtml+xml, */*;q=0.8"), ofByteArray());
            assertEquals(200, listing.statusCode());
            assertPublicCors(listing);
            assertEquals("no-store", header(listing, "Cache-Control"));
            assertTrue(header(listing, "Content-Type").startsWith("text/html"));
            String html = new String(listing.body(), UTF_8);
            assertTrue(html.contains("Müller &amp; Freunde {{name}} #1.ndjson.gz"));
            assertFalse(html.contains("No dumps are available."));
            assertTrue(html.contains("Timestamp (UTC)"));
            assertTrue(html.contains("Records</th>"));
            assertTrue(html.contains("<td>2</td>"));
            assertTrue(html.contains("<td>Unknown</td>"));
            assertTrue(html.contains("<time datetime=\"2020-04-03T02:01:00Z\">2020-04-03 02:01:00</time><small>File modified</small>"));
            assertTrue(html.contains("<time datetime=\"2026-12-06T07:08:09Z\">2026-12-06 07:08:09</time></td>"));
            assertTrue(html.contains("href=\"./" + publishedName + "\""));
            assertTrue(html.contains("href=\"./entityfacts.ndjson.gz\"")); // A different file on this PVC.
            assertTrue(html.contains("title=\"2 bytes\">2 B</td>"));
            for (String publicName : List.of("ZZ.jsonld", "a.ndjson", "z.jsonld.gz")) {
                assertTrue(html.contains("href=\"./" + publicName + "\""));
            }
            assertTrue(html.indexOf("ZZ.jsonld") < html.indexOf("a.ndjson"));
            for (String hidden : List.of("pending", ".private", ".publish", ".pica", "archive", "link.ndjson")) {
                assertFalse(html.contains(hidden));
            }
            var alias = client.send(request(root.resolve("/dumps"), "GET", "Accept", "text/html"), ofByteArray());
            assertEquals(200, alias.statusCode());
            URI url = root.resolve("/dumps/" + encoded);
            for (var page : List.of(listing, alias)) {
                var link = Pattern.compile("href=\"([^\"]*" + Pattern.quote(encoded) + ")\"")
                        .matcher(new String(page.body(), UTF_8));
                assertTrue(link.find(), () -> "Missing download link on " + page.uri());
                assertEquals(url, page.uri().resolve(link.group(1)));
                // The browser sees this prefix even though the service received /dumps/ or /dumps.
                URI publicBase = URI.create("https://catalog.example/entityfacts/");
                URI publicPage = publicBase.resolve(page.uri().getRawPath().substring(1));
                assertEquals(publicBase.resolve("dumps/" + encoded), publicPage.resolve(link.group(1)));
            }
            var head = client.send(request(catalog, "HEAD", "Origin", "https://catalog.example",
                    "Accept", "text/html"), ofByteArray());
            assertEquals(200, head.statusCode());
            assertPublicCors(head);
            assertEquals(listing.body().length, Long.parseLong(header(head, "Content-Length")));
            assertEquals(0, head.body().length);

            Files.delete(legacy);
            Files.createLink(legacy, published);
            String linked = new String(client.send(request(catalog, "GET", "Accept", "text/html"), ofByteArray()).body(), UTF_8);
            assertFalse(linked.contains("href=\"./entityfacts.ndjson.gz\""));
            assertTrue(linked.contains("href=\"./" + publishedName + "\""));
            assertArrayEquals(zipped, client.send(request(catalog.resolve("entityfacts.ndjson.gz"), "GET"), ofByteArray()).body());

            assertCorsPreflight(client, url);
            var get = client.send(request(url, "GET", "Accept-Encoding", "gzip"), ofByteArray());
            assertEquals(200, get.statusCode());
            assertEquals("bytes", header(get, "Accept-Ranges"));
            assertEquals("application/gzip", header(get, "Content-Type"));
            assertTrue(header(get, "Content-Disposition").startsWith("attachment;"));
            assertTrue(get.headers().firstValue("Content-Encoding").isEmpty());
            assertEquals(zipped.length, Long.parseLong(header(get, "Content-Length")));
            assertArrayEquals(zipped, get.body());
            var fileHead = client.send(request(url, "HEAD"), ofByteArray());
            assertEquals(zipped.length, Long.parseLong(header(fileHead, "Content-Length")));
            assertEquals(0, fileHead.body().length);
            URI plainUrl = root.resolve("/dumps/ZZ.jsonld");
            var plain = client.send(request(plainUrl, "GET", "Accept-Encoding", "gzip"), ofByteArray());
            assertEquals(200, plain.statusCode());
            assertEquals("application/ld+json", header(plain, "Content-Type"));
            assertEquals(2, Long.parseLong(header(plain, "Content-Length")));
            assertArrayEquals("{}".getBytes(UTF_8), plain.body());
            var plainHead = client.send(request(plainUrl, "HEAD", "Accept-Encoding", "gzip"), ofByteArray());
            assertEquals(200, plainHead.statusCode());
            assertEquals(2, Long.parseLong(header(plainHead, "Content-Length")));
            assertEquals(0, plainHead.body().length);
            var plainRange = client.send(request(plainUrl, "GET", "Range", "bytes=0-0", "Accept-Encoding", "gzip"),
                    ofByteArray());
            assertEquals(206, plainRange.statusCode());
            assertEquals("bytes 0-0/2", header(plainRange, "Content-Range"));
            assertEquals(1, Long.parseLong(header(plainRange, "Content-Length")));
            assertArrayEquals("{".getBytes(UTF_8), plainRange.body());
            assertEquals("application/x-ndjson", header(client.send(request(root.resolve("/dumps/a.ndjson"), "GET"),
                    ofByteArray()), "Content-Type"));
            assertDownloadRanges(client, url, zipped);
            Files.createFile(dumps.resolve("empty.ndjson"));
            var emptySuffix = client.send(request(catalog.resolve("empty.ndjson"), "GET", "Range", "bytes=-1"), ofByteArray());
            assertEquals(200, emptySuffix.statusCode());
            assertEquals("0", header(emptySuffix, "Content-Length"));
            assertEquals(0, emptySuffix.body().length);
            assertTrue(emptySuffix.headers().firstValue("Content-Range").isEmpty());
            for (String hidden : List.of("pending.json", ".private.ndjson", "archive/archive.ndjson", "missing.jsonld",
                    "%2e%2e/private.ndjson")) {
                assertProblem(client.send(request(root.resolve("/dumps/" + hidden), "GET"), ofByteArray()), 404, "Not Found");
            }
            if (symlinkCreated) {
                assertProblem(client.send(request(root.resolve("/dumps/link.ndjson"), "GET"), ofByteArray()), 404, "Not Found");
            }
            byte[] update = gzip("{\"@id\":\"2\"}\n{\"@id\":\"2\"}\n".getBytes(UTF_8));
            Files.move(Files.write(dumps.resolve(".publish.tmp"), update), file,
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            assertArrayEquals(update, client.send(request(url, "GET"), ofByteArray()).body());
            var refreshed = client.send(request(catalog, "GET"), ofByteArray());
            var refreshedCatalog = new JSONParser(new String(refreshed.body(), UTF_8)).parseObject();
            var replaced = ((List<?>) refreshedCatalog.get("datasets")).stream().map(entry -> (Map<?, ?>) entry)
                    .filter(dataset -> name.equals(((Map<?, ?>) dataset.get("distribution")).get("name")))
                    .findFirst().orElseThrow();
            assertEquals(2, ((Number) replaced.get("recordCount")).intValue());
            assertDownloadSurvivesPublication(client, root.resolve("/dumps/live.ndjson"), dumps);
            Path archived = directory.resolve("previous volume");
            Files.move(dumps, archived);
            Files.writeString(dumps, "not a directory");
            assertProblem(client.send(request(catalog, "GET", "If-None-Match", "*"), ofByteArray()), 503, "Service Unavailable");
        } finally {
            stop(process);
        }
    }

    private static void assertDownloadRanges(HttpClient client, URI url, byte[] bytes) throws Exception {
        var slice = client.send(request(url, "GET", "Range", "bytes=3-9"), ofByteArray());
        assertEquals(206, slice.statusCode());
        assertEquals("bytes 3-9/" + bytes.length, header(slice, "Content-Range"));
        assertEquals(7, Long.parseLong(header(slice, "Content-Length")));
        assertArrayEquals(Arrays.copyOfRange(bytes, 3, 10), slice.body());
        var suffix = client.send(request(url, "GET", "Range", "bytes=-4"), ofByteArray());
        assertArrayEquals(Arrays.copyOfRange(bytes, bytes.length - 4, bytes.length), suffix.body());
        var ifRange = client.send(request(url, "GET", "Range", "bytes=1-3", "If-Range", "\"obsolete\""), ofByteArray());
        assertEquals(200, ifRange.statusCode());
        assertArrayEquals(bytes, ifRange.body());
        var multi = client.send(request(url, "GET", "Range", "bytes=0-1,4-"), ofByteArray());
        assertEquals(200, multi.statusCode());
        assertArrayEquals(bytes, multi.body());
        var invalid = client.send(request(url, "GET", "Range", "bytes=200-"), ofByteArray());
        assertProblem(invalid, 416, "Requested range not satisfiable");
        assertEquals("bytes */" + bytes.length, header(invalid, "Content-Range"));
    }

    private static void assertDownloadSurvivesPublication(HttpClient client, URI url, Path dumps) throws Exception {
        Path current = dumps.resolve("live.ndjson");
        long length = 16L * 1024 * 1024;
        byte[] line = new byte[16 * 1024];
        Arrays.fill(line, (byte) ' ');
        line[0] = '{';
        line[1] = '}';
        line[line.length - 1] = '\n';
        try (var out = Files.newOutputStream(current)) {
            for (long offset = 0; offset < length; offset += line.length) out.write(line);
        }
        Path replacement = Files.writeString(dumps.resolve(".next"), "{\"next\":true}\n");
        var download = client.send(request(url, "GET"), HttpResponse.BodyHandlers.ofInputStream());
        try (var stream = download.body()) {
            assertEquals(length, Long.parseLong(header(download, "Content-Length")));
            assertEquals('{', stream.read());
            try {
                Files.move(replacement, current, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AccessDeniedException locked) {
                // Windows may keep the destination locked until the last reader closes it.
                if (java.io.File.separatorChar != '\\') throw locked;
            }
            assertEquals(length - 1, stream.transferTo(OutputStream.nullOutputStream()));
        }
        if (Files.exists(replacement)) {
            Files.move(replacement, current, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        }
        assertEquals("{\"next\":true}\n", new String(client.send(request(url, "GET"), ofByteArray()).body(), UTF_8));
    }

    private static byte[] gzip(byte[] bytes) throws IOException {
        var output = new ByteArrayOutputStream();
        try (var gzip = new GZIPOutputStream(output)) {
            gzip.write(bytes);
        }
        return output.toByteArray();
    }

    private static void assertAccessLog(String output, String agent, String clientIp, String expectedPath,
                                        HttpResponse<byte[]> response) throws Exception {
        var entries = output.lines().filter(line -> line.contains("CatalogClient")).toList();
        assertEquals(1, entries.size(), "Expected one access event per request");
        var access = new JSONParser(entries.getFirst()).parseObject();
        assertNotNull(access.get("@timestamp"));
        var event = (Map<?, ?>) access.get("event");
        assertEquals("entityfacts.access", event.get("dataset"));
        assertTrue(((Number) event.get("duration")).longValue() >= 0);
        assertEquals(Map.of("ip", clientIp), access.get("client"));
        assertEquals(Map.of("path", expectedPath), access.get("url"));
        assertEquals(Map.of("original", agent), access.get("user_agent"));
        var http = (Map<?, ?>) access.get("http");
        assertEquals(Map.of("method", "GET"), http.get("request"));
        var loggedResponse = (Map<?, ?>) http.get("response");
        assertEquals(response.statusCode(), ((Number) loggedResponse.get("status_code")).intValue());
        var body = (Map<?, ?>) loggedResponse.get("body");
        assertEquals(response.body().length, ((Number) body.get("bytes")).longValue());
        assertFalse(output.contains("private-query-value"));
        assertFalse(output.contains("private-auth-value"));
        assertFalse(output.contains("private-cookie-value"));
        assertFalse(entries.getFirst().contains("private-path-session"));
    }

    private static String header(HttpResponse<?> response, String name) {
        return response.headers().firstValue(name).orElseThrow(() -> new AssertionError("Missing header " + name));
    }

    private static void assertDumpHeaders(HttpResponse<?> response) {
        assertEquals(DUMP_VERSION, header(response, "EntityFacts-Dump-Version"));
        assertEquals(DUMP_TIMESTAMP, header(response, "EntityFacts-Dump-Timestamp"));
    }

    private static void assertValidationSkipsTheBody(HttpClient client, URI entity) throws Exception {
        // This fixture has a validator without a value. A body read would turn either cache hit into a 500.
        var head = client.send(request(entity, "HEAD"), ofByteArray());
        assertEquals(200, head.statusCode());
        assertEquals(HTTP_ETAG, header(head, "ETag"));
        assertEquals(0, head.body().length);
        var hit = client.send(request(entity, "GET", "If-None-Match", ETAG), ofByteArray());
        assertEquals(304, hit.statusCode());
        assertEquals(0, hit.body().length);
        for (String candidate : List.of(HTTP_ETAG, ETAG)) {
            var failed = client.send(request(entity, "GET", "If-Match", candidate,
                    "If-None-Match", ETAG), ofByteArray());
            assertProblem(failed, 412, "Precondition Failed");
        }
        var missingBody = client.send(request(entity, "GET"), ofByteArray());
        String detail = assertProblem(missingBody, 500, "Internal Server Error");
        assertFalse(detail.contains(TAG_ONLY_ID));
        assertFalse(detail.contains("Sparkey"));
    }

    private static String assertProblem(HttpResponse<byte[]> response, int status, String title) throws Exception {
        assertEquals(status, response.statusCode());
        assertPublicCors(response);
        assertEquals("no-store", header(response, "Cache-Control"));
        assertEquals("application/problem+json", header(response, "Content-Type"));
        assertEquals("en", header(response, "Content-Language"));
        assertTrue(response.headers().firstValue("ETag").isEmpty());
        var json = new JSONParser(new String(response.body(), UTF_8)).parseObject();
        assertEquals("about:blank", json.get("type"));
        assertEquals(title, json.get("title"));
        assertEquals(status, ((Number) json.get("status")).intValue());
        String detail = (String) json.get("detail");
        assertFalse(detail.isBlank());
        return detail;
    }

    private static void assertCorsPreflight(HttpClient client, URI entity) throws Exception {
        var plain = client.send(request(entity, "OPTIONS"), ofByteArray());
        assertEquals(200, plain.statusCode());
        assertEquals(List.of("get", "head", "options"), tokens(plain, "Allow"));
        for (String method : List.of("GET", "HEAD", "OPTIONS")) {
            var preflight = client.send(request(entity, "OPTIONS", "Origin", "https://catalog.example",
                    "Access-Control-Request-Method", method,
                    "Access-Control-Request-Headers", "if-none-match, if-match, authorization, x-custom"), ofByteArray());
            assertEquals(200, preflight.statusCode());
            assertPublicCors(preflight);
            assertEquals(0, preflight.body().length);
            var allowedMethods = tokens(preflight, "Access-Control-Allow-Methods");
            assertTrue(allowedMethods.contains(method.toLowerCase(Locale.ROOT)), method);
            assertTrue(List.of("get", "head", "options").containsAll(allowedMethods));
            assertEquals(List.of("if-none-match", "if-match", "authorization", "x-custom"),
                    tokens(preflight, "Access-Control-Allow-Headers"));
        }
        var denied = client.send(request(entity, "OPTIONS", "Origin", "https://library.example",
                "Access-Control-Request-Method", "POST"), ofByteArray());
        assertProblem(denied, 403, "Forbidden");
        assertTrue(denied.headers().firstValue("Access-Control-Allow-Methods").isEmpty());
    }

    private static void assertVersionRepresentations(HttpClient client, URI uri) throws Exception {
        var version = client.send(request(uri, "GET", "Origin", "https://catalog.example"), ofByteArray());
        assertEquals(200, version.statusCode());
        assertEquals("application/ld+json", header(version, "Content-Type"));
        assertEquals("no-store", header(version, "Cache-Control"));
        assertTrue(tokens(version, "Vary").contains("accept"));
        assertDumpHeaders(version);
        assertPublicCors(version);

        var linked = new JSONParser(new String(version.body(), UTF_8)).parseObject();
        assertEquals("#release-" + DUMP_VERSION, linked.get("@id"));
        assertEquals(List.of("dcat:Dataset", "hydra:Collection"), linked.get("@type"));
        var context = (Map<?, ?>) linked.get("@context");
        assertEquals(Set.of("dcat", "dct", "hydra", "xsd", "version", "timestamp", "recordCount"), context.keySet());
        assertEquals("dcat:version", context.get("version"));
        assertEquals(Map.of("@id", "dct:created", "@type", "xsd:dateTime"), context.get("timestamp"));
        assertEquals("hydra:totalItems", ((Map<?, ?>) context.get("recordCount")).get("@id"));
        assertEquals(DUMP_VERSION, linked.get("version"));
        assertEquals(DUMP_TIMESTAMP, linked.get("timestamp"));
        assertEquals(3L, ((Number) linked.get("recordCount")).longValue());
        for (String accept : List.of("*/*", "application/*", "application/ld+json", "application/json;q=0.5, */*")) {
            var response = client.send(request(uri, "GET", "Accept", accept), ofByteArray());
            assertEquals("application/ld+json", header(response, "Content-Type"), accept);
            assertArrayEquals(version.body(), response.body(), accept);
        }

        for (String accept : List.of("application/json", "application/json, */*", "application/ld+json;q=0, */*")) {
            var response = client.send(request(uri, "GET", "Accept", accept), ofByteArray());
            assertEquals("application/json", header(response, "Content-Type"), accept);
            assertArrayEquals(version.body(), response.body(), accept);
        }
        assertProblem(client.send(request(uri, "GET", "Accept", "text/html"), ofByteArray()), 406, "Not Acceptable");
    }

    private static void assertPublicCors(HttpResponse<?> response) {
        assertEquals("*", header(response, "Access-Control-Allow-Origin"));
        assertTrue(tokens(response, "Access-Control-Expose-Headers").containsAll(List.of(
                "etag", "accept-ranges", "content-range", "entityfacts-dump-version", "entityfacts-dump-timestamp")));
        assertTrue(response.headers().firstValue("Access-Control-Allow-Credentials").isEmpty());
    }

    private static byte[] decompress(byte[] bytes) throws IOException {
        try (var stream = new GZIPInputStream(new ByteArrayInputStream(bytes))) {
            return stream.readAllBytes();
        }
    }

    private static void assertCacheHeaders(HttpResponse<?> response) {
        assertPublicCors(response);
        String control = header(response, "Cache-Control");
        assertTrue(control.contains("public") && control.contains("max-age=42"), control);
        assertTrue(tokens(response, "Vary").containsAll(List.of("accept-encoding", "origin")));
    }

    private static List<String> tokens(HttpResponse<?> response, String name) {
        return response.headers().allValues(name).stream().flatMap(line -> Arrays.stream(line.split(",")))
                .map(String::trim).map(value -> value.toLowerCase(Locale.ROOT)).toList();
    }

    private static HttpRequest request(URI uri, String method, String... headers) {
        var request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(10))
                .method(method, HttpRequest.BodyPublishers.noBody());
        if (headers.length > 0) request.headers(headers);
        return request.build();
    }

    private void writeFixture(Path snapshot, String compression) throws Exception {
        String classpath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        Path log = directory.resolve("fixture.log");
        var writer = new ProcessBuilder(JAVA, "--enable-native-access=ALL-UNNAMED", "-cp", classpath,
                SnapshotFixture.class.getName(), snapshot.toString(), compression)
                .redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            assertTrue(writer.waitFor(20, TimeUnit.SECONDS), "Fixture writer hung");
            assertEquals(0, writer.exitValue(), () -> readLog(log));
        } finally {
            stop(writer);
        }
    }

    private Process start(Path snapshot, Path log, String... options) throws IOException {
        var command = new ArrayList<>(List.of(JAVA, "-Xmx128m", "-Duser.language=de", "-Duser.country=DE",
                "-jar", JAR.toString(), "--server.address=127.0.0.1",
                "--server.port=0", "--entityfacts-ng.snapshot=" + snapshot,
                "--entityfacts-ng.max-age-seconds=42", "--spring.output.ansi.enabled=never"));
        command.addAll(List.of(options));
        return new ProcessBuilder(command).directory(directory.toFile()).redirectErrorStream(true).redirectOutput(log.toFile()).start();
    }

    private static URI awaitStartup(Process process, Path log) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(45).toNanos();
        while (process.isAlive() && System.nanoTime() < deadline) {
            var match = PORT.matcher(readLog(log));
            if (match.find()) return URI.create("http://127.0.0.1:" + match.group(1));
            Thread.sleep(50);
        }
        throw new AssertionError("Service failed to start: " + readLog(log));
    }

    private static String readLog(Path log) {
        try {
            return Files.readString(log);
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    private static void stop(Process process) throws InterruptedException {
        if (process.isAlive()) {
            process.destroyForcibly();
            assertTrue(process.waitFor(10, TimeUnit.SECONDS), "Test process did not exit");
        }
    }
}
