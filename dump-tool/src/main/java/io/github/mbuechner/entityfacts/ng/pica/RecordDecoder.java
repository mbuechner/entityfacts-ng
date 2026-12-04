/*
 * SPDX-License-Identifier: Apache-2.0
 * Project contact: Michael Büchner, Deutsche Digitale Bibliothek (https://github.com/mbuechner)
 * Project development assisted by OpenAI Codex (GPT-6).
 */
package io.github.mbuechner.entityfacts.ng.pica;

import java.util.List;

import org.metafacture.biblio.pica.DumpPicaDecoder;
import org.metafacture.framework.MissingIdException;
import org.metafacture.javaintegration.EventList;

/**
 * Adapts the Metafacture PICA+ decoder to the dump's per-record input and batch processing.
 * A dump reuses a decoder sequentially. Mapping needs a separate event list per record;
 * the raw selection only needs the type and GND identifier.
 */
public final class RecordDecoder {
    // A conventional raw export never needs the event parser.
    private DumpPicaDecoder decoder;

    /** Creates a decoder for a sequential series of PICA+ records. */
    public RecordDecoder() {}

    /**
     * Decodes the fields used for selection and retains the complete event sequence for the
     * mapping. Local dumps can spell field boundaries using printable markers; CATMIR
     * supplies native control characters. The raw export retains the original representation.
     * Metafacture requires the internal record identifier in {@code 003@ $0}. The dump's
     * GND-ID filter and enrichment lookups use {@code 007K $0}, which can be absent.
     *
     * @param raw one PICA+ record as supplied by {@link PicaSource#next()}
     * @return the decoded record, including its type prefix and optional GND identifier
     * @throws IllegalArgumentException if the record identifier is missing or the type is absent or too short
     */
    public PicaRecord decode(String raw) {
        return decode(raw, false);
    }

    /**
     * Reads only the metadata needed to select raw PICA for output. No mapping events are
     * retained. Conventional PICA fields can be read directly. Other field layouts use
     * the same Metafacture parser and validation as {@link #decode(String)}.
     * @param raw original record, preserved unchanged for raw output
     * @return the selection metadata and source text, with an empty event list
     * @throws IllegalArgumentException if the internal ID or a usable type is missing
     */
    public PicaRecord decodeForSelection(String raw) {
        return decode(raw, true);
    }

    private PicaRecord decode(String raw, boolean selectionOnly) {
        String normalized = raw.indexOf('\u001e') >= 0 ? raw
                : raw.replace("<uf/>", "\u001f").replace("<fe/>", "\u001e").replace("<se/>", "");
        if (selectionOnly) {
            PicaRecord selected = readSelection(raw, normalized);
            if (selected != null) return selected;
        }
        if (decoder == null) decoder = new DumpPicaDecoder();
        var sink = new EventList();
        try {
            decoder.process(normalized, sink);
        } catch (MissingIdException e) {
            throw new IllegalArgumentException("Missing PICA record identifier (003@ $0)", e);
        }

        String field = null;
        String type = null;
        String gndId = null;
        var events = sink.getEvents();
        for (var event : events) {
            switch (event.getType()) {
                case START_ENTITY -> field = event.getName();
                case END_ENTITY -> field = null;
                case LITERAL -> {
                    if ("0".equals(event.getName())) {
                        if ("002@".equals(field)) {
                            type = event.getValue();
                        } else if ("007K".equals(field)) {
                            gndId = event.getValue();
                        }
                    }
                }
                default -> { }
            }
        }
        if (type == null || type.length() < 2) {
            throw new IllegalArgumentException("Missing or short PICA record type (002@ $0)");
        }
        return new PicaRecord(raw, type.substring(0, 2), gndId, selectionOnly ? List.of() : events);
    }

    // Null delegates unusual serialization and missing/invalid mandatory fields to Metafacture.
    private static PicaRecord readSelection(String raw, String record) {
        if (record.indexOf('\n') >= 0 || record.indexOf('\u001d') >= 0) return null;
        boolean hasInternalId = false;
        String type = null;
        String gndId = null;
        int start = 0;
        while (start < record.length()) {
            int end = record.indexOf('\u001e', start);
            if (end < 0) end = record.length();
            if (start < end) {
                char first = record.charAt(start);
                if (first < '0' || first > '9') return null; // Field names may be indented.
                if (record.startsWith("003@ \u001f0", start)) hasInternalId = true;
                boolean typeField = record.startsWith("002@", start);
                if (typeField || record.startsWith("007K", start)) {
                    if (!record.startsWith(" \u001f", start + 4)) return null;
                    // Field and subfield repetitions are legal. The last $0 wins, and an
                    // embedded tag name in a subfield value must never act as a new field.
                    int marker = record.indexOf("\u001f0", start + 5, end);
                    while (marker >= 0) {
                        int value = marker + 2;
                        int next = record.indexOf('\u001f', value, end);
                        int valueEnd = next < 0 ? end : next;
                        if (typeField) {
                            if (valueEnd - value < 2) return null;
                            type = record.substring(value, value + 2);
                        } else {
                            gndId = record.substring(value, valueEnd);
                        }
                        marker = next < 0 ? -1 : record.indexOf("\u001f0", next, end);
                    }
                }
            }
            start = end + 1;
        }
        return hasInternalId && type != null ? new PicaRecord(raw, type, gndId, List.of()) : null;
    }
}
