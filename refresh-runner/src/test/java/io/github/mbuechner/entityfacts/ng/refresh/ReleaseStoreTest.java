/*
 * SPDX-License-Identifier: Apache-2.0
 * Project contact: Michael Büchner, Deutsche Digitale Bibliothek (https://github.com/mbuechner)
 * Project development assisted by OpenAI Codex (GPT-6).
 */
package io.github.mbuechner.entityfacts.ng.refresh;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

/** Exercises crash recovery with real journal files and a controllable Deployment. */
class ReleaseStoreTest {
    @TempDir Path dumps;
    private static final Release EMPTY = new Release("bootstrap", "service:unpublished");
    private static final Release FIRST = new Release("first", "service@sha256:" + "1".repeat(64));
    private static final Release NEXT = new Release("next", "service@sha256:" + "2".repeat(64));

    @Test
    void selectingTheCurrentReleaseWhileUnhealthyStillAllowsRollbackToAnotherArchive() throws Exception {
        var cluster = new Deployment();
        var store = new Store(cluster);
        store.prepare(FIRST);
        store.promote(FIRST);
        cluster.unavailable = FIRST;

        store.promote(FIRST);
        assertFalse(Files.exists(dumps.resolve("pending.json")));

        // Older versions could leave this journal after trying to roll back to the same unhealthy release.
        String current = Files.readString(dumps.resolve("published.json"));
        Path pending = dumps.resolve("pending.json");
        Files.writeString(pending, "{\"previous\":%s,\"target\":%s,\"rollback\":true}".formatted(current, current));
        store.recover();
        assertFalse(Files.exists(pending));
        store.prepare(NEXT);
        store.promote(NEXT);
        assertEquals(NEXT, cluster.current());
    }

    @Test
    void canRestoreTheEmptyInstallationAfterCrashDuringFirstPublication() throws Exception {
        var cluster = new Deployment();
        var store = new Store(cluster);
        store.prepare(FIRST);
        store.interruptAfterPublication = true;
        assertThrows(InterruptedPublication.class, () -> store.promote(FIRST));
        assertTrue(Files.exists(dumps.resolve("entityfacts.ndjson.gz")));
        assertTrue(Files.exists(dumps.resolve("pending.json")));

        cluster.unavailable = FIRST;
        var resumed = new Store(cluster);
        assertThrows(RolloutFailure.class, resumed::recover);
        assertEquals(EMPTY, cluster.current());
        assertFalse(Files.exists(dumps.resolve("entityfacts.ndjson.gz")));
        assertFalse(Files.exists(dumps.resolve("published.json")));
        assertFalse(Files.exists(dumps.resolve("pending.json")));
    }

    @Test
    void interruptedRollbackResumesThePreviousDigestAndCanLaterSelectAnArchivedRelease() throws Exception {
        var cluster = new Deployment();
        var store = new Store(cluster);
        store.prepare(FIRST);
        store.promote(FIRST);
        store.prepare(NEXT);
        cluster.unavailable = NEXT;
        cluster.breakBeforeRollback = true;
        assertThrows(IOException.class, () -> store.promote(NEXT));
        assertTrue(Files.exists(dumps.resolve("pending.json")));
        assertTrue(Files.isSameFile(store.archive("first"), dumps.resolve("entityfacts.ndjson.gz")));
        new Store(cluster).recover();
        assertEquals(FIRST, cluster.current());
        assertFalse(Files.exists(dumps.resolve("pending.json")));

        cluster.unavailable = null;
        store.promote(NEXT);
        store.promote(store.manifest("first"));
        assertEquals(FIRST, cluster.current());
        assertTrue(Files.isSameFile(store.archive("first"), dumps.resolve("entityfacts.ndjson.gz")));
    }

    /** Simulates abrupt termination between replacing the public dump and clearing the journal. */
    private static final class InterruptedPublication extends Error {}

    /** Injects publication failures while retaining the real archive and journal operations. */
    private final class Store extends ReleaseStore {
        boolean interruptAfterPublication;
        Store(Cluster cluster) throws IOException {
            super(dumps, cluster);
        }
        void prepare(Release release) throws IOException {
            Path file = archive(release.release());
            Files.createDirectory(file.getParent());
            Files.writeString(file, release.release());
            record(release);
        }
        @Override void syncDir(Path dir) throws IOException {
            if (!System.getProperty("os.name").startsWith("Windows")) super.syncDir(dir);
        }
        @Override void publish(Release target) throws IOException {
            super.publish(target);
            if (interruptAfterPublication) throw new InterruptedPublication();
        }
    }

    /** Holds the desired release across restarts and can interrupt a rollback or reject a rollout. */
    private static final class Deployment implements Cluster {
        Release live = EMPTY;
        Release unavailable;
        boolean breakBeforeRollback;

        public Release current() { return live; }
        public String build(Path snapshot) { throw new UnsupportedOperationException(); }
        public void testCandidate(String image, Path dump) { throw new UnsupportedOperationException(); }
        public void setRelease(Release from, Release target) throws IOException {
            assertEquals(from, live);
            if (breakBeforeRollback && target.equals(FIRST)) {
                breakBeforeRollback = false;
                throw new IOException("Fixture API unavailable while restoring previous image");
            }
            live = target;
        }
        public void waitRollout(Release release) throws RolloutFailure {
            if (release.equals(unavailable)) throw new RolloutFailure("Fixture progress deadline");
        }
    }
}
