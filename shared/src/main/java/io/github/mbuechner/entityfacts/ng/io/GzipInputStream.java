/*
 * SPDX-License-Identifier: Apache-2.0
 * Project contact: Michael Büchner, Deutsche Digitale Bibliothek (https://github.com/mbuechner)
 * Project development assisted by OpenAI Codex (GPT-6).
 */
package io.github.mbuechner.entityfacts.ng.io;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.util.Objects;
import java.util.zip.CRC32;
import java.util.zip.CheckedInputStream;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;
import java.util.zip.ZipException;

/**
 * Decodes concatenated gzip members and requires physical EOF after the final trailer.
 * The JDK GZIPInputStream accepts an invalid subsequent header as end of input.
 */
public final class GzipInputStream extends InputStream {
    private final CompressedInput compressed;
    private final DataInputStream wire;
    private final CRC32 checksum = new CRC32();
    private final Inflater inflater = new Inflater(true);
    private final byte[] single = new byte[1];
    private boolean eof;
    private boolean closed;

    /**
     * Opens the first member and checks its header, leaving ownership of the source with the
     * caller if opening fails. Closing the decoder also closes the source.
     * @param source encoded gzip bytes
     * @throws IOException if the header is missing or invalid
     */
    public GzipInputStream(InputStream source) throws IOException {
        compressed = new CompressedInput(source);
        wire = new DataInputStream(compressed);
        try {
            readHeader(wire.readUnsignedByte());
        } catch (IOException | RuntimeException e) {
            inflater.end();
            throw e;
        }
    }

    // The first magic byte has already been consumed to distinguish physical EOF from a short header.
    private void readHeader(int first) throws IOException {
        checksum.reset();
        checksum.update(first);
        var header = new DataInputStream(new CheckedInputStream(compressed, checksum));
        if (first != 0x1f || header.readUnsignedByte() != 0x8b || header.readUnsignedByte() != 8) {
            throw new ZipException("Invalid gzip member header");
        }
        int flags = header.readUnsignedByte();
        if ((flags & 0xe0) != 0) throw new ZipException("Reserved gzip header flags are set");
        header.skipNBytes(6); // Modification time, extra flags, operating system.
        if ((flags & 4) != 0) header.skipNBytes(Short.toUnsignedInt(Short.reverseBytes(header.readShort())));
        if ((flags & 8) != 0) skipTerminatedField(header); // Original file name.
        if ((flags & 16) != 0) skipTerminatedField(header); // Comment.
        if ((flags & 2) != 0 && Short.reverseBytes(wire.readShort()) != (short) checksum.getValue()) {
            throw new ZipException("Invalid gzip header checksum");
        }
        checksum.reset();
    }

    private static void skipTerminatedField(DataInputStream header) throws IOException {
        while (header.readUnsignedByte() != 0) {
            // Metadata is optional and can be discarded without retaining its contents.
        }
    }

    /**
     * Inflates across gzip member boundaries. Reading through EOF verifies the CRC and size of
     * every trailer and rejects a partial following member. Closing early skips the unread suffix.
     * @param bytes destination for uncompressed bytes
     * @param offset first destination index
     * @param length maximum number of bytes requested
     * @return bytes written, zero for an empty request, or -1 at the end of the last member
     * @throws IOException if the stream is closed, input fails, or a gzip member is incomplete or invalid
     */
    @Override
    public int read(byte[] bytes, int offset, int length) throws IOException {
        Objects.checkFromIndexSize(offset, length, bytes.length);
        if (closed) throw new IOException("Gzip stream is closed");
        if (length == 0) return 0;
        while (!eof) {
            if (inflater.finished()) {
                compressed.returnUnused(inflater.getRemaining());
                if (Integer.reverseBytes(wire.readInt()) != (int) checksum.getValue()
                        || Integer.reverseBytes(wire.readInt()) != (int) inflater.getBytesWritten()) {
                    throw new ZipException("Invalid gzip trailer");
                }
                int first = wire.read();
                if (first < 0) {
                    eof = true;
                    break;
                }
                readHeader(first);
                inflater.reset();
            }
            try {
                int count = inflater.inflate(bytes, offset, length);
                if (count > 0) {
                    checksum.update(bytes, offset, count);
                    return count;
                }
                if (inflater.needsDictionary()) throw new ZipException("Unexpected gzip dictionary");
                if (!inflater.finished() && inflater.needsInput()) compressed.supply(inflater);
            } catch (DataFormatException e) {
                var invalid = new ZipException("Invalid gzip deflate data");
                invalid.initCause(e);
                throw invalid;
            }
        }
        return -1;
    }

    @Override
    public int read() throws IOException {
        return read(single, 0, 1) < 0 ? -1 : Byte.toUnsignedInt(single[0]);
    }

    @Override
    public void close() throws IOException {
        closed = true;
        inflater.end();
        wire.close();
    }

    /** Shares one buffer between gzip framing and the inflater, including any bytes read ahead. */
    private static final class CompressedInput extends BufferedInputStream {
        CompressedInput(InputStream source) {
            super(source, 64 * 1024);
        }

        void supply(Inflater inflater) throws IOException {
            if (pos == count) {
                if (read() < 0) throw new EOFException("Incomplete gzip member");
                pos--; // read() has refilled the buffer. Include its first byte in the deflate input.
            }
            inflater.setInput(buf, pos, count - pos);
            pos = count;
        }

        void returnUnused(int remaining) {
            pos -= remaining;
        }
    }
}
