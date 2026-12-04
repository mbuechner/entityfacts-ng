/*
 * SPDX-License-Identifier: Apache-2.0
 * Project contact: Michael Büchner, Deutsche Digitale Bibliothek (https://github.com/mbuechner)
 * Project development assisted by OpenAI Codex (GPT-6).
 */
package io.github.mbuechner.entityfacts.ng.cli;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import io.github.mbuechner.entityfacts.ng.index.SparkeySnapshot;
import io.github.mbuechner.entityfacts.ng.io.FileLocations;
import io.github.mbuechner.entityfacts.ng.pica.PicaFileSource;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Checks path resolution against real directories and symbolic links so that cache and dump
 * files cannot overwrite one another.
 */
class CommonsCacheLocationsTest {
    @TempDir Path directory;

    @Test
    void jobPathsReachTheSharedCacheAndCannotTraverseRegularFiles() throws Exception {
        Path job = Files.createDirectories(directory.resolve("jobs/jsonld"));
        Path cache = job.resolve("../../cache/commons.sqlite");
        var settings = new CommonsCacheSettings(cache, Duration.ofDays(30), Duration.ofDays(1));
        Path shared = directory.resolve("cache/commons.sqlite");
        assertThrows(IOException.class, () -> settings.requireSeparateFile(shared));
        try (var _ = settings.open()) {
            assertTrue(Files.isRegularFile(shared));
        }
        assertThrows(IOException.class, () -> FileLocations.physical(shared.resolve("../sibling")));
        Path beyondMissing = directory.resolve("missing/../sibling");
        assertThrows(NoSuchFileException.class, () -> FileLocations.physical(beyondMissing));
        assertThrows(NoSuchFileException.class, () -> FileLocations.entry(beyondMissing));
    }

    @Test
    void parentAfterDirectoryLinkRefersToTheLinkedDirectoryForChecksAndIo() throws Exception {
        Path physical = Files.createDirectory(directory.resolve("real"));
        Path child = Files.createDirectory(physical.resolve("child"));
        Path alias = directory.resolve("link");
        try {
            Files.createSymbolicLink(alias, child);
        } catch (IOException | UnsupportedOperationException unavailable) {
            Assumptions.abort("Directory symlinks unavailable: " + unavailable.getMessage());
        }

        Path throughLink = alias.resolve("..");
        var cache = new CommonsCacheSettings(throughLink.resolve("snapshot/commons.sqlite"),
                Duration.ofDays(30), Duration.ofDays(1));
        Path snapshot = physical.resolve("snapshot");
        for (String suffix : List.of("", "-wal", "-shm", "-journal")) {
            assertThrows(IOException.class, () -> cache.requireSeparateFile(snapshot.resolve("commons.sqlite" + suffix)));
        }
        try (var _ = cache.open()) {
            assertTrue(Files.isRegularFile(snapshot.resolve("commons.sqlite")));
        }
        Files.writeString(physical.resolve("input.pica"), "record\u001d");
        try (var source = new PicaFileSource(throughLink.resolve("input.pica"))) {
            assertEquals("record", source.next());
        }
        try (var export = SparkeySnapshot.create(throughLink.resolve("published"))) {
            export.publish();
        }
        assertTrue(Files.exists(physical.resolve("published/records.spi")));
        assertFalse(Files.exists(directory.resolve("published")));
    }
}
