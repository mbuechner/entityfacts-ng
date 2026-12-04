/*
 * SPDX-License-Identifier: Apache-2.0
 * Project contact: Michael Büchner, Deutsche Digitale Bibliothek (https://github.com/mbuechner)
 * Project development assisted by OpenAI Codex (GPT-6).
 */
package io.github.mbuechner.entityfacts.ng.pica;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.CharacterCodingException;
import java.util.Arrays;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Checks CATMIR record framing at UTF-8 and buffer boundaries, including embedded newlines and
 * the maximum record size.
 */
class CatmirPicaReaderTest {
    @Test
    void preservesEmbeddedLfAndRecognizesFieldEndFollowedByLfAcrossReads() throws Exception {
        String first = "002@ \u001f0Tb1\u001e050G \u001fbBücherei\n𝄞\u001e";
        String last = "002@ \u001f0Tgz\u001e";
        byte[] response = ('\n' + first + '\n' + last).getBytes(UTF_8);
        var singleBytes = new ByteArrayInputStream(response) {
            @Override
            public synchronized int read(byte[] destination, int offset, int length) {
                return super.read(destination, offset, Math.min(1, length));
            }
        };
        try (var source = new CatmirPicaReader(singleBytes)) {
            assertEquals(first, source.next());
            assertEquals(last, source.next()); // Clean EOF after the last field, without a trailing LF.
            assertNull(source.next());
        }
    }

    @Test
    void enforcesEightMiBInBytesExcludingTheNetworkLf() throws Exception {
        int limit = 8 * 1024 * 1024;
        var bytes = new byte[limit + 2];
        Arrays.fill(bytes, (byte) 'a');
        bytes[limit - 1] = 0x1e;
        bytes[limit] = '\n';
        try (var source = new CatmirPicaReader(new ByteArrayInputStream(bytes, 0, limit + 1))) {
            assertEquals(limit, source.next().length());
            assertNull(source.next());
        }

        bytes[limit - 1] = 'a';
        bytes[limit] = 0x1e;
        bytes[limit + 1] = '\n';
        try (var source = new CatmirPicaReader(new ByteArrayInputStream(bytes))) {
            assertThrows(IOException.class, source::next);
        }
    }

    @Test
    void rejectsBytesThatWouldSplitTheRecordInTheLocalDump() throws Exception {
        byte[] response = "050G \u001fbTeil\u001dtext\u001e\n".getBytes(UTF_8);
        try (var source = new CatmirPicaReader(new ByteArrayInputStream(response))) {
            assertThrows(IOException.class, source::next);
        }
    }

    @Test
    void reportsInvalidUtf8OnlyWhenReadingTheAffectedRecord() throws Exception {
        byte[] bytes = { 'A', 0x1e, '\n', (byte) 0xc3, 0x28, 0x1e, '\n' };
        try (var source = new CatmirPicaReader(new ByteArrayInputStream(bytes))) {
            assertEquals("A\u001e", source.next());
            assertThrows(CharacterCodingException.class, source::next);
        }
    }

    @Test
    void distinguishesLiteralReplacementCharactersFromInvalidUtf8InTheSameStream() throws Exception {
        String valid = "050G \u001fbSchlüssel \ufffd 𝄞\u001e";
        byte[] prefix = (valid + "\n050G \u001fb\ufffd").getBytes(UTF_8);
        byte[] invalid = { (byte) 0xed, (byte) 0xa0, (byte) 0x80, 0x1e, '\n' }; // UTF-8 forbids surrogates.
        byte[] response = Arrays.copyOf(prefix, prefix.length + invalid.length);
        System.arraycopy(invalid, 0, response, prefix.length, invalid.length);
        try (var source = new CatmirPicaReader(new ByteArrayInputStream(response))) {
            assertEquals(valid, source.next());
            assertThrows(CharacterCodingException.class, source::next);
        }
    }
}
