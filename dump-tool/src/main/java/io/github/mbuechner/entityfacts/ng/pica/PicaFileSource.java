/*
 * SPDX-License-Identifier: Apache-2.0
 * Project contact: Michael Büchner, Deutsche Digitale Bibliothek (https://github.com/mbuechner)
 * Project development assisted by OpenAI Codex (GPT-6).
 */
package io.github.mbuechner.entityfacts.ng.pica;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

import io.github.mbuechner.entityfacts.ng.io.FileLocations;
import io.github.mbuechner.entityfacts.ng.io.GzipInputStream;

/**
 * Reads a local dump in which every record, including the last, ends with {@code 0x1D}.
 * Framing takes place before UTF-8 decoding so a read boundary may fall inside a multibyte
 * character and a subfield may contain a newline. A record may occupy at most 8 MiB of
 * uncompressed UTF-8 data, excluding its terminator.
 */
public final class PicaFileSource implements PicaSource {
    private static final int MAX_RECORD_BYTES = 8 * 1024 * 1024;
    private final InputStream input;
    private final CharsetDecoder utf8 = StandardCharsets.UTF_8.newDecoder();
    private final byte[] buffer = new byte[32 * 1024];
    private int cursor;
    private int end;

    /**
     * Opens the dump and enables gzip decompression for a {@code .gz} suffix (case-insensitive).
     *
     * @param path local PICA+ dump file
     * @throws IOException if the file or its gzip header cannot be read
     */
    public PicaFileSource(Path path) throws IOException {
        var file = Files.newInputStream(FileLocations.physical(path));
        try {
            input = path.toString().toLowerCase(Locale.ROOT).endsWith(".gz")
                    ? new GzipInputStream(file) : file;
        } catch (IOException e) {
            file.close();
            throw e;
        }
    }

    @Override
    public String next() throws IOException {
        // Most records fit within one read. Join fragments only when a record spans buffers.
        ByteArrayOutputStream fragments = null;
        while (true) {
            if (cursor >= end) {
                end = input.read(buffer);
                cursor = 0;
                if (end < 0) {
                    if (fragments == null) return null;
                    throw new IOException("The final PICA+ record is missing the 0x1D record separator");
                }
            }
            int start = cursor;
            while (cursor < end && buffer[cursor] != 0x1d) cursor++;
            int length = cursor - start;
            if (fragments != null && length > MAX_RECORD_BYTES - fragments.size()) {
                throw new IOException("PICA+ record exceeds the 8 MiB limit");
            }
            if (cursor < end) {
                cursor++;
                if (fragments == null) return utf8.decode(ByteBuffer.wrap(buffer, start, length)).toString();
                fragments.write(buffer, start, length);
                return utf8.decode(ByteBuffer.wrap(fragments.toByteArray())).toString();
            }
            if (fragments == null) fragments = new ByteArrayOutputStream(length);
            fragments.write(buffer, start, length);
        }
    }

    @Override
    public void close() throws IOException {
        input.close();
    }
}
