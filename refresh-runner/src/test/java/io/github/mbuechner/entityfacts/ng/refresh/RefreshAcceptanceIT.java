/*
 * SPDX-License-Identifier: Apache-2.0
 * Project contact: Michael Büchner, Deutsche Digitale Bibliothek (https://github.com/mbuechner)
 * Project development assisted by OpenAI Codex (GPT-6).
 */
package io.github.mbuechner.entityfacts.ng.refresh;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetSocketAddress;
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
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.zip.GZIPInputStream;

import com.sun.net.httpserver.HttpServer;
import io.github.mbuechner.entityfacts.ng.refresh.openshift.CandidateProbe;
import io.github.mbuechner.entityfacts.ng.refresh.openshift.Deadline;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

/** Opt-in acceptance of the Java release workflow with real fixture JARs, OCI images and HTTP. */
class RefreshAcceptanceIT {
    private static final Path ROOT = Path.of("..").toAbsolutePath().normalize();
    private static final Path TOOL = ROOT.resolve("dump-tool/target/entityfacts-ng-dump-tool.jar");
    private static final String SERVICE = "service/target/entityfacts-ng-service.jar";
    private static final String PUBLIC_BASE = "https://data.example.org/entityfacts/";
    private static final String FIRST = "20261201-011500-aaaaaaaaaaaa";
    private static final String SECOND = "20261202-011500-bbbbbbbbbbbb";
    private static final String THIRD = "20261203-011500-cccccccccccc";
    private static final List<String> PROFILES = List.of("download", "jsonld", "sparkey");
    private static final Set<String> FIXTURE_OS_ENV = Set.of("PATH", "SYSTEMROOT", "WINDIR", "TEMP", "TMP", "TMPDIR",
            "HOME", "USERPROFILE", "LOCALAPPDATA", "LANG", "LC_ALL", "LD_LIBRARY_PATH", "DYLD_LIBRARY_PATH");

    @TempDir Path temp;
    private Path profiles;

    @Test
    void streamsToolProgressBeforeCatmirRespondsAndReportsTheFailureWithoutItsAccessToken() throws Exception {
        String progress = " INFO Dump progress | Written 0 | PICA 0 read | CATMIR pending";
        var catmir = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            catmir.createContext("/records", exchange -> {
                try (exchange) {
                    // Bound the wait so a regression in live logging yields a diagnostic instead of a deadlock.
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                    while (System.nanoTime() < deadline) {
                        if (Files.readString(temp.resolve("runner.log"), ISO_8859_1).contains(progress)) {
                            exchange.sendResponseHeaders(503, -1);
                            return;
                        }
                        try {
                            Thread.sleep(25);
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                            return;
                        }
                    }
                    exchange.sendResponseHeaders(504, -1);
                }
            });
            catmir.start();
            Files.createDirectories(temp.resolve("data"));
            String profileText = "DUMP_PROGRESS_INTERVAL_SECONDS=1\nCATMIR_URL=http://127.0.0.1:"
                    + catmir.getAddress().getPort() + "/records?token=private-fixture-token\n";
            for (String profile : PROFILES) {
                Path dir = Files.createDirectories(temp.resolve("jobs").resolve(profile));
                Files.writeString(dir.resolve(".env"), profile.equals("download") ? profileText : "");
            }
            var failure = assertThrows(IOException.class,
                    () -> generateFixture(temp.resolve("entityfacts.ndjson.gz"), temp.resolve("index"), temp));
            String report = failure.getMessage();
            assertTrue(report.contains(progress), report);
            assertTrue(report.contains(" INFO Dump stopped | Written 0 | PICA 0 read | CATMIR pending"), report);
            assertTrue(report.contains(" ERROR Dump aborted: CATMIR returned HTTP 503"), report);
            assertTrue(report.contains(" INFO Total elapsed time:"), report);
            assertTrue(report.contains("download: Failed (exit code 1)"), report);
            assertFalse(report.contains(" INFO Dump complete"), report);
            assertFalse(report.contains("jsonld: Starting"), report);
            assertFalse(report.contains("private-fixture-token"), report);
        } finally {
            catmir.stop(0);
        }
    }

    @Test
    void publishesOnlyCheckedReleasesAndRecoversInterruptedPublication() throws Exception {
        profiles = Files.createDirectory(temp.resolve("operator-profiles"));
        Files.writeString(profiles.resolve("download"), "INPUT=../../data/source.pica\nFORMAT=pica\n");
        Files.writeString(profiles.resolve("sparkey"), "FORMAT=sparkey\n");
        select(1);
        Path dumps = Files.createDirectory(temp.resolve("dumps"));
        try (var cluster = new LocalCluster(temp, dumps)) {
            var store = new TestStore(dumps, cluster);
            run(store, FIRST, 2);
            String log = Files.readString(temp.resolve(FIRST).resolve("runner.log"));
            assertTrue(log.contains(" INFO Dump complete | Written 1 | PICA 1 read | MySQL 0 rows (0 queries)"
                    + " | Wikimedia 0 HTTP requests (0 retries, 0 failed, 0 failed batches)"
                    + " | Commons metadata 0 found, 0 missing | SQLite off | "), log);
            assertTrue(log.contains(" INFO Dump complete | Written 1 | NDJSON 1 read | "), log);
            assertFalse(Files.exists(temp.resolve(FIRST).resolve("data/gnd-auswahl.pica.gz")));
            assertTrue(Files.isRegularFile(temp.resolve(FIRST).resolve("data/source.pica")));
            verifyPublication("first", FIRST, 1, dumps, cluster);
            run(store, SECOND, 0);
            verifyPublication("edited-profile", SECOND, 2, dumps, cluster);

            cluster.fault = Fault.BUILD;
            var buildFailure = assertThrows(IOException.class, () -> run(store, "20261202-020000-000000000001", 0));
            assertTrue(buildFailure.getMessage().contains("podman build failed"), buildFailure::toString);
            verifyPublication("build", SECOND, 2, dumps, cluster);

            cluster.fault = Fault.CORRUPT;
            var invalid = assertThrows(IOException.class, () -> run(store, "20261202-030000-000000000002", 0));
            assertTrue(invalid.getMessage().contains("exited before readiness"), invalid::toString);
            System.out.println("Rejected unreadable candidate " + cluster.candidate);
            verifyPublication("corrupt", SECOND, 2, dumps, cluster);

            cluster.fault = Fault.ROLLOUT;
            assertThrows(RolloutFailure.class, () -> run(store, "20261202-040000-000000000003", 0));
            verifyPublication("rollout-rollback", SECOND, 2, dumps, cluster);

            select(3);
            store.stopBeforePublication = true;
            assertThrows(InterruptedPublication.class, () -> run(store, THIRD, 0));
            assertTrue(Files.exists(dumps.resolve("pending.json")));
            assertEquals(THIRD, cluster.current().release());
            Path previousDump = dumps.resolve("authorities-gnd_entityfacts_20261202-011500.ndjson.gz");
            assertTrue(Files.isSameFile(previousDump, store.archive(SECOND)));
            verifyDownload(cluster, previousDump, 2);
            new TestStore(dumps, cluster).recover();
            verifyPublication("recovery", THIRD, 3, dumps, cluster);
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
                (dump, snapshot) -> generateFixture(dump, snapshot, work));
    }

    /** Runs the real dump subprocesses with only the test profiles and the host's OS settings. */
    private static void generateFixture(Path dump, Path snapshot, Path work) throws IOException, InterruptedException {
        var java = Path.of(System.getProperty("java.home"), "bin", "java");
        var child = new ProcessBuilder(java.toString(), "-Dstdout.encoding=UTF-8", "-Dstderr.encoding=UTF-8",
                "-cp", System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")),
                RefreshAcceptanceIT.class.getName(), dump.toString(), snapshot.toString(), work.toString());
        child.environment().keySet().removeIf(key -> !FIXTURE_OS_ENV.contains(key.toUpperCase(Locale.ROOT)));
        Path log = work.resolve("runner.log");
        var process = child.redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            if (!process.waitFor(90, TimeUnit.SECONDS)) throw new IOException("Fixture dump timed out");
            String report = Files.readString(log);
            if (process.exitValue() != 0) throw new IOException(report);
            System.out.print(report);
        } finally {
            if (process.isAlive()) {
                process.descendants().forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly();
            }
        }
    }

    /** Entry point of the isolated fixture process launched by {@link #generateFixture}. */
    public static void main(String[] args) throws Exception {
        DumpJobs.generate(Path.of(args[0]), Path.of(args[1]), Path.of(args[2]), TOOL);
    }

    private static void verifyPublication(String scenario, String id, long count, Path dumps, LocalCluster cluster)
            throws Exception {
        Path dump = dumps.resolve("authorities-gnd_entityfacts_" + id.substring(0, 15) + ".ndjson.gz");
        assertTrue(Files.isSameFile(dump, dumps.resolve("releases").resolve(id).resolve("entityfacts.ndjson.gz")));
        assertTrue(Files.isSameFile(dump, dumps.resolve("entityfacts.ndjson.gz")));
        assertEquals(id, cluster.current().release());
        assertTrue(Files.readString(dumps.resolve("published.json")).contains(cluster.current().image()));
        try (var gzip = new GZIPInputStream(Files.newInputStream(dump));
             var reader = new BufferedReader(new InputStreamReader(gzip, UTF_8))) {
            var first = JsonMapper.builder().build().readTree(reader.readLine());
            assertEquals(PUBLIC_BASE + "context/v1/entityfacts.jsonld", first.path("@context").asString());
            assertEquals(PUBLIC_BASE + "118577166", first.at("/describedBy/@id").asString());
            assertEquals(count - 1, reader.lines().count());
        }
        CandidateProbe.verify(cluster.production.url(), dump, id);
        verifyDownload(cluster, dump, count);
        byte[] sha = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(dump));
        System.out.printf("EVIDENCE %s %s %s %s%n", scenario, id, cluster.current().image(),
                HexFormat.of().formatHex(sha));
    }

    private static void verifyDownload(LocalCluster cluster, Path expectedDump, long count) throws Exception {
        URI base = cluster.production.url();
        var deadline = Deadline.after(Duration.ofSeconds(15));
        var index = deadline.send(cluster.http, HttpRequest.newBuilder(base.resolve("/dumps/")).GET().build(),
                HttpResponse.BodyHandlers.ofString(UTF_8));
        assertEquals(200, index.statusCode());
        URI downloadUri = base.resolve("/dumps/" + expectedDump.getFileName());
        assertEquals("application/ld+json", index.headers().firstValue("Content-Type").orElseThrow().split(";")[0]);
        var datasets = JsonMapper.builder().build().readTree(index.body()).required("datasets");
        assertEquals(1, datasets.size(), index::body);
        var dataset = datasets.required(0);
        assertEquals(count, dataset.required("recordCount").asLong());
        assertEquals(downloadUri, index.uri().resolve(dataset.at("/distribution/downloadURL").asString()));
        assertFalse(index.body().contains("pending.json"));
        assertFalse(index.body().contains("published.json"));
        var request = HttpRequest.newBuilder(downloadUri)
                .header("Accept-Encoding", "gzip").GET().build();
        var download = deadline.send(cluster.http, request, HttpResponse.BodyHandlers.ofByteArray());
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
        void publish(Release target, Release obsolete) throws IOException {
            if (stopBeforePublication) throw new InterruptedPublication();
            super.publish(target, obsolete);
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
        private final List<String> containers = new ArrayList<>();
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
        public void testCandidate(Release target, Path dump) throws Exception {
            Running running = start(target);
            try {
                CandidateProbe.verify(running.url(), dump, target.release());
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
            Running next = start(target);
            if (production != null) remove(production.name());
            production = next;
        }

        private Running start(Release target) throws Exception {
            String image = target.image();
            String name = "entityfacts-acceptance-" + UUID.randomUUID();
            containers.add(name); // Also covers cleanup after a failed stop of the previous release.
            var startup = Deadline.after(Duration.ofSeconds(60));
            try {
                podman(startup, "run", "-d", "--name", name, "--pull=never", "--read-only", "--read-only-tmpfs=false",
                        "--user", "27341:0", "--cap-drop=ALL", "--tmpfs", "/tmp:rw,exec,nosuid,nodev",
                        "--env", "ENTITYFACTS_NG_DUMP_VERSION=" + target.release(),
                        "--volume", dumps.toAbsolutePath() + ":/dumps:ro",
                        "-p", "127.0.0.1::8080", image);
                URI base = URI.create("http://" + podman(startup, "port", name, "8080/tcp"));
                var probe = HttpRequest.newBuilder(base.resolve("/health/ready")).build();
                while (!startup.expired()) {
                    try {
                        var response = startup.cappedAt(Duration.ofSeconds(2)).send(http, probe, HttpResponse.BodyHandlers.discarding());
                        if (response.statusCode() == 200) {
                            return new Running(name, base);
                        }
                    } catch (IOException ignored) {
                        // The port can precede Tomcat's listener during startup.
                    }
                    if (startup.expired()) break;
                    if (!"true".equals(podman(startup, "inspect", "--format", "{{.State.Running}}", name))) {
                        throw new IOException("Image exited before readiness: " + image);
                    }
                    startup.pause(Duration.ofMillis(250));
                }
                throw new IOException("Image did not become ready: " + image);
            } catch (Exception e) {
                remove(name);
                throw e;
            }
        }

        private void remove(String name) throws Exception {
            podman("rm", "--force", "--ignore", name);
            containers.remove(name);
        }

        private String podman(String... args) throws Exception {
            return podman(Deadline.after(Duration.ofMinutes(5)), args);
        }

        private String podman(Deadline deadline, String... args) throws Exception {
            var command = new ArrayList<>(List.of("podman"));
            command.addAll(List.of(args));
            Path out = path.resolve("podman.out");
            Path err = path.resolve("podman.err");
            var process = new ProcessBuilder(command).redirectOutput(out.toFile()).redirectError(err.toFile()).start();
            if (!process.waitFor(deadline.endNanos() - System.nanoTime(), TimeUnit.NANOSECONDS)) {
                process.destroyForcibly().waitFor();
                throw new IOException("podman " + args[0] + " timed out");
            }
            if (process.exitValue() != 0) throw new IOException("podman " + args[0] + " failed: " + Files.readString(err));
            return Files.readString(out).strip();
        }

        @Override
        public void close() throws Exception {
            http.close();
            if (!containers.isEmpty()) {
                var cleanup = new ArrayList<>(List.of("rm", "--force", "--ignore"));
                cleanup.addAll(containers);
                podman(cleanup.toArray(String[]::new));
            }
            for (String tag : tags.reversed()) podman("rmi", tag);
        }
    }
}
