/*
 * SPDX-License-Identifier: Apache-2.0
 * Project contact: Michael Büchner, Deutsche Digitale Bibliothek (https://github.com/mbuechner)
 * Project development assisted by OpenAI Codex (GPT-6).
 */
package io.github.mbuechner.entityfacts.ng.refresh;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.UUID;

import io.github.mbuechner.entityfacts.ng.refresh.openshift.OpenShift;

import static java.nio.file.StandardOpenOption.CREATE;
import static java.nio.file.StandardOpenOption.WRITE;

/** Entry point of the scheduled Job and manual recovery/rollback Jobs. */
public final class Refresh {
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneOffset.UTC);

    /** Produces one dump and its matching index at fresh destinations under the publication lock. */
    @FunctionalInterface
    interface Generate {
        void run(Path dump, Path snapshot) throws Exception;
    }

    /**
     * Acquires the dump-volume lock, reconciles the journal, then runs the requested operation.
     * @param args empty for a refresh, or {@code --help}, {@code --recover-only} or {@code --rollback RELEASE}
     * @throws Exception if a competing job holds the lock or the operation cannot complete
     */
    public static void main(String[] args) throws Exception {
        Locale.setDefault(Locale.ENGLISH);
        boolean rollback = args.length == 2 && args[0].equals("--rollback");
        boolean recoverOnly = args.length == 1 && args[0].equals("--recover-only");
        if (args.length > 0 && !rollback && !recoverOnly) {
            System.err.println("Usage: java -jar entityfacts-ng-refresh.jar [--recover-only | --rollback RELEASE]");
            if (args.length != 1 || !args[0].equals("--help")) System.exit(2);
            return;
        }
        Path root = Path.of("/dumps");
        try (var file = FileChannel.open(root.resolve(".refresh.lock"), CREATE, WRITE); var lock = file.tryLock()) {
            if (lock == null) throw new IOException("Another job holds the PVC lock");
            var store = new ReleaseStore(root, OpenShift.inCluster());
            System.out.println("recovery: Acquired the dump PVC lock. Checking for an unfinished publication");
            store.recover();
            if (rollback) {
                Release target = store.manifest(args[1]);
                System.out.println("rollback: Activating archived release " + target.release());
                store.promote(target);
            } else if (!recoverOnly) {
                store.prune(Integer.parseInt(System.getenv("RETENTION_DAYS")));
                String id = STAMP.format(Instant.now()) + "-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
                buildRelease(store, id, Path.of("/work/data", id + ".sparkey"), DumpJobs::generate);
            }
        }
    }

    /** Records a release for promotion only after its immutable candidate passes the HTTP probe. */
    static void buildRelease(ReleaseStore store, String id, Path snapshot, Generate generate) throws Exception {
        System.out.println("release: Starting daily refresh " + id);
        Path dump = store.archive(id);
        Files.createDirectory(dump.getParent());
        generate.run(dump, snapshot);
        Release target = new Release(id, store.cluster.build(snapshot));
        store.cluster.testCandidate(target.image(), dump);
        store.record(target);
        store.promote(target);
    }
}
