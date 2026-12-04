/*
 * SPDX-License-Identifier: Apache-2.0
 * Project contact: Michael Büchner, Deutsche Digitale Bibliothek (https://github.com/mbuechner)
 * Project development assisted by OpenAI Codex (GPT-6).
 */
package io.github.mbuechner.entityfacts.ng.index;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.UUID;

import com.spotify.sparkey.CompressionType;
import com.spotify.sparkey.Sparkey;
import com.spotify.sparkey.SparkeyWriter;
import io.github.mbuechner.entityfacts.ng.io.FileLocations;

/**
 * Builds one immutable directory containing {@code records.spl} (data) and {@code records.spi}
 * (lookup index). Records are appended in source order. The index resolves duplicate keys to
 * their last value. Only a completed pair is published at the requested destination.
 */
public final class SparkeySnapshot implements AutoCloseable {
    private static final long MAX_INDEX_MEMORY = 64L * 1024 * 1024;
    private static final int SNAPPY_BLOCK_SIZE = 8 * 1024;
    private static final String ETAG_PREFIX = "etag:";
    private final Path destination;
    private final boolean snappy;
    private final MessageDigest sha256;
    private Path staging;
    private SparkeyWriter writer;

    private SparkeySnapshot(Path destination, boolean snappy) throws IOException {
        this.destination = destination;
        this.snappy = snappy;
        try {
            sha256 = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable in this Java runtime", e);
        }
        // The published directory may be read by a different user or pod.
        staging = Files.createDirectory(destination.resolveSibling(".entityfacts-sparkey-" + UUID.randomUUID()));
    }

    /**
     * Creates a snapshot with Snappy block compression.
     * @param destination new directory name for this snapshot
     * @return builder that discards unpublished data on close
     * @throws IOException if the destination already exists or staging cannot be created
     */
    public static SparkeySnapshot create(Path destination) throws IOException {
        return create(destination, true);
    }

    /**
     * Reserves a working directory on the destination filesystem. The parent must exist.
     * @param destination new directory name for this snapshot
     * @param snappy whether to compress data blocks with Snappy
     * @return builder that discards unpublished data on close
     * @throws IOException if the destination already exists or staging cannot be created
     */
    public static SparkeySnapshot create(Path destination, boolean snappy) throws IOException {
        Path target = FileLocations.entry(destination);
        requireNewDestination(target);
        return new SparkeySnapshot(target, snappy);
    }

    private static void requireNewDestination(Path target) throws IOException {
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Sparkey output already exists: " + target);
        }
    }

    /**
     * Stores the original UTF-8 JSON under the bare ID and a quoted SHA-256 entity tag under
     * {@code etag:<id>}. Both entries refer to the same bytes, excluding the NDJSON line ending.
     * @param gndId bare GND identifier, outside the reserved ETag namespace
     * @param jsonLd original JSON-LD line
     * @throws IOException if writing the log fails
     */
    public void put(String gndId, String jsonLd) throws IOException {
        if (gndId.startsWith(ETAG_PREFIX)) throw new IOException("The GND ID uses the reserved ETag namespace");
        byte[] body = jsonLd.getBytes(StandardCharsets.UTF_8);
        String etag = "\"" + HexFormat.of().formatHex(sha256.digest(body)) + "\"";
        var store = writer();
        store.put(gndId.getBytes(StandardCharsets.UTF_8), body);
        store.put(ETAG_PREFIX + gndId, etag);
    }

    private SparkeyWriter writer() throws IOException {
        if (staging == null) throw new IllegalStateException("The Sparkey export is already closed");
        if (writer == null) {
            var file = staging.resolve("records").toFile();
            writer = snappy ? Sparkey.createNew(file, CompressionType.SNAPPY, SNAPPY_BLOCK_SIZE)
                    : Sparkey.createNew(file, CompressionType.NONE, 0);
            writer.setFsync(true);
            // AUTO uses external sorting when the estimated index exceeds this memory budget.
            writer.setMaxMemory(Math.min(MAX_INDEX_MEMORY, Runtime.getRuntime().maxMemory() / 8));
        }
        return writer;
    }

    /**
     * Builds the index, including for an empty export, closes the files and publishes the pair
     * with one directory rename. Concurrent exports to the same name cannot overwrite a
     * published pair because its directory is nonempty. Java's atomic directory move can
     * replace an empty directory created between the final check and the rename on POSIX.
     * Leave the destination absent until this method returns.
     * @throws IOException if indexing, closing or atomic publication fails
     */
    public void publish() throws IOException {
        writer().writeHash();
        closeWriter();
        var index = Sparkey.getIndexHeader(staging.resolve("records.spi").toFile());
        var data = Sparkey.getLogHeader(staging.resolve("records.spl").toFile());
        if (index.getFileIdentifier() != data.getFileIdentifier() || index.getDataEnd() != data.getDataEnd()) {
            throw new IOException("The Sparkey index and data files do not match");
        }
        requireNewDestination(destination);
        Files.move(staging, destination, StandardCopyOption.ATOMIC_MOVE);
        staging = null;
    }

    private void closeWriter() throws IOException {
        if (writer != null) {
            writer.close();
            writer = null;
        }
    }

    /**
     * Discards an unpublished snapshot and any temporary index files made by Sparkey.
     * @throws IOException if the writer cannot be closed or cleanup fails
     */
    @Override
    public void close() throws IOException {
        if (staging == null) return;
        try {
            closeWriter();
        } finally {
            try (var files = Files.newDirectoryStream(staging)) {
                for (Path file : files) Files.delete(file);
            }
            Files.delete(staging);
            staging = null;
        }
    }
}
