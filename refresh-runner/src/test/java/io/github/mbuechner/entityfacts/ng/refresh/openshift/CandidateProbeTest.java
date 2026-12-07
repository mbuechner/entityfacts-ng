/*
 * SPDX-License-Identifier: Apache-2.0
 * Project contact: Michael Büchner, Deutsche Digitale Bibliothek (https://github.com/mbuechner)
 * Project development assisted by OpenAI Codex (GPT-6).
 */
package io.github.mbuechner.entityfacts.ng.refresh.openshift;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.zip.GZIPOutputStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

/** Checks NDJSON sampling at block boundaries, where a partial final read can hide or split a record. */
class CandidateProbeTest {
    @TempDir Path temp;

    @Test
    void retainsExactBytesAcrossBuffersAndLineEndings() throws IOException {
        String large = "Straße🌲".repeat(20_000);
        for (String end : new String[] {"", "\r\n", "\n"}) {
            for (int prefixSize : new int[] {0, 65_534, 65_535, 65_536}) {
                String prefix = prefixSize == 0 ? "" : "a".repeat(prefixSize) + "\n";
                assertArrayEquals(large.getBytes(UTF_8), CandidateProbe.lastRow(dump(prefix + large + end)));
            }
        }
        assertArrayEquals("x".repeat(65_535).getBytes(UTF_8), CandidateProbe.lastRow(dump("x".repeat(65_535) + "\r\n")));
        assertArrayEquals(new byte[0], CandidateProbe.lastRow(dump("x\n\n")));
        assertThrows(IOException.class, () -> CandidateProbe.lastRow(dump("")));
    }

    private Path dump(String text) throws IOException {
        Path file = temp.resolve("dump.gz");
        try (var gzip = new GZIPOutputStream(Files.newOutputStream(file))) {
            gzip.write(text.getBytes(UTF_8));
        }
        return file;
    }

    @Test
    void acceptsCompleteGzipMembersAndRejectsBrokenTrailingMembers() throws IOException {
        byte[] first = Files.readAllBytes(dump("first\n"));
        byte[] last = Files.readAllBytes(dump("last\n"));
        Path archive = Files.write(temp.resolve("combined.gz"), first);
        Files.write(archive, last, StandardOpenOption.APPEND);
        assertArrayEquals("last".getBytes(UTF_8), CandidateProbe.lastRow(archive));
        for (byte[] trailing : new byte[][] {{42}, {0x1f}, {0x1f, (byte) 0x8b}}) {
            Files.write(archive, first);
            Files.write(archive, trailing, StandardOpenOption.APPEND);
            assertThrows(IOException.class, () -> CandidateProbe.lastRow(archive));
        }

        // Insert an incorrect optional header checksum into an otherwise complete second member.
        byte[] badCrc = new byte[last.length + 2];
        System.arraycopy(last, 0, badCrc, 0, 10);
        badCrc[3] = 2;
        System.arraycopy(last, 10, badCrc, 12, last.length - 10);
        Files.write(archive, first);
        Files.write(archive, badCrc, StandardOpenOption.APPEND);
        assertThrows(IOException.class, () -> CandidateProbe.lastRow(archive));
    }
}
