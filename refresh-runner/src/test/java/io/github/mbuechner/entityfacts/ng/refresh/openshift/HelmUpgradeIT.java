/*
 * SPDX-License-Identifier: Apache-2.0
 * Project contact: Michael Büchner, Deutsche Digitale Bibliothek (https://github.com/mbuechner)
 * Project development assisted by OpenAI Codex (GPT-6).
 */
package io.github.mbuechner.entityfacts.ng.refresh.openshift;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** Exercise Helm's live lookup with the real CLI and an isolated API discovery endpoint. */
class HelmUpgradeIT {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String DEPLOYMENT = "/apis/apps/v1/namespaces/default/deployments/ef-smoke";
    private static final String CLAIMS = "/api/v1/namespaces/default/persistentvolumeclaims/";
    private static final String IMAGE = "example.invalid/service@sha256:" + "c".repeat(64);
    @TempDir Path temp;

    @Test
    void bootstrapAndUpgradePreserveTheLiveReleaseAndHpaCount() throws Exception {
        Map<String, Object> documents = discovery();
        var api = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        api.createContext("/", exchange -> {
            try (exchange) {
                Object document = documents.get(exchange.getRequestURI().getPath());
                int status = document == null ? 404 : 200;
                if (document == null) document = Map.of("kind", "Status", "apiVersion", "v1", "status", "Failure",
                        "reason", "NotFound", "message", "not found", "code", status);
                byte[] body = JSON.writeValueAsBytes(document);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(status, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        api.start();
        try {
            Files.writeString(temp.resolve("kubeconfig"), """
                    apiVersion: v1
                    kind: Config
                    current-context: fixture
                    clusters:
                    - name: fixture
                      cluster:
                        server: http://127.0.0.1:%d
                    contexts:
                    - name: fixture
                      context:
                        cluster: fixture
                    """.formatted(api.getAddress().getPort()));
            String bootstrap = render(true, true);
            assertTrue(bootstrap.contains("  replicas: 0\n"));
            assertTrue(bootstrap.contains("kind: HorizontalPodAutoscaler"));
            assertTrue(bootstrap.contains("mbuechner.github.io/release: \"bootstrap\""));
            assertTrue(bootstrap.contains("app.kubernetes.io/name: entityfacts-ng\n"));
            assertTrue(bootstrap.contains("secretName: \"entityfacts-ng-download\""));
            assertTrue(bootstrap.contains("accessModes: [ReadWriteMany]"));
            assertTrue(bootstrap.contains("accessModes: [ReadWriteOnce]"));
            assertStorageRequest(bootstrap, "ef-smoke-cache", "5Gi");
            assertStorageRequest(bootstrap, "ef-smoke-dumps", "20Gi");
            assertMounts(bootstrap, "ef-smoke-dumps");

            // Exercise the first upgrade from the previous chart's release annotation.
            var annotations = new ConcurrentHashMap<>(Map.of("entityfacts.dnb.de/release", "release-fixture"));
            documents.put(DEPLOYMENT, Map.of("apiVersion", "apps/v1", "kind", "Deployment",
                    "metadata", Map.of("name", "ef-smoke", "namespace", "default", "resourceVersion", "42",
                            "labels", Map.of("app.kubernetes.io/managed-by", "Helm"), "annotations", Map.of(
                                    "meta.helm.sh/release-name", "smoke", "meta.helm.sh/release-namespace", "default")),
                    "spec", Map.of("replicas", 7, "selector", Map.of("matchLabels", Map.of(
                            "app.kubernetes.io/name", "entityfacts", "app.kubernetes.io/instance", "smoke")),
                            "template", Map.of("metadata", Map.of("annotations", annotations),
                            "spec", Map.of("containers", List.of(Map.of("name", "service", "image", IMAGE)))))));
            var oldVolumes = List.of(Map.of("name", "download", "secret", Map.of("secretName", "legacy-download")));
            documents.put("/apis/batch/v1/namespaces/default/cronjobs/ef-smoke", Map.of("apiVersion", "batch/v1",
                    "kind", "CronJob", "metadata", Map.of("name", "ef-smoke", "namespace", "default",
                            "labels", Map.of("app.kubernetes.io/managed-by", "Helm"), "annotations", Map.of(
                                    "meta.helm.sh/release-name", "smoke", "meta.helm.sh/release-namespace", "default")),
                    "spec", Map.of("jobTemplate", Map.of("spec", Map.of("template", Map.of("spec",
                            Map.of("volumes", oldVolumes)))))));
            documents.put(CLAIMS + "ef-smoke-cache", claim("ef-smoke-cache", "ReadWriteOnce", "20Gi", true));
            documents.put(CLAIMS + "ef-smoke-dumps", claim("ef-smoke-dumps", "ReadWriteOnce", "80Gi", true));
            assertTrue(render(true, false).contains("migrate to an RWX PVC"));
            for (boolean hpa : List.of(true, false)) {
                String upgraded = render(hpa, true, "refresh.storage.dumps.accessMode=ReadWriteOnce");
                assertTrue(upgraded.contains("resourceVersion: \"42\""));
                assertTrue(upgraded.contains("  replicas: " + (hpa ? 7 : 3) + "\n"));
                assertTrue(upgraded.contains("image: \"" + IMAGE + "\""));
                assertTrue(upgraded.contains("mbuechner.github.io/release: \"release-fixture\""));
                assertEquals(3L, upgraded.lines().map(String::strip)
                        .filter("app.kubernetes.io/name: entityfacts"::equals).count());
                assertTrue(upgraded.contains("secretName: \"legacy-download\""));
                assertTrue(upgraded.contains("volumeName: ef-smoke-dumps-data"));
                assertTrue(upgraded.contains("storageClassName: legacy"));
                assertStorageRequest(upgraded, "ef-smoke-cache", "20Gi");
                assertStorageRequest(upgraded, "ef-smoke-dumps", "80Gi");
                assertMounts(upgraded, "ef-smoke-dumps");
            }
            String expanded = render(true, true, "refresh.storage.dumps.accessMode=ReadWriteOnce",
                    "refresh.storage.cache.size=24576Mi", "refresh.storage.dumps.size=100Gi");
            assertStorageRequest(expanded, "ef-smoke-cache", "24576Mi");
            assertStorageRequest(expanded, "ef-smoke-dumps", "100Gi");

            documents.put(CLAIMS + "shared-dumps", claim("shared-dumps", "ReadWriteMany", "120Gi", false));
            String migrated = render(true, true, "refresh.storage.dumps.existingClaim=shared-dumps",
                    "refresh.storage.dumps.size=100Gi");
            assertMounts(migrated, "shared-dumps");
            assertStorageRequest(migrated, "ef-smoke-dumps", "80Gi");
            assertTrue(migrated.contains("volumeName: ef-smoke-dumps-data"));
            assertTrue(migrated.contains("helm.sh/resource-policy: keep"));
            assertFalse(migrated.contains("name: shared-dumps\n"), "external PVC rendered as a Helm resource");
            documents.remove(CLAIMS + "ef-smoke-dumps");
            annotations.clear();
            assertTrue(render(false, false).contains("no data release ID"));
        } finally {
            api.stop(0);
        }
    }

    private static Map<String, Object> claim(String name, String mode, String size, boolean chartOwned) {
        return Map.of("apiVersion", "v1", "kind", "PersistentVolumeClaim",
                "metadata", Map.of("name", name, "namespace", "default",
                        "labels", chartOwned ? Map.of("app.kubernetes.io/managed-by", "Helm") : Map.of(),
                        "annotations", chartOwned
                        ? Map.of("meta.helm.sh/release-name", "smoke", "meta.helm.sh/release-namespace", "default")
                        : Map.of()),
                "spec", Map.of("accessModes", List.of(mode), "storageClassName", "legacy", "volumeName", name + "-data",
                        "resources", Map.of("requests", Map.of("storage", size))));
    }

    private static void assertStorageRequest(String rendered, String name, String expected) {
        var requests = Arrays.stream(rendered.split("(?m)^---$"))
                .filter(doc -> doc.contains("\nkind: PersistentVolumeClaim\n") && doc.contains("\n  name: " + name + "\n"))
                .flatMap(String::lines)
                .filter(line -> line.startsWith("      storage: "))
                .map(line -> line.strip().replace("\"", ""))
                .toList();
        assertEquals(List.of("storage: " + expected), requests, "Storage request for PVC " + name);
    }

    private static void assertMounts(String rendered, String claimName) {
        String claim = "claimName: \"" + claimName + "\"";
        assertEquals(2, rendered.lines().filter(line -> line.strip().equals(claim)).count());
        assertTrue(rendered.contains("mountPath: /dumps\n              readOnly: true"));
        assertTrue(rendered.contains(claim + "\n            readOnly: true"));
        assertTrue(rendered.contains("name: ENTITYFACTS_NG_DUMPS\n              value: /dumps"));
    }

    private String render(boolean hpa, boolean expectSuccess, String... extraSettings) throws IOException, InterruptedException {
        Path output = temp.resolve("rendered.yaml");
        var command = new ArrayList<>(List.of("helm", "template", "smoke", "../deploy/helm/entityfacts-ng",
                "--dry-run=server", "--disable-openapi-validation", "--kubeconfig", temp.resolve("kubeconfig").toString(),
                "--set", "autoscaling.enabled=" + hpa, "--set", "replicaCount=3"));
        for (String setting : extraSettings) command.addAll(List.of("--set", setting));
        var process = new ProcessBuilder(command)
                .redirectErrorStream(true).redirectOutput(output.toFile()).start();
        try {
            assertTrue(process.waitFor(30, TimeUnit.SECONDS), "helm template timed out");
            String rendered = Files.readString(output).replace("\r\n", "\n");
            assertEquals(expectSuccess, process.exitValue() == 0, rendered);
            return rendered;
        } finally {
            process.destroyForcibly();
        }
    }

    private static Map<String, Object> discovery() {
        Map<String, Object> paths = new ConcurrentHashMap<>();
        paths.put("/version", Map.of("major", "1", "minor", "33", "gitVersion", "v1.33.0"));
        paths.put("/api", Map.of("kind", "APIVersions", "apiVersion", "v1", "versions", List.of("v1")));
        var groups = new ArrayList<>();
        Map.of("v1", List.of("Service", "ServiceAccount", "PersistentVolumeClaim"),
                "apps/v1", List.of("Deployment"), "batch/v1", List.of("CronJob"),
                "autoscaling/v2", List.of("HorizontalPodAutoscaler"), "rbac.authorization.k8s.io/v1", List.of("Role", "RoleBinding"),
                "build.openshift.io/v1", List.of("BuildConfig"), "image.openshift.io/v1", List.of("ImageStream"))
                .forEach((group, kinds) -> {
                    if (group.contains("/")) {
                        String[] parts = group.split("/");
                        var version = Map.of("groupVersion", group, "version", parts[1]);
                        groups.add(Map.of("name", parts[0], "versions", List.of(version), "preferredVersion", version));
                    }
                    var resources = kinds.stream().map(k -> Map.of("name", k.toLowerCase(Locale.ROOT) + "s",
                            "kind", k, "namespaced", true, "verbs", List.of("get"))).toList();
                    paths.put((group.equals("v1") ? "/api/" : "/apis/") + group, Map.of("kind", "APIResourceList",
                            "apiVersion", "v1", "groupVersion", group, "resources", resources));
                });
        paths.put("/apis", Map.of("kind", "APIGroupList", "apiVersion", "v1", "groups", groups));
        return paths;
    }
}
