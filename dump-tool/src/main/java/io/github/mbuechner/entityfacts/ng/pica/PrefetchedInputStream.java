/*
 * SPDX-License-Identifier: Apache-2.0
 * Project contact: Michael Büchner, Deutsche Digitale Bibliothek (https://github.com/mbuechner)
 * Project development assisted by OpenAI Codex (GPT-6).
 */
package io.github.mbuechner.entityfacts.ng.pica;

import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;

/**
 * Reads a decoded CATMIR response on one virtual thread while the caller processes earlier
 * bytes. Four reusable blocks bound decoded read-ahead to 256 KiB independently of record size.
 * The worker owns and closes the response. A socket read on a virtual thread is interruptible,
 * so a consumer stopping early can cancel it without waiting for another HTTP chunk.
 */
final class PrefetchedInputStream extends InputStream {
    private static final int BLOCK_COUNT = 4;
    private static final int BLOCK_SIZE = 64 * 1024;
    private static final Block END = new Block(0);

    /** Reusable byte buffer passed from producer to consumer and returned after its last byte is read. */
    private static final class Block {
        private final byte[] data;
        private int size;

        private Block(int capacity) {
            data = new byte[capacity];
        }
    }

    private final ArrayBlockingQueue<Block> spare = new ArrayBlockingQueue<>(BLOCK_COUNT);
    // Reserve room for EOF even if the caller stops consuming with every data block queued.
    private final ArrayBlockingQueue<Block> ready = new ArrayBlockingQueue<>(BLOCK_COUNT + 1);
    private final Thread worker;
    private IOException failure;
    private volatile boolean closed;
    private Block current;
    private int position;

    /**
     * Starts reading a response. The caller must close this stream, also after a partial read.
     * @param source decoded HTTP body whose underlying socket read can be interrupted
     */
    PrefetchedInputStream(InputStream source) {
        for (int i = 0; i < BLOCK_COUNT; i++) spare.add(new Block(BLOCK_SIZE));
        worker = Thread.ofVirtual().name("catmir-download").start(() -> pump(source));
    }

    private void pump(InputStream source) {
        try (source) {
            while (!closed) {
                var block = spare.take();
                block.size = source.read(block.data);
                if (block.size < 0) break;
                ready.add(block);
            }
        } catch (IOException e) {
            failure = e;
        } catch (Throwable e) {
            // A worker failure must never masquerade as EOF and publish a partial dump.
            failure = new IOException("Failed to read the CATMIR stream", e);
        } finally {
            // Queue publication makes failure visible after all preceding data blocks.
            ready.add(END);
        }
    }

    private boolean hasData() throws IOException {
        if (closed) throw new IOException("The CATMIR stream is closed");
        while (current != END && (current == null || position == current.size)) {
            if (current != null) {
                spare.add(current);
                current = null;
            }
            try {
                current = ready.take();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new InterruptedIOException("Interrupted while reading the CATMIR stream");
            }
            position = 0;
        }
        if (current == END && failure != null) throw failure;
        return current != END;
    }

    @Override
    public int read(byte[] b, int off, int len) throws IOException {
        Objects.checkFromIndexSize(off, len, b.length);
        if (len == 0) return 0;
        if (!hasData()) return -1;
        int count = Math.min(len, current.size - position);
        System.arraycopy(current.data, position, b, off, count);
        position += count;
        return count;
    }

    @Override
    public int read() throws IOException {
        return hasData() ? Byte.toUnsignedInt(current.data[position++]) : -1;
    }

    @Override
    public void close() throws IOException {
        closed = true;
        worker.interrupt();
        try {
            worker.join();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("Interrupted while waiting for the CATMIR reader thread");
        }
    }
}
