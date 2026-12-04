/*
 * SPDX-License-Identifier: Apache-2.0
 * Project contact: Michael Büchner, Deutsche Digitale Bibliothek (https://github.com/mbuechner)
 * Project development assisted by OpenAI Codex (GPT-6).
 */
package io.github.mbuechner.entityfacts.ng.pica;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.time.Duration;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.GZIPOutputStream;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Exercises the streaming HTTP reader against a loopback server, including framing errors,
 * compressed byte counts and early cancellation.
 */
class CatmirHttpTest {
    private final HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    private final URI endpoint = Catmir.recordsUri("http://127.0.0.1:" + server.getAddress().getPort() + "/records");
    private final AtomicReference<String> requestedEncoding = new AtomicReference<>();

    CatmirHttpTest() throws IOException {}

    @AfterEach
    void stop() {
        server.stop(0);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void requestsGzipAndCountsCompressedBytesForTheDeclaredHttpLength(boolean prefetch) throws Exception {
        String record = "002@ \u001f0Tb1\u001e050G \u001fb" + "Bücherei".repeat(12_000) + "\u001e";
        byte[] body = gzip(record + '\n' + record + '\n');
        serve("gzip", body, body.length);
        var transfer = new Catmir.Transfer();
        assertEquals("pending", transfer.encoding());
        try (var source = Catmir.open(endpoint, transfer, prefetch)) {
            assertEquals(record, source.next());
            assertEquals(record, source.next());
            assertNull(source.next());
            assertEquals(body.length, transfer.bytesRead());
            assertEquals("gzip", transfer.encoding());
        }
        assertEquals("gzip", requestedEncoding.get());
    }

    @Test
    void acceptsAnUncompressedChunkedResponse() throws Exception {
        byte[] body = "002@ \u001f0Tgz\u001e\n".getBytes(UTF_8);
        serve(null, body, 0);
        var transfer = new Catmir.Transfer();
        try (var source = Catmir.open(endpoint, transfer)) {
            assertEquals("002@ \u001f0Tgz\u001e", source.next());
            assertNull(source.next());
            assertEquals("identity", transfer.encoding());
            assertEquals(body.length, transfer.bytesRead());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void rejectsACorruptGzipTrailer(boolean prefetch) throws Exception {
        byte[] body = gzip("002@ \u001f0Tgz\u001e\n");
        body[body.length - 8] ^= 1;
        serve("gzip", body, body.length);
        assertThrows(IOException.class, () -> readAll(prefetch));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void rejectsASubsequentGzipMemberWithAnInvalidHeader(boolean prefetch) throws Exception {
        var body = new ByteArrayOutputStream();
        body.write(gzip("002@ \u001f0Tgz\u001e\n"));
        body.write(new byte[]{0x1f, (byte) 0x8b, 0x09});
        serve("gzip", body.toByteArray(), body.size());
        assertThrows(IOException.class, () -> readAll(prefetch));
    }

    @Test
    void rejectsASingleTrailingByteInAChunkedGzipResponse() throws Exception {
        var body = new ByteArrayOutputStream();
        body.write(gzip("002@ \u001f0Tgz\u001e\n"));
        body.write(0x1f);
        serve("gzip", body.toByteArray(), 0);
        assertThrows(IOException.class, () -> readAll(false));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void rejectsAnIncompleteHttpBodyEvenWhenItContainsACompleteGzipMember(boolean prefetch) throws Exception {
        byte[] body = gzip("002@ \u001f0Tgz\u001e\n");
        serve("gzip", body, body.length + 100);
        assertThrows(IOException.class, () -> readAll(prefetch));
    }

    @Test
    void rejectsUnsupportedContentEncodingBeforeReadingRecords() throws Exception {
        serve("br", new byte[0], -1);
        assertThrows(IOException.class, () -> Catmir.open(endpoint));
    }

    @Test
    void readsAllConcatenatedGzipMembers() throws Exception {
        byte[] first = gzip("002@ \u001f0Tgz\u001e\n");
        byte[] next = gzip("002@ \u001f0Tb1\u001e\n");
        byte[] both = Arrays.copyOf(first, first.length + next.length);
        System.arraycopy(next, 0, both, first.length, next.length);
        serve("gzip", both, 0);
        try (var source = Catmir.open(endpoint)) {
            assertEquals("002@ \u001f0Tgz\u001e", source.next());
            assertEquals("002@ \u001f0Tb1\u001e", source.next());
            assertNull(source.next());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void closingAfterTheFirstRecordCancelsAStalledHttpRead(boolean compressed) throws Exception {
        var release = new CountDownLatch(1);
        String record = "002@ \u001f0Tb1\u001e";
        server.createContext("/records", exchange -> {
            try (exchange) {
                if (compressed) exchange.getResponseHeaders().set("Content-Encoding", "gzip");
                exchange.sendResponseHeaders(200, 0);
                try (var body = compressed ? new GZIPOutputStream(exchange.getResponseBody(), true) : exchange.getResponseBody()) {
                    body.write((record + '\n').getBytes(UTF_8));
                    body.flush();
                    release.await();
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        });
        server.start();
        try {
            assertTimeoutPreemptively(Duration.ofSeconds(3), () -> {
                try (var stream = Catmir.open(endpoint, new Catmir.Transfer(), true)) {
                    assertEquals(record, stream.next());
                }
            });
        } finally {
            release.countDown();
        }
    }

    private void readAll(boolean prefetch) throws IOException {
        try (var source = Catmir.open(endpoint, new Catmir.Transfer(), prefetch)) {
            while (source.next() != null) {
                // Consume EOF so gzip and HTTP can both validate their trailers/length.
            }
        }
    }

    private void serve(String encoding, byte[] body, long length) {
        server.createContext("/records", exchange -> {
            try (exchange) {
                requestedEncoding.set(exchange.getRequestHeaders().getFirst("Accept-Encoding"));
                if (encoding != null) exchange.getResponseHeaders().set("Content-Encoding", encoding);
                exchange.getResponseHeaders().set("Connection", "close");
                exchange.sendResponseHeaders(200, length);
                if (body.length > 0) exchange.getResponseBody().write(body);
            }
        });
        server.start();
    }

    private static byte[] gzip(String content) throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var out = new GZIPOutputStream(bytes)) {
            out.write(content.getBytes(UTF_8));
        }
        return bytes.toByteArray();
    }
}
