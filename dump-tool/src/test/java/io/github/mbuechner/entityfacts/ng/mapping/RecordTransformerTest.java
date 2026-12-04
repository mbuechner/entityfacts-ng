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
 * Checks how the person mapping groups PICA fields, how its JSON events are encoded,
 * and how the pipeline handles an enrichment failure.
 */
class RecordTransformerTest {
    @Test
    void groupsRelationshipValuesWithinEachPicaField() throws Exception {
        // The Johannes Maior field comes from GND 102488177. The other fields test independent relations.
        String pica = """
                002@ $0Tp
                003@ $0102488177
                007K $agnd$0102488177
                028R $dJohannes$aMaior$4beza$vJoachimsthal; VD-16 Mitverf.$vVD-16 Mitverf.
                028R $aFamily A$4bezf$vFirst$vSecond
                028R $aPerson B$4rela$vSingle
                028R $aFamily B$4bezf
                028R $aPerson C$4beza
                """;
        var record = new RecordDecoder().decode(pica.replace('$', '\u001f').replace('\n', '\u001e'));
        try (var transformer = new RecordTransformer("de", true)) {
            var result = JSON.readTree(transformer.transform(record, receiver -> {}));
            assertEquals(JSON.readTree("""
                    [
                      {"preferredName":"Johannes Maior","relationship":["Joachimsthal; VD-16 Mitverf.","VD-16 Mitverf."]},
                      {"preferredName":"Person B","relationship":["Single"]},
                      {"preferredName":"Person C"}
                    ]
                    """), result.required("relatedPerson"));
            assertEquals(JSON.readTree("""
                    [
                      {"preferredName":"Family A","relationship":["First","Second"]},
                      {"preferredName":"Family B"}
                    ]
                    """), result.required("familialRelationship"));
        }
    }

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
