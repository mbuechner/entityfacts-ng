/*
 * SPDX-License-Identifier: Apache-2.0
 * Project contact: Michael Büchner, Deutsche Digitale Bibliothek (https://github.com/mbuechner)
 * Project development assisted by OpenAI Codex (GPT-6).
 */
package io.github.mbuechner.entityfacts.ng.index;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.regex.Pattern;

import io.github.mbuechner.entityfacts.ng.dump.DumpWriter;
import io.github.mbuechner.entityfacts.ng.io.FileLocations;
import io.github.mbuechner.entityfacts.ng.io.GzipInputStream;
import io.github.mbuechner.entityfacts.ng.mapping.DocumentUris;
import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.core.ObjectReadContext;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.json.JsonFactory;

/** Streams already enriched Entity Facts objects into an index without reserializing their payloads. */
public final class NdjsonIndexer {
    private static final JsonFactory JSON = JsonFactory.builder().build();
    private static final JsonFactory STRICT_JSON = JsonFactory.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build();
    private static final Pattern ENTITY_URI = Pattern.compile("https?://d-nb\\.info/gnd/([A-Za-z0-9-]+)");
    private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z0-9-]+");
    // Older dumps may use either scheme and carry only a relative context or no context at all.
    private static final String LEGACY_HTTP = DocumentUris.DEFAULT.base().replaceFirst("^https:", "http:");
    private final String configuredBase;
    private String validatedContext;

    private NdjsonIndexer(DocumentUris documents) {
        configuredBase = documents.base();
    }

    /**
     * Indexes a local UTF-8 dump in file order. The value is the exact line without its line terminator.
     * A suffix of {@code .gz} selects gzip, including verification of its trailer when read to EOF.
     * @param input NDJSON dump as produced by the JSON-LD export
     * @param sink destination accepting bare GND identifiers and their JSON-LD values
     * @param options ID selection and maximum number of matching records
     * @param counts progress counters for this run
     * @throws IOException if a line lacks a usable identifier, or the input or destination fails
     * @throws InterruptedException if index construction is interrupted
     */
    public static void write(Path input, DumpWriter.JsonRecordSink sink, DumpWriter.Settings options,
                             DumpWriter.Counts counts) throws IOException, InterruptedException {
        try (var file = Files.newInputStream(FileLocations.physical(input));
             var data = input.toString().toLowerCase(Locale.ROOT).endsWith(".gz") ? new GzipInputStream(file) : file) {
            var lines = new Lines(data);
            var indexer = new NdjsonIndexer(options.documents());
            while (true) {
                if (Thread.currentThread().isInterrupted()) throw new InterruptedException("Indexing interrupted");
                if (counts.written() >= options.limit()) break;
                long number = counts.read() + 1;
                String line;
                String id;
                try {
                    line = lines.next();
                    if (line == null) break;
                    counts.recordRead();
                    id = indexer.gndId(line, options.strictJsonValidation());
                } catch (IOException | JacksonException e) {
                    throw new IOException("NDJSON line " + number + ": " + e.getMessage(), e);
                }
                if (!options.ids().isEmpty() && !options.ids().contains(id)) continue;
                sink.put(id, line);
                counts.recordWritten();
            }
        }
    }

    /**
     * Frames bytes before decoding so malformed UTF-8 in the next line neither changes this
     * line's error location nor invalidates an already complete selection. Only a record
     * spanning several reads needs a separate assembly buffer.
     */
    private static final class Lines {
        // The UTF-8 bytes, decoded text and Sparkey value can coexist during indexing.
        private static final long MAX_LINE_BYTES = Math.min(Integer.MAX_VALUE - 8L, Runtime.getRuntime().maxMemory() / 8);
        private final InputStream input;
        private final byte[] buffer = new byte[64 * 1024];
        private final CharsetDecoder utf8 = StandardCharsets.UTF_8.newDecoder();
        private int cursor;
        private int end;

        private Lines(InputStream input) {
            this.input = input;
        }

        private String next() throws IOException {
            ByteArrayOutputStream fragments = null;
            boolean objectStarted = false;
            boolean carriageReturn = false;
            while (true) {
                if (cursor >= end) {
                    end = input.read(buffer);
                    cursor = 0;
                    if (end < 0) {
                        if (carriageReturn) throw new IOException("Expected LF after CR at the end of the file");
                        return fragments == null ? null : decode(fragments.toByteArray(), 0, fragments.size());
                    }
                }
                int start = cursor;
                while (cursor < end && buffer[cursor] != '\n') {
                    byte value = buffer[cursor++];
                    if (carriageReturn) throw new IOException("Expected LF after CR");
                    carriageReturn = value == '\r';
                    if (!objectStarted && value != ' ' && value != '\t') {
                        // PICA may span gigabytes without a newline. Detect a wrong input immediately.
                        if (value != '{') throw new IOException("Expected a JSON object");
                        objectStarted = true;
                    }
                }
                int length = cursor - start;
                long payloadBytes = (fragments == null ? 0L : fragments.size()) + length - (carriageReturn ? 1 : 0);
                if (payloadBytes > MAX_LINE_BYTES) {
                    throw new IOException("JSON-LD record exceeds the " + MAX_LINE_BYTES + "-byte limit for this JVM heap");
                }
                if (cursor < end) {
                    cursor++;
                    if (fragments == null) return decode(buffer, start, length);
                    fragments.write(buffer, start, length);
                    return decode(fragments.toByteArray(), 0, fragments.size());
                }
                if (fragments == null) fragments = new ByteArrayOutputStream(length);
                fragments.write(buffer, start, length);
            }
        }

        private String decode(byte[] bytes, int start, int length) throws IOException {
            if (length > 0 && bytes[start + length - 1] == '\r') length--;
            return utf8.decode(ByteBuffer.wrap(bytes, start, length)).toString();
        }
    }

    // The mapping derives describedBy.@id from PICA 007K $0, even on a redirect whose 003U
    // (the top-level @id) is absent. Nested IDs of related entities are never record keys.
    private String gndId(String line, boolean strictJsonValidation) throws IOException {
        JsonFactory factory = strictJsonValidation ? STRICT_JSON : JSON;
        try (var parser = factory.createParser(ObjectReadContext.empty(), line)) {
            if (parser.nextToken() != JsonToken.START_OBJECT) throw new IOException("Expected a JSON object");
            String entity = null;
            String documentUri = null;
            String context = null;
            boolean sawDescribedBy = false;
            String field;
            while ((field = parser.nextName()) != null) {
                parser.nextToken();
                switch (field) {
                    case "@id" -> {
                        var uri = ENTITY_URI.matcher(readUniqueUri(parser, entity, "@id"));
                        if (!uri.matches()) throw new IOException("Invalid identifier URI in @id");
                        entity = uri.group(1);
                    }
                    case "@context" -> {
                        if (parser.currentToken() == JsonToken.VALUE_STRING) context = parser.getString();
                        else parser.skipChildren();
                    }
                    case "describedBy" -> {
                        if (sawDescribedBy) throw new IOException("Duplicate field: describedBy");
                        sawDescribedBy = true;
                        documentUri = documentUri(parser);
                    }
                    default -> parser.skipChildren();
                }
            }
            if (parser.currentToken() != JsonToken.END_OBJECT) throw new IOException("Incomplete JSON object");
            if (parser.nextToken() != null) throw new IOException("More than one JSON value on the same line");
            String document = documentUri == null ? null : documentId(documentUri, context);
            if (document == null && entity == null) throw new IOException("Missing GND ID in describedBy.@id or @id");
            if (document != null && entity != null && !document.equals(entity)) {
                throw new IOException("Conflicting GND IDs in describedBy.@id and @id");
            }
            return document != null ? document : entity;
        }
    }

    private static String documentUri(JsonParser parser) throws IOException {
        if (parser.currentToken() != JsonToken.START_OBJECT) throw new IOException("Expected an object in describedBy");
        String id = null;
        String field;
        while ((field = parser.nextName()) != null) {
            parser.nextToken();
            if ("@id".equals(field)) id = readUniqueUri(parser, id, "describedBy.@id");
            else parser.skipChildren();
        }
        return id;
    }

    private static String readUniqueUri(JsonParser parser, String previous, String field) throws IOException {
        if (previous != null) throw new IOException("Duplicate field: " + field);
        if (parser.currentToken() == JsonToken.VALUE_STRING) return parser.getString();
        throw new IOException("Invalid identifier URI in " + field);
    }

    private String documentId(String document, String context) throws IOException {
        int start = document.lastIndexOf('/') + 1;
        if (IDENTIFIER.matcher(document).region(start, document.length()).matches()
                && (hasBase(document, start, configuredBase) || hasBase(document, start, DocumentUris.DEFAULT.base())
                || hasBase(document, start, LEGACY_HTTP) || matchesContext(document, start, context))) {
            return document.substring(start);
        }
        throw new IOException("Invalid identifier URI in describedBy.@id");
    }

    private static boolean hasBase(String document, int length, String base) {
        return length == base.length() && document.startsWith(base);
    }

    // A separate indexing job can discover the export's base from the absolute context, even
    // on a redirect with no top-level @id. Validate a repeated namespace only once per dump.
    private boolean matchesContext(String document, int length, String context) {
        if (context == null || context.length() != length + DocumentUris.CONTEXT_PATH.length()
                || !context.startsWith(DocumentUris.CONTEXT_PATH, length) || !context.regionMatches(0, document, 0, length)) {
            return false;
        }
        if (!context.equals(validatedContext)) {
            try {
                if (!new DocumentUris(document.substring(0, length)).context().equals(context)) return false;
            } catch (IllegalArgumentException e) {
                return false;
            }
            validatedContext = context;
        }
        return true;
    }
}
