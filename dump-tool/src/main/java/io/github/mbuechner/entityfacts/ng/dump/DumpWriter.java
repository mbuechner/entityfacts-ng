/*
 * SPDX-License-Identifier: Apache-2.0
 * Project contact: Michael Büchner, Deutsche Digitale Bibliothek (https://github.com/mbuechner)
 * Project development assisted by OpenAI Codex (GPT-6).
 */
package io.github.mbuechner.entityfacts.ng.dump;

import java.io.IOException;
import java.io.Writer;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import io.github.mbuechner.entityfacts.ng.enrichment.BatchEnrichment;
import io.github.mbuechner.entityfacts.ng.mapping.DocumentUris;
import io.github.mbuechner.entityfacts.ng.mapping.RecordTransformer;
import io.github.mbuechner.entityfacts.ng.pica.PicaRecord;
import io.github.mbuechner.entityfacts.ng.pica.PicaSource;
import io.github.mbuechner.entityfacts.ng.pica.RecordDecoder;
import org.metafacture.framework.StreamReceiver;
import org.metafacture.metamorph.MetamorphException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.JacksonException;
import tools.jackson.core.exc.StreamWriteException;

/**
 * Selects PICA records in input order and writes the requested serialization. Raw exports are
 * emitted as soon as a record matches. JSON exports look up links and images for one bounded
 * batch while replaying the previous batch through the mapping in input order.
 */
public final class DumpWriter {
    private static final Logger LOG = LoggerFactory.getLogger(DumpWriter.class);
    private static final int MAX_BATCH_CHARS = 1024 * 1024;

    private DumpWriter() {}

    /** Serializations supported by the dump writer. */
    public enum Format {
        /** One JSON-LD object per line. */
        NDJSON,
        /** A single JSON array containing all selected objects. */
        ARRAY,
        /** Raw PICA records separated by the local dump terminator (0x1D). */
        PICA,
        /** A Sparkey store mapping GND IDs to individual JSON-LD objects. */
        SPARKEY
    }

    /** Receives one mapped record at a time, in source order. */
    @FunctionalInterface
    public interface JsonRecordSink {
        /**
         * Accepts a single JSON-LD object before any array or line framing is added.
         * @param gndId GND identifier from PICA 007K $0, such as {@code 4005728-8}
         * @param jsonLd the mapped and enriched JSON-LD object
         * @throws IOException if the destination cannot accept this record
         */
        void put(String gndId, String jsonLd) throws IOException;
    }

    /**
     * Selection and mapping options shared by file and network inputs.
     *
     * @param format output serialization
     * @param language language passed to the mapping rules
     * @param limit maximum matching records to emit, including repeated IDs; -1 selects all records
     * @param ids accepted GND IDs from 007K $0; an empty set selects all IDs
     * @param batchSize maximum selected records in one enrichment lookup
     * @param strictJsonValidation whether every JSON object must have unique property names
     * @param documents public namespace for generated document URLs
     * @param excludedPicaStatuses exact status codes excluded from raw PICA output
     */
    public record Settings(Format format, String language, long limit, Set<String> ids, int batchSize,
                           boolean strictJsonValidation, DocumentUris documents, Set<String> excludedPicaStatuses) {
        /**
         * Selects records and output format with strict JSON validation.
         * @param format serialization format
         * @param language language used in mapping rules
         * @param limit maximum matching records to emit, or -1 for all records
         * @param ids GND IDs to include, or an empty set for all IDs
         * @param batchSize maximum selected records per enrichment lookup
         */
        public Settings(Format format, String language, long limit, Set<String> ids, int batchSize) {
            this(format, language, limit, ids, batchSize, true);
        }

        /**
         * Selects mapping and validation options for the published Entity Facts namespace.
         * @param format serialization format
         * @param language language used in mapping rules
         * @param limit maximum matching records to emit, or -1 for all records
         * @param ids GND IDs to include, or an empty set for all IDs
         * @param batchSize maximum selected records per enrichment lookup
         * @param strictJsonValidation whether each JSON object must have unique keys
         */
        public Settings(Format format, String language, long limit, Set<String> ids, int batchSize,
                        boolean strictJsonValidation) {
            this(format, language, limit, ids, batchSize, strictJsonValidation, DocumentUris.DEFAULT);
        }

        /** Uses the default GND exclusions for raw PICA output. */
        public Settings(Format format, String language, long limit, Set<String> ids, int batchSize,
                        boolean strictJsonValidation, DocumentUris documents) {
            this(format, language, limit, ids, batchSize, strictJsonValidation, documents,
                    Set.copyOf(RecordDecoder.DEFAULT_EXCLUDED_STATUSES));
        }

        /** Copies the filters so selection stays stable during a run. */
        public Settings {
            Objects.requireNonNull(format);
            Objects.requireNonNull(language);
            Objects.requireNonNull(documents);
            ids = Set.copyOf(ids);
            excludedPicaStatuses = Set.copyOf(excludedPicaStatuses);
            if (limit < -1) throw new IllegalArgumentException("NUM_RECORDS (--num-records) must be -1 or a nonnegative integer");
            if (limit == -1) limit = Long.MAX_VALUE;
            if (batchSize < 1 || batchSize > 65535) throw new IllegalArgumentException("--batch-size must be between 1 and 65535");
        }
    }

    /**
     * Progress of one export. The writer updates the counts while a reporter may sample
     * them from another thread, including while the writer waits on enrichment.
     */
    public static final class Counts {
        private volatile long read;
        private volatile long written;

        /** Starts an export with zero input and output records. */
        public Counts() {}

        /** Records one input record before selection or validation. */
        public void recordRead() {
            read++;
        }

        /** Records one logical record after the destination accepted it. */
        public void recordWritten() {
            written++;
        }

        /**
         * Counts each complete raw record returned by the source, including records later
         * rejected by the decoder or filters.
         * @return records received from the source
         */
        public long read() {
            return read;
        }

        /**
         * Returns the number of records handed to the supplied writer, including each record's
         * terminator for PICA and NDJSON. Repeated keys in a Sparkey export each count as
         * a record accepted by the sink. Publication of the completed dump belongs to the caller.
         * @return complete records handed to the writer
         */
        public long written() {
            return written;
        }
    }

    /**
     * Consumes the source until EOF or the selected-record limit. The limit also bounds the
     * final lookup. Each invocation owns its decoder and mappings; the caller owns the source,
     * output writer and enrichment resources.
     *
     * @param source sequential input positioned at the first record to consider
     * @param out destination for the selected format, which may contain a partial result on failure
     * @param options selection, output format and batch size
     * @param enrichment batch lookups used for JSON output
     * @throws IOException if a record cannot be read or decoded, an image lookup fails or writing fails
     * @throws SQLException if a link lookup fails
     * @throws InterruptedException if the run or a lookup is interrupted
     */
    public static void write(PicaSource source, Writer out, Settings options, BatchEnrichment enrichment)
            throws IOException, SQLException, InterruptedException {
        write(source, out, options, enrichment, new Counts());
    }

    /**
     * Writes an export and updates its live progress. After a failure the counts reflect the
     * work completed before the exception.
     * @param source sequential input
     * @param out destination for the selected format
     * @param options selection, output format and batch size
     * @param enrichment batch lookups used for JSON output
     * @param counts fresh counters for this writer invocation
     * @throws IOException if a record or image lookup cannot be read, decoded or written
     * @throws SQLException if a link lookup fails
     * @throws InterruptedException if processing is interrupted
     */
    public static void write(PicaSource source, Writer out, Settings options, BatchEnrichment enrichment, Counts counts)
            throws IOException, SQLException, InterruptedException {
        switch (options.format) {
            case PICA -> writePicaSelection(source, out, options, counts);
            case NDJSON -> writeJsonRecords(source, (id, json) -> {
                out.write(json);
                out.write('\n');
            }, options, enrichment, counts);
            case ARRAY -> {
                out.write('[');
                writeJsonRecords(source, (id, json) -> {
                    out.write(counts.written() == 0 ? "\n" : ",\n");
                    out.write(json);
                }, options, enrichment, counts);
                out.write(counts.written() == 0 ? "]\n" : "\n]\n");
            }
            case SPARKEY -> throw new IllegalArgumentException("Sparkey requires a completed NDJSON dump");
        }
    }

    /**
     * Maps and enriches a bounded batch at a time, streaming one object per selected GND record
     * to the destination. Repeated identifiers reach the destination in source order. The
     * written count increases only after the destination has accepted the record.
     * @param source sequential input positioned at the first record to consider
     * @param sink destination for the GND identifier and unframed JSON-LD object
     * @param options selection, JSON output format and batch size
     * @param enrichment batch lookups for the selected records
     * @param counts fresh counters for this writer invocation
     * @throws IOException if input, image lookup or output fails
     * @throws SQLException if a link lookup fails
     * @throws InterruptedException if processing is interrupted
     */
    public static void writeJsonRecords(PicaSource source, JsonRecordSink sink, Settings options,
                                        BatchEnrichment enrichment, Counts counts)
            throws IOException, SQLException, InterruptedException {
        if (options.format == Format.PICA) throw new IllegalArgumentException("JSON-LD output format required");
        var records = new SelectedRecords(source, options, counts);
        try (var transformer = new RecordTransformer(options.language, options.strictJsonValidation(), options.documents())) {
            var worker = Executors.newSingleThreadExecutor(
                    Thread.ofPlatform().daemon().name("entityfacts-enrichment").factory());
            try {
                var pending = worker.submit(() -> prepareBatch(records, enrichment));
                while (true) {
                    var current = awaitBatch(pending);
                    if (current.records().isEmpty()) break;
                    // A slow input or sparse selection can delay the next batch but not this write.
                    pending = worker.submit(() -> prepareBatch(records, enrichment));
                    writeBatch(current.records(), current.additions(), transformer, sink, counts);
                }
            } finally {
                records.cancelled = true;
                stopWorker(worker);
            }
        }
    }

    /**
     * Writes selected records in local PICA framing, stopping as soon as the requested number
     * of exportable records has been reached. The caller owns the source and writer.
     *
     * @param source sequential input
     * @param out writer for the local PICA selection
     * @param options filters and record limit for {@link Format#PICA}
     * @throws IllegalArgumentException if the format is not PICA
     * @throws IOException if a record cannot be read, decoded or written
     * @throws InterruptedException if processing is interrupted
     */
    public static void writePicaSelection(PicaSource source, Writer out, Settings options)
            throws IOException, InterruptedException {
        writePicaSelection(source, out, options, new Counts());
    }

    /**
     * Writes a local PICA selection while counting progress through the original input stream.
     * @param source sequential input
     * @param out writer for the local PICA selection
     * @param options filters and record limit for {@link Format#PICA}
     * @param counts fresh counters for this selection
     * @throws IllegalArgumentException if the format is not PICA
     * @throws IOException if a record cannot be read, decoded or written
     * @throws InterruptedException if processing is interrupted
     */
    public static void writePicaSelection(PicaSource source, Writer out, Settings options, Counts counts)
            throws IOException, InterruptedException {
        if (options.format != Format.PICA) throw new IllegalArgumentException("PICA output format required");
        var records = new SelectedRecords(source, options, counts);
        PicaRecord record;
        while ((record = records.next()) != null) {
            out.write(record.raw());
            out.write('\u001d');
            counts.recordWritten();
            checkInterrupted();
        }
    }

    /** Keeps physical input positions for diagnostics and counts only matching records toward the limit. */
    private static final class SelectedRecords {
        private final RecordDecoder decoder = new RecordDecoder();
        private final PicaSource source;
        private final Settings options;
        private final Counts counts;
        private long selected;
        private boolean eof;
        // A source can swallow interruption and return a final record after its owner closes it.
        private volatile boolean cancelled;

        private SelectedRecords(PicaSource source, Settings options, Counts counts) {
            this.source = source;
            this.options = options;
            this.counts = counts;
        }

        private List<PicaRecord> nextBatch() throws IOException, InterruptedException {
            var batch = new ArrayList<PicaRecord>();
            long chars = 0;
            while (batch.size() < options.batchSize && chars < MAX_BATCH_CHARS) {
                PicaRecord record = next();
                if (record == null) break;
                batch.add(record);
                chars += record.raw().length();
            }
            return batch;
        }

        private PicaRecord next() throws IOException, InterruptedException {
            while (!eof && selected < options.limit) {
                checkInterrupted();
                long recordNumber = counts.read + 1;
                PicaRecord record;
                try {
                    String raw = source.next();
                    if (cancelled) return null;
                    if (raw == null) {
                        eof = true;
                        return null;
                    }
                    counts.recordRead();
                    record = options.format == Format.PICA
                            ? decoder.decodeForSelection(raw, options.excludedPicaStatuses) : decoder.decode(raw);
                } catch (RuntimeException | IOException e) {
                    throw new IOException("PICA+ record " + recordNumber + ": " + e.getMessage(), e);
                }
                if (record.excludedByStatus() || !record.supported()) continue;
                String id = record.gndId();
                boolean hasId = id != null && !id.isEmpty();
                if (options.format != Format.PICA && !hasId) continue;
                if (!options.ids.isEmpty() && (!hasId || !options.ids.contains(id))) continue;
                selected++;
                return record;
            }
            return null;
        }
    }

    /** One selected batch with the external metadata required to emit it in source order. */
    private record PreparedBatch(List<PicaRecord> records, Map<String, Consumer<StreamReceiver>> additions) {}

    private static PreparedBatch prepareBatch(SelectedRecords records, BatchEnrichment enrichment)
            throws IOException, SQLException, InterruptedException {
        var batch = records.nextBatch();
        if (records.cancelled || batch.isEmpty()) return new PreparedBatch(List.of(), Map.of());
        var ids = batch.stream().map(PicaRecord::gndId).toList();
        checkInterrupted();
        var additions = enrichment.enrich(ids);
        checkInterrupted();
        return new PreparedBatch(batch, additions);
    }

    private static void stopWorker(ExecutorService worker) {
        worker.shutdownNow();
        try {
            // A stalled input or client may ignore interruption. The caller still owns and closes it.
            if (!worker.awaitTermination(1, TimeUnit.SECONDS)) {
                LOG.warn("The input or enrichment task did not stop after cancellation.");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private static PreparedBatch awaitBatch(Future<PreparedBatch> pending)
            throws IOException, SQLException, InterruptedException {
        try {
            return pending.get();
        } catch (ExecutionException failed) {
            Throwable cause = failed.getCause();
            if (cause instanceof IOException io) throw io;
            if (cause instanceof SQLException sql) throw sql;
            if (cause instanceof InterruptedException interrupted) throw interrupted;
            if (cause instanceof RuntimeException runtime) throw runtime;
            if (cause instanceof Error error) throw error;
            throw new IllegalStateException(cause);
        }
    }

    private static void writeBatch(List<PicaRecord> batch, Map<String, Consumer<StreamReceiver>> additions,
                                   RecordTransformer transformer, JsonRecordSink sink, Counts counts)
            throws IOException, InterruptedException {
        checkInterrupted();
        for (PicaRecord record : batch) {
            String json;
            try {
                json = transformer.transform(record, additions.getOrDefault(record.gndId(), receiver -> {}));
            } catch (JacksonException | MetamorphException e) {
                String detail = e instanceof StreamWriteException write && write.processor() != null
                        ? write.getOriginalMessage() + " at JSON Pointer " + write.processor().streamWriteContext().pathAsPointer()
                        : e.getMessage();
                throw new IOException("JSON-LD for GND ID " + record.gndId() + ": " + detail, e);
            }
            checkInterrupted();
            sink.put(record.gndId(), json);
            counts.recordWritten();
            checkInterrupted();
        }
    }

    private static void checkInterrupted() throws InterruptedException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException("Processing interrupted");
    }
}
