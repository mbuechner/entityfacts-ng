/*
 * SPDX-License-Identifier: Apache-2.0
 * Project contact: Michael Büchner, Deutsche Digitale Bibliothek (https://github.com/mbuechner)
 * Project development assisted by OpenAI Codex (GPT-6).
 */
package io.github.mbuechner.entityfacts.ng.dump;

import java.io.IOException;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import io.github.mbuechner.entityfacts.ng.enrichment.BatchEnrichment;
import io.github.mbuechner.entityfacts.ng.pica.PicaSource;
import org.junit.jupiter.api.Test;

import static io.github.mbuechner.entityfacts.ng.testing.DumpFixtures.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Coordinates a blocked lookup with a streaming writer to check batch ordering, bounded
 * read-ahead and cancellation after a sink failure.
 */
class DumpWriterLookaheadTest {
    @Test
    void boundsLookaheadToOneSelectedBatchAndStopsAtLimit() throws Exception {
        var input = List.of(EXCLUDED, record(PERSON), record(EVENT), record(PLACE),
                record(FAMILY), record(PERSON)).iterator();
        var counts = new DumpWriter.Counts();
        PicaSource source = () -> {
            // The fifth raw input starts the third selected batch.
            if (counts.read() == 4) assertTrue(counts.written() >= 1, "read beyond the next batch");
            return input.next();
        };
        var settings = new DumpWriter.Settings(DumpWriter.Format.NDJSON, "de", 3, Set.of(PERSON, PLACE, FAMILY), 1);
        var lookups = new ArrayList<List<String>>();
        var enrichment = new BatchEnrichment(ids -> {
            lookups.add(List.copyOf(ids));
            return List.of();
        }, images -> Map.of());
        var output = new ArrayList<String>();

        DumpWriter.writeJsonRecords(source, (id, json) -> output.add(id), settings, enrichment, counts);

        assertEquals(List.of(PERSON, PLACE, FAMILY), output);
        assertEquals(List.of(List.of(PERSON), List.of(PLACE), List.of(FAMILY)), lookups);
        assertEquals(5, counts.read());
        assertEquals(3, counts.written());
        assertEquals(record(PERSON), input.next());
    }

    @Test
    void readsEofOnlyOnceWhileEnrichingTheFinalPartialBatch() throws Exception {
        var input = Arrays.asList(record(PERSON), record(PLACE), record(FAMILY), null).iterator();
        var batches = new ArrayList<List<String>>();
        var enrichment = new BatchEnrichment(ids -> {
            batches.add(List.copyOf(ids));
            return List.of();
        }, images -> Map.of());
        var settings = new DumpWriter.Settings(DumpWriter.Format.NDJSON, "de", Long.MAX_VALUE, Set.of(), 2);
        var accepted = new ArrayList<String>();

        // The iterator returns null for EOF. Any read past it fails the test.
        DumpWriter.writeJsonRecords(input::next, (id, json) -> accepted.add(id), settings, enrichment, new DumpWriter.Counts());

        assertEquals(List.of(List.of(PERSON, PLACE), List.of(FAMILY)), batches);
        assertEquals(List.of(PERSON, PLACE, FAMILY), accepted);
    }

    @Test
    void propagatesLookupFailureAfterWritingThePrecedingBatch() throws Exception {
        var failure = new SQLException("second batch failed", "42000");
        var enrichment = new BatchEnrichment(ids -> {
            if (ids.contains(PLACE)) throw failure;
            return List.of();
        }, images -> Map.of());
        var input = List.of(record(PERSON), record(PLACE)).iterator();
        var settings = new DumpWriter.Settings(DumpWriter.Format.NDJSON, "de", 2, Set.of(), 1);
        var counts = new DumpWriter.Counts();
        var accepted = new ArrayList<String>();

        assertSame(failure, assertThrows(SQLException.class, () -> DumpWriter.writeJsonRecords(input::next,
                (key, json) -> accepted.add(key), settings, enrichment, counts)));

        assertEquals(List.of(PERSON), accepted);
        assertEquals(1, counts.written());
    }

    @Test
    void emitsTheReadyBatchWhileTheNextInputRecordIsStillUnavailable() throws Exception {
        var firstWritten = new CountDownLatch(1);
        var first = new AtomicBoolean(true);
        PicaSource source = () -> {
            if (first.getAndSet(false)) return record(PERSON);
            try {
                if (!firstWritten.await(5, TimeUnit.SECONDS)) throw new IOException("ready batch was not written");
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
                throw new IOException(stopped);
            }
            return null;
        };
        var settings = new DumpWriter.Settings(DumpWriter.Format.NDJSON, "de", 2, Set.of(), 1);
        var counts = new DumpWriter.Counts();
        DumpWriter.writeJsonRecords(source, (id, json) -> firstWritten.countDown(), settings,
                new BatchEnrichment(ids -> List.of(), images -> Map.of()), counts);
        assertEquals(1, counts.written());
    }

    @Test
    void cancelsTheNextLookupWhenTheCurrentSinkFails() throws Exception {
        var secondLookupStarted = new CountDownLatch(1);
        var releaseLookup = new CountDownLatch(1);
        var cleanupStarted = new CountDownLatch(1);
        var releaseCleanup = new CountDownLatch(1);
        var image = new BatchEnrichment.Link(PLACE, 205, "https://example.org/image", null, null, null, null);
        var enrichment = new BatchEnrichment(ids -> ids.contains(PLACE) ? List.of(image) : List.of(), images -> {
            secondLookupStarted.countDown();
            try {
                assertTrue(releaseLookup.await(10, TimeUnit.SECONDS), "lookup was not cancelled");
            } catch (InterruptedException stopped) {
                cleanupStarted.countDown();
                releaseCleanup.await();
                throw stopped;
            }
            return Map.of();
        });
        var input = List.of(record(PERSON), record(PLACE)).iterator();
        var settings = new DumpWriter.Settings(DumpWriter.Format.NDJSON, "de", 2, Set.of(), 1);
        var counts = new DumpWriter.Counts();
        var failure = new IOException("sink failed");
        var write = new FutureTask<Void>(() -> {
            DumpWriter.writeJsonRecords(input::next, (id, json) -> {
                assertEquals(PERSON, id);
                awaitLookup(secondLookupStarted);
                throw failure;
            }, settings, enrichment, counts);
            return null;
        });
        var writer = Thread.ofPlatform().daemon().start(write);
        try {
            assertTrue(cleanupStarted.await(10, TimeUnit.SECONDS), "lookup was not interrupted");
            assertThrows(TimeoutException.class, () -> write.get(100, TimeUnit.MILLISECONDS));
            releaseCleanup.countDown();
            var thrown = assertThrows(ExecutionException.class, () -> write.get(10, TimeUnit.SECONDS));
            assertSame(failure, thrown.getCause());
            assertEquals(0, counts.written());
        } finally {
            releaseLookup.countDown();
            releaseCleanup.countDown();
            assertTrue(writer.join(Duration.ofSeconds(10)), "writer did not terminate after worker cleanup");
        }
    }

    @Test
    void reportsSinkFailureEvenWhenPendingLookupIgnoresInterrupts() throws Exception {
        var lookupStarted = new CountDownLatch(1);
        var releaseLookup = new Semaphore(0);
        var enrichment = new BatchEnrichment(ids -> {
            if (ids.contains(PLACE)) {
                lookupStarted.countDown();
                releaseLookup.acquireUninterruptibly();
            }
            return List.of();
        }, images -> Map.of());
        var input = List.of(record(PERSON), record(PLACE)).iterator();
        var settings = new DumpWriter.Settings(DumpWriter.Format.NDJSON, "de", 2, Set.of(), 1);
        var failure = new IOException("sink failed");
        var write = new FutureTask<Void>(() -> {
            DumpWriter.writeJsonRecords(input::next, (id, json) -> {
                awaitLookup(lookupStarted);
                throw failure;
            }, settings, enrichment, new DumpWriter.Counts());
            return null;
        });
        var writer = Thread.ofPlatform().daemon().start(write);
        try {
            var thrown = assertThrows(ExecutionException.class, () -> write.get(15, TimeUnit.SECONDS));
            assertSame(failure, thrown.getCause());
        } finally {
            releaseLookup.release();
            assertTrue(writer.join(Duration.ofSeconds(10)), "writer did not terminate after releasing lookup");
        }
    }

    @Test
    void stalledInputRemainsOwnedByTheCallerAndCannotStartALookupAfterCancellation() throws Exception {
        var started = new CountDownLatch(1);
        var closed = new Semaphore(0);
        var reader = new AtomicReference<Thread>();
        var seen = new ArrayList<List<String>>();
        var enrichment = new BatchEnrichment(ids -> {
            seen.add(List.copyOf(ids));
            return List.of();
        }, images -> Map.of());
        var settings = new DumpWriter.Settings(DumpWriter.Format.NDJSON, "de", 2, Set.of(), 1);
        var counts = new DumpWriter.Counts();
        var failure = new IOException("sink failed");
        try (PicaSource source = new PicaSource() {
            boolean first = true;
            public String next() throws IOException {
                if (first) {
                    first = false;
                    return record(PERSON);
                }
                reader.set(Thread.currentThread());
                started.countDown();
                closed.acquireUninterruptibly();
                Thread.interrupted(); // Simulate an input that consumes the interruption.
                return record(PLACE);
            }
            public void close() {
                closed.release();
            }
        }) {
            assertTimeoutPreemptively(Duration.ofSeconds(10), () ->
                    assertSame(failure, assertThrows(IOException.class, () -> DumpWriter.writeJsonRecords(source, (id, json) -> {
                        awaitLookup(started);
                        throw failure;
                    }, settings, enrichment, counts))));
            assertTrue(reader.get().isAlive(), "only the caller closes this source");
        }
        assertTrue(reader.get().join(Duration.ofSeconds(10)), "worker did not terminate after input closed");
        assertEquals(1, counts.read());
        assertEquals(List.of(List.of(PERSON)), seen);
    }

    private static void awaitLookup(CountDownLatch started) throws IOException {
        try {
            assertTrue(started.await(10, TimeUnit.SECONDS), "lookup must overlap this write");
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            throw new IOException(stopped);
        }
    }
}
