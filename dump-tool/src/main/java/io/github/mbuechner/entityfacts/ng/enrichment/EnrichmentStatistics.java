/*
 * SPDX-License-Identifier: Apache-2.0
 * Project contact: Michael Büchner, Deutsche Digitale Bibliothek (https://github.com/mbuechner)
 * Project development assisted by OpenAI Codex (GPT-6).
 */
package io.github.mbuechner.entityfacts.ng.enrichment;

/**
 * Counters shared by the database and Commons adapters of a single export. A progress
 * reporter may take a consistent snapshot while a backend call is in progress.
 */
public final class EnrichmentStatistics {
    private long mysqlQueries;
    private long mysqlRows;
    private long commonsAttempts;
    private long commonsRetries;
    private long commonsFailedAttempts;
    private long commonsFailedBatches;
    private long cacheHits;
    private long cacheNegativeHits;
    private long cacheMisses;
    private long metadataFound;
    private long metadataMissing;

    /** Starts a new run with zero counts. */
    public EnrichmentStatistics() {}

    /**
     * Backend activity up to a single point in time. Title counts are distinct within
     * each lookup batch. Later lookups of the same title contribute their own counts.
     * @param mysqlQueries successfully completed nonempty database queries
     * @param mysqlRows rows returned by those queries
     * @param commonsAttempts HTTP attempts started, including retries
     * @param commonsRetries additional HTTP attempts started after a failed attempt
     * @param commonsFailedAttempts attempts ending in transport, HTTP, protocol or API failure
     * @param commonsFailedBatches title groups that ultimately failed
     * @param cacheHits titles served by a fresh positive SQLite entry
     * @param cacheNegativeHits titles served by a fresh confirmed absence in SQLite
     * @param cacheMisses titles needing a request after consulting an enabled cache
     * @param metadataFound requested titles with metadata at the end of a successful lookup batch
     * @param metadataMissing requested titles without metadata at the end of a successful lookup batch
     */
    public record Snapshot(long mysqlQueries, long mysqlRows, long commonsAttempts, long commonsRetries,
                           long commonsFailedAttempts, long commonsFailedBatches, long cacheHits,
                           long cacheNegativeHits, long cacheMisses, long metadataFound, long metadataMissing) {}

    /**
     * Reads all backend counters together.
     * @return counts from this run only
     */
    public synchronized Snapshot snapshot() {
        return new Snapshot(mysqlQueries, mysqlRows, commonsAttempts, commonsRetries, commonsFailedAttempts,
                commonsFailedBatches, cacheHits, cacheNegativeHits, cacheMisses, metadataFound, metadataMissing);
    }

    /**
     * Records one completed MySQL batch query.
     * @param rows number of rows returned, including zero
     */
    synchronized void mysqlQueryCompleted(int rows) {
        mysqlQueries++;
        mysqlRows += rows;
    }

    /**
     * Records an outgoing HTTP attempt when the rate-limit wait has finished.
     * @param retry whether this is an additional attempt for the same title group
     */
    synchronized void commonsAttemptStarted(boolean retry) {
        commonsAttempts++;
        if (retry) commonsRetries++;
    }

    /**
     * Records an unsuccessful HTTP attempt, including unusable API responses.
     * @param terminal whether this failure also ends the title group
     */
    synchronized void commonsAttemptFailed(boolean terminal) {
        commonsFailedAttempts++;
        if (terminal) commonsFailedBatches++;
    }

    /**
     * Separates fresh positive and negative entries from titles that need a refresh.
     * @param hits fresh positive entries
     * @param negativeHits fresh confirmed absences
     * @param misses absent, invalid or expired entries
     */
    synchronized void cacheRead(int hits, int negativeHits, int misses) {
        cacheHits += hits;
        cacheNegativeHits += negativeHits;
        cacheMisses += misses;
    }

    /**
     * Counts titles after combining cached and remote answers, including usable stale metadata.
     * @param found requested titles with metadata
     * @param missing requested titles without usable metadata
     */
    synchronized void metadataResolved(int found, int missing) {
        metadataFound += found;
        metadataMissing += missing;
    }
}
