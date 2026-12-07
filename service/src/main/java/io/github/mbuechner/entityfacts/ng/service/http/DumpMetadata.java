/*
 * SPDX-License-Identifier: Apache-2.0
 * Project contact: Michael Büchner, Deutsche Digitale Bibliothek (https://github.com/mbuechner)
 * Project development assisted by OpenAI Codex (GPT-6).
 */
package io.github.mbuechner.entityfacts.ng.service.http;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.boot.json.JsonWriter;

/** Shared JSON-LD terms for the public dump catalog and the replica's dataset version. */
public final class DumpMetadata {
    public static final List<String> DATASET_TYPES = List.of("dcat:Dataset", "hydra:Collection");
    private static final Map<String, Object> CONTEXT = Map.ofEntries(
            Map.entry("dcat", "http://www.w3.org/ns/dcat#"),
            Map.entry("dct", "http://purl.org/dc/terms/"),
            Map.entry("hydra", "http://www.w3.org/ns/hydra/core#"),
            Map.entry("xsd", "http://www.w3.org/2001/XMLSchema#"),
            Map.entry("datasets", Map.of("@id", "dcat:dataset", "@container", "@set")),
            Map.entry("distribution", "dcat:distribution"),
            Map.entry("name", "dct:title"),
            Map.entry("downloadURL", Map.of("@id", "dcat:downloadURL", "@type", "@id")),
            Map.entry("byteSize", Map.of("@id", "dcat:byteSize", "@type", "xsd:nonNegativeInteger")),
            Map.entry("created", Map.of("@id", "dct:created", "@type", "xsd:dateTime")),
            Map.entry("modified", Map.of("@id", "dct:modified", "@type", "xsd:dateTime")),
            Map.entry("version", "dcat:version"),
            Map.entry("timestamp", Map.of("@id", "dct:created", "@type", "xsd:dateTime")),
            Map.entry("recordCount", Map.of("@id", "hydra:totalItems", "@type", "xsd:integer")));

    private DumpMetadata() {}

    /** Embeds the context so consumers can expand the document without fetching dependencies. */
    public static byte[] jsonLd(Map<String, Object> node) {
        var document = new LinkedHashMap<String, Object>();
        document.put("@context", CONTEXT);
        document.putAll(node);
        return JsonWriter.standard().write(document).toByteArray();
    }
}
