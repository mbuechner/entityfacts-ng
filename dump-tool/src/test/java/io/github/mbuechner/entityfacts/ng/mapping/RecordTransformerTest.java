/*
 * SPDX-License-Identifier: Apache-2.0
 * Project contact: Michael Büchner, Deutsche Digitale Bibliothek (https://github.com/mbuechner)
 * Project development assisted by OpenAI Codex (GPT-6).
 */
package io.github.mbuechner.entityfacts.ng.mapping;

import io.github.mbuechner.entityfacts.ng.pica.RecordDecoder;
import org.junit.jupiter.api.Test;
import tools.jackson.core.exc.StreamWriteException;
import tools.jackson.databind.JsonNode;

import static io.github.mbuechner.entityfacts.ng.testing.DumpFixtures.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Checks how the person mapping groups PICA fields, how its JSON events are encoded,
 * and how the pipeline handles an enrichment failure.
 */
class RecordTransformerTest {
    @Test
    void emitsOnlyCompleteCoordinatePairsThatIdentifyOnePoint() {
        String header = "002@ $0Tg1\n003@ $0040562549\n";
        String locations = """
                037H $Adgx$dE007.1$eE007.1$fN049.2$gN048.1
                037H $Adgx$dE007.2$eE007.2$fN049.3
                037H $Adgx$dE007.3$eE007.3
                037H $Adgx$dE007.4$eE007.4$fN049.4$gN049.4
                """;
        var record = new RecordDecoder().decode((header + locations).replace('$', '\u001f').replace('\n', '\u001e'));
        try (var transformer = new RecordTransformer("de", true)) {
            var points = JSON.readTree(transformer.transform(record, receiver -> {})).required("location");
            assertEquals(JSON.readTree("""
                    [{"type":"Feature","geometry":{"type":"Point","coordinates":["7.4","49.4"]}}]
                    """), points);
        }
    }

    @Test
    void keepsEachDecimalPointForSpiesenElversberg() throws Exception {
        String header = "002@ $0Tg1\n003@ $0040562549\n";
        String sexagesimal = "037H $Aagx$dE 007 07 59$eE 007 07 59$fN 049 19 00$gN 049 19 00\n";
        String first = "037H $Adgx$dE007.133329$eE007.133329$fN049.316670$gN049.316670\n";
        String second = "037H $Adgx$dE007.133055$eE007.133055$fN049.316666$gN049.316666\n";
        var decoder = new RecordDecoder();
        try (var transformer = new RecordTransformer("de", true)) {
            var both = decoder.decode((header + first + sexagesimal + second).replace('$', '\u001f').replace('\n', '\u001e'));
            var locations = JSON.readTree(transformer.transform(both, receiver -> {})).required("location");
            assertEquals(JSON.readTree("""
                    [
                      {"type":"Feature","geometry":{"type":"Point","coordinates":["7.133329","49.316670"]}},
                      {"type":"Feature","geometry":{"type":"Point","coordinates":["7.133055","49.316666"]}}
                    ]
                    """), locations);
            var one = decoder.decode((header + sexagesimal + first).replace('$', '\u001f').replace('\n', '\u001e'));
            var single = JSON.readTree(transformer.transform(one, receiver -> {})).required("location");
            assertEquals(JSON.createArrayNode().add(locations.get(0)), single);
            var none = decoder.decode((header + sexagesimal).replace('$', '\u001f').replace('\n', '\u001e'));
            assertFalse(JSON.readTree(transformer.transform(none, receiver -> {})).has("location"));
        }
    }

    @Test
    void emitsOneSameAsEntryPerFilmportalField() throws Exception {
        // GND 1216143145 has two Filmportal identifiers. Other sources can use the same PICA tag.
        String pica = """
                002@ $0Tp1
                003@ $01216143145
                070A/02 $SDE-Wi17FP$02DFF2DCFB35F450791FEF90341EB01DB
                070A/02 $SOther$0unrelated
                070A/02 $SDE-Wi17FP$0DB06ED90E04B46F78DC122B9C30BCA06
                """;
        var record = new RecordDecoder().decode(pica.replace('$', '\u001f').replace('\n', '\u001e'));
        try (var transformer = new RecordTransformer("de", true)) {
            var sameAs = JSON.readTree(transformer.transform(record, receiver -> {})).required("sameAs");
            assertEquals(2, sameAs.size());
            assertEquals("https://www.filmportal.de/2DFF2DCFB35F450791FEF90341EB01DB", sameAs.at("/0/@id").asString());
            assertEquals("https://www.filmportal.de/DB06ED90E04B46F78DC122B9C30BCA06", sameAs.at("/1/@id").asString());
            assertEquals("filmportal.de", sameAs.at("/0/collection/abbr").asString());
            assertEquals(sameAs.at("/0/collection"), sameAs.at("/1/collection"));
        }
    }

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
    void emitsActivityPeriodsAsAnArrayWhenPresent() {
        // GND 1206377739 has two activity fields. A birth date must not count as an activity.
        String birth = "060R $a1960$4datl|";
        String activity = "060R $a2018$4datw|";
        try (var transformer = new RecordTransformer("de", true)) {
            var repeated = mapPersonWithDates(transformer, "1206377739", activity + birth + "060R $a2021$4datw|");
            assertEquals(JSON.readTree("[\"2018\",\"2021\"]"), repeated.required("periodOfActivity"));
            assertFalse(mapPersonWithDates(transformer, "1206377739", birth).has("periodOfActivity"));
            var single = mapPersonWithDates(transformer, "1206377739", activity);
            assertEquals(JSON.readTree("[\"2018\"]"), single.required("periodOfActivity"));
        }
    }

    @Test
    void preservesAlternativeCalendarDatesIndependentlyOfActivityPeriods() {
        String first = "060R $d-930 oder 931$4datl|";
        String hijri = "060R $d-318h$4datl$vHiǧra-Lebensdaten|";
        String period = "060R $a900$4datw|";
        try (var transformer = new RecordTransformer("de", true)) {
            var repeated = mapPersonWithDates(transformer, "102836116", first + hijri + period);
            assertEquals(JSON.readTree("[\"-930 oder 931\",\"-318h\"]"), repeated.required("dateOfBirthAndDeath"));
            assertEquals(JSON.readTree("[\"900\"]"), repeated.required("periodOfActivity"));
            var single = mapPersonWithDates(transformer, "102836116", hijri + period + "060R $a910$4datw|");
            assertEquals(JSON.readTree("[\"-318h\"]"), single.required("dateOfBirthAndDeath"));
            assertEquals(JSON.readTree("[\"900\",\"910\"]"), single.required("periodOfActivity"));
            assertFalse(mapPersonWithDates(transformer, "102836116", period).has("dateOfBirthAndDeath"));
        }
    }

    private static JsonNode mapPersonWithDates(RecordTransformer transformer, String gndId, String dates) {
        String pica = "002@ $0Tp3|003@ $0" + gndId + "|" + dates;
        var record = new RecordDecoder().decode(pica.replace('$', '\u001f').replace('|', '\u001e'));
        return JSON.readTree(transformer.transform(record, receiver -> {}));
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
