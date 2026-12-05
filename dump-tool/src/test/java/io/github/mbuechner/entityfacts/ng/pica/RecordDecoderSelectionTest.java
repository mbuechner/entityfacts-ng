/*
 * SPDX-License-Identifier: Apache-2.0
 * Project contact: Michael Büchner, Deutsche Digitale Bibliothek (https://github.com/mbuechner)
 * Project development assisted by OpenAI Codex (GPT-6).
 */
package io.github.mbuechner.entityfacts.ng.pica;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import static io.github.mbuechner.entityfacts.ng.testing.DumpFixtures.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Compares the selection-only PICA decoder with full decoding for valid records and malformed
 * identifiers.
 */
class RecordDecoderSelectionTest {
    private final RecordDecoder decoder = new RecordDecoder();

    @Test
    void agreesWithFullDecodingAndPreservesTheOriginalRecord() throws Exception {
        var records = new ArrayList<>(List.of(record(PERSON), record(FAMILY), record(PLACE),
                record(ORGANISATION), record(EVENT), EXCLUDED));
        String header = "002@ $0Tp4|003@ $01234|";
        records.add(nativePica(header)); // A missing GND ID is valid for raw PICA.
        records.add(nativePica("003@ $0|002@ $aignored$0Tp4$0Tb3$aextra|007K $0a$1b$0|"));
        records.add(nativePica("003@ $0   $aother|002@ $$0Tp|007K $$0id"));
        records.add(nativePica("002@ $0Tp|007K $aonly|003@ $0"));
        records.add(nativePica("002@ $0Tp|003@ $0$asecond|007K $0"));
        records.add(nativePica(header + "007K $aa$0first$zv$0last|007K $aonly|"));
        records.add(nativePica("002@\t$0Tg|003@  $0second-space|007K  $0gnd|"));
        records.add(nativePica(header + "007K $agnd$$0multiple-markers|"));
        records.add(nativePica(header + "007K $0first$0second|007K/01 $0ignored|007K $0last|002@ $0Tf"));
        records.add(nativePica(header + "001A $a007K $0unrelated|003U $ahttps://invalid/002@|007K $0correct|"));
        // Metafacture tolerates empty entities and incomplete subfields in unrelated tags.
        records.add(nativePica(header + "999X|998? $$|8invalid field name$|007K $0correct|"));
        records.add(nativePica(header + "001A $aField content\n007K $0after-linefeed|"));
        records.add(nativePica(header + "   007K $0indented|"));
        records.add(nativePica("002@ $0Tb|107F $0legacy|007K $0legacy-id|"));
        records.add(nativePica("002@ $0Tp|203@/01 $0legacy|"));
        records.add("<fe/>002@ <uf/>0Tg<fe/>003@ <uf/>01234<fe/>007K <uf/>agnd<uf/>0abc<fe/><se/>");

        for (String raw : records) {
            PicaRecord mapped = decoder.decode(raw);
            PicaRecord selected = decoder.decodeForSelection(raw);
            assertEquals(mapped.type(), selected.type());
            assertEquals(mapped.gndId(), selected.gndId());
            assertEquals(mapped.supported(), selected.supported());
            assertSame(raw, selected.raw());
            assertTrue(selected.events().isEmpty());
        }
    }

    @Test
    void detectsRedirectsAndDeletionsInBothDecodingPaths() {
        String header = "002@ $0Tp|003@ $01234|007K $agnd$01234|";
        var cases = Map.of(
                "008@ $au|", true,
                "008@ $ad|", true,
                "008@ $azu|", true,
                "008@ $aother$azd$aother|", true,
                "008@/01 $azu|008@ $aother|", true,
                "008@ $bzu$azd-extra|", false,
                "008@ $bu$bd$aud$ad-extra|", false,
                "008@ $as$ap$ag|", false,
                "009@ $azd|", false,
                "", false);
        cases.forEach((fields, expected) -> {
            String nativeRecord = nativePica(header + fields);
            String printableRecord = nativeRecord.replace("\u001e", "<fe/>").replace("\u001f", "<uf/>");
            for (String raw : List.of(nativeRecord, printableRecord)) {
                assertEquals(expected, decoder.decode(raw).excludedByStatus(), fields);
                assertEquals(expected, decoder.decodeForSelection(raw).excludedByStatus(), fields);
            }
        });
    }

    @Test
    void rejectsTheSameInvalidHeadersAsTheFullDecoder() {
        for (String raw : List.of("", " ", "broken", "002@ $0Tp|007K $0has-gnd-but-no-internal-id",
                "002@ $0Tp|123A $aembedded 003@ $0not-an-internal-id|",
                "002@ $0Tp|003@ ", "002@ $0Tp|003@ $$0noncanonical", "002@ $0|003@ $0",
                "002@ $0Tp|003@/01 $0123|", "003@ $0123|007K $0missing-type|",
                "002@ $0Tp|003@ $0156|002@ $0T|")) {
            String record = nativePica(raw);
            var expected = assertThrows(IllegalArgumentException.class, () -> decoder.decode(record));
            var actual = assertThrows(IllegalArgumentException.class, () -> decoder.decodeForSelection(record));
            assertEquals(expected.getMessage(), actual.getMessage());
        }
    }

    private static String nativePica(String fields) {
        return fields.replace('|', '\u001e').replace('$', '\u001f');
    }
}
