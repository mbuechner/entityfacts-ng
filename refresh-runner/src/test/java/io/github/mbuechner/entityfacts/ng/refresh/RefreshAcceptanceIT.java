/*
 * SPDX-License-Identifier: Apache-2.0
 * Project contact: Michael Büchner, Deutsche Digitale Bibliothek (https://github.com/mbuechner)
 * Project development assisted by OpenAI Codex (GPT-6).
 */
package io.github.mbuechner.entityfacts.ng.refresh;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;

import io.github.mbuechner.entityfacts.ng.refresh.openshift.CandidateProbe;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

/** Opt-in acceptance of the Java release workflow with real fixture JARs, OCI images and HTTP. */
class RefreshAcceptanceIT {
    private static final Path ROOT = Path.of("..").toAbsolutePath().normalize();
    private static final Path TOOL = ROOT.resolve("dump-tool/target/entityfacts-ng-dump-tool.jar");
    private static final String SERVICE = "service/target/entityfacts-ng-service.jar";
    private static final String PUBLIC_BASE = "https://data.example.org/entityfacts/";
    private static final List<String> PROFILES = List.of("download", "jsonld", "sparkey");

    @TempDir Path temp;
    private Path profiles;

    @Test
    void publishesOnlyCheckedReleasesAndRecoversInterruptedPublication() throws Exception {
        profiles = Files.createDirectory(temp.resolve("operator-profiles"));
        Files.writeString(profiles.resolve("download"), "INPUT=../../data/source.pica\nFORMAT=pica\n");
        Files.writeString(profiles.resolve("sparkey"), "FORMAT=sparkey\n");
        select(1);
        Path dumps = Files.createDirectory(temp.resolve("dumps"));
        try (var cluster = new LocalCluster(temp, dumps)) {
            var store = new TestStore(dumps, cluster);
            run(store, "fixture-a", 2);
            assertFalse(Files.exists(temp.resolve("fixture-a/data/gnd-auswahl.pica.gz")));
            assertTrue(Files.isRegularFile(temp.resolve("fixture-a/data/source.pica")));
            verifyPublication("first", "fixture-a", 1, dumps, cluster);
            run(store, "fixture-b", 0);
            verifyPublication("edited-profile", "fixture-b", 2, dumps, cluster);

            cluster.fault = Fault.BUILD;
            var buildFailure = assertThrows(IOException.class, () -> run(store, "fixture-build", 0));
            assertTrue(buildFailure.getMessage().contains("podman build failed"), buildFailure::toString);
            verifyPublication("build", "fixture-b", 2, dumps, cluster);

            cluster.fault = Fault.CORRUPT;
            var invalid = assertThrows(IOException.class, () -> run(store, "fixture-corrupt", 0));
            assertTrue(invalid.getMessage().contains("exited before readiness"), invalid::toString);
            System.out.println("Rejected unreadable candidate " + cluster.candidate);
            verifyPublication("corrupt", "fixture-b", 2, dumps, cluster);

            cluster.fault = Fault.ROLLOUT;
            assertThrows(RolloutFailure.class, () -> run(store, "fixture-rollout", 0));
            verifyPublication("rollout-rollback", "fixture-b", 2, dumps, cluster);

            select(3);
            store.stopBeforePublication = true;
            assertThrows(InterruptedPublication.class, () -> run(store, "fixture-c", 0));
            assertTrue(Files.exists(dumps.resolve("pending.json")));
            assertEquals("fixture-c", cluster.current().release());
            assertTrue(Files.isSameFile(dumps.resolve("entityfacts.ndjson.gz"), store.archive("fixture-b")));
            verifyDownload(cluster, store.archive("fixture-b"));
            new TestStore(dumps, cluster).recover();
            verifyPublication("recovery", "fixture-c", 3, dumps, cluster);
            assertFalse(Files.exists(dumps.resolve("pending.json")));
        }
    }

    private void select(int count) throws IOException {
        Files.writeString(profiles.resolve("jsonld"), "OFFLINE=true\nBASE_URL=" + PUBLIC_BASE + "\nNUM_RECORDS=" + count + "\n");
    }

    private void run(ReleaseStore store, String id, int editAfterMount) throws Exception {
        Path work = Files.createDirectory(temp.resolve(id));
        Files.createDirectories(work.resolve("data/.entityfacts-cache"));
        // Model the initial views supplied by the three read-only Kubernetes subPath mounts.
        for (String name : PROFILES) {
            Path cwd = Files.createDirectories(work.resolve("jobs").resolve(name));
            Files.copy(profiles.resolve(name), cwd.resolve(".env"));
        }
        if (editAfterMount > 0) select(editAfterMount);
        Path fixtures = ROOT.resolve("dump-tool/src/test/resources/fixtures");
        try (var out = Files.newBufferedWriter(work.resolve("data/source.pica"))) {
            for (String key : List.of("118577166", "118505556", "4005728-8")) {
                var fields = Files.readAllLines(fixtures.resolve(key + ".txt"));
                out.write("\u001e" + String.join("\u001e", fields).replace('$', '\u001f') + "\u001e\u001d");
            }
        }
        Refresh.buildRelease(store, id, work.resolve("snapshot"),
                (dump, snapshot) -> DumpJobs.generate(dump, snapshot, work, TOOL));
    }

    private static void verifyPublication(String scenario, String id, long count, Path dumps, LocalCluster cluster)
            throws Exception {
        Path dump = dumps.resolve("entityfacts.ndjson.gz");
        assertTrue(Files.isSameFile(dump, dumps.resolve("releases").resolve(id).resolve(dump.getFileName())));
        assertEquals(id, cluster.current().release());
        assertTrue(Files.readString(dumps.resolve("published.json")).contains(cluster.current().image()));
        try (var gzip = new GZIPInputStream(Files.newInputStream(dump));
             var reader = new BufferedReader(new InputStreamReader(gzip, UTF_8))) {
            var first = JsonMapper.builder().build().readTree(reader.readLine());
            assertEquals(PUBLIC_BASE + "context/v1/entityfacts.jsonld", first.path("@context").asString());
            assertEquals(PUBLIC_BASE + "118577166", first.at("/describedBy/@id").asString());
            assertEquals(count - 1, reader.lines().count());
        }
        CandidateProbe.verify(cluster.production.url(), dump);
        verifyDownload(cluster, dump);
        byte[] sha = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(dump));
        System.out.printf("EVIDENCE %s %s %s %s%n", scenario, id, cluster.current().image(),
                HexFormat.of().formatHex(sha));
    }

    private static void verifyDownload(LocalCluster cluster, Path expectedDump) throws Exception {
        URI base = cluster.production.url();
        var index = cluster.http.send(HttpRequest.newBuilder(base.resolve("/dumps/")).GET().build(),
                HttpResponse.BodyHandlers.ofString(UTF_8));
        assertEquals(200, index.statusCode());
        var link = Pattern.compile("<a href=\"([^\"]+)\">entityfacts\\.ndjson\\.gz</a>").matcher(index.body());
        assertTrue(link.find(), index::body);
        URI downloadUri = index.uri().resolve(link.group(1));
        assertEquals(base.resolve("/dumps/entityfacts.ndjson.gz"), downloadUri);
        assertFalse(index.body().contains("pending.json"));
        assertFalse(index.body().contains("published.json"));
        var request = HttpRequest.newBuilder(downloadUri)
                .header("Accept-Encoding", "gzip").GET().build();
        var download = cluster.http.send(request, HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(200, download.statusCode());
        assertEquals("application/gzip", download.headers().firstValue("Content-Type").orElseThrow());
        assertTrue(download.headers().firstValue("Content-Encoding").isEmpty());
        assertArrayEquals(Files.readAllBytes(expectedDump), download.body());
    }

    /** Simulates termination after rollout but before the public dump changes. */
    private static final class InterruptedPublication extends Error {}

    /** Reuses the real publication transaction with a controllable crash point on the test volume. */
    private static final class TestStore extends ReleaseStore {
        private boolean stopBeforePublication;

        TestStore(Path root, Cluster cluster) throws IOException {
            super(root, cluster);
        }

        @Override
        void syncDir(Path dir) throws IOException {
            // Opening a directory as a FileChannel is a Linux operation. NTFS links and renames remain real.
            if (!System.getProperty("os.name").startsWith("Windows")) super.syncDir(dir);
        }

        @Override
        void publish(Release target) throws IOException {
            if (stopBeforePublication) throw new InterruptedPublication();
            super.publish(target);
        }
    }

    /** Selects which step of the local build-to-publication sequence fails in a scenario. */
    private enum Fault { NONE, BUILD, CORRUPT, ROLLOUT }

    /** Identifies the running test container and its dynamically mapped HTTP endpoint. */
    private record Running(String name, URI url) {}

    /** Substitute for the cluster API. Real container builds, digest references and HTTP serve the fixture. */
    private static final class LocalCluster implements Cluster, AutoCloseable {
        private final String repository = "localhost/entityfacts-acceptance-" + UUID.randomUUID();
        private final Path path;
        private final Path dumps;
        private final List<String> tags = new ArrayList<>();
        private final HttpClient http = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).build();
        private Release current = new Release("bootstrap", repository + ":unpublished");
        private Running production;
        private Fault fault = Fault.NONE;
        private String candidate;

        LocalCluster(Path path, Path dumps) {
            this.path = path;
            this.dumps = dumps;
        }

        @Override
        public Release current() {
            return current;
        }

        @Override
        public String build(Path snapshot) throws Exception {
            candidate = null;
            Path context = Files.createTempDirectory(path, "context");
            Files.copy(ROOT.resolve("deploy/container/Containerfile"), context.resolve("Containerfile"));
            Files.createDirectories(context.resolve(SERVICE).getParent());
            Files.copy(ROOT.resolve(SERVICE), context.resolve(SERVICE));
            Path data = Files.createDirectories(context.resolve("data/entityfacts.sparkey"));
            if (fault != Fault.BUILD) Files.copy(snapshot.resolve("records.spi"), data.resolve("records.spi"));
            if (fault == Fault.CORRUPT) Files.writeString(data.resolve("records.spl"), "truncated");
            else Files.copy(snapshot.resolve("records.spl"), data.resolve("records.spl"));
            String tag = repository + ":b" + tags.size();
            podman("build", "--pull=never", "--layers=false", "--tag", tag, context.toString());
            tags.add(tag);
            String digest = podman("image", "inspect", "--format", "{{.Digest}}", tag);
            candidate = repository + "@" + digest;
            return candidate;
        }

        @Override
        public void testCandidate(String image, Path dump) throws Exception {
            Running running = start(image);
            try {
                CandidateProbe.verify(running.url(), dump);
            } finally {
                remove(running.name());
            }
        }

        @Override
        public void setRelease(Release previous, Release target) {
            assertEquals(current, previous);
            current = target;
        }

        @Override
        public void waitRollout(Release target) throws Exception {
            if (fault == Fault.ROLLOUT) {
                fault = Fault.NONE;
                throw new RolloutFailure("Injected rollout timeout");
            }
            Running next = start(target.image());
            if (production != null) remove(production.name());
            production = next;
        }

        private Running start(String image) throws Exception {
            String name = "entityfacts-acceptance-" + UUID.randomUUID();
            try {
                podman("run", "-d", "--name", name, "--pull=never", "--read-only", "--read-only-tmpfs=false",
                        "--user", "27341:0", "--cap-drop=ALL", "--tmpfs", "/tmp:rw,exec,nosuid,nodev",
                        "--volume", dumps.toAbsolutePath() + ":/dumps:ro",
                        "-p", "127.0.0.1::8080", image);
                URI base = URI.create("http://" + podman("port", name, "8080/tcp"));
                var probe = HttpRequest.newBuilder(base.resolve("/health/ready")).timeout(Duration.ofSeconds(2)).build();
                long deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
                while (System.nanoTime() < deadline) {
                    try {
                        if (http.send(probe, HttpResponse.BodyHandlers.discarding()).statusCode() == 200) {
                            return new Running(name, base);
                        }
                    } catch (IOException ignored) {
                        // The port can precede Tomcat's listener during startup.
                    }
                    if (!"true".equals(podman("inspect", "--format", "{{.State.Running}}", name))) {
                        throw new IOException("Image exited before readiness: " + image);
                    }
                    Thread.sleep(250);
                }
                throw new IOException("Image did not become ready: " + image);
            } catch (Exception e) {
                remove(name);
                throw e;
            }
        }

        private void remove(String name) throws Exception {
            podman("rm", "--force", "--ignore", name);
        }

        private String podman(String... args) throws Exception {
            var command = new ArrayList<>(List.of("podman"));
            command.addAll(List.of(args));
            Path out = path.resolve("podman.out");
            Path err = path.resolve("podman.err");
            var process = new ProcessBuilder(command).redirectOutput(out.toFile()).redirectError(err.toFile()).start();
            if (!process.waitFor(5, TimeUnit.MINUTES)) {
                process.destroyForcibly().waitFor();
                throw new IOException("podman " + args[0] + " timed out");
            }
            if (process.exitValue() != 0) throw new IOException("podman " + args[0] + " failed: " + Files.readString(err));
            return Files.readString(out).strip();
        }

        @Override
        public void close() throws Exception {
            http.close();
            if (production != null) remove(production.name());
            for (String tag : tags.reversed()) podman("rmi", tag);
        }
    }
}
