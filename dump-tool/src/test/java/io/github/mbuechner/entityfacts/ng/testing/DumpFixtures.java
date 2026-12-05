/*
 * SPDX-License-Identifier: Apache-2.0
 * Project contact: Michael Büchner, Deutsche Digitale Bibliothek (https://github.com/mbuechner)
 * Project development assisted by OpenAI Codex (GPT-6).
 */
package io.github.mbuechner.entityfacts.ng.testing;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

import io.github.mbuechner.entityfacts.ng.enrichment.BatchEnrichment;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

/** Shared PICA records and frozen enrichment responses for the dump tests. */
public final class DumpFixtures {
    /** Parses expected JSON-LD and the frozen Commons HTTP data used across tests. */
    public static final ObjectMapper JSON = new ObjectMapper();
    /** GND key for the person fixture. */
    public static final String PERSON = "118577166";
    /** GND key for the family fixture. */
    public static final String FAMILY = "118505556";
    /** GND key for the place fixture. */
    public static final String PLACE = "4005728-8";
    /** GND key for the organization fixture. */
    public static final String ORGANISATION = "10140798-1";
    /** GND key for the event fixture. */
    public static final String EVENT = "1161350764";
    /** Well-formed record with an unsupported type for testing selection before enrichment. */
    public static final String EXCLUDED = "\u001e002@ \u001f0Ts\u001e003@ \u001f0123\u001e007K \u001fagnd\u001f0123\u001e";

    private DumpFixtures() {}

    /**
     * Removes inherited exporter options and classpath settings before a test launches the CLI.
     * @param child process builder whose environment is updated in place
     */
    public static void clearDumpEnvironment(ProcessBuilder child) {
        var settings = Set.of("INPUT", "CATMIR_URL", "CATMIR_PREFETCH", "OUTPUT", "FORMAT", "GZIP", "GZIP_LEVEL", "LANGUAGE", "NUM_RECORDS",
                "IDS", "PICA_EXCLUDE_STATUS", "BATCH_SIZE", "OFFLINE", "BASE_URL", "STRICT_JSON_VALIDATION", "SPARKEY_SNAPPY", "DUMP_PROGRESS_INTERVAL_SECONDS", "CLASSPATH");
        child.environment().keySet().removeIf(key -> {
            String name = key.toUpperCase(Locale.ROOT);
            return settings.contains(name) || name.startsWith("ENTITYFACTS_") || name.startsWith("DATABASE_")
                    || name.startsWith("COMMONS_");
        });
    }

    /**
     * Reads a UTF-8 test resource from the classpath.
     * @param name resource path relative to the test classpath root
     * @return the complete fixture text
     * @throws IOException if the fixture cannot be read
     */
    public static String resource(String name) throws IOException {
        try (var stream = Objects.requireNonNull(DumpFixtures.class.getResourceAsStream("/" + name), name)) {
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    /**
     * Loads the seven-column LOD fixture, retaining empty source and icon fields.
     * @return link rows in file order
     * @throws IOException if the tab-separated fixture cannot be read
     */
    public static List<BatchEnrichment.Link> links() throws IOException {
        return resource("fixtures/links.tsv").lines().skip(1).map(line -> {
            String[] c = line.split("\t", -1);
            if (c.length != 7) throw new IllegalArgumentException("Expected 7 LOD columns: " + line);
            return new BatchEnrichment.Link(c[0], Integer.parseInt(c[1]), c[2], c[3], c[4], c[5], c[6]);
        }).toList();
    }

    /**
     * Loads the fixed image metadata used in place of network requests during mapping tests.
     * @return original image references mapped to their credit and license fields
     * @throws IOException if the fixture cannot be read
     */
    public static Map<String, Map<String, String>> commonsMetadata() throws IOException {
        return JSON.readValue(resource("fixtures/commons.json"), new TypeReference<>() {});
    }

    /**
     * Restores native field and subfield separators from the human-readable fixture.
     * @param gndId bare GND identifier used as the fixture filename
     * @return one PICA record without the dump's record terminator
     * @throws IOException if the fixture cannot be read
     */
    public static String record(String gndId) throws IOException {
        return resource("fixtures/" + gndId + ".txt").lines()
                .map(line -> line.replace('$', '\u001f'))
                .collect(Collectors.joining("\u001e", "\u001e", "\u001e"));
    }
}
