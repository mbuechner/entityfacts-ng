/*
 * SPDX-License-Identifier: Apache-2.0
 * Project contact: Michael Büchner, Deutsche Digitale Bibliothek (https://github.com/mbuechner)
 * Project development assisted by OpenAI Codex (GPT-6).
 */
package io.github.mbuechner.entityfacts.ng.mapping;

import io.github.mbuechner.entityfacts.ng.pica.RecordDecoder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import tools.jackson.databind.JsonNode;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Locale;

import static io.github.mbuechner.entityfacts.ng.testing.DumpFixtures.JSON;
import static org.junit.jupiter.api.Assertions.*;

/** Exercises GND date subfields and the locale-independent timestamp in the public JSON-LD. */
class MappingDatesTest {
    @Test
    void formatsEarlyYearsAndRetainsUnrecognisedDates() {
        var dates = map("Tp", "060R $a7$b50$4datl|060R $a01.02.7$b03.04.50$4datx|");
        assertEquals("1. Februar 7", dates.required("dateOfBirth").asString());
        assertEquals("3. April 50", dates.required("dateOfDeath").asString());
        var unknown = map("Tp", "060R $a00.02.1910$b03.04.1980$4datx|");
        assertEquals("00.02.1910", unknown.required("dateOfBirth").asString());
    }

    @Test
    void acceptsDeathInASeparateLifeDateFieldButNotTheEndOfAnActivity() {
        String birth = "060R $a03.04.1901$4datx|";
        String years = "060R $a1901$b1984$4datl|";
        assertEquals("3. April 1901", map("Tp", birth + years).required("dateOfBirth").asString());
        assertEquals("3. April 1901", map("Tp", years + birth).required("dateOfBirth").asString());
        var noDeath = map("Tp", birth + "060R $a1901$4datl|060R $a1930$b1945$4datw|");
        assertEquals("1901", noDeath.required("dateOfBirth").asString());
        assertFalse(noDeath.has("dateOfDeath"));
    }

    @Test
    void keepsOpenProductionIntervalsAndTheirFieldBoundaries() {
        var place = map("Tg", "060R $a1980$b1984$4dats|060R $a1900$4dats|060R $b1931$4dats|"
                + "060R $c1903$4dats|060R $dca. 1880$4dats|060R $a1950$4datb|042B $aXA-MK|");
        assertEquals(JSON.readTree("[\"1980–1984\",\"1900–\",\"–1931\",\"1903\",\"ca. 1880\"]"),
                place.required("dateOfProduction"));
        assertEquals("Nordmazedonien", place.at("/associatedCountry/0/preferredName").asString());
    }

    @Test
    @ResourceLock(Resources.LOCALE)
    void writesGregorianUtcTimestampsWithAThaiDefaultLocale() {
        Locale previous = Locale.getDefault();
        Locale display = Locale.getDefault(Locale.Category.DISPLAY);
        Locale format = Locale.getDefault(Locale.Category.FORMAT);
        try {
            Locale.setDefault(Locale.forLanguageTag("th-TH"));
            Instant start = Instant.now().truncatedTo(ChronoUnit.SECONDS);
            Instant valid = Instant.parse(map("Tp", "").at("/describedBy/valid").asString());
            assertFalse(valid.isBefore(start) || valid.isAfter(Instant.now()));
        } finally {
            Locale.setDefault(previous);
            Locale.setDefault(Locale.Category.DISPLAY, display);
            Locale.setDefault(Locale.Category.FORMAT, format);
        }
    }

    private static JsonNode map(String type, String fields) {
        String pica = "002@ $0" + type + "1|003@ $011111|007K $011111|" + fields;
        var record = new RecordDecoder().decode(pica.replace('$', '\u001f').replace('|', '\u001e'));
        try (var transformer = new RecordTransformer("de", true)) {
            return JSON.readTree(transformer.transform(record, receiver -> {}));
        }
    }
}
