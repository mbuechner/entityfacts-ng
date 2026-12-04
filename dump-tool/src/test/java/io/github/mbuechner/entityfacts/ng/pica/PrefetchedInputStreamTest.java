/*
 * SPDX-License-Identifier: Apache-2.0
 * Project contact: Michael Büchner, Deutsche Digitale Bibliothek (https://github.com/mbuechner)
 * Project development assisted by OpenAI Codex (GPT-6).
 */
package io.github.mbuechner.entityfacts.ng.pica;

import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.util.Arrays;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Checks that the reader returns prefetched blocks in order and unblocks both threads on
 * closure, interruption or source failure.
 */
class PrefetchedInputStreamTest {
    @Test
    void boundsReadAheadAndRecyclesBlocksInSourceOrder() throws Exception {
        var firstFour = new CountDownLatch(4);
        var fifth = new CountDownLatch(1);
        InputStream source = new InputStream() {
            private int block;

            @Override
            public int read(byte[] b, int off, int len) {
                if (block == 8) return -1;
                Arrays.fill(b, off, off + len, (byte) ++block);
                firstFour.countDown();
                if (block == 5) fifth.countDown();
                return len;
            }

            @Override
            public int read() {
                throw new AssertionError("bulk reads expected");
            }
        };
        try (var stream = new PrefetchedInputStream(source)) {
            assertTrue(firstFour.await(3, TimeUnit.SECONDS));
            assertFalse(fifth.await(100, TimeUnit.MILLISECONDS));
            var actual = stream.readAllBytes();
            var expected = new byte[8 * 64 * 1024];
            for (int i = 0; i < expected.length; i++) expected[i] = (byte) (1 + i / (64 * 1024));
            assertArrayEquals(expected, actual);
            assertEquals(-1, stream.read());
        }
    }

    @Test
    void deliversQueuedBytesBeforeAnUpstreamFailureAndClosesTheSource() throws Exception {
        var closed = new AtomicBoolean();
        var expected = new IOException("upstream failure");
        var source = new InputStream() {
            private boolean sent;

            @Override
            public int read(byte[] b, int off, int len) throws IOException {
                if (sent) throw expected;
                sent = true;
                b[off] = 123;
                return 1;
            }

            @Override
            public int read() {
                throw new AssertionError("bulk reads expected");
            }

            @Override
            public void close() {
                closed.set(true);
            }
        };
        try (var stream = new PrefetchedInputStream(source)) {
            assertEquals(123, stream.read());
            assertSame(expected, assertThrows(IOException.class, stream::read));
        }
        assertTrue(closed.get());
    }

    @Test
    void interruptingAWaitingConsumerCancelsTheProducerAndPreservesInterruptStatus() throws Exception {
        var receiving = new CountDownLatch(1);
        var released = new CountDownLatch(1);
        var source = new InputStream() {
            @Override
            public int read() throws IOException {
                receiving.countDown();
                try {
                    released.await();
                    return -1;
                } catch (InterruptedException stopped) {
                    throw new InterruptedIOException();
                }
            }

            @Override
            public void close() {
                released.countDown();
            }
        };
        var result = new CompletableFuture<Boolean>();
        var consumer = Thread.ofVirtual().start(() -> {
            try (var stream = new PrefetchedInputStream(source)) {
                stream.read();
                result.complete(false);
            } catch (InterruptedIOException expected) {
                result.complete(Thread.currentThread().isInterrupted());
            } catch (Throwable unexpected) {
                result.completeExceptionally(unexpected);
            }
        });
        try {
            assertTrue(receiving.await(3, TimeUnit.SECONDS));
            consumer.interrupt();
            assertTrue(result.get(3, TimeUnit.SECONDS));
            assertTrue(released.await(3, TimeUnit.SECONDS));
        } finally {
            released.countDown();
            consumer.interrupt();
        }
    }
}
