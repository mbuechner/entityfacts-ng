/*
 * SPDX-License-Identifier: Apache-2.0
 * Project contact: Michael Büchner, Deutsche Digitale Bibliothek (https://github.com/mbuechner)
 * Project development assisted by OpenAI Codex (GPT-6).
 */
package io.github.mbuechner.entityfacts.ng.index;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.zip.GZIPOutputStream;

import io.github.mbuechner.entityfacts.ng.dump.DumpWriter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Checks that selected NDJSON rows retain their original bytes and that malformed data is
 * reported at its physical input line.
 */
class NdjsonIndexerTest {
    private static final String PERSON = "{\"@id\":\"https://d-nb.info/gnd/118577166\"}";
    @TempDir Path directory;

    @Test
    void preservesUnicodeAndWhitespaceAcrossBufferBoundariesAndUsesTheOriginalRedirectId() throws Exception {
        String redirect = " \t{\"relation\":[{\"@id\":\"https://d-nb.info/gnd/999\"}],"
                + "\"describedBy\":{\"@id\":\"http://hub.culturegraph.org/entityfacts/0012-3X\"},"
                + "\"label\":\"" + "Bücherei 🎻".repeat(9000) + "\"}  ";
        Path gzip = directory.resolve("snapshot.NDJSON.GZ");
        try (var stream = new GZIPOutputStream(Files.newOutputStream(gzip))) {
            stream.write((PERSON + "\r\n" + redirect).getBytes(StandardCharsets.UTF_8));
        }
        var ids = new ArrayList<String>();
        var values = new ArrayList<String>();
        NdjsonIndexer.write(gzip, (id, value) -> { ids.add(id); values.add(value); },
                selection(Long.MAX_VALUE, Set.of()), new DumpWriter.Counts());
        assertEquals(List.of("118577166", "0012-3X"), ids);
        assertEquals(List.of(PERSON, redirect), values);
    }

    @Test
    void preservesRepeatedPayloadPropertiesVerbatim() throws Exception {
        String line = """
                {"@id":"https://d-nb.info/gnd/123", "familialRelationship":[{"relationship":"A","relationship":"B"}],
                "describedBy":{"@id":"https://hub.culturegraph.org/entityfacts/123","note":"ü","note":"ß"},
                "note":1,"note":2}""".replace("\n", "");
        Path input = directory.resolve("repeated-properties.ndjson");
        Files.writeString(input, line + "\n");
        var records = new ArrayList<String>();

        NdjsonIndexer.write(input, (id, value) -> {
            assertEquals("123", id);
            records.add(value);
        }, new DumpWriter.Settings(DumpWriter.Format.SPARKEY, "de", Long.MAX_VALUE, Set.of(), 1, false),
                new DumpWriter.Counts());

        assertEquals(List.of(line), records);
    }

    @Test
    void honorsTheIdFilterBeforeCountingMatchesAndStopsBeforeMalformedUtf8InLaterRows() throws Exception {
        Path input = directory.resolve("selection.ndjson");
        String selected = "{\"@id\":\"http://d-nb.info/gnd/123\","
                + "\"describedBy\":{\"@id\":\"https://hub.culturegraph.org/entityfacts/123\"}}";
        try (var out = Files.newOutputStream(input)) {
            out.write((PERSON + "\n" + selected + "\n{\"label\":\"").getBytes(StandardCharsets.UTF_8));
            out.write(0xff);
            out.write("\"}\n".getBytes(StandardCharsets.UTF_8));
        }
        var result = new ArrayList<String>();
        var counts = new DumpWriter.Counts();
        NdjsonIndexer.write(input, (id, value) -> result.add(value), selection(1, Set.of("123")), counts);
        assertEquals(List.of(selected), result);
        assertEquals(2, counts.read());
        assertEquals(1, counts.written());
        var error = assertThrows(IOException.class, () -> NdjsonIndexer.write(input, (id, value) -> {},
                selection(Long.MAX_VALUE, Set.of()), new DumpWriter.Counts()));
        assertTrue(error.getMessage().contains("NDJSON line 3"), error.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "{\"@id\":\"https://d-nb.info/gnd/123\",\"@id\":\"https://d-nb.info/gnd/123\"}",
        "{\"@id\":\"https://d-nb.info/gnd/123\",\"describedBy\":{},\"describedBy\":{}}",
        "{\"describedBy\":{\"@id\":\"https://hub.culturegraph.org/entityfacts/123\",\"@id\":\"https://hub.culturegraph.org/entityfacts/123\"}}",
        "{\"@id\":\"https://d-nb.info/gnd/123\",\"payload\":{\"value\":\"first\",\"value\":[}}",
        "{\"@id\":\"https://d-nb.info/gnd/123\",\"payload\":{\"value\":\"\\z\"}}",
        "", "{}", "[]", "{broken}", PERSON + " " + PERSON, "{\"@id\":\"https://d-nb.info/gnd/123\"",
        "{\"@id\":\"https://d-nb.info/gnd/123\",\"describedBy\":{\"@id\":\"https://hub.culturegraph.org/entityfacts/456\"}}",
        "{\"seeAlso\":[{\"@id\":\"https://d-nb.info/gnd/123\"}]}",
        "{\"@context\":\"https://records.example/site/context/v1/entityfacts.jsonld\",\"describedBy\":{\"@id\":\"https://other.example/site/123\"}}",
        "{\"describedBy\":{\"@id\":\"file:///tmp/123\"},\"@context\":\"file:///tmp/context/v1/entityfacts.jsonld\"}",
        "{\"@id\":\"https://d-nb.info/gnd/etag:123\"}",
        "{\"@id\":\"https://d-nb.info/gnd/123/456\"}",
        "{\"@id\":\"https://d-nb.info/gnd/123?other=456\"}",
        "{\"@id\":\"https://other.invalid/gnd/123\"}",
        "{\"@id\":\"https://d-nb.info/gnd/123\",\"@id\":\"https://d-nb.info/gnd/456\"}"
    })
    void reportsThePhysicalLineForInvalidObjectsAndAmbiguousKeys(String invalid) throws Exception {
        Path input = directory.resolve("invalid.ndjson");
        Files.writeString(input, PERSON + "\n" + invalid + "\n");
        for (boolean strict : List.of(true, false)) {
            var ids = new ArrayList<String>();
            var options = new DumpWriter.Settings(DumpWriter.Format.SPARKEY, "de", Long.MAX_VALUE, Set.of(), 1, strict);
            var error = assertThrows(IOException.class, () -> NdjsonIndexer.write(input,
                    (id, value) -> ids.add(id), options, new DumpWriter.Counts()));
            assertTrue(error.getMessage().contains("NDJSON line 2"), error.getMessage());
            assertEquals(List.of("118577166"), ids);
        }
    }

    @Test
    void rejectsTruncatedGzipEvenAfterACompleteJsonLine() throws Exception {
        Path gzip = directory.resolve("truncated.ndjson.gz");
        try (var out = new GZIPOutputStream(Files.newOutputStream(gzip))) {
            out.write((PERSON + "\n").getBytes(StandardCharsets.UTF_8));
        }
        byte[] bytes = Files.readAllBytes(gzip);
        Files.write(gzip, Arrays.copyOf(bytes, bytes.length - 4));
        assertThrows(IOException.class, () -> NdjsonIndexer.write(gzip, (id, value) -> {},
                selection(Long.MAX_VALUE, Set.of()), new DumpWriter.Counts()));
    }

    @Test
    void doesNotPublishAfterInterruptionDuringTheFinalWrite() throws Exception {
        Path input = directory.resolve("single.ndjson");
        Files.writeString(input, PERSON);
        var counts = new DumpWriter.Counts();
        try {
            assertThrows(InterruptedException.class, () -> NdjsonIndexer.write(input,
                    (id, value) -> Thread.currentThread().interrupt(), selection(1, Set.of()), counts));
        } finally {
            Thread.interrupted();
        }
        assertEquals(1, counts.written());
    }

    @Test
    void rejectsALoneCarriageReturnAtEndOfInput() throws Exception {
        Path input = directory.resolve("incomplete-crlf.ndjson");
        Files.writeString(input, PERSON + "\r");
        assertThrows(IOException.class, () -> NdjsonIndexer.write(input, (id, value) -> {},
                selection(Long.MAX_VALUE, Set.of()), new DumpWriter.Counts()));
    }

    private static DumpWriter.Settings selection(long limit, Set<String> ids) {
        return new DumpWriter.Settings(DumpWriter.Format.SPARKEY, "de", limit, ids, 1);
    }
}
