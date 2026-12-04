/*
 * SPDX-License-Identifier: Apache-2.0
 * Project contact: Michael Büchner, Deutsche Digitale Bibliothek (https://github.com/mbuechner)
 * Project development assisted by OpenAI Codex (GPT-6).
 */
package io.github.mbuechner.entityfacts.ng.mapping;

import io.github.mbuechner.entityfacts.ng.pica.PicaRecord;
import org.metafacture.framework.StreamReceiver;
import org.metafacture.metamorph.Metamorph;
import org.metafacture.metamorph.Splitter;

import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * Transforms decoded GND records to JSON-LD using the bundled Metamorph rules.
 * The splitter routes the events for each record according to its PICA type in {@code 002@ $0}.
 * All four mappings feed the same JSON encoder. Create one transformer per dump and call it
 * sequentially so the rules are loaded only once, including across enrichment batches.
 */
public final class RecordTransformer implements AutoCloseable {
    private final Splitter splitter = new Splitter(resource("gnd_type_splitter.xml"));
    private final JsonRecordEncoder output;
    private boolean acceptsRecords = true;

    /**
     * Loads the splitter and the type-specific rules from the application classpath.
     *
     * @param language value of the {@code LANGUAGE} parameter used by the mapping rules
     */
    public RecordTransformer(String language) {
        this(language, false);
    }

    /**
     * Loads the mappings and optionally checks for duplicate JSON keys while emitting each object.
     * @param language language passed to the mapping rules
     * @param strictJsonValidation whether the output must be an object with unique keys at every level
     */
    public RecordTransformer(String language, boolean strictJsonValidation) {
        this(language, strictJsonValidation, DocumentUris.DEFAULT);
    }

    /**
     * Loads the mappings with deployment-specific document and context URLs.
     * @param language language passed to the mapping rules
     * @param strictJsonValidation whether the output must have unique keys at every level
     * @param documents public document namespace used by every mapped record
     */
    public RecordTransformer(String language, boolean strictJsonValidation, DocumentUris documents) {
        output = new JsonRecordEncoder(strictJsonValidation);
        var parameters = Map.of("LANGUAGE", language, "BASE_URL", documents.base(), "JSONLDURI", documents.context());
        // Each receiver name matches a result of gnd_type_splitter.xml and a type accepted by PicaRecord.
        for (String type : new String[]{"Tp", "Tg", "Tb", "Tf"}) {
            String path = "v1/" + type.toLowerCase(Locale.ROOT) + "2json.xml";
            splitter.setReceiver(type, new Metamorph(resource(path), parameters)).setReceiver(output);
        }
    }

    private static String resource(String name) {
        // The script's JAR URL also gives the XML parser a base for its relative XIncludes.
        return Objects.requireNonNull(RecordTransformer.class.getResource("/" + name), name).toExternalForm();
    }

    /**
     * Replays one record, preserving field and subfield order. Immediately before the record ends,
     * the callback can append the additional entities used by the {@code sameAs} and
     * {@code depiction} rules. The record's end event then flushes the mapped object to the encoder.
     *
     * @param record decoded record of one of the supported GND types
     * @param enrichment callback that emits any enrichment events belonging to this record
     * @return the unframed JSON-LD object for NDJSON, array or key/value output
     * @throws IllegalStateException if the transformer was closed or a previous record failed
     */
    public String transform(PicaRecord record, Consumer<StreamReceiver> enrichment) {
        if (!acceptsRecords) throw new IllegalStateException("The mapping pipeline is closed or was interrupted");
        // A callback may fail halfway through an entity. Only a complete record releases the
        // splitter and the shared encoder for reuse. Exceptions propagate with their original cause.
        acceptsRecords = false;
        for (var event : record.events()) {
            switch (event.getType()) {
                case START_RECORD -> splitter.startRecord(event.getName());
                case START_ENTITY -> splitter.startEntity(event.getName());
                case LITERAL -> splitter.literal(event.getName(), event.getValue());
                case END_ENTITY -> splitter.endEntity();
                case END_RECORD -> {
                    enrichment.accept(splitter);
                    splitter.endRecord();
                }
            }
        }
        String result = Objects.requireNonNull(output.takeRecord(), "No mapping produced JSON for " + record.type());
        acceptsRecords = true;
        return result;
    }

    /** Closes the Metafacture stream after the caller has processed the final record. */
    @Override
    public void close() {
        acceptsRecords = false;
        splitter.closeStream();
    }
}
