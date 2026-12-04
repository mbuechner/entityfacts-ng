/*
 * SPDX-License-Identifier: Apache-2.0
 * Project contact: Michael Büchner, Deutsche Digitale Bibliothek (https://github.com/mbuechner)
 * Project development assisted by OpenAI Codex (GPT-6).
 */
package io.github.mbuechner.entityfacts.ng.enrichment;

import java.io.IOException;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import org.jsoup.Jsoup;
import org.metafacture.framework.StreamReceiver;

/**
 * Collects enrichment events for a batch of GND records before the XML mappings run.
 * The link lookup takes GND identifiers from PICA field {@code 007K $0}. Its image
 * references supply the input for the subsequent Commons lookup. The resulting events
 * are grouped by GND identifier so repeated source records can reuse the same result.
 */
public final class BatchEnrichment {
    // Relation identifiers stored in facts.relation by the LOD database.
    private static final int FOAF_IMAGE = 205;
    private static final int FOAF_HOMEPAGE = 227;
    private static final int OWL_SAME_AS = 330;

    private final LodLookup lod;
    private final CommonsLookup commons;

    /**
     * Uses lookups supplied by the caller, which manages their connections.
     * @param lod resolves GND identifiers to LOD links
     * @param commons resolves image references from those links
     */
    public BatchEnrichment(LodLookup lod, CommonsLookup commons) {
        this.lod = lod;
        this.commons = commons;
    }

    /**
     * A linked target and the source attribution used by the mapping.
     * @param gndId GND identifier of the source record
     * @param relation numeric predicate from the LOD database
     * @param url linked target or image reference
     * @param abbr source identifier
     * @param collection source name displayed with the link
     * @param institution institution responsible for the source
     * @param icon URL of the source icon
     */
    public record Link(String gndId, int relation, String url, String abbr, String collection,
                       String institution, String icon) {}

    /** Supplies LOD links for a single record batch. */
    @FunctionalInterface
    public interface LodLookup {
        /**
         * Reads links for the selected records in one batch.
         * @param gndIds distinct GND identifiers
         * @return matching links in the order to use within each record
         * @throws SQLException if the lookup fails
         */
        List<Link> find(List<String> gndIds) throws SQLException;
    }

    /** Supplies the Wikimedia Commons fields needed for depiction events. */
    @FunctionalInterface
    public interface CommonsLookup {
        /**
         * Resolves the image references shared by records in a batch.
         * @param imageUrls image references from LOD links
         * @return available extended metadata fields keyed by the original reference
         * @throws IOException if a metadata request or cache operation fails
         * @throws InterruptedException if interrupted while waiting for Commons
         */
        Map<String, Map<String, String>> find(List<String> imageUrls) throws IOException, InterruptedException;
    }

    /**
     * Completes the lookups before returning. Calling a returned consumer emits
     * {@code seeAlso} and {@code depiction} entities into the current record's receiver.
     * The mapping publishes the selected image only when Commons supplies a nonblank license code.
     * @param gndIds GND identifiers in the batch, possibly repeated
     * @return event emitters keyed by GND identifier, omitting records without a nonblank target
     * @throws SQLException if the LOD lookup fails
     * @throws IOException if reading Commons metadata fails
     * @throws InterruptedException if a Commons request or delay is interrupted
     */
    public Map<String, Consumer<StreamReceiver>> enrich(List<String> gndIds)
            throws SQLException, IOException, InterruptedException {
        if (gndIds.isEmpty()) {
            return Map.of();
        }
        var records = new HashMap<String, List<Link>>();
        var images = new LinkedHashSet<String>();
        var recordsWithImage = new HashSet<String>();
        for (Link link : lod.find(gndIds.stream().distinct().toList())) {
            if (link.url() == null || link.url().isBlank()) {
                continue;
            }
            if (link.relation() == FOAF_IMAGE) {
                // Keep the first image in lookup order, including when Commons has no metadata for it.
                if (!recordsWithImage.add(link.gndId())) continue;
                images.add(link.url());
            }
            records.computeIfAbsent(link.gndId(), ignored -> new ArrayList<>()).add(link);
        }
        Map<String, Map<String, String>> metadata = images.isEmpty() ? Map.of() : commons.find(List.copyOf(images));
        var result = new HashMap<String, Consumer<StreamReceiver>>();
        records.forEach((id, links) -> result.put(id, receiver -> {
            for (Link link : links) {
                switch (link.relation()) {
                    case FOAF_IMAGE -> depiction(receiver, link.url(), metadata.get(link.url()));
                    case FOAF_HOMEPAGE, OWL_SAME_AS -> seeAlso(receiver, link);
                }
            }
        }));
        return result;
    }

    private static void seeAlso(StreamReceiver out, Link link) {
        out.startEntity("seeAlso");
        out.literal("url", link.url());
        if (link.abbr() != null) out.literal("abbr", link.abbr());
        if (link.collection() != null) out.literal("collection", link.collection());
        if (link.institution() != null) out.literal("institution", link.institution());
        if (link.icon() != null && !link.icon().isEmpty()) out.literal("icon", link.icon());
        out.endEntity();
    }

    private static void depiction(StreamReceiver out, String url, Map<String, String> fields) {
        out.startEntity("depiction");
        out.literal("image", url);
        if (fields == null) {
            out.literal("extmetadata", "missing");
            out.literal("license", "missing");
        } else {
            out.literal("source", "Wikimedia Commons");
            out.literal("copyrighted", bool(fields.get("Copyrighted")));
            out.literal("artist", plainText(fields.getOrDefault("Artist", "")));
            out.literal("credit", plainText(fields.getOrDefault("Credit", "")));
            String code = fields.getOrDefault("License", "");
            if (!code.isBlank()) {
                license(out, code, fields);
            }
            out.literal("extmetadata", "ok");
            out.literal("license", code.isBlank() ? "missing" : "ok");
        }
        out.endEntity();
    }

    private static void license(StreamReceiver out, String code, Map<String, String> fields) {
        // The Entity Facts mapping uses the same public-domain mark for all codes starting with "pd".
        if (code.regionMatches(true, 0, "pd", 0, 2)) {
            out.literal("licenseid", "https://creativecommons.org/publicdomain/mark/1.0/");
            out.literal("licensecode", "pd");
            out.literal("licenseshort", "PD");
            out.literal("usageTerms", "Public Domain");
            out.literal("attributionRequired", "false");
            out.literal("restrictions", "");
        } else {
            out.literal("licenseid", fields.getOrDefault("LicenseUrl", ""));
            out.literal("licensecode", code);
            out.literal("licenseshort", fields.getOrDefault("LicenseShortName", ""));
            out.literal("usageTerms", fields.getOrDefault("UsageTerms", ""));
            out.literal("attributionRequired", bool(fields.get("AttributionRequired")));
            out.literal("restrictions", fields.getOrDefault("Restrictions", ""));
        }
    }

    // Commons uses text for these flags. Only an explicit "false" clears the flag.
    private static String bool(String field) {
        return Boolean.toString(!"false".equalsIgnoreCase(field));
    }

    private static String plainText(String html) {
        // Commons supplies HTML fragments. Extract visible text so entities reach JSON as characters.
        return Jsoup.parseBodyFragment(html).body().text().replaceAll("\\s+", " ");
    }
}
