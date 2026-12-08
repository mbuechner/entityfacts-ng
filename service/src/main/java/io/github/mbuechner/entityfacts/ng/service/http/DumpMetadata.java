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

/** Embedded JSON-LD contexts for the dataset version and the public download catalog. */
public enum DumpMetadata {
    VERSION(Map.of(
            "version", "dcat:version",
            "timestamp", Map.of("@id", "dct:created", "@type", "xsd:dateTime"))),
    CATALOG(Map.of(
            "datasets", Map.of("@id", "dcat:dataset", "@container", "@set"),
            "distribution", "dcat:distribution",
            "name", "dct:title",
            "downloadURL", Map.of("@id", "dcat:downloadURL", "@type", "@id"),
            "byteSize", Map.of("@id", "dcat:byteSize", "@type", "xsd:nonNegativeInteger"),
            "created", Map.of("@id", "dct:created", "@type", "xsd:dateTime"),
            "modified", Map.of("@id", "dct:modified", "@type", "xsd:dateTime")));

    public static final List<String> DATASET_TYPES = List.of("dcat:Dataset", "hydra:Collection");
    private final Map<String, Object> context;

    DumpMetadata(Map<String, Object> terms) {
        var definitions = new LinkedHashMap<String, Object>();
        definitions.put("dcat", "http://www.w3.org/ns/dcat#");
        definitions.put("dct", "http://purl.org/dc/terms/");
        definitions.put("hydra", "http://www.w3.org/ns/hydra/core#");
        definitions.put("xsd", "http://www.w3.org/2001/XMLSchema#");
        definitions.put("recordCount", Map.of("@id", "hydra:totalItems", "@type", "xsd:integer"));
        definitions.putAll(terms);
        context = Map.copyOf(definitions);
    }

    /** Embeds the context so consumers can expand the document without fetching dependencies. */
    public byte[] jsonLd(Map<String, Object> node) {
        var document = new LinkedHashMap<String, Object>();
        document.put("@context", context);
        document.putAll(node);
        return JsonWriter.standard().write(document).toByteArray();
    }
}
