/*
 * SPDX-License-Identifier: Apache-2.0
 * Project contact: Michael Büchner, Deutsche Digitale Bibliothek (https://github.com/mbuechner)
 * Project development assisted by OpenAI Codex (GPT-6).
 */
package io.github.mbuechner.entityfacts.ng.service.http;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.ResolverStyle;
import java.util.Locale;

import jakarta.servlet.http.HttpServletResponse;

/** Identifies the immutable index served by this process, independently of the current public download. */
record DumpVersion(String version, String timestamp) {
    static final String VERSION_HEADER = "EntityFacts-Dump-Version";
    static final String TIMESTAMP_HEADER = "EntityFacts-Dump-Timestamp";
    private static final DateTimeFormatter RELEASE_TIME = DateTimeFormatter.ofPattern("uuuuMMdd-HHmmss", Locale.ROOT)
            .withResolverStyle(ResolverStyle.STRICT);

    /** The refresh runner starts each release with a UTC timestamp and a random suffix. */
    static DumpVersion from(String release) {
        if (release.isEmpty()) return new DumpVersion(null, null);
        if (!release.matches("[0-9]{8}-[0-9]{6}-[0-9a-f]{12}")) {
            throw new IllegalArgumentException("Invalid dump version. Expected yyyyMMdd-HHmmss-<12 hex digits>.");
        }
        var started = LocalDateTime.parse(release.substring(0, 15), RELEASE_TIME).toInstant(ZoneOffset.UTC);
        return new DumpVersion(release, started.toString());
    }

    /** Adds snapshot metadata whenever the producer recorded it for this index. */
    void addHeaders(HttpServletResponse response) {
        if (version != null) {
            response.setHeader(VERSION_HEADER, version);
            response.setHeader(TIMESTAMP_HEADER, timestamp);
        }
    }
}
