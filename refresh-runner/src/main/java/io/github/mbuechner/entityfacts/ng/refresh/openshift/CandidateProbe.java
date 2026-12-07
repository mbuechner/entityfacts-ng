/*
 * SPDX-License-Identifier: Apache-2.0
 * Project contact: Michael Büchner, Deutsche Digitale Bibliothek (https://github.com/mbuechner)
 * Project development assisted by OpenAI Codex (GPT-6).
 */
package io.github.mbuechner.entityfacts.ng.refresh.openshift;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.Arrays;
import java.util.HexFormat;

import io.github.mbuechner.entityfacts.ng.io.GzipInputStream;
import tools.jackson.databind.ObjectMapper;

/** Checks a running service against the final record in the release dump. */
public final class CandidateProbe {
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(15);

    private CandidateProbe() {}

    /** Keep the final NDJSON row as original UTF-8 bytes without decoding the entire dump. */
    static byte[] lastRow(Path dump) throws IOException {
        byte[] buffer = new byte[64 * 1024];
        var tail = new ByteArrayOutputStream();
        boolean atLineStart = true;
        try (var file = Files.newInputStream(dump);
             var gzip = new GzipInputStream(file)) {
            int count;
            while ((count = gzip.readNBytes(buffer, 0, buffer.length)) > 0) {
                boolean terminated = buffer[count - 1] == '\n';
                int delimiter = terminated ? count - 2 : count - 1;
                while (delimiter >= 0 && buffer[delimiter] != '\n') delimiter--;
                if (delimiter >= 0 || atLineStart) tail.reset();
                tail.write(buffer, delimiter + 1, count - delimiter - 1);
                atLineStart = terminated;
            }
        }
        if (tail.size() == 0) throw new IOException("Empty NDJSON dump");
        byte[] row = tail.toByteArray();
        if (!atLineStart) return row;
        int end = row.length - 1; // LF, optionally preceded by CR
        if (end > 0 && row[end - 1] == '\r') end--;
        return Arrays.copyOf(row, end);
    }

    /**
     * Checks the candidate against the final dump row, which wins if a GND ID occurs more than once.
     * @param base candidate service URI
     * @param dump gzip-compressed NDJSON used for the candidate's index
     * @param version release ID expected in the service response
     * @throws Exception if the sample cannot be read or the response differs from the release
     */
    public static void verify(URI base, Path dump, String version) throws Exception {
        // Sparkey resolves duplicate keys to their last value. The final row always wins.
        verify(base, lastRow(dump), version, Deadline.after(REQUEST_TIMEOUT));
    }

    static void verify(URI base, byte[] expected, String version, Deadline deadline) throws Exception {
        var row = new ObjectMapper().readTree(expected);
        String uri = row.has("@id") ? row.required("@id").asString() : row.required("describedBy").required("@id").asString();
        String id = uri.substring(uri.lastIndexOf('/') + 1);
        if (!id.matches("[a-zA-Z0-9-]+")) throw new IOException("Invalid GND identifier in sample");
        String etag = "W/\"" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(expected)) + "\"";

        var request = HttpRequest.newBuilder(base.resolve("/" + id))
                .header("Accept-Encoding", "identity").GET().build();
        try (var client = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).build()) {
            var response = deadline.cappedAt(REQUEST_TIMEOUT).send(client, request,
                    BodyHandlers.limiting(BodyHandlers.ofByteArray(), expected.length));
            String media = response.headers().firstValue("Content-Type").orElse("").split(";", 2)[0].trim();
            if (response.statusCode() != 200 || !media.equalsIgnoreCase("application/ld+json")
                    || !response.headers().firstValue("ETag").orElse("").equals(etag)
                    || !Arrays.equals(response.body(), expected)) {
                throw new IOException("Candidate returned unexpected JSON-LD or ETag for " + id);
            }
            if (!response.headers().firstValue("EntityFacts-Dump-Version").orElse("").equals(version)) {
                throw new IOException("Candidate did not report the expected dump version " + version);
            }
        }
        System.out.printf("candidate: GND %s returned HTTP 200 and application/ld+json, response bytes and ETag match the dump%n", id);
    }
}
