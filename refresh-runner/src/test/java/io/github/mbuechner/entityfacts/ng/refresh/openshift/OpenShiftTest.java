/*
 * SPDX-License-Identifier: Apache-2.0
 * Project contact: Michael Büchner, Deutsche Digitale Bibliothek (https://github.com/mbuechner)
 * Project development assisted by OpenAI Codex (GPT-6).
 */
package io.github.mbuechner.entityfacts.ng.refresh.openshift;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpTimeoutException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.GZIPOutputStream;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import io.github.mbuechner.entityfacts.ng.refresh.Release;
import io.github.mbuechner.entityfacts.ng.refresh.RolloutFailure;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import static org.junit.jupiter.api.Assertions.*;

/** Exercises binary uploads, candidate cleanup and rollout deadlines against a loopback cluster API. */
class OpenShiftTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String BUILD = "/apis/build.openshift.io/v1/namespaces/library";
    private static final String INSTANTIATE = BUILD + "/buildconfigs/ef-test/instantiatebinary";
    private static final String NAMED_BUILD = BUILD + "/builds/ef-test-37";
    private static final String DEPLOYMENT = "/apis/apps/v1/namespaces/library/deployments/ef-test";
    private static final String REPOSITORY = "registry.local:5000/library/ef-test";
    private static final String DIGEST = "sha256:" + "ab".repeat(32);
    private static final String RELEASE = "mbuechner.github.io/release";
    private static final String PODS = "/api/v1/namespaces/library/pods";
    private static final String POD_UID = "f31f01aa-96a8-4ed8-9d75-be80279ee3c9";
    private final AtomicReference<Throwable> handlerFailure = new AtomicReference<>();
    private final Map<String, byte[]> archive = new HashMap<>();
    private final Map<String, String> env = new HashMap<>(Map.of("RESOURCE_NAME", "ef-test", "INITIAL_REPLICAS", "3",
            "UPLOAD_TIMEOUT_SECONDS", "5", "BUILD_TIMEOUT_SECONDS", "5",
            "ROLLOUT_TIMEOUT_SECONDS", "5", "CANDIDATE_TIMEOUT_SECONDS", "5",
            "JOB_NAME", "fixture", "JOB_UID", "456ea01d-85cc-425b-8bd2-1c96de3afd97"));
    @TempDir Path temp;
    private HttpServer server;
    private HttpClient client;
    private OpenShift cluster;
    private Path token;
    private Path snapshot;

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.start();
        token = temp.resolve("token");
        Files.writeString(token, "first");
        Path assets = Files.createDirectory(temp.resolve("assets"));
        snapshot = Files.createDirectory(temp.resolve("snapshot"));
        for (String name : List.of("Containerfile", "service/target/entityfacts-ng-service.jar",
                "data/entityfacts.sparkey/records.spi", "data/entityfacts.sparkey/records.spl")) {
            byte[] data = new byte[400 + 666 * archive.size()];
            Arrays.fill(data, (byte) (17 + archive.size()));
            archive.put(name, data);
            Path file = name.startsWith("data/") ? snapshot.resolve(Path.of(name).getFileName()) : assets.resolve(name);
            Files.createDirectories(file.getParent());
            Files.write(file, data);
        }
        Files.writeString(assets.resolve(".env"), "Excluded profile fixture");
        Files.writeString(snapshot.resolve("scratch"), "Excluded extra file");
        client = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).build();
        cluster = new OpenShift(client, URI.create("http://127.0.0.1:" + server.getAddress().getPort()),
                token, "library", assets, env);
    }

    @AfterEach
    void stop() {
        server.stop(0);
        client.close();
        if (handlerFailure.get() != null) throw new AssertionError("Unexpected API request", handlerFailure.get());
    }

    private void serve(HttpHandler handler) {
        server.createContext("/", exchange -> {
            try (exchange) {
                try {
                    handler.handle(exchange);
                } catch (Throwable failure) {
                    handlerFailure.set(failure);
                    exchange.sendResponseHeaders(500, -1);
                }
            }
        });
    }

    private void respond(HttpExchange exchange, Object body) throws IOException {
        byte[] response = JSON.writeValueAsBytes(body);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, response.length);
        exchange.getResponseBody().write(response);
    }

    private void serveBuild(String phase, String digest) {
        serve(exchange -> {
            String path = exchange.getRequestURI().getPath();
            if (path.equals(INSTANTIATE)) {
                assertEquals("POST", exchange.getRequestMethod());
                assertEquals("Bearer first", exchange.getRequestHeaders().getFirst("Authorization"));
                assertEquals("application/octet-stream", exchange.getRequestHeaders().getFirst("Content-Type"));
                byte[] tar = exchange.getRequestBody().readAllBytes();
                assertEquals(tar.length, Long.parseLong(exchange.getRequestHeaders().getFirst("Content-Length")));
                List<String> names = new ArrayList<>();
                try (var entries = new TarArchiveInputStream(new ByteArrayInputStream(tar))) {
                    for (var entry = entries.getNextEntry(); entry != null; entry = entries.getNextEntry()) {
                        assertTrue(entry.isFile());
                        names.add(entry.getName());
                        assertArrayEquals(archive.get(entry.getName()), entries.readAllBytes());
                    }
                }
                assertEquals(archive.keySet().stream().sorted().toList(), names.stream().sorted().toList());
                Files.writeString(token, "rotated");
                respond(exchange, Map.of("metadata", Map.of("name", "ef-test-37")));
            } else {
                assertEquals(NAMED_BUILD, path);
                assertEquals("GET", exchange.getRequestMethod());
                assertEquals("Bearer rotated", exchange.getRequestHeaders().getFirst("Authorization"));
                respond(exchange, Map.of("status", Map.of("phase", phase,
                        "outputDockerImageReference", REPOSITORY + ":candidate",
                        "output", Map.of("to", Map.of("imageDigest", digest)))));
            }
        });
    }

    @Test
    void streamsFourRegularFilesAndUsesTheCompletedBuildsDigest() throws Exception {
        serveBuild("Complete", DIGEST);
        assertEquals(REPOSITORY + "@" + DIGEST, cluster.build(snapshot));
    }

    @Test
    void supportsFilesBeyondTheOctalTarSizeLimit() throws Exception {
        long size = (1L << 33) + 127;
        byte[] header = BinaryBuildContext.tarHeader("data/entityfacts.sparkey/records.spl", size);
        try (var archive = new TarArchiveInputStream(new ByteArrayInputStream(header))) {
            var entry = archive.getNextEntry();
            assertEquals(size, entry.getSize());
            assertTrue(entry.isCheckSumOK());
        }
    }

    @Test
    void failedBuildCannotPublishEvenWithDigestPresent() {
        serveBuild("Failed", DIGEST);
        assertTrue(assertThrows(IOException.class, () -> cluster.build(snapshot)).getMessage().contains("Failed"));
    }

    @Test
    void completeRequiresADigest() {
        serveBuild("Complete", "");
        assertTrue(assertThrows(IOException.class, () -> cluster.build(snapshot)).getMessage().contains("digest"));
    }

    @Test
    void firstPromotionGuardsAgainstContainerReorderingAndSetsReplicas() throws Exception {
        var old = new Release("bootstrap", REPOSITORY + ":unpublished");
        var next = new Release("fixture", REPOSITORY + "@" + DIGEST);
        var service = Map.of("name", "service", "image", old.image());
        var sidecar = Map.of("name", "sidecar", "image", old.image());
        var patch = new AtomicReference<JsonNode>();
        serve(exchange -> {
            assertEquals(DEPLOYMENT, exchange.getRequestURI().getPath());
            if (exchange.getRequestMethod().equals("PATCH")) {
                assertEquals("application/json-patch+json", exchange.getRequestHeaders().getFirst("Content-Type"));
                patch.set(JSON.readTree(exchange.getRequestBody().readAllBytes()));
            }
            respond(exchange, Map.of("spec", Map.of("template", Map.of(
                    "metadata", Map.of("annotations", Map.of(RELEASE, old.release())),
                    "spec", Map.of("containers", List.of(sidecar, service))))));
        });
        assertEquals(old, cluster.current());
        cluster.setRelease(old, next);
        String container = "/spec/template/spec/containers/1";
        String release = "/spec/template/metadata/annotations/mbuechner.github.io~1release";
        assertEquals(JSON.valueToTree(List.of(
                Map.of("op", "test", "path", container + "/name", "value", "service"),
                Map.of("op", "test", "path", container + "/image", "value", old.image()),
                Map.of("op", "test", "path", release, "value", old.release()),
                Map.of("op", "replace", "path", container + "/image", "value", next.image()),
                Map.of("op", "replace", "path", release, "value", next.release()),
                Map.of("op", "add", "path", "/spec/replicas", "value", 3))), patch.get());
        // After a concurrent reorder only the container name distinguishes these two images.
        var reordered = JSON.valueToTree(Map.of("spec", Map.of("template", Map.of(
                "spec", Map.of("containers", List.of(service, sidecar))))));
        var nameTest = patch.get().get(0);
        var imageTest = patch.get().get(1);
        assertNotEquals(nameTest.get("value"), reordered.at(nameTest.get("path").asString()));
        assertEquals(imageTest.get("value"), reordered.at(imageTest.get("path").asString()));
        assertThrows(IOException.class, () -> cluster.setRelease(next, old));
    }

    private static Map<String, ?> pendingDeployment(Release target) {
        var container = Map.of("name", "service", "image", target.image());
        return Map.of("spec", Map.of("template", Map.of(
                "metadata", Map.of("annotations", Map.of(RELEASE, target.release())),
                "spec", Map.of("containers", List.of(container)))));
    }

    @Test
    void responsiveButIncompleteRolloutExpiresBeforeTheNextPoll() {
        env.put("ROLLOUT_TIMEOUT_SECONDS", "1");
        var target = new Release("fixture", REPOSITORY + "@" + DIGEST);
        serve(exchange -> respond(exchange, pendingDeployment(target)));
        assertTimeoutPreemptively(Duration.ofMillis(2500), () ->
                assertThrows(RolloutFailure.class, () -> cluster.waitRollout(target)));
    }

    @Test
    void stalledRolloutBodyUsesOnlyTheTimeLeftAfterTheFirstPoll() {
        var target = new Release("fixture", REPOSITORY + "@" + DIGEST);
        var polls = new AtomicInteger();
        var partialBody = new CountDownLatch(1);
        var releaseBody = new CountDownLatch(1);
        serve(exchange -> {
            assertEquals(DEPLOYMENT, exchange.getRequestURI().getPath());
            if (polls.incrementAndGet() == 1) {
                respond(exchange, pendingDeployment(target));
                return;
            }
            exchange.sendResponseHeaders(200, 200);
            exchange.getResponseBody().write('{');
            exchange.getResponseBody().flush();
            partialBody.countDown();
            try {
                releaseBody.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        });
        try {
            // The first poll and pause consume three of the five rollout seconds.
            assertTimeoutPreemptively(Duration.ofSeconds(7), () ->
                    assertThrows(RolloutFailure.class, () -> cluster.waitRollout(target)));
            assertEquals(0, partialBody.getCount());
            assertEquals(2, polls.get());
        } finally {
            releaseBody.countDown();
        }
    }

    @Test
    void stalledStatusReadWithinRolloutBudgetLeavesRecoveryPending() {
        var target = new Release("fixture", REPOSITORY + "@" + DIGEST);
        var releaseBody = new CountDownLatch(1);
        serve(exchange -> {
            exchange.sendResponseHeaders(200, 200);
            exchange.getResponseBody().write('{');
            exchange.getResponseBody().flush();
            try {
                releaseBody.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
            }
        });
        try {
            assertThrows(HttpTimeoutException.class, () -> cluster.waitRollout(target, Duration.ofMillis(200)));
        } finally {
            releaseBody.countDown();
        }
    }

    @Test
    void unreadableDumpFailsBeforeAnyCandidateApiRequest() {
        serve(exchange -> fail("Unexpected candidate API request for a missing dump"));
        assertThrows(NoSuchFileException.class, () -> cluster.testCandidate(new Release("fixture", REPOSITORY + "@" + DIGEST),
                temp.resolve("missing.ndjson.gz")));
    }

    @Test
    void podOutsideTheServiceKeepsProbesAndReadOnlyMountsAndMustReachReady() throws Exception {
        String path = PODS;
        var target = new Release("20261204-145429-e01ab74d041c", REPOSITORY + "@" + DIGEST);
        var probe = Map.of("httpGet", Map.of("path", "/health/ready", "port", "http"));
        var mount = Map.of("name", "tmp", "mountPath", "/tmp");
        var security = Map.of("readOnlyRootFilesystem", true);
        var container = Map.of("name", "service", "image", REPOSITORY + ":unpublished",
                "readinessProbe", probe, "securityContext", security, "volumeMounts", List.of(mount));
        var spec = Map.of("containers", List.of(container), "volumes", List.of(Map.of("name", "tmp", "emptyDir", Map.of())));
        var reads = new AtomicInteger();
        var deletes = new AtomicInteger();
        var createdMetadata = new AtomicReference<JsonNode>();
        serve(exchange -> {
            String url = exchange.getRequestURI().getPath();
            if (url.equals(DEPLOYMENT)) {
                respond(exchange, Map.of("spec", Map.of("template", Map.of("spec", spec))));
            } else if (url.equals(path)) {
                assertEquals("POST", exchange.getRequestMethod());
                var pod = JSON.readTree(exchange.getRequestBody().readAllBytes());
                assertEquals("ef-test-candidate", pod.at("/metadata/name").stringValue());
                assertEquals(Map.of("mbuechner.github.io/candidate", "ef-test"),
                        JSON.treeToValue(pod.at("/metadata/labels"), Map.class));
                assertEquals("fixture", pod.at("/metadata/ownerReferences/0/name").stringValue());
                assertFalse(pod.at("/spec/automountServiceAccountToken").booleanValue());
                assertEquals("Never", pod.at("/spec/restartPolicy").stringValue());
                assertEquals(target.image(), pod.at("/spec/containers/0/image").stringValue());
                assertEquals(target.release(), pod.path("metadata").path("annotations").path(RELEASE).stringValue());
                assertEquals(JSON.valueToTree(probe), pod.at("/spec/containers/0/readinessProbe"));
                assertEquals(JSON.valueToTree(security), pod.at("/spec/containers/0/securityContext"));
                assertEquals(JSON.valueToTree(mount), pod.at("/spec/containers/0/volumeMounts/0"));
                createdMetadata.set(((ObjectNode) pod.path("metadata")).put("uid", POD_UID));
                respond(exchange, Map.of());
            } else {
                assertEquals(path + "/ef-test-candidate", url);
                if (exchange.getRequestMethod().equals("DELETE")) {
                    deletes.incrementAndGet();
                    assertEquals(POD_UID, JSON.readTree(exchange.getRequestBody().readAllBytes()).at("/preconditions/uid").asString());
                    exchange.sendResponseHeaders(500, -1);
                } else {
                    switch (reads.incrementAndGet()) {
                        case 1 -> exchange.sendResponseHeaders(404, -1); // old candidate gone
                        case 2 -> respond(exchange, Map.of("metadata", createdMetadata.get(), "status", Map.of("phase", "Running",
                                "conditions", List.of(Map.of("type", "Ready", "status", "False")))));
                        default -> respond(exchange, Map.of("metadata", createdMetadata.get(), "status", Map.of("phase", "Failed")));
                    }
                }
            }
        });
        Path dump = candidateDump();
        var error = assertThrows(IOException.class, () -> cluster.testCandidate(target, dump));
        assertEquals("Candidate stopped: Failed", error.getMessage());
        assertEquals(1, error.getSuppressed().length);
        assertTrue(error.getSuppressed()[0].getMessage().contains("returned HTTP 500"));
        assertEquals(4, reads.get());
        assertEquals(1, deletes.get());
    }

    private Path candidateDump() throws IOException {
        Path dump = temp.resolve("entityfacts.ndjson.gz");
        try (var gzip = new GZIPOutputStream(Files.newOutputStream(dump))) {
            gzip.write(JSON.writeValueAsBytes(Map.of("@id", "https://d-nb.info/gnd/123")));
            gzip.write('\n');
        }
        return dump;
    }

    @Test
    void lostCreateResponseDeletesOnlyThePodFromThisAttempt() throws Exception {
        var created = new AtomicReference<JsonNode>();
        var attempts = new AtomicInteger();
        var deletes = new AtomicInteger();
        serve(exchange -> {
            String path = exchange.getRequestURI().getPath();
            if (path.equals(DEPLOYMENT)) {
                var target = new Release("bootstrap", REPOSITORY + ":unpublished");
                respond(exchange, pendingDeployment(target));
            } else if (path.equals(PODS)) {
                var pod = JSON.readTree(exchange.getRequestBody().readAllBytes());
                var metadata = ((ObjectNode) pod.path("metadata")).put("uid", POD_UID);
                if (attempts.incrementAndGet() == 2) {
                    // Same name and Job; the Pod belongs to another probe attempt.
                    ((ObjectNode) metadata.path("annotations")).put("mbuechner.github.io/probe-id", "other-attempt");
                }
                created.set(pod);
                exchange.sendResponseHeaders(201, 100);
                exchange.getResponseBody().write('{'); // The Pod exists, but its response body is truncated.
            } else {
                assertEquals(PODS + "/ef-test-candidate", path);
                if ("DELETE".equals(exchange.getRequestMethod())) {
                    var options = JSON.readTree(exchange.getRequestBody().readAllBytes());
                    assertEquals(POD_UID, options.at("/preconditions/uid").asString());
                    deletes.incrementAndGet();
                    created.set(null);
                    respond(exchange, Map.of());
                } else if (created.get() == null) {
                    exchange.sendResponseHeaders(404, -1);
                } else {
                    respond(exchange, created.get());
                }
            }
        });
        Path dump = candidateDump();
        var target = new Release("fixture", REPOSITORY + "@" + DIGEST);
        assertThrows(IOException.class, () -> cluster.testCandidate(target, dump));
        assertNull(created.get());
        assertEquals(1, deletes.get());
        assertThrows(IOException.class, () -> cluster.testCandidate(target, dump));
        assertNotNull(created.get());
        assertEquals(1, deletes.get());
    }

    @Test
    void rolloutRequiresAllUpdatedReplicasAndObservedGeneration() throws Exception {
        var target = new Release("fixture", REPOSITORY + "@" + DIGEST);
        var container = Map.of("name", "service", "image", target.image());
        var template = Map.of("metadata", Map.of("annotations", Map.of(RELEASE, target.release())),
                "spec", Map.of("containers", List.of(container)));
        var requests = new AtomicInteger();
        var updated = new AtomicInteger(2);
        serve(exchange -> {
            assertEquals(DEPLOYMENT, exchange.getRequestURI().getPath());
            var status = Map.of("observedGeneration", requests.incrementAndGet() == 1 ? 1 : 2, "replicas", 3, "updatedReplicas", updated.get(),
                    "readyReplicas", 3, "availableReplicas", 3, "conditions", List.of(Map.of("reason", "ProgressDeadlineExceeded")));
            respond(exchange, Map.of("metadata", Map.of("generation", 2), "spec", Map.of("replicas", 3, "template", template),
                    "status", status));
        });
        // A stale generation must not finish the rollout or trigger a rollback.
        assertThrows(RolloutFailure.class, () -> cluster.waitRollout(target));
        assertEquals(2, requests.get());
        updated.set(3);
        cluster.waitRollout(target);
        assertEquals(3, requests.get());
    }

    @Test
    void bootstrapRollbackWaitsForPodsToDisappearDespiteThePreviousProgressDeadline() throws Exception {
        var target = new Release("bootstrap", REPOSITORY + ":unpublished");
        var template = JSON.valueToTree(pendingDeployment(target)).at("/spec/template");
        var requests = new AtomicInteger();
        serve(exchange -> {
            int remaining = requests.incrementAndGet() == 1 ? 1 : 0;
            var status = Map.of("observedGeneration", 2, "replicas", remaining,
                    "conditions", List.of(Map.of("reason", "ProgressDeadlineExceeded")));
            respond(exchange, Map.of("metadata", Map.of("generation", 2), "spec", Map.of("replicas", 0, "template", template),
                    "status", status));
        });
        cluster.waitRollout(target);
        assertEquals(2, requests.get());
    }
}
