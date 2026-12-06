/*
 * SPDX-License-Identifier: Apache-2.0
 * Project contact: Michael Büchner, Deutsche Digitale Bibliothek (https://github.com/mbuechner)
 * Project development assisted by OpenAI Codex (GPT-6).
 */
package io.github.mbuechner.entityfacts.ng.refresh;

import java.nio.file.Path;

/** Cluster operations needed by the release transaction. */
public interface Cluster {
    /**
     * Reads the release annotation and container image from the same Deployment template.
     * @return the configured service release, including the bootstrap state
     * @throws Exception if the Deployment cannot be read or contains an invalid pair
     */
    Release current() throws Exception;
    /**
     * Uploads the prepared Sparkey pair with the service JAR and waits for that binary build.
     * @param snapshot directory containing records.spi and records.spl
     * @return registry pull reference pinned to the completed image digest
     * @throws Exception if upload, build or digest resolution fails
     */
    String build(Path snapshot) throws Exception;
    /**
     * Verifies a record and its ETag on a temporary service running the candidate digest.
     * @param target dump release and immutable pull reference to verify together
     * @param dump gzip-compressed NDJSON used to build the index
     * @throws Exception if startup or comparison fails
     */
    void testCandidate(Release target, Path dump) throws Exception;
    /**
     * Changes the Deployment only while it still points at the expected release.
     * @param previous release observed before the switch
     * @param target release to deploy
     * @throws Exception if the Deployment changed concurrently or the update fails
     */
    void setRelease(Release previous, Release target) throws Exception;
    /**
     * Waits for the requested image to serve the desired replica count.
     * @param target release expected in the Deployment
     * @throws RolloutFailure if the observed rollout fails and should be rolled back
     * @throws Exception if the cluster state cannot be established and recovery must be retried
     */
    void waitRollout(Release target) throws Exception;
}
