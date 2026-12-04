/*
 * SPDX-License-Identifier: Apache-2.0
 * Project contact: Michael Büchner, Deutsche Digitale Bibliothek (https://github.com/mbuechner)
 * Project development assisted by OpenAI Codex (GPT-6).
 */
package io.github.mbuechner.entityfacts.ng.pica;

import java.io.EOFException;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;

import io.github.mbuechner.entityfacts.ng.io.GzipInputStream;

/**
 * Opens CATMIR's full-catalogue PICA+ stream. Offline expansion supplies names and GND
 * identifiers for linked records in the fields consumed by the Entity Facts mappings.
 */
public final class Catmir {
    private Catmir() {}

    /** HTTP entity-body progress for one request. The reporting thread may sample it while CATMIR is streaming. */
    public static final class Transfer {
        private volatile long bytesRead;
        private volatile String encoding = "pending";
        private long contentLength = -1;

        /** Starts counters before the first response headers arrive. */
        public Transfer() {}

        /**
         * Reports the size already read from the HTTP representation.
         * @return bytes before decompression, excluding headers and HTTP chunk framing
         */
        public long bytesRead() {
            return bytesRead;
        }

        /**
         * Reports the content encoding selected by the server.
         * @return {@code pending} before the response, otherwise {@code gzip} or {@code identity}
         */
        public String encoding() {
            return encoding;
        }

        /**
         * Checks the encoded HTTP representation against the declared Content-Length at EOF.
         * @throws EOFException when the transport ended at a different byte count
         */
        void verifyComplete() throws EOFException {
            if (contentLength >= 0 && bytesRead != contentLength) {
                throw new EOFException("CATMIR transfer ended after " + bytesRead + " of " + contentLength + " bytes");
            }
        }

        private InputStream count(InputStream body) {
            return new FilterInputStream(body) {
                @Override
                public int read(byte[] b, int off, int len) throws IOException {
                    int count = super.read(b, off, len);
                    if (count > 0) bytesRead += count;
                    return count;
                }

                @Override
                public int read() throws IOException {
                    int value = super.read();
                    if (value >= 0) bytesRead++;
                    return value;
                }
            };
        }
    }

    /**
     * Builds the record-stream URI, adding {@code expansion=offline} if needed and
     * preserving the other query parameters.
     *
     * @param value HTTP(S) URL of the CATMIR records endpoint
     * @return the URI to pass to {@link #open(URI)}
     * @throws IllegalArgumentException if the URL is invalid or requests JSON or a different expansion mode
     */
    public static URI recordsUri(String value) {
        URI uri;
        try {
            uri = new URI(value);
        } catch (URISyntaxException malformed) {
            // The parser's diagnostic includes the full input, which can carry credentials or query tokens.
            throw new IllegalArgumentException("Invalid URI in CATMIR_URL (--catmir-url)");
        }
        if (!("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))
                || uri.getHost() == null || uri.getFragment() != null) {
            throw new IllegalArgumentException("--catmir-url requires an HTTP or HTTPS URL for the records endpoint");
        }
        String query = uri.getRawQuery();
        if (query == null) return URI.create(uri + "?expansion=offline");
        boolean expanded = false;
        for (String part : query.split("&")) {
            String[] pair = part.split("=", 2);
            String key = URLDecoder.decode(pair[0], StandardCharsets.UTF_8);
            String parameter = pair.length == 2 ? URLDecoder.decode(pair[1], StandardCharsets.UTF_8) : "";
            if (key.equals("expansion")) {
                if (!parameter.equals("offline")) {
                    throw new IllegalArgumentException("CATMIR requires expansion=offline");
                }
                expanded = true;
            }
            if (key.equals("json") && !parameter.equals("false")) {
                throw new IllegalArgumentException("CATMIR downloads require PICA+ records (json=false)");
            }
        }
        if (expanded) return uri;
        return URI.create(uri + (query.isEmpty() ? "" : "&") + "expansion=offline");
    }

    /**
     * Opens a streaming GET. The read timeout applies to a stalled read so a full dump can
     * continue for hours. If CATMIR supplies a content length, the reader checks it at EOF.
     *
     * @param uri expanded PICA+ endpoint returned by {@link #recordsUri(String)}
     * @return a source that the caller must close to release the response stream
     * @throws IOException if the connection fails or CATMIR does not return HTTP 200
     */
    public static PicaSource open(URI uri) throws IOException {
        return open(uri, new Transfer());
    }

    /**
     * Requests gzip over HTTP and accepts an uncompressed response when the server chooses that
     * representation. Decompression and record framing are streaming in both cases.
     * @param uri expanded PICA+ records endpoint
     * @param transfer fresh counters for this request, also used to verify Content-Length at EOF
     * @return the response owned by the caller
     * @throws IOException if the request, content encoding or gzip header is invalid
     */
    public static PicaSource open(URI uri, Transfer transfer) throws IOException {
        return open(uri, transfer, false);
    }

    /**
     * Opens one streaming GET with optional bounded read-ahead of the decoded response.
     * @param uri expanded PICA+ records endpoint
     * @param transfer fresh counters for the encoded HTTP response
     * @param prefetch overlap reception and decompression with processing previous blocks
     * @return the ordered record source owned by the caller
     * @throws IOException if the request, content encoding or gzip header is invalid
     */
    public static PicaSource open(URI uri, Transfer transfer, boolean prefetch) throws IOException {
        var connection = (HttpURLConnection) uri.toURL().openConnection();
        connection.setConnectTimeout(30_000);
        connection.setReadTimeout(120_000);
        connection.setRequestProperty("Accept-Encoding", "gzip");
        try {
            int status = connection.getResponseCode();
            if (status != HttpURLConnection.HTTP_OK) throw new IOException("CATMIR returned HTTP " + status);
            String encoding = connection.getContentEncoding();
            boolean gzip = "gzip".equalsIgnoreCase(encoding);
            if (!gzip && encoding != null && !"identity".equalsIgnoreCase(encoding)) {
                throw new IOException("Unsupported CATMIR content encoding: " + encoding);
            }
            transfer.contentLength = connection.getContentLengthLong();
            transfer.encoding = gzip ? "gzip" : "identity";
            var wire = transfer.count(connection.getInputStream());
            var data = gzip ? new GzipInputStream(wire) : wire;
            return new CatmirPicaReader(prefetch ? new PrefetchedInputStream(data) : data, transfer);
        } catch (IOException | RuntimeException e) {
            connection.disconnect();
            throw e;
        }
    }
}
