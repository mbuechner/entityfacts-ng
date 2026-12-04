/*
 * SPDX-License-Identifier: Apache-2.0
 * Project contact: Michael Büchner, Deutsche Digitale Bibliothek (https://github.com/mbuechner)
 * Project development assisted by OpenAI Codex (GPT-6).
 */
package io.github.mbuechner.entityfacts.ng.pica;

import java.io.IOException;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.zip.GZIPOutputStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static io.github.mbuechner.entityfacts.ng.testing.DumpFixtures.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Checks local PICA record boundaries and UTF-8 decoding, including truncated records and
 * incomplete gzip members.
 */
class PicaFileSourceTest {
    @TempDir Path directory;

    @Test
    void readsMultibyteTextAndEmbeddedNewlinesAcrossInputBuffers() throws Exception {
        String person = record(PERSON) + "050G \u001fb" + "Bücherei\n𝄞".repeat(8000) + "\u001e";
        String event = record(EVENT);
        Path gzip = directory.resolve("records.pica.gz");
        try (var out = new GZIPOutputStream(Files.newOutputStream(gzip))) {
            out.write((person + '\u001d' + event + '\u001d').getBytes(StandardCharsets.UTF_8));
        }
        try (var source = new PicaFileSource(gzip)) {
            assertEquals(person, source.next());
            assertEquals(event, source.next());
            assertNull(source.next());
        }
    }

    @Test
    void rejectsTruncatedRecordAfterCompletePredecessor() throws Exception {
        Path input = directory.resolve("truncated.pica");
        String first = record(ORGANISATION);
        Files.writeString(input, first + '\u001d' + record(EVENT));
        try (var source = new PicaFileSource(input)) {
            assertEquals(first, source.next());
            assertThrows(IOException.class, source::next);
        }
    }

    @Test
    void concatenatedGzipMembersMustEndOnACompleteTrailer() throws Exception {
        Path gzip = directory.resolve("records.pica.gz");
        for (String part : new String[]{"first\u001dsec", "", "ond\u001d"}) {
            try (var out = new GZIPOutputStream(Files.newOutputStream(gzip, StandardOpenOption.CREATE, StandardOpenOption.APPEND))) {
                out.write(part.getBytes(StandardCharsets.UTF_8));
            }
        }
        try (var source = new PicaFileSource(gzip)) {
            assertEquals("first", source.next());
            assertEquals("second", source.next());
            assertNull(source.next());
        }
        Files.write(gzip, new byte[]{0x1f}, StandardOpenOption.APPEND);
        try (var source = new PicaFileSource(gzip)) {
            assertEquals("first", source.next());
            assertEquals("second", source.next());
            assertThrows(IOException.class, source::next);
        }
    }

    @Test
    void reportsMalformedUtf8() throws Exception {
        Path input = directory.resolve("bad-utf8.pica");
        Files.write(input, new byte[]{'A', 0x1d, (byte) 0xe2, 0x28, (byte) 0xa1, 0x1d});
        try (var source = new PicaFileSource(input)) {
            assertEquals("A", source.next()); // Invalid bytes in the following record must not break this read.
            assertThrows(CharacterCodingException.class, source::next);
        }
    }
}
