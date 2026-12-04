/*
 * SPDX-License-Identifier: Apache-2.0
 * Project contact: Michael Büchner, Deutsche Digitale Bibliothek (https://github.com/mbuechner)
 * Project development assisted by OpenAI Codex (GPT-6).
 */
package io.github.mbuechner.entityfacts.ng.dump;

import java.io.FilterWriter;
import java.io.IOException;
import java.io.StringWriter;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import io.github.mbuechner.entityfacts.ng.enrichment.BatchEnrichment;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import static io.github.mbuechner.entityfacts.ng.testing.DumpFixtures.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Compares mapped records to reference JSON-LD and checks framing, output counts and
 * cancellation for the supported serializations.
 */
class DumpWriterExamplesTest {
    // These records are reconstructed PICA field fixtures for the five historical JSON examples.
    // Lookups read independent, frozen MySQL rows and Commons metadata. No network or clock fixture is needed.
    @ParameterizedTest
    @ValueSource(ints = {1, 2})
    void fullReferenceObjectsMatchWithReusedPipelines(int batchSize) throws Exception {
        var ids = List.of(PERSON, FAMILY, PLACE, ORGANISATION, EVENT, PERSON);
        var input = new ArrayList<String>();
        input.add(EXCLUDED);
        for (String id : ids) {
            input.add(record(id));
        }
        input.add(2, EXCLUDED);
        var rows = links();
        var metadata = commonsMetadata();
        var lookups = new ArrayList<List<String>>();
        var imageLookups = new ArrayList<String>();
        var enrichment = new BatchEnrichment(batch -> {
            lookups.add(List.copyOf(batch));
            return rows.stream().filter(row -> batch.contains(row.gndId())).toList();
        }, images -> {
            imageLookups.addAll(images);
            return images.stream().collect(Collectors.toMap(image -> image, metadata::get));
        });

        var iterator = input.iterator();
        var output = new StringWriter();
        var settings = new DumpWriter.Settings(DumpWriter.Format.NDJSON, "de", Long.MAX_VALUE, Set.of(), batchSize);
        var counts = new DumpWriter.Counts();
        DumpWriter.write(() -> iterator.hasNext() ? iterator.next() : null, output, settings, enrichment, counts);

        var lines = output.toString().lines().toList();
        assertEquals(input.size(), counts.read());
        assertEquals(lines.size(), counts.written());
        assertEquals(ids.size(), lines.size());
        for (int i = 0; i < ids.size(); i++) {
            String id = ids.get(i);
            JsonNode reference = JSON.readTree(resource("examples/" + id + ".json"));
            if (reference.isArray()) {
                assertEquals(1, reference.size());
                reference = reference.get(0);
            }
            assertEquals(withoutTimestamp(reference), withoutTimestamp(JSON.readTree(lines.get(i))), id);
        }

        var expectedLookups = new ArrayList<List<String>>();
        for (int i = 0; i < ids.size(); i += batchSize) {
            expectedLookups.add(ids.subList(i, Math.min(i + batchSize, ids.size())));
        }
        assertEquals(expectedLookups, lookups);
        assertEquals(4, imageLookups.size()); // Person twice, place and organisation once each
        assertEquals(metadata.keySet(), Set.copyOf(imageLookups));
    }

    @Test
    void streamsUnframedEnrichedObjectsWithBareGndKeysAndCountsSelectedRecords() throws Exception {
        String withoutGndId = "\u001e002@ \u001f0Tp\u001e003@ \u001f0123\u001e";
        var records = List.of(EXCLUDED, withoutGndId, record(FAMILY), record(PLACE), record(PLACE), record(EVENT));
        var iterator = records.iterator();
        var settings = new DumpWriter.Settings(DumpWriter.Format.SPARKEY, "de", 2, Set.of(PLACE, EVENT), 1);
        var keys = new ArrayList<String>();
        var values = new ArrayList<String>();
        var counts = new DumpWriter.Counts();
        var rows = links();
        var metadata = commonsMetadata();
        var enrichment = new BatchEnrichment(ids -> rows.stream().filter(row -> ids.contains(row.gndId())).toList(),
                images -> metadata);

        DumpWriter.writeJsonRecords(iterator::next, (key, json) -> {
            keys.add(key);
            values.add(json);
        }, settings, enrichment, counts);

        assertEquals(5, counts.read());
        assertEquals(2, counts.written());
        assertEquals(List.of(PLACE, PLACE), keys);
        assertEquals(record(EVENT), iterator.next()); // Stopped at the second match.
        var reference = JSON.readTree(resource("examples/" + PLACE + ".json"));
        var expected = withoutTimestamp(reference.isArray() ? reference.get(0) : reference);
        for (String value : values) {
            assertTrue(value.startsWith("{") && value.endsWith("}"));
            assertEquals(expected, withoutTimestamp(JSON.readTree(value)));
        }
    }

    @Test
    void selectsOnlyTheFirstImageAndKeepsLaterLinksForTheSamePerson() throws Exception {
        String person = "1021158194";
        String base = "https://commons.wikimedia.org/wiki/Special:FilePath/";
        String portrait = base + "Poul%20Pilgaard%20Johnsen%20by%20Christian%20Ursilva.jpg";
        String otherPhoto = base + "Poul%20Pilgaard%20Johnsen.jpg";
        String authority = "https://example.org/authority/" + person;
        var links = List.of(new BatchEnrichment.Link(person, 205, portrait, null, null, null, null),
                new BatchEnrichment.Link(person, 205, otherPhoto, null, null, null, null),
                new BatchEnrichment.Link(person, 330, authority, "TEST", null, null, null));
        var enrichment = new BatchEnrichment(ids -> links, urls -> {
            assertEquals(List.of(portrait), urls);
            return Map.of(portrait, Map.of("Artist", "Christian Ursilva from København, Danmark",
                    "License", "cc-by-sa-4.0", "LicenseUrl", "https://creativecommons.org/licenses/by-sa/4.0/"));
        });
        String pica = "002@ $0Tp|003@ $01021158194|007K $agnd$01021158194|"
                .replace('$', '\u001f').replace('|', '\u001e');
        var output = new StringWriter();
        var settings = new DumpWriter.Settings(DumpWriter.Format.NDJSON, "de", 1, Set.of(), 1, true);
        DumpWriter.write(List.of(pica).iterator()::next, output, settings, enrichment);

        JsonNode result = JSON.readTree(output.toString());
        assertEquals(portrait, result.at("/depiction/@id").asString());
        assertEquals("Christian Ursilva from København, Danmark", result.at("/depiction/creator/0").asString());
        assertEquals("https://creativecommons.org/licenses/by-sa/4.0/", result.at("/depiction/license/0/@id").asString());
        assertEquals(authority, result.at("/sameAs/0/@id").asString());
    }

    @Test
    void omitsTheFirstImageWithoutACommonsLicenseCodeEvenWhenAnotherImageIsLicensed() throws Exception {
        String base = "https://commons.wikimedia.org/wiki/Special:FilePath/";
        String image = base + "EnglebertFisen.jpg";
        String second = base + "Second.jpg";
        String missing = base + "Dirk%20Ploenissen.jpg";
        String empty = base + "Empty.jpg";
        String whitespace = base + "Whitespace.jpg";
        var links = List.of(new BatchEnrichment.Link(PERSON, 205, image, null, null, null, null),
                new BatchEnrichment.Link(PERSON, 205, second, null, null, null, null),
                new BatchEnrichment.Link(PLACE, 205, missing, null, null, null, null),
                new BatchEnrichment.Link(ORGANISATION, 205, empty, null, null, null, null),
                new BatchEnrichment.Link(EVENT, 205, whitespace, null, null, null, null));
        String license = "http://artlibre.org/licence/lal/en";
        var metadata = Map.of(image, Map.of("Artist", "Englebert Fisen", "LicenseUrl", license),
                second, Map.of("License", "pd"),
                empty, Map.of("License", "", "LicenseUrl", license),
                whitespace, Map.of("License", "  ", "LicenseUrl", license));
        var enrichment = new BatchEnrichment(ids -> links, urls -> {
            assertEquals(List.of(image, missing, empty, whitespace), urls);
            return urls.stream().filter(metadata::containsKey).collect(Collectors.toMap(url -> url, metadata::get));
        });
        var records = List.of(record(PERSON), record(PLACE), record(ORGANISATION), record(EVENT));
        var settings = new DumpWriter.Settings(DumpWriter.Format.NDJSON, "de", records.size(), Set.of(), records.size(), true);
        var output = new StringWriter();
        DumpWriter.write(records.iterator()::next, output, settings, enrichment);

        var result = output.toString().lines().map(JSON::readTree).toList();
        assertEquals(records.size(), result.size());
        for (var row : result) {
            assertFalse(row.has("depiction"), row.required("@id").asString());
        }
    }

    @Test
    void emitsPlainTextFromCommonsArtistAndCredit() throws Exception {
        String image = "https://commons.wikimedia.org/wiki/Special:FilePath/Portrait.jpg";
        var link = new BatchEnrichment.Link(PERSON, 205, image, null, null, null, null);
        var fields = Map.of("License", "pd", "Artist", "<b>A &amp; <i>B</i></b><script>hidden</script>",
                "Credit", "<pre>Archiv\n   &lt;Berlin&gt;</pre><style>.hidden{}</style>");
        var enrichment = new BatchEnrichment(ids -> List.of(link), urls -> Map.of(image, fields));
        var settings = new DumpWriter.Settings(DumpWriter.Format.NDJSON, "de", 1, Set.of(), 1);
        var output = new StringWriter();
        var input = List.of(record(PERSON)).iterator();
        DumpWriter.write(input::next, output, settings, enrichment);

        JsonNode depiction = JSON.readTree(output.toString()).required("depiction");
        assertEquals("A & B", depiction.required("creator").get(0).asString());
        assertEquals("Archiv <Berlin>", depiction.required("creditText").get(0).asString());
    }

    @Test
    void rejectsJsonSettingsForRawSelectionBeforeReadingTheFirstRecord() {
        var counts = new DumpWriter.Counts();
        var output = new StringWriter();
        for (var format : List.of(DumpWriter.Format.NDJSON, DumpWriter.Format.ARRAY, DumpWriter.Format.SPARKEY)) {
            var settings = new DumpWriter.Settings(format, "de", 1, Set.of(), 1);
            assertThrows(IllegalArgumentException.class, () -> DumpWriter.writePicaSelection(
                    () -> fail("invalid settings must be rejected before reading the source"), output, settings, counts));
        }
        assertEquals(0, counts.read());
        assertEquals("", output.toString());
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2})
    void interruptsAfterAcceptedRecordsIncludingTheFinalRecord(int batchSize) throws Exception {
        var inputs = List.of(record(PERSON), record(PLACE)).iterator();
        var settings = new DumpWriter.Settings(DumpWriter.Format.SPARKEY, "de", batchSize, Set.of(), batchSize);
        var enrichment = new BatchEnrichment(ids -> List.of(), urls -> Map.of());
        var counts = new DumpWriter.Counts();
        var accepted = new ArrayList<String>();
        try {
            assertThrows(InterruptedException.class, () -> DumpWriter.writeJsonRecords(inputs::next, (id, json) -> {
                accepted.add(id);
                Thread.currentThread().interrupt();
            }, settings, enrichment, counts));
        } finally {
            Thread.interrupted(); // Restore the test runner's thread before the next test.
        }
        assertEquals(List.of(PERSON), accepted);
        assertEquals(1, counts.written());
    }

    @Test
    void detectsAnInterruptFromEnrichmentBeforeEmittingTheBatch() throws Exception {
        var input = List.of(record(PERSON)).iterator();
        var settings = new DumpWriter.Settings(DumpWriter.Format.SPARKEY, "de", 1, Set.of(), 1);
        var enrichment = new BatchEnrichment(ids -> {
            Thread.currentThread().interrupt();
            return List.of();
        }, urls -> Map.of());
        var counts = new DumpWriter.Counts();
        try {
            assertThrows(InterruptedException.class, () -> DumpWriter.writeJsonRecords(input::next,
                    (id, json) -> fail("interrupted enrichment must stop before emitting a record"), settings, enrichment, counts));
        } finally {
            Thread.interrupted();
        }
        assertEquals(1, counts.read());
        assertEquals(0, counts.written());
    }

    @Test
    void countsOnlyCompletedPicaWritesWhenTheOutputFails() throws Exception {
        var input = List.of(EXCLUDED, record(PLACE), record(PERSON)).iterator();
        var counts = new DumpWriter.Counts();
        var output = new FilterWriter(new StringWriter()) {
            @Override
            public void write(int character) throws IOException {
                if (character == 0x1d && counts.written() == 1) throw new IOException("second terminator failed");
                super.write(character);
            }
        };
        var settings = new DumpWriter.Settings(DumpWriter.Format.PICA, "de", Long.MAX_VALUE, Set.of(), 2);
        assertThrows(IOException.class, () -> DumpWriter.writePicaSelection(
                () -> input.hasNext() ? input.next() : null, output, settings, counts));
        assertEquals(3, counts.read());
        assertEquals(1, counts.written());
    }

    private static JsonNode withoutTimestamp(JsonNode record) {
        var description = (ObjectNode) record.required("describedBy");
        Instant.parse(description.required("valid").asString());
        description.remove("valid");
        return record;
    }

}
