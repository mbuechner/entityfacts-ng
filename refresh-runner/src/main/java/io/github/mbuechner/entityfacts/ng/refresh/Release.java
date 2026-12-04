/*
 * SPDX-License-Identifier: Apache-2.0
 * Project contact: Michael Büchner, Deutsche Digitale Bibliothek (https://github.com/mbuechner)
 * Project development assisted by OpenAI Codex (GPT-6).
 */
package io.github.mbuechner.entityfacts.ng.refresh;

/**
 * Links the service image deployed by the cluster to its dump archive on the PVC.
 * @param release directory name used by the archive and publication journal
 * @param image immutable registry reference, or the initial placeholder for {@code bootstrap}
 */
public record Release(String release, String image) {
    /** Validates the archive key and requires a SHA-256 digest for every published release. */
    public Release {
        requireId(release);
        if (image == null || image.isBlank() ||
                (!release.equals("bootstrap") && !image.matches("[^@\\s]+@sha256:[0-9a-f]{64}"))) {
            throw new IllegalArgumentException("Expected an immutable service image for " + release);
        }
    }

    static void requireId(String id) {
        if (id == null || !id.matches("[a-z0-9][a-z0-9-]{0,62}")) throw new IllegalArgumentException("Invalid release ID");
    }

    /** @return whether the Deployment is waiting for its first published dump */
    public boolean bootstrap() {
        return "bootstrap".equals(release);
    }
}
