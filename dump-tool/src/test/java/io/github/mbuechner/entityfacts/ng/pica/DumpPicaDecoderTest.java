/*
 * SPDX-License-Identifier: Apache-2.0
 * Project contact: Michael Büchner, Deutsche Digitale Bibliothek (https://github.com/mbuechner)
 * Project development assisted by OpenAI Codex (GPT-6).
 */
package io.github.mbuechner.entityfacts.ng.pica;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.metafacture.biblio.pica.DumpPicaDecoder;
import org.metafacture.biblio.pica.PicaDecoder;
import org.metafacture.framework.MissingIdException;
import org.metafacture.javaintegration.EventList;
import org.metafacture.javaintegration.EventList.Event;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Compares the optimized PICA decoder to the upstream Metafacture decoder using the same input
 * and emitted event stream.
 */
class DumpPicaDecoderTest {
    private final DumpPicaDecoder dumpDecoder = new DumpPicaDecoder();
    private final PicaDecoder referenceDecoder = new PicaDecoder();

    @Test
    void matchesMetafacturesEventsAcrossRecordIdsAndFieldBoundaries() {
        for (String pica : List.of(
                "002@ $0Tp3|003@ $0person|007K $0gnd|",
                "003@  $0with-second-space|003@ $0later|",
                "002@ $0Tp|107F $0legacy$1next|003@ $0other",
                "002@ $0Tp|203@/01 $0occurrence|003@ $0other",
                "203@ $0|003@ $0later|",
                "|\u001d003@ $0after-leading-markers|",
                "107F $0value\u0085continues\u2028here\u2029too\r|",
                "203@/01\u0085not-part-of-occurrence $0ignored|003@ $0real-id|",
                "003@ $0umlaut-ß😀$aé|  007K $0indented|",
                "001A $aembedded 003@ $0in-text\u001d003@ $0after-marker",
                "001A $aembedded\r003@ $0in-text|003@ $0actual\rvalue|",
                "203@/0 $0short|107F $0alternate|",
                "002@ $0Tp|001A $ain field\n107F $0after-linefeed|",
                "003@ $0first\r\n003@ $0second|",
                "002@ $0Tf|003@ $0third|",
                "", " \t")) {
            String record = normalized(pica);
            var expected = new EventList();
            referenceDecoder.setReceiver(expected);
            try {
                referenceDecoder.process(record);
            } finally {
                referenceDecoder.setReceiver(null);
                referenceDecoder.resetStream();
            }
            var actual = new EventList();
            dumpDecoder.process(record, actual);
            assertEquals(events(expected), events(actual), pica);
        }
    }

    @Test
    void reportsMissingIdsAndCanDecodeTheNextRecord() {
        for (String pica : List.of("002@ $0Tp|", "002@ $0Tp|001A $a003@ $0embedded|",
                "003@/00 $0occurrence|", "203@/0 $0too-short|", "003@   $0third-space|",
                "003@ $aabc$0id-must-come-first|", "001A $afoo\n003@ $aignored|")) {
            String record = normalized(pica);
            var receiver = new EventList();
            referenceDecoder.setReceiver(receiver);
            try {
                var expected = assertThrows(MissingIdException.class, () -> referenceDecoder.process(record));
                var actual = assertThrows(MissingIdException.class, () -> dumpDecoder.process(record, receiver));
                assertEquals(expected.getMessage(), actual.getMessage());
                assertTrue(receiver.getEvents().isEmpty());
            } finally {
                referenceDecoder.setReceiver(null);
                referenceDecoder.resetStream();
            }
        }
        var receiver = new EventList();
        dumpDecoder.process(normalized("003@ $0next|"), receiver);
        assertEquals("next", receiver.getEvents().getFirst().getName());
    }

    /**
     * Value-based view of a Metafacture event for comparing two independently decoded streams.
     * @param type event kind
     * @param name record identifier or field name when present
     * @param value literal payload when present
     */
    private record DecodedEvent(Event.Type type, String name, String value) {}

    private static List<DecodedEvent> events(EventList list) {
        return list.getEvents().stream()
                .map(event -> new DecodedEvent(event.getType(), event.getName(), event.getValue())).toList();
    }

    private static String normalized(String fields) {
        return fields.replace('|', '\u001e').replace('$', '\u001f');
    }
}
