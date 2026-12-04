/*
 * SPDX-License-Identifier: Apache-2.0
 * Project contact: Michael Büchner, Deutsche Digitale Bibliothek (https://github.com/mbuechner)
 * Project development assisted by OpenAI Codex (GPT-6).
 */
package io.github.mbuechner.entityfacts.ng.refresh.image;

import java.io.IOException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;

/** Prepares the JARs embedded in the runner image at build time. */
public final class RunnerImage {
    private RunnerImage() {}

    /**
     * Strips other platforms' native libraries from the exporter JAR in the runner image.
     * @param args exporter JAR, SQLite platform directory and Snappy platform directory
     * @throws IOException if the JAR cannot be updated or lacks the requested platform
     */
    public static void main(String[] args) throws IOException {
        if (args.length != 3) {
            throw new IllegalArgumentException("Expected dump JAR, SQLite target and Snappy target");
        }
        try (var jar = FileSystems.newFileSystem(Path.of(args[0]))) {
            keepTarget(jar.getPath("/org/sqlite/native"), args[1], "sqlitejdbc");
            keepTarget(jar.getPath("/org/xerial/snappy/native"), args[2], "snappyjava");
        }
    }

    private static void keepTarget(Path root, String target, String library) throws IOException {
        Path keep = root.resolve(target);
        if (!Files.isRegularFile(keep.resolve(System.mapLibraryName(library)))) {
            throw new IOException("Missing " + library + " for image platform " + target);
        }
        try (var files = Files.walk(root)) {
            // Preserve documentation and other resources at the native root.
            for (Path file : files.filter(Files::isRegularFile).toList()) {
                if (!file.getParent().equals(root) && !file.startsWith(keep)) Files.delete(file);
            }
        }
    }
}
