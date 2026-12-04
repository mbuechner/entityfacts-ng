/*
 * SPDX-License-Identifier: Apache-2.0
 * Project contact: Michael Büchner, Deutsche Digitale Bibliothek (https://github.com/mbuechner)
 * Project development assisted by OpenAI Codex (GPT-6).
 */
package io.github.mbuechner.entityfacts.ng.mapping;

import java.io.StringWriter;
import org.metafacture.framework.helpers.DefaultStreamReceiver;
import tools.jackson.core.JsonGenerator;
import tools.jackson.core.ObjectWriteContext;
import tools.jackson.core.StreamWriteFeature;
import tools.jackson.core.exc.StreamWriteException;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.core.json.JsonWriteFeature;

/** Writes the mapping's entity events directly to compact JSON. Entity names ending in [] denote arrays. */
final class JsonRecordEncoder extends DefaultStreamReceiver {
    private static final JsonFactory JSON = JsonFactory.builder()
            .disable(JsonWriteFeature.ESCAPE_FORWARD_SLASHES).rootValueSeparator("").build();
    private static final JsonFactory STRICT = JSON.rebuild().enable(StreamWriteFeature.STRICT_DUPLICATE_DETECTION).build();
    private final StringWriter buffer = new StringWriter();
    private final JsonGenerator json;
    private String record;

    /**
     * Creates an encoder for successive mapping results.
     * @param strict whether to reject duplicate object fields and require an object at the root
     */
    JsonRecordEncoder(boolean strict) {
        json = (strict ? STRICT : JSON).createGenerator(ObjectWriteContext.empty(), buffer);
    }

    @Override public void startRecord(String name) {
        buffer.getBuffer().setLength(0);
        if (name.endsWith("[]")) {
            if (json.isEnabled(StreamWriteFeature.STRICT_DUPLICATE_DETECTION)) {
                throw new StreamWriteException(json, "Expected a JSON object");
            }
            json.writeStartArray();
        } else {
            json.writeStartObject();
        }
    }

    @Override public void startEntity(String name) {
        boolean array = name.endsWith("[]");
        if (json.streamWriteContext().inObject()) {
            json.writeName(array ? name.substring(0, name.length() - 2) : name);
        }
        if (array) json.writeStartArray();
        else json.writeStartObject();
    }

    @Override public void literal(String name, String value) {
        if (json.streamWriteContext().inObject()) json.writeName(name);
        json.writeString(value);
    }

    @Override public void endEntity() {
        if (json.streamWriteContext().inArray()) json.writeEndArray();
        else json.writeEndObject();
    }

    @Override public void endRecord() {
        endEntity();
        json.flush();
        record = buffer.toString();
    }

    /**
     * Consumes the last complete mapping result.
     * @return the encoded record, or {@code null} if there is no result to collect
     */
    String takeRecord() {
        String result = record;
        record = null;
        return result;
    }

    @Override public void closeStream() {
        json.close();
    }
}
