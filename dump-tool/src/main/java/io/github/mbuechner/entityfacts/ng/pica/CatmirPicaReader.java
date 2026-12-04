/*
 * SPDX-License-Identifier: Apache-2.0
 * Project contact: Michael Büchner, Deutsche Digitale Bibliothek (https://github.com/mbuechner)
 * Project development assisted by OpenAI Codex (GPT-6).
 */
package io.github.mbuechner.entityfacts.ng.pica;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * Reads UTF-8 records from a CATMIR HTTP body. CATMIR frames each record boundary with
 * a field terminator ({@code 0x1E}) followed by LF. The field terminator belongs to the
 * PICA+ record. LF elsewhere in the record belongs to the field content.
 *
 * <p>The first record may have a leading framing LF. A clean EOF may follow the final
 * field terminator directly. EOF inside a field or before the declared content length
 * signals truncation. Each raw record, excluding the framing LF, is limited to 8 MiB.
 */
final class CatmirPicaReader implements PicaSource {
    private static final int MAX_RECORD_BYTES = 8 * 1024 * 1024;
    private static final byte FIELD_END = 0x1e;
    private final InputStream input;
    private final CharsetDecoder utf8 = StandardCharsets.UTF_8.newDecoder();
    private byte[] buffer = new byte[32 * 1024];
    private int start;
    private int end;
    private boolean streamStart = true;
    private boolean eof;
    private final Catmir.Transfer transfer;

    /**
     * Reads a body whose length is unknown, using the final field terminator to check the last record.
     * @param input CATMIR byte stream closed by this reader
     */
    CatmirPicaReader(InputStream input) {
        this(input, new Catmir.Transfer());
    }

    /**
     * Checks HTTP transfer completion once the decoded stream reaches EOF.
     * @param input decoded CATMIR byte stream closed by this reader
     * @param transfer counters of the underlying HTTP body, before decompression
     */
    CatmirPicaReader(InputStream input, Catmir.Transfer transfer) {
        this.input = input;
        this.transfer = transfer;
    }

    @Override
    public String next() throws IOException {
        int scan = start;
        while (true) {
            for (; scan < end; scan++) {
                if (buffer[scan] == 0x1d) throw new IOException("Unexpected record separator 0x1D in the CATMIR stream");
                if (buffer[scan] == '\n' && scan > start && buffer[scan - 1] == FIELD_END) {
                    return takeRecord(scan, scan + 1);
                }
            }
            int length = end - start;
            if (length > MAX_RECORD_BYTES) throw new IOException("CATMIR record exceeds the 8 MiB limit");
            if (eof) {
                if (length == 0) return null;
                if (buffer[end - 1] != FIELD_END) throw new IOException("Incomplete final CATMIR record");
                return takeRecord(end, end);
            }

            // Keep a partial record contiguous, including a field terminator split from its LF.
            if (start > 0) {
                System.arraycopy(buffer, start, buffer, 0, length);
                start = 0;
                end = length;
            } else if (end == buffer.length) {
                // One extra byte distinguishes an exact 8 MiB record followed by LF from an oversized one.
                buffer = Arrays.copyOf(buffer, Math.min(2 * end, MAX_RECORD_BYTES + 1));
            }
            scan = end;
            int count = input.read(buffer, end, buffer.length - end);
            if (count < 0) {
                transfer.verifyComplete();
                eof = true;
            } else if (count > 0) {
                end += count;
                if (streamStart) {
                    streamStart = false;
                    if (buffer[0] == '\n') {
                        start = 1;
                        scan = start;
                    }
                }
            }
        }
    }

    private String takeRecord(int recordEnd, int nextStart) throws IOException {
        int length = recordEnd - start;
        String record = new String(buffer, start, length, StandardCharsets.UTF_8);
        // The UTF-8 String constructor emits U+FFFD for malformed bytes. Validate only
        // ambiguous records; a literal, correctly encoded replacement character is valid.
        if (record.indexOf('\ufffd') >= 0) utf8.decode(ByteBuffer.wrap(buffer, start, length));
        start = nextStart;
        return record;
    }

    @Override
    public void close() throws IOException {
        input.close();
    }
}
