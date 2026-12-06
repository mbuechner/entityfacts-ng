/*
 * SPDX-License-Identifier: Apache-2.0
 * Project contact: Michael Büchner, Deutsche Digitale Bibliothek (https://github.com/mbuechner)
 * Project development assisted by OpenAI Codex (GPT-6).
 */
package io.github.mbuechner.entityfacts.ng.refresh.openshift;

import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublisher;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse.BodyHandlers;
import java.net.http.HttpTimeoutException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.CertificateFactory;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;

import io.github.mbuechner.entityfacts.ng.refresh.Cluster;
import io.github.mbuechner.entityfacts.ng.refresh.Release;
import io.github.mbuechner.entityfacts.ng.refresh.RolloutFailure;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** Namespaced, in-cluster API operations for a single Helm installation. */
public final class OpenShift implements Cluster {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String RELEASE = "mbuechner.github.io/release";
    private static final String CANDIDATE = "mbuechner.github.io/candidate";
    private static final String ATTEMPT = "mbuechner.github.io/probe-id";
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(30);
    private static final Duration POLL = Duration.ofSeconds(3);

    /** Reports state changes immediately and confirms once a minute that polling is still active. */
    private static final class WaitStatus {
        private final String operation;
        private final long started = System.nanoTime();
        private long lastReport;
        private String previous;

        WaitStatus(String operation) {
            this.operation = operation;
        }

        void report(String state) {
            long now = System.nanoTime();
            if (!state.equals(previous) || now - lastReport >= Duration.ofMinutes(1).toNanos()) {
                System.out.printf("%s %s | elapsed=%ds%n", operation, state, Duration.ofNanos(now - started).toSeconds());
                previous = state;
                lastReport = now;
            }
        }
    }

    private final HttpClient client;
    private final URI api;
    private final Path token;
    private final Path assets;
    private final Map<String, String> env;
    private final String name;
    private final String builds;
    private final String deployments;
    private final String pods;

    /**
     * Builds a namespaced API client using the mounted service-account CA and projected token.
     * @return client configured for the current Job
     * @throws Exception if the service-account files or cluster settings cannot be used
     */
    public static OpenShift inCluster() throws Exception {
        var account = Path.of("/var/run/secrets/kubernetes.io/serviceaccount");
        var certificates = CertificateFactory.getInstance("X.509");
        var store = KeyStore.getInstance(KeyStore.getDefaultType());
        store.load(null, null);
        try (var ca = Files.newInputStream(account.resolve("ca.crt"))) {
            int i = 0;
            for (var certificate : certificates.generateCertificates(ca)) {
                store.setCertificateEntry("cluster-" + i++, certificate);
            }
        }
        var managers = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        managers.init(store);
        var tls = SSLContext.getInstance("TLS");
        tls.init(null, managers.getTrustManagers(), null);
        var client = HttpClient.newBuilder().sslContext(tls).connectTimeout(REQUEST_TIMEOUT)
                .proxy(HttpClient.Builder.NO_PROXY).followRedirects(HttpClient.Redirect.NEVER).build();
        var api = new URI("https", null, System.getenv("KUBERNETES_SERVICE_HOST"),
                Integer.parseInt(System.getenv("KUBERNETES_SERVICE_PORT_HTTPS")), null, null, null);
        return new OpenShift(client, api, account.resolve("token"),
                Files.readString(account.resolve("namespace")).strip(), Path.of("/opt/entityfacts-ng"), System.getenv());
    }

    OpenShift(HttpClient client, URI api, Path token, String namespace, Path assets, Map<String, String> env) {
        this.client = client;
        this.api = api;
        this.token = token;
        this.assets = assets;
        this.env = env;
        name = env.get("RESOURCE_NAME");
        if (!namespace.matches("[a-z0-9-]+") || name == null || !name.matches("[a-z0-9-]+")) {
            throw new IllegalArgumentException("Invalid namespace or Helm resource name");
        }
        builds = "/apis/build.openshift.io/v1/namespaces/" + namespace;
        deployments = "/apis/apps/v1/namespaces/" + namespace + "/deployments/" + name;
        pods = "/api/v1/namespaces/" + namespace + "/pods";
    }

    private Deadline deadline(String envKey) {
        return Deadline.after(Duration.ofSeconds(Long.parseLong(env.get(envKey))));
    }

    private JsonNode request(String method, String path, BodyPublisher body, String contentType,
                             Deadline deadline, boolean allowMissing) throws IOException, InterruptedException {
        // Kubelet rotates the projected token while a long-running Job is active.
        var builder = HttpRequest.newBuilder(api.resolve(path))
                .header("Accept", "application/json")
                .header("Authorization", "Bearer " + Files.readString(token).strip());
        if (contentType != null) builder.header("Content-Type", contentType);
        var response = deadline.send(client, builder.method(method, body).build(), BodyHandlers.ofByteArray());
        if (allowMissing && response.statusCode() == 404) return null;
        if (response.statusCode() / 100 != 2) {
            throw new IOException(method + " " + path + " returned HTTP " + response.statusCode());
        }
        return JSON.readTree(response.body());
    }

    private JsonNode get(String path, Deadline deadline) throws IOException, InterruptedException {
        return request("GET", path, BodyPublishers.noBody(), null, deadline.cappedAt(REQUEST_TIMEOUT), false);
    }

    private JsonNode write(String method, String path, Object body, String type, Deadline deadline)
            throws IOException, InterruptedException {
        return request(method, path, BodyPublishers.ofByteArray(JSON.writeValueAsBytes(body)), type,
                deadline.cappedAt(REQUEST_TIMEOUT), false);
    }

    private static int serviceIndex(JsonNode spec) throws IOException {
        var containers = spec.path("containers");
        for (int i = 0; i < containers.size(); i++) {
            if ("service".equals(containers.get(i).path("name").stringValue())) return i;
        }
        throw new IOException("Service container missing from Deployment");
    }

    private static Release deployed(JsonNode deployment) throws IOException {
        var template = deployment.at("/spec/template");
        var spec = template.path("spec");
        return new Release(template.path("metadata").path("annotations").path(RELEASE).stringValue(),
                spec.path("containers").get(serviceIndex(spec)).path("image").stringValue());
    }

    @Override
    public Release current() throws Exception {
        return deployed(get(deployments, Deadline.after(REQUEST_TIMEOUT)));
    }

    @Override
    public String build(Path snapshot) throws Exception {
        var context = BinaryBuildContext.from(assets, snapshot);
        System.out.printf("build: Uploading the Containerfile, service JAR and Sparkey index to BuildConfig %s | bytes=%d%n",
                name, context.contentLength());
        var started = request("POST", builds + "/buildconfigs/" + name + "/instantiatebinary",
                context, "application/octet-stream", deadline("UPLOAD_TIMEOUT_SECONDS"), false);
        String build = started.at("/metadata/name").stringValue("");
        if (!build.matches(Pattern.quote(name) + "-[0-9]+")) throw new IOException("Unexpected Build name");
        System.out.printf("build: Upload accepted. Waiting for Build %s to produce the service image%n", build);
        var progress = new WaitStatus("build: " + build);
        var deadline = deadline("BUILD_TIMEOUT_SECONDS");
        while (!deadline.expired()) {
            var status = get(builds + "/builds/" + build, deadline).path("status");
            String phase = status.path("phase").stringValue("");
            progress.report(switch (phase) {
                case "New", "Pending", "Running", "Complete", "Failed", "Error", "Cancelled" -> "phase=" + phase;
                default -> "awaiting a known Build phase";
            });
            switch (phase) {
                case "Complete" -> {
                    String digest = status.at("/output/to/imageDigest").stringValue("");
                    String reference = status.path("outputDockerImageReference").stringValue("");
                    if (!digest.matches("sha256:[0-9a-f]{64}") || !reference.matches("[^@\\s]+:candidate")) {
                        throw new IOException("No candidate reference and digest on completed Build " + build);
                    }
                    System.out.printf("build: Build %s produced service image digest %s%n", build, digest);
                    return reference.substring(0, reference.lastIndexOf(':')) + "@" + digest;
                }
                case "Failed", "Error", "Cancelled" -> throw new IOException("Build " + build + ": " + phase);
                default -> deadline.pause(POLL);
            }
        }
        throw new IOException("Build exceeded timeout: " + build);
    }

    /** A null attempt accepts a stale candidate of an earlier Job from this Helm installation. */
    private void requireCandidate(JsonNode pod, String attempt) throws IOException {
        var metadata = pod.path("metadata");
        if (name.equals(metadata.path("labels").path(CANDIDATE).stringValue("")) && (attempt == null
                || attempt.equals(metadata.path("annotations").path(ATTEMPT).stringValue("")))) {
            for (var owner : metadata.path("ownerReferences")) {
                if ("batch/v1".equals(owner.path("apiVersion").stringValue("")) && "Job".equals(owner.path("kind").stringValue(""))
                        && !owner.path("uid").stringValue("").isEmpty()
                        && (attempt == null || env.get("JOB_UID").equals(owner.path("uid").stringValue("")))) return;
            }
        }
        throw new IOException("Pod at the candidate name belongs to another workload or probe attempt");
    }

    private boolean deleteCandidate(String path, String attempt, Deadline deadline) throws IOException, InterruptedException {
        var pod = request("GET", path, BodyPublishers.noBody(), null, deadline.cappedAt(REQUEST_TIMEOUT), true);
        if (pod == null) return false;
        requireCandidate(pod, attempt);
        String uid = pod.at("/metadata/uid").stringValue("");
        if (uid.isEmpty()) throw new IOException("Missing candidate Pod UID");
        // A Pod replaced after the lookup must survive this deletion.
        var options = Map.of("apiVersion", "v1", "kind", "DeleteOptions", "preconditions", Map.of("uid", uid));
        request("DELETE", path, BodyPublishers.ofByteArray(JSON.writeValueAsBytes(options)), "application/json",
                deadline.cappedAt(REQUEST_TIMEOUT), true);
        return true;
    }

    @Override
    public void testCandidate(Release target, Path dump) throws Exception {
        System.out.println("candidate: Scanning the compressed JSON-LD dump for its last record to check the service response");
        byte[] expected = CandidateProbe.lastRow(dump);
        String pod = name + "-candidate";
        String path = pods + "/" + pod;
        var deadline = deadline("CANDIDATE_TIMEOUT_SECONDS");
        var spec = (ObjectNode) get(deployments, deadline).at("/spec/template/spec");
        ((ObjectNode) spec.path("containers").get(serviceIndex(spec))).put("image", target.image());
        spec.put("restartPolicy", "Never").put("automountServiceAccountToken", false);
        var owner = Map.of("apiVersion", "batch/v1", "kind", "Job",
                "name", env.get("JOB_NAME"), "uid", env.get("JOB_UID"));
        String attempt = UUID.randomUUID().toString();
        var metadata = Map.of("name", pod, "ownerReferences", List.of(owner),
                "labels", Map.of(CANDIDATE, name), "annotations", Map.of(ATTEMPT, attempt, RELEASE, target.release()));
        var candidate = Map.of("apiVersion", "v1", "kind", "Pod", "metadata", metadata, "spec", spec);
        System.out.printf("candidate: Clearing any previous test Pod before creating %s%n", pod);
        var progress = new WaitStatus("candidate: Pod " + pod);
        if (deleteCandidate(path, null, deadline)) {
            while (request("GET", path, BodyPublishers.noBody(), null, deadline.cappedAt(REQUEST_TIMEOUT), true) != null) {
                progress.report("waiting for the previous test Pod to terminate");
                deadline.pause(POLL);
                if (deadline.expired()) throw new IOException("Previous candidate still present");
            }
        }
        // The API can create the Pod even when the response is lost. Cleanup has its own time budget.
        try (AutoCloseable cleanup = () -> {
            if (deleteCandidate(path, attempt, Deadline.after(REQUEST_TIMEOUT))) {
                System.out.printf("candidate: Requested deletion of test Pod %s%n", pod);
            }
        }) {
            write("POST", pods, candidate, "application/json", deadline);
            System.out.printf("candidate: Created Pod %s. Waiting for its readiness probe%n", pod);
            while (!deadline.expired()) {
                var running = get(path, deadline);
                requireCandidate(running, attempt);
                var status = running.path("status");
                String phase = status.path("phase").stringValue("");
                if (phase.equals("Succeeded") || phase.equals("Failed")) {
                    progress.report("phase=" + phase + ", stopped before the HTTP check");
                    throw new IOException("Candidate stopped: " + phase);
                }
                for (var condition : status.path("conditions")) {
                    if ("Ready".equals(condition.path("type").stringValue()) && "True".equals(condition.path("status").stringValue())) {
                        System.out.printf("candidate: Pod %s is ready, checking the last dump record over HTTP%n", pod);
                        var address = InetAddress.ofLiteral(status.path("podIP").stringValue()).getHostAddress();
                        var base = new URI("http", null, address, 8080, null, null, null);
                        CandidateProbe.verify(base, expected, target.release(), deadline);
                        return;
                    }
                }
                progress.report(switch (phase) {
                    case "Pending", "Running", "Unknown" -> "phase=" + phase + ", waiting for readiness";
                    default -> "waiting for Pod status and readiness";
                });
                deadline.pause(POLL);
            }
            throw new IOException("Candidate did not become ready");
        }
    }

    @Override
    public void setRelease(Release previous, Release target) throws Exception {
        var deployment = get(deployments, Deadline.after(REQUEST_TIMEOUT));
        if (!previous.equals(deployed(deployment))) throw new IOException("Deployment changed before patch");
        int index = serviceIndex(deployment.at("/spec/template/spec"));
        String container = "/spec/template/spec/containers/" + index;
        String image = container + "/image";
        String release = "/spec/template/metadata/annotations/" + RELEASE.replace("/", "~1");
        List<Map<String, Object>> patch = new ArrayList<>();
        patch.add(Map.of("op", "test", "path", container + "/name", "value", "service"));
        patch.add(Map.of("op", "test", "path", image, "value", previous.image()));
        patch.add(Map.of("op", "test", "path", release, "value", previous.release()));
        patch.add(Map.of("op", "replace", "path", image, "value", target.image()));
        patch.add(Map.of("op", "replace", "path", release, "value", target.release()));
        if (previous.bootstrap() || target.bootstrap()) {
            int replicas = target.bootstrap() ? 0 : Integer.parseInt(env.get("INITIAL_REPLICAS"));
            patch.add(Map.of("op", "add", "path", "/spec/replicas", "value", replicas));
        }
        System.out.printf("rollout: Updating Deployment %s from release %s to %s%n", name, previous.release(), target.release());
        write("PATCH", deployments, patch, "application/json-patch+json", Deadline.after(REQUEST_TIMEOUT));
    }

    @Override
    public void waitRollout(Release target) throws Exception {
        waitRollout(target, REQUEST_TIMEOUT);
    }

    /** A stalled status request can consume its own budget or the remaining rollout budget. */
    void waitRollout(Release target, Duration statusReadTimeout) throws Exception {
        var deadline = deadline("ROLLOUT_TIMEOUT_SECONDS");
        var progress = new WaitStatus("rollout: Deployment " + name);
        while (!deadline.expired()) {
            JsonNode deployment;
            try {
                deployment = get(deployments, deadline.cappedAt(statusReadTimeout));
            } catch (HttpTimeoutException timeout) {
                if (!deadline.expired()) throw timeout;
                break;
            }
            if (!deployed(deployment).equals(target)) throw new IOException("Deployment changed during rollout");
            var status = deployment.path("status");
            int replicas = deployment.at("/spec/replicas").asInt();
            long generation = deployment.at("/metadata/generation").asLong();
            if (status.path("observedGeneration").asLong(-1) == generation) {
                int total = status.path("replicas").asInt(0);
                int updated = status.path("updatedReplicas").asInt(0);
                int ready = status.path("readyReplicas").asInt(0);
                int available = status.path("availableReplicas").asInt(0);
                progress.report("replicas desired=%d total=%d updated=%d ready=%d available=%d".formatted(replicas,
                        total, updated, ready, available));
                if ((target.bootstrap() ? replicas == 0 : replicas > 0) && total == replicas && updated == replicas
                        && ready == replicas && available == replicas) return;
                for (var condition : status.path("conditions")) {
                    if (!target.bootstrap() && "ProgressDeadlineExceeded".equals(condition.path("reason").stringValue())) {
                        throw new RolloutFailure("Deployment exceeded its progress deadline");
                    }
                }
            } else {
                progress.report("waiting for the controller to observe generation " + generation);
            }
            deadline.pause(POLL);
        }
        throw new RolloutFailure("Deployment exceeded rollout timeout");
    }
}
