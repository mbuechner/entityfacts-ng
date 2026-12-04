/*
 * SPDX-License-Identifier: Apache-2.0
 * Project contact: Michael Büchner, Deutsche Digitale Bibliothek (https://github.com/mbuechner)
 * Project development assisted by OpenAI Codex (GPT-6).
 */
package io.github.mbuechner.entityfacts.ng.refresh;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Comparator;
import java.util.HashSet;

import tools.jackson.databind.ObjectMapper;

import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;
import static java.nio.file.StandardOpenOption.READ;
import static java.nio.file.StandardOpenOption.WRITE;

/** Persistent state of one Deployment, always accessed under the dump PVC's exclusive lock. */
class ReleaseStore {
    private static final ObjectMapper JSON = new ObjectMapper();
    /** Records intent before the first Deployment change, including the direction to resume after a crash. */
    private record Journal(Release previous, Release target, boolean rollback) {}

    final Cluster cluster;
    private final Path root;
    private final Path releases;
    private final Path pending;
    private final Path published;
    private final Path publicDump;

    ReleaseStore(Path root, Cluster cluster) throws IOException {
        this.cluster = cluster;
        this.root = root;
        releases = Files.createDirectories(root.resolve("releases"));
        pending = root.resolve("pending.json");
        published = root.resolve("published.json");
        publicDump = root.resolve("entityfacts.ndjson.gz");
    }

    Path archive(String id) {
        Release.requireId(id);
        if ("bootstrap".equals(id)) throw new IllegalArgumentException("Bootstrap has no archive");
        return releases.resolve(id).resolve("entityfacts.ndjson.gz");
    }

    Release manifest(String id) throws IOException {
        Path dump = archive(id);
        var target = JSON.readValue(Files.readAllBytes(dump.resolveSibling("release.json")), Release.class);
        if (!target.release().equals(id) || !Files.isRegularFile(dump)) {
            throw new IOException("Missing dump or inconsistent release manifest for " + id);
        }
        return target;
    }

    void record(Release target) throws IOException {
        Path dump = archive(target.release());
        // The exporter creates its temporary file owner-only. Readers mounting
        // the dump PVC read-only share its fsGroup with the publisher.
        var attributes = Files.getFileAttributeView(dump, PosixFileAttributeView.class);
        if (attributes != null) {
            var permissions = new HashSet<>(attributes.readAttributes().permissions());
            permissions.add(PosixFilePermission.GROUP_READ);
            attributes.setPermissions(permissions);
        }
        try (var file = FileChannel.open(dump, WRITE)) {
            file.force(true);
        }
        save(dump.resolveSibling("release.json"), target);
        syncDir(releases);
    }

    private void save(Path path, Object value) throws IOException {
        Path temp = path.resolveSibling(path.getFileName() + ".tmp");
        Files.write(temp, JSON.writerWithDefaultPrettyPrinter().writeValueAsBytes(value));
        try (var file = FileChannel.open(temp, WRITE)) {
            file.force(true);
        }
        Files.move(temp, path, ATOMIC_MOVE, REPLACE_EXISTING);
        syncDir(path.getParent());
    }

    void syncDir(Path directory) throws IOException {
        try (var dir = FileChannel.open(directory, READ)) {
            dir.force(true);
        }
    }

    private Release current() throws Exception {
        Release live = cluster.current();
        if (live.bootstrap()) {
            if (Files.exists(published) || Files.exists(publicDump)) throw new IOException("Bootstrap has published data");
        } else if (!JSON.readValue(Files.readAllBytes(published), Release.class).equals(live)
                || !Files.isSameFile(publicDump, archive(live.release()))) {
            throw new IOException("Deployment differs from the published dump");
        }
        return live;
    }

    void promote(Release target) throws Exception {
        if (Files.exists(pending)) throw new IOException("Recover the pending release first");
        if (!target.equals(manifest(target.release()))) throw new IOException("Release differs from the tested image");
        Release previous = current();
        if (previous.equals(target)) {
            System.out.printf("publish: Release %s is already published%n", target.release());
            return;
        }
        Journal journal = new Journal(previous, target, false);
        save(pending, journal);
        apply(journal);
    }

    /** Replays the recorded decision against the live Deployment before exposing the corresponding dump. */
    void recover() throws Exception {
        if (!Files.exists(pending)) {
            Release live = current();
            System.out.printf("recovery: No unfinished publication | current release=%s%n", live.release());
            return;
        }
        Journal journal = JSON.readValue(Files.readAllBytes(pending), Journal.class);
        // Earlier runners journaled rollbacks to the currently published release, even if it was unhealthy.
        if (journal.previous().equals(journal.target()) && current().equals(journal.target())) {
            clearJournal();
            System.out.printf("recovery: Release %s was already published. Cleared its redundant journal%n", journal.target().release());
            return;
        }
        System.out.printf("recovery: Resuming %s from the publication journal%n",
                journal.rollback() ? "rollback to " + journal.previous().release() : "publication of " + journal.target().release());
        apply(journal);
    }

    /** Applies the durable decision for both a new publication and a resumed one. */
    private void apply(Journal journal) throws Exception {
        if (journal.rollback()) {
            switchTo(journal.target(), journal.previous());
            finish(journal.previous());
            return;
        }
        try {
            switchTo(journal.previous(), journal.target());
        } catch (RolloutFailure failure) {
            // Record the decision before the API call, including on the very first rollout.
            save(pending, new Journal(journal.previous(), journal.target(), true));
            System.err.printf("rollback: Rollout of %s failed (%s). Restoring %s%n",
                    journal.target().release(), failure.getMessage(), journal.previous().release());
            switchTo(journal.target(), journal.previous());
            finish(journal.previous());
            throw failure;
        }
        finish(journal.target());
    }

    private void switchTo(Release from, Release to) throws Exception {
        Release live = cluster.current();
        if (!live.equals(to)) {
            if (!live.equals(from)) throw new IOException("Deployment differs from both releases in pending.json");
            cluster.setRelease(from, to);
        }
        cluster.waitRollout(to);
    }

    private void finish(Release target) throws IOException {
        System.out.println(target.bootstrap()
                ? "publish: Restoring the empty installation and removing the public dump"
                : "publish: Making the dump for release " + target.release() + " available for download");
        publish(target);
        clearJournal();
        if (target.bootstrap()) {
            System.out.println("publish: Empty installation restored. No dump is published");
        } else {
            System.out.printf("publish: Release %s is live | download=/dumps/entityfacts.ndjson.gz%n", target.release());
        }
    }

    private void clearJournal() throws IOException {
        Files.delete(pending);
        syncDir(root);
    }

    /** Replaces the public name with a hard link on the same volume so existing downloads can finish. */
    void publish(Release target) throws IOException {
        Path temp = root.resolve(".publish.tmp");
        Files.deleteIfExists(temp);
        if (target.bootstrap()) {
            Files.deleteIfExists(publicDump);
            Files.deleteIfExists(published);
            syncDir(root);
        } else {
            Path dump = archive(target.release());
            if (!Files.exists(publicDump) || !Files.isSameFile(dump, publicDump)) {
                Files.createLink(temp, dump);
                Files.move(temp, publicDump, ATOMIC_MOVE, REPLACE_EXISTING);
            }
            save(published, target);
        }
    }

    void prune(int days) throws Exception {
        if (days < 0) throw new IllegalArgumentException("Negative retention period");
        if (days == 0) {
            System.out.println("cleanup: Archive retention is disabled");
            return;
        }
        if (Files.exists(pending)) throw new IOException("Cannot prune during publication");
        String active = current().release();
        Instant cutoff = Instant.now().minus(days, ChronoUnit.DAYS);
        System.out.printf("cleanup: Checking for inactive archives older than %d days%n", days);
        int removed = 0;
        try (var entries = Files.newDirectoryStream(releases)) {
            for (Path dir : entries) {
                String id = dir.getFileName().toString();
                if (!id.matches("[0-9]{8}-[0-9]{6}-[0-9a-f]{12}") || id.equals(active)
                        || !Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)
                        || !Files.getLastModifiedTime(dir).toInstant().isBefore(cutoff)) continue;
                // walk does not follow symbolic links. Delete only generated release directories.
                try (var paths = Files.walk(dir)) {
                    for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
                }
                removed++;
                System.out.println("cleanup: Deleted expired archive " + id);
            }
        }
        System.out.println("cleanup: Completed | archives deleted=" + removed);
    }
}
