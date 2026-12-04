/*
 * SPDX-License-Identifier: Apache-2.0
 * Project contact: Michael Büchner, Deutsche Digitale Bibliothek (https://github.com/mbuechner)
 * Project development assisted by OpenAI Codex (GPT-6).
 */
package io.github.mbuechner.entityfacts.ng.io;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Random;
import java.util.zip.CRC32;
import java.util.zip.GZIPOutputStream;
import java.util.zip.ZipException;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Constructs gzip members with optional headers and verifies checksums across compressed input
 * buffer boundaries.
 */
class GzipInputStreamTest {
    @Test
    void verifiesOptionalHeaderFieldsAndPayloadAcrossMultipleInputBuffers() throws IOException {
        byte[] content = new byte[160_000];
        new Random(42).nextBytes(content);
        var plain = new ByteArrayOutputStream();
        try (var gzip = new GZIPOutputStream(plain)) {
            gzip.write(content);
        }

        byte[] member = plain.toByteArray();
        member[3] = 0x1e; // FHCRC, FEXTRA, FNAME, FCOMMENT.
        var encoded = new ByteArrayOutputStream();
        encoded.write(member, 0, 10);
        encoded.write(new byte[]{3, 0, 'a', 'b', 'c', 'n', 0, 'c', 0});
        var crc = new CRC32();
        crc.update(encoded.toByteArray());
        int checksumOffset = encoded.size();
        encoded.write((int) crc.getValue());
        encoded.write((int) (crc.getValue() >>> 8));
        encoded.write(member, 10, member.length - 10);
        byte[] data = encoded.toByteArray();
        try (var input = new GzipInputStream(new ByteArrayInputStream(data))) {
            assertArrayEquals(content, input.readAllBytes());
        }
        data[checksumOffset] ^= 1;
        assertThrows(ZipException.class, () -> new GzipInputStream(new ByteArrayInputStream(data)));
    }
}
