/*
 * SPDX-License-Identifier: Apache-2.0
 * Project contact: Michael Büchner, Deutsche Digitale Bibliothek (https://github.com/mbuechner)
 * Project development assisted by OpenAI Codex (GPT-6).
 */
package io.github.mbuechner.entityfacts.ng.mapping;

import io.github.mbuechner.entityfacts.ng.pica.RecordDecoder;
import org.junit.jupiter.api.Test;
import tools.jackson.core.exc.StreamWriteException;

import static io.github.mbuechner.entityfacts.ng.testing.DumpFixtures.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Checks JSON event encoding and the state of a reused mapping pipeline after an enrichment
 * callback fails.
 */
class RecordTransformerTest {
    @Test
    void retainsTheExactJsonEncodingAcrossRecords() {
        var encoder = new JsonRecordEncoder(false);
        encoder.startRecord("");
        encoder.startEntity("people[]");
        encoder.startEntity("");
        encoder.literal("label", "A\n📚 / \"B\"");
        encoder.literal("label", null);
        encoder.endEntity();
        encoder.startEntity("[]");
        encoder.literal("", "x");
        encoder.endEntity();
        encoder.endEntity();
        encoder.endRecord();
        assertEquals("{\"people\":[{\"label\":\"A\\n📚 / \\\"B\\\"\",\"label\":null},[\"x\"]]}", encoder.takeRecord());
        encoder.startRecord("");
        encoder.endRecord();
        assertEquals("{}", encoder.takeRecord());
        encoder.closeStream();
    }

    @Test
    void strictEncodingChecksNestedObjectKeysAndRequiresAnObjectAtTheRoot() {
        var encoder = new JsonRecordEncoder(true);
        assertThrows(StreamWriteException.class, () -> encoder.startRecord("[]"));
        encoder.startRecord("");
        encoder.startEntity("people[]");
        encoder.startEntity("");
        encoder.literal("label", "A");
        var duplicate = assertThrows(StreamWriteException.class, () -> encoder.literal("label", "B"));
        assertTrue(duplicate.getMessage().contains("label"));
        encoder.closeStream();
    }

    @Test
    void rejectsAnotherRecordAfterAnEnrichmentCallbackFailsWithAnOpenEntity() throws Exception {
        var decoder = new RecordDecoder();
        var person = decoder.decode(record(PERSON));
        var place = decoder.decode(record(PLACE));
        var failure = new IllegalArgumentException("cannot finish seeAlso");
        try (var transformer = new RecordTransformer("de")) {
            var thrown = assertThrows(IllegalArgumentException.class, () -> transformer.transform(person, receiver -> {
                receiver.startEntity("seeAlso");
                receiver.literal("url", "https://example.org/partial-record");
                throw failure;
            }));
            assertSame(failure, thrown);
            assertThrows(IllegalStateException.class, () -> transformer.transform(place,
                    receiver -> fail("a failed pipeline must reject new records before enrichment")));
        }
    }
}
