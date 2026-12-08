/*
 * SPDX-License-Identifier: Apache-2.0
 * Project contact: Michael Büchner, Deutsche Digitale Bibliothek (https://github.com/mbuechner)
 * Project development assisted by OpenAI Codex (GPT-6).
 */
package io.github.mbuechner.entityfacts.ng.service.http;

import java.util.Comparator;
import java.util.List;

import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.InvalidMediaTypeException;
import org.springframework.http.MediaType;
import org.springframework.web.server.ResponseStatusException;

import static java.nio.charset.StandardCharsets.UTF_8;

/** Prefers JSON-LD and serves the catalog's HTML representation only on explicit request. */
public final class MetadataMediaTypes {
    public static final MediaType JSON_LD = MediaType.parseMediaType("application/ld+json");

    private MetadataMediaTypes() {}

    public static MediaType select(HttpHeaders headers, MediaType alternative) {
        List<MediaType> ranges;
        try {
            ranges = headers.getAccept();
        } catch (InvalidMediaTypeException e) {
            throw new ResponseStatusException(HttpStatus.NOT_ACCEPTABLE, null, e);
        }
        if (ranges.isEmpty()) return JSON_LD;
        var supported = ranges.stream().filter(MetadataMediaTypes::supportedParameters).toList();
        // A more specific range overrides a wildcard even when its quality is zero (RFC 9110 §12.5.1).
        var precedence = Comparator.comparingInt(MetadataMediaTypes::specificity)
                .thenComparing(range -> range.getCharset() != null).thenComparingDouble(MediaType::getQualityValue);
        var preferred = supported.stream().filter(range -> range.includes(JSON_LD)).max(precedence);
        var alternate = supported.stream().filter(range -> range.includes(alternative))
                .filter(range -> !MediaType.TEXT_HTML.equals(alternative) || range.equalsTypeAndSubtype(alternative))
                .max(precedence);
        double defaultQuality = preferred.map(MediaType::getQualityValue).orElse(0.0);
        double alternateQuality = alternate.map(MediaType::getQualityValue).orElse(0.0);
        if (alternateQuality > 0 && (alternateQuality > defaultQuality || alternateQuality == defaultQuality
                && specificity(alternate.orElseThrow()) > specificity(preferred.orElseThrow()))) return alternative;
        if (defaultQuality > 0) return JSON_LD;
        throw new ResponseStatusException(HttpStatus.NOT_ACCEPTABLE);
    }

    private static boolean supportedParameters(MediaType range) {
        return range.getParameters().keySet().stream().allMatch(name -> name.equalsIgnoreCase("q")
                || name.equalsIgnoreCase("charset") && UTF_8.equals(range.getCharset()));
    }

    private static int specificity(MediaType range) {
        if (range.isWildcardType()) return 0;
        if (range.getSubtype().equals("*")) return 1;
        return range.isWildcardSubtype() ? 2 : 3;
    }
}
