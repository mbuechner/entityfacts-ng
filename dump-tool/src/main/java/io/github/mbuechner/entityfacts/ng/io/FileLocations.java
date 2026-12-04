/*
 * SPDX-License-Identifier: Apache-2.0
 * Project contact: Michael Büchner, Deutsche Digitale Bibliothek (https://github.com/mbuechner)
 * Project development assisted by OpenAI Codex (GPT-6).
 */
package io.github.mbuechner.entityfacts.ng.io;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.NotDirectoryException;
import java.nio.file.Path;

/** Resolves existing links and directory junctions before processing a subsequent {@code ..}. */
public final class FileLocations {
    private FileLocations() {}

    /**
     * Finds the location used to open a file, including the location of future cache files.
     * @param path configured path
     * @return absolute path with existing links resolved
     * @throws IOException if a link cannot be followed or an existing parent is not a directory
     */
    public static Path physical(Path path) throws IOException {
        return resolve(path, true);
    }

    /**
     * Finds the directory entry to publish with a rename. An existing final symlink is the
     * entry itself, while symlinks in its parent path are followed.
     * @param path output file or snapshot directory
     * @return absolute name of the directory entry
     * @throws IOException if the parent path cannot be resolved
     */
    public static Path entry(Path path) throws IOException {
        return resolve(path, false);
    }

    private static Path resolve(Path path, boolean followLeaf) throws IOException {
        Path absolute = path.toAbsolutePath();
        Path location = absolute.getRoot().toRealPath();
        var names = absolute.iterator();
        while (names.hasNext()) {
            // Only the current component may be collapsed. Its parent has already been resolved.
            Path name = names.next();
            // Future parents are fine, but a missing directory cannot be traversed to reach an existing file.
            if (name.toString().equals("..") && Files.notExists(location)) {
                throw new NoSuchFileException(location.toString());
            }
            location = location.resolve(name).normalize();
            if (!names.hasNext() && !followLeaf) break;
            if (!Files.notExists(location, LinkOption.NOFOLLOW_LINKS)) {
                location = location.toRealPath();
                if (names.hasNext() && !Files.isDirectory(location)) {
                    throw new NotDirectoryException(location.toString());
                }
            }
        }
        return location;
    }
}
