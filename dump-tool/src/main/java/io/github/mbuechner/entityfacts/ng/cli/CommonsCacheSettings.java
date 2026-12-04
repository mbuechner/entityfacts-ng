/*
 * SPDX-License-Identifier: Apache-2.0
 * Project contact: Michael Büchner, Deutsche Digitale Bibliothek (https://github.com/mbuechner)
 * Project development assisted by OpenAI Codex (GPT-6).
 */
package io.github.mbuechner.entityfacts.ng.cli;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import io.github.mbuechner.entityfacts.ng.enrichment.SqliteCommonsMetadataCache;
import io.github.mbuechner.entityfacts.ng.io.FileLocations;

/**
 * Lifetime and location of cached Commons responses across exports.
 * @param path SQLite file, or {@code null} when the operator explicitly disables persistence
 * @param hitTtl lifetime of metadata for an existing image
 * @param missingTtl lifetime of a confirmed absence before checking Commons again
 */
record CommonsCacheSettings(Path path, Duration hitTtl, Duration missingTtl) {
    /**
     * Resolves the database location and the lifetimes of positive and negative lookups.
     * An explicit blank path disables persistence.
     *
     * @param settings effective configuration for this run
     * @return cache location and expiry durations for the Commons client
     * @throws IllegalArgumentException if the path is invalid or a lifetime is not a positive integer of days
     */
    static CommonsCacheSettings from(DumpSettings settings) {
        String location = settings.get("COMMONS_CACHE_PATH", ".entityfacts-cache/commons.sqlite");
        return new CommonsCacheSettings(location.isBlank() ? null : Path.of(location),
                Duration.ofDays(settings.integer("COMMONS_CACHE_TTL_DAYS", 30, 1, Integer.MAX_VALUE)),
                Duration.ofDays(settings.integer("COMMONS_CACHE_MISSING_TTL_DAYS", 1, 1, Integer.MAX_VALUE)));
    }

    /**
     * Opens the SQLite database for one export. The caller closes it when the run finishes.
     *
     * @return the initialized cache, or {@code null} when persistence is disabled
     * @throws IOException if the database cannot be opened or initialized
     */
    SqliteCommonsMetadataCache open() throws IOException {
        return path == null ? null : new SqliteCommonsMetadataCache(path);
    }

    /**
     * Checks that an input or output path is separate from the SQLite database, its rollback
     * journal and its WAL sidecars. Resolves existing links before comparing file locations.
     *
     * @param file dump file to check, or {@code null} for a network input or stdout
     * @throws IOException if the paths overlap or their locations cannot be resolved
     */
    void requireSeparateFile(Path file) throws IOException {
        if (path == null || file == null) return;
        Path cache = FileLocations.physical(path);
        Path other = FileLocations.entry(file);
        for (String suffix : List.of("", "-wal", "-shm", "-journal")) {
            Path reserved = Path.of(cache + suffix);
            if (reserved.equals(other) || (Files.exists(reserved) && Files.exists(other) && Files.isSameFile(reserved, other))) {
                throw new IOException("The dump file must be separate from the SQLite cache and its sidecar files");
            }
        }
    }

}
