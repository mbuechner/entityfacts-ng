/*
 * SPDX-License-Identifier: Apache-2.0
 * Project contact: Michael Büchner, Deutsche Digitale Bibliothek (https://github.com/mbuechner)
 * Project development assisted by OpenAI Codex (GPT-6).
 */
package io.github.mbuechner.entityfacts.ng.cli;

import java.util.Locale;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import io.github.mbuechner.entityfacts.ng.dump.DumpWriter;
import io.github.mbuechner.entityfacts.ng.enrichment.EnrichmentStatistics;
import io.github.mbuechner.entityfacts.ng.pica.Catmir;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Reports progress independently of the export thread, including while a backend is waiting. */
final class DumpProgress implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(DumpProgress.class);

    /** Input and output record counts for the running job. */
    final DumpWriter.Counts output = new DumpWriter.Counts();
    /** Counters shared by the online enrichment clients for this run. */
    final EnrichmentStatistics enrichment = new EnrichmentStatistics();
    /** HTTP entity body bytes, counted before any gzip decompression. */
    final Catmir.Transfer transfer = new Catmir.Transfer();

    private final DumpOptions options;
    private final long started;
    private final ScheduledExecutorService timer;
    private boolean closed;
    private boolean cacheOpened;
    private long sampledAt;
    private long sampledRead;
    private long sampledWritten;
    private long sampledBytes;

    /**
     * Starts periodic reports using a daemon thread when the configured interval is positive.
     * @param options effective settings for the run
     * @param started monotonic start time of this invocation, from {@link System#nanoTime()}
     */
    DumpProgress(DumpOptions options, long started) {
        this.options = options;
        this.started = started;
        sampledAt = started;
        int interval = options.progressIntervalSeconds();
        if (interval > 0) {
            timer = Executors.newSingleThreadScheduledExecutor(
                    Thread.ofPlatform().daemon().name("entityfacts-dump-progress").factory());
            timer.scheduleWithFixedDelay(this::report, interval, interval, TimeUnit.SECONDS);
        } else {
            timer = null;
        }
    }

    /** Marks the cache active after its connection has been opened successfully. */
    synchronized void cacheOpened() {
        cacheOpened = true;
    }

    private synchronized void report() {
        if (!closed) snapshot("Dump progress");
    }

    /** Writes the success summary after stdout is checked or the destination file is published. */
    synchronized void complete() {
        finish("Dump complete");
    }

    /** Stops the timer and reports partial counters if the run has not completed successfully. */
    @Override
    public synchronized void close() {
        finish("Dump stopped");
    }

    private void finish(String label) {
        if (closed) return;
        closed = true;
        if (timer != null) timer.shutdown();
        snapshot(label);
    }

    private void snapshot(String label) {
        long written = output.written();
        long now = System.nanoTime();
        double seconds = (now - started) / 1e9;
        if (options.catmirUrl() != null) {
            reportDownload(label, now, seconds, written);
            return;
        }
        double rate = seconds > 0 ? written / seconds : 0;
        if (options.export().format() == DumpWriter.Format.SPARKEY) {
            LOG.info(String.format(Locale.ROOT, "%s | Written %d | NDJSON %d read | %.1f s | %.1f records/s",
                    label, written, output.read(), seconds, rate));
            return;
        }
        var stats = enrichment.snapshot();
        String sqlite = "off";
        if (cacheOpened) {
            sqlite = String.format(Locale.ROOT, "active (%d hits, %d negative hits, %d misses)",
                    stats.cacheHits(), stats.cacheNegativeHits(), stats.cacheMisses());
        } else if (options.usesExternalEnrichment() && options.cache().path() != null) {
            sqlite = "not opened";
        }
        LOG.info(String.format(Locale.ROOT, "%s | Written %d | PICA %d read | MySQL %d rows (%d queries)"
                        + " | Wikimedia %d HTTP requests (%d retries, %d failed, %d failed batches)"
                        + " | Commons metadata %d found, %d missing | SQLite %s | %.1f s | %.1f records/s",
                label, written, output.read(), stats.mysqlRows(), stats.mysqlQueries(), stats.commonsAttempts(),
                stats.commonsRetries(), stats.commonsFailedAttempts(), stats.commonsFailedBatches(),
                stats.metadataFound(), stats.metadataMissing(), sqlite, seconds, rate));
    }

    private void reportDownload(String label, long now, double elapsed, long written) {
        long read = output.read();
        long bytes = transfer.bytesRead();
        // Periodic reports show the latest interval. The final report covers the whole run,
        // including waiting for the response and finishing the output file.
        double span = closed ? elapsed : (now - sampledAt) / 1e9;
        double perSecond = span > 0 ? 1 / span : 0;
        long input = closed ? read : read - sampledRead;
        long outputCount = closed ? written : written - sampledWritten;
        long received = closed ? bytes : bytes - sampledBytes;
        LOG.info(String.format(Locale.ROOT, "%s | Written %d | PICA %d read | CATMIR %s (%d HTTP bytes)"
                        + " | %s: %.1f PICA/s, %.1f written/s, %.2f MiB/s | %.1f s",
                label, written, read, transfer.encoding(), bytes, closed ? "average" : "interval",
                input * perSecond, outputCount * perSecond, received * perSecond / (1024 * 1024), elapsed));
        sampledAt = now;
        sampledRead = read;
        sampledWritten = written;
        sampledBytes = bytes;
    }
}
