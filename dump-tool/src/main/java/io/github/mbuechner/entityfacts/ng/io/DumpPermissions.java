/*
 * SPDX-License-Identifier: Apache-2.0
 * Project contact: Michael Büchner, Deutsche Digitale Bibliothek (https://github.com/mbuechner)
 * Project development assisted by OpenAI Codex (GPT-6).
 */
package io.github.mbuechner.entityfacts.ng.io;

import java.io.IOException;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFileAttributes;

/**
 * Restores the existing destination's access attributes on its replacement before publication.
 * POSIX files retain their group and mode. Filesystems with ACL support use the destination's
 * access list. On first publication the temporary file supplies the initial permissions.
 */
public final class DumpPermissions {
    private DumpPermissions() {}

    /**
     * Copies the access attributes supported by the destination filesystem before the atomic move.
     *
     * @param destination published path whose access settings should survive replacement
     * @param tempFile completed file on the same filesystem that will replace the destination
     * @throws IOException if access settings cannot be read or applied before the move
     */
    public static void copyFromExisting(final Path destination, final Path tempFile) throws IOException {
        final FileStore store = Files.getFileStore(tempFile);
        if (store.supportsFileAttributeView(PosixFileAttributeView.class)) {
            final Class<? extends PosixFileAttributeView> viewType = PosixFileAttributeView.class;
            final var destinationView = Files.getFileAttributeView(destination, viewType);
            final var temporary = Files.getFileAttributeView(tempFile, viewType);
            if (destinationView == null || temporary == null) {
                throw new IOException("Could not access POSIX attributes for dump publication");
            }
            final PosixFileAttributes existing;
            try {
                existing = destinationView.readAttributes();
            } catch (NoSuchFileException ignored) {
                return;
            }
            if (!temporary.readAttributes().group().equals(existing.group())) {
                temporary.setGroup(existing.group());
            }
            temporary.setPermissions(existing.permissions());
            return;
        }
        try {
            if (store.supportsFileAttributeView(AclFileAttributeView.class)) {
                final Class<? extends AclFileAttributeView> aclType = AclFileAttributeView.class;
                final var destinationAcl = Files.getFileAttributeView(destination, aclType);
                final var tempAcl = Files.getFileAttributeView(tempFile, aclType);
                if (destinationAcl == null || tempAcl == null) {
                    throw new IOException("Could not access ACLs for dump publication");
                }
                tempAcl.setAcl(destinationAcl.getAcl());
            }
        } catch (NoSuchFileException ignored) {
            // First publication keeps the temp file's default permissions.
        }
    }
}
