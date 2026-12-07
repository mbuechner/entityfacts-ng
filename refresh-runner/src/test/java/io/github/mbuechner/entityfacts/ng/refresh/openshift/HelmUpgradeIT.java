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
import java.math.BigDecimal;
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

/** Exercises chart upgrades with Helm, temporary chart metadata and an isolated API discovery endpoint. */
class HelmUpgradeIT {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Path CHART = Path.of("../deploy/helm/entityfacts-ng");
    private static final String DEPLOYMENT = "/apis/apps/v1/namespaces/default/deployments/ef-smoke";
    private static final String CLAIMS = "/api/v1/namespaces/default/persistentvolumeclaims/";
    private static final String LIMIT_RANGES = "/api/v1/namespaces/default/limitranges";
    private static final String IMAGE = "example.invalid/service@sha256:" + "c".repeat(64);
    @TempDir Path temp;

    @Test
    void runnerBuildFollowsThePackagedCommitAcrossUpgrades() throws Exception {
        Path chart = temp.resolve("chart");
        try (var files = Files.walk(CHART)) {
            for (Path file : files.toList()) Files.copy(file, chart.resolve(CHART.relativize(file)));
        }
        Path metadata = chart.resolve("Chart.yaml");
        String source = """
                apiVersion: v2
                name: entityfacts-ng
                sources: ["https://git.example.org/catalog.git"]
                version: 1.0.0
                appVersion: "7.0.0"
                """;
        Files.writeString(metadata, source);
        var command = new ArrayList<>(List.of("helm", "template", "smoke", chart.toString(), "--namespace", "catalog"));
        String checkout = runHelm(command, true);
        assertTrue(checkout.contains("deploy/runner/Containerfile.source"));
        assertTrue(checkout.contains("https://git.example.org/catalog.git"));
        assertTrue(checkout.contains("ref: \"v1.0.0\""));

        String first = "a".repeat(40);
        String second = "b".repeat(40);
        String pin = "annotations:\n  mbuechner.github.io/source-revision: ";
        Files.writeString(metadata, source + pin + first + "\n");
        String install = runHelm(command, true);
        String originalImage = cronJobImage(install);
        assertTrue(originalImage.startsWith("image-registry.openshift-image-registry.svc:5000/catalog/ef-smoke:"));
        assertTrue(install.contains(first));

        // A new release commit needs its own runner even when the software version stays the same.
        command.add("--is-upgrade");
        Files.writeString(metadata, source.replace("1.0.0", "1.0.1") + pin + first + "\n");
        assertEquals(originalImage, cronJobImage(runHelm(command, true)));
        Files.writeString(metadata, source.replace("1.0.0", "1.0.1") + pin + second + "\n");
        String upgrade = runHelm(command, true);
        assertTrue(upgrade.contains(second));
        assertFalse(upgrade.contains(first));
        assertNotEquals(originalImage, cronJobImage(upgrade));

        // Sites with their own prebuilt runner only need the daily service BuildConfig.
        String mirror = "mirror.example.org/runner@sha256:" + "f".repeat(64);
        command.addAll(List.of("--set-string", "refresh.image=" + mirror));
        String overridden = runHelm(command, true);
        assertEquals(mirror, cronJobImage(overridden));
        assertFalse(overridden.contains("deploy/runner/Containerfile.source"));
        assertTrue(overridden.contains("type: Binary"));
    }

    private static String cronJobImage(String manifests) {
        return Arrays.stream(manifests.split("(?m)^---$"))
                .filter(doc -> doc.contains("\nkind: CronJob\n"))
                .flatMap(String::lines).map(String::strip)
                .filter(line -> line.startsWith("image: "))
                .map(line -> line.substring("image: ".length()).replace("\"", ""))
                .findFirst().orElseThrow();
    }

    @Test
    void rejectsReleaseNamesThatWouldProduceAnInvalidService() throws Exception {
        String error = runHelm(List.of("helm", "template", "daily.test", CHART.toString()), false);
        assertTrue(error.contains("Use a Helm release name without dots"), error);
    }

    @Test
    void buildsAndRefreshJobGetOneCpuByDefaultAndKeepSmallRequests() throws Exception {
        var command = List.of("helm", "template", "smoke", CHART.toString());
        var example = new ArrayList<>(command);
        example.addAll(List.of("--values", CHART.resolve("values-openshift.example.yaml").toString()));
        for (var profile : List.of(command, example)) {
            String manifests = runHelm(profile, true);
            String runner = workload(manifests, "BuildConfig", "dockerfilePath: deploy/runner/Containerfile.source");
            String binary = workload(manifests, "BuildConfig", "dockerfilePath: Containerfile");
            String cron = workload(manifests, "CronJob", "name: refresh");
            String service = workload(manifests, "Deployment", "name: service");
            String probe = workload(manifests, "Pod", "name: runner-check");
            assertTrue(binary.contains("\n      imageOptimizationPolicy: SkipLayers\n"), binary);
            assertFalse(runner.contains("imageOptimizationPolicy: SkipLayers"), runner);
            for (String document : List.of(runner, binary, cron)) {
                assertEquals("100m", quantity(document, "requests", "cpu"), document);
                assertEquals(1000, cpuInMillicores(document, "limits"), document);
            }
            for (String document : List.of(service, probe)) {
                String cpu = quantity(document, "requests", "cpu");
                assertTrue(cpu.matches("[1-9][0-9]*m"), document);
                assertTrue(Integer.parseInt(cpu.substring(0, cpu.length() - 1)) <= 200, document);
                assertEquals("", quantity(document, "limits", "cpu"), document);
            }
            assertEquals("8Gi", quantity(cron, "requests", "ephemeral-storage"));
            assertEquals("12Gi", quantity(cron, "limits", "ephemeral-storage"));
            assertEquals("32Gi", quantity(binary, "requests", "ephemeral-storage"));
            assertEquals("64Gi", quantity(binary, "limits", "ephemeral-storage"));
        }

        var custom = new ArrayList<>(command);
        custom.addAll(List.of("--set-string", "refresh.runnerBuild.resources.requests.cpu=175m"));
        String runner = workload(runHelm(custom, true), "BuildConfig", "dockerfilePath: deploy/runner/Containerfile.source");
        assertEquals("175m", quantity(runner, "requests", "cpu"));
        assertFalse(quantity(runner, "requests", "memory").isEmpty(), runner);
        assertFalse(quantity(runner, "limits", "memory").isEmpty(), runner);
    }

    @Test
    void buildsAndRefreshJobUseTheSmallestApplicableProjectCpuMaximum() throws Exception {
        Map<String, Object> documents = discovery();
        try (var cluster = mockCluster(documents)) {
            var containerDefault = Map.of("type", "Container", "default", Map.of("cpu", "200m"));
            var volumeLimit = Map.of("type", "PersistentVolumeClaim", "max", Map.of("storage", "1Ti"));
            var defaults = limitRange("defaults", List.of(containerDefault, volumeLimit));
            documents.put(LIMIT_RANGES, limitRangeList(defaults));
            assertCpu(render(false, true), "limits", 1000, 1000, 1000);
            var largerDefault = limitRange("larger-default",
                    List.of(Map.of("type", "Container", "default", Map.of("cpu", "2"))));
            documents.put(LIMIT_RANGES, limitRangeList(largerDefault));
            assertCpu(render(false, true), "limits", 2000, 2000, 2000);

            var container = limitRange("containers", List.of(Map.of("type", "Container", "max", Map.of("cpu", "2"))));
            var pod = limitRange("pods", List.of(Map.of("type", "Pod", "max", Map.of("cpu", "1500m"))));
            documents.put(LIMIT_RANGES, limitRangeList(defaults, container, pod));
            assertCpu(render(false, true), "limits", 1500, 1500, 1500);
            assertCpu(render(false, true, "refresh.runnerBuild.resources.limits.cpu=1"), "limits", 1000, 1500, 1500);
            assertCpu(render(false, true, "refresh.buildResources.limits.cpu=750m"), "limits", 1500, 750, 1500);
            assertCpu(render(false, true, "refresh.resources.limits.cpu=900m"), "limits", 1500, 1500, 900);

            var small = limitRange("small", List.of(Map.of("type", "Container", "max", Map.of("cpu", "200m"))));
            documents.put(LIMIT_RANGES, limitRangeList(small));
            assertCpu(render(false, true), "limits", 200, 200, 200);
        }
    }

    @Test
    void automaticCpuRespectsProjectRequestsAndLimitRatios() throws Exception {
        Map<String, Object> documents = discovery();
        try (var cluster = mockCluster(documents)) {
            var verySmall = limitRange("small", List.of(Map.of("type", "Container", "max", Map.of("cpu", "50m"))));
            documents.put(LIMIT_RANGES, limitRangeList(verySmall));
            String manifests = render(false, true);
            assertCpu(manifests, "requests", 50, 50, 50);
            assertCpu(manifests, "limits", 50, 50, 50);

            var minimum = limitRange("minimum", List.of(Map.of("type", "Container", "min", Map.of("cpu", "250m"))));
            documents.put(LIMIT_RANGES, limitRangeList(minimum));
            manifests = render(false, true);
            assertCpu(manifests, "requests", 250, 250, 250);
            assertCpu(manifests, "limits", 1000, 1000, 1000);

            var ratio = limitRange("ratio", List.of(Map.of("type", "Container", "maxLimitRequestRatio", Map.of("cpu", "4"))));
            documents.put(LIMIT_RANGES, limitRangeList(ratio));
            manifests = render(false, true);
            assertCpu(manifests, "requests", 100, 100, 100);
            assertCpu(manifests, "limits", 400, 400, 400);

            var maximum = limitRange("maximum", List.of(Map.of("type", "Pod", "max", Map.of("cpu", "2"))));
            documents.put(LIMIT_RANGES, limitRangeList(ratio, maximum));
            manifests = render(false, true);
            assertCpu(manifests, "requests", 500, 500, 500);
            assertCpu(manifests, "limits", 2000, 2000, 2000);

            var fractionalRatio = limitRange("fractional",
                    List.of(Map.of("type", "Container", "maxLimitRequestRatio", Map.of("cpu", "1.5"))));
            documents.put(LIMIT_RANGES, limitRangeList(fractionalRatio));
            manifests = render(false, true, "refresh.runnerBuild.resources.requests.cpu=333m",
                    "refresh.resources.requests.cpu=250m");
            assertCpu(manifests, "requests", 333, 100, 250);
            assertCpu(manifests, "limits", 499, 150, 375);
        }
    }

    @Test
    void explicitCpuLimitsWorkWithoutPermissionToListProjectLimitRanges() throws Exception {
        var documents = discovery();
        documents.put(LIMIT_RANGES, Map.of("apiVersion", "v1", "kind", "Status", "status", "Failure",
                "reason", "Forbidden", "message", "limitranges is forbidden", "code", 403));
        try (var cluster = mockCluster(documents)) {
            assertTrue(render(false, false, "refresh.runnerBuild.resources.limits.cpu=2",
                    "refresh.buildResources.limits.cpu=750m").contains("limitranges is forbidden"));
            String manifests = render(false, true, "refresh.runnerBuild.resources.limits.cpu=2",
                    "refresh.buildResources.limits.cpu=750m", "refresh.resources.limits.cpu=1");
            assertCpu(manifests, "limits", 2000, 750, 1000);
        }
    }

    private static Map<String, Object> limitRange(String name, List<?> limits) {
        return Map.of("apiVersion", "v1", "kind", "LimitRange", "metadata", Map.of("name", name),
                "spec", Map.of("limits", limits));
    }

    private static Map<String, Object> limitRangeList(Object... ranges) {
        return Map.of("apiVersion", "v1", "kind", "LimitRangeList", "items", List.of(ranges));
    }

    private static void assertCpu(String manifests, String block, int runnerMilli, int serviceBuildMilli, int refreshMilli) {
        String runner = workload(manifests, "BuildConfig", "dockerfilePath: deploy/runner/Containerfile.source");
        String binary = workload(manifests, "BuildConfig", "dockerfilePath: Containerfile");
        String refresh = workload(manifests, "CronJob", "name: refresh");
        assertEquals(runnerMilli, cpuInMillicores(runner, block), runner);
        assertEquals(serviceBuildMilli, cpuInMillicores(binary, block), binary);
        assertEquals(refreshMilli, cpuInMillicores(refresh, block), refresh);
    }

    private static int cpuInMillicores(String document, String block) {
        String cpu = quantity(document, block, "cpu");
        return cpu.endsWith("m") ? Integer.parseInt(cpu.substring(0, cpu.length() - 1))
                : new BigDecimal(cpu).movePointRight(3).intValueExact();
    }

    private static String workload(String manifests, String kind, String field) {
        return Arrays.stream(manifests.split("(?m)^---$"))
                .filter(doc -> doc.contains("\nkind: " + kind + "\n") && doc.contains(field + "\n"))
                .findFirst().orElseThrow(() -> new AssertionError("Missing " + kind + " with " + field));
    }

    /** Reads one direct child from the rendered requests or limits block. */
    private static String quantity(String document, String block, String key) {
        var lines = document.lines().dropWhile(line -> !line.strip().equals(block + ":")).iterator();
        if (!lines.hasNext()) return "";
        String header = lines.next();
        String indent = " ".repeat(header.indexOf(block) + 2);
        String prefix = indent + key + ": ";
        while (lines.hasNext()) {
            String line = lines.next();
            if (!line.startsWith(indent)) break;
            if (line.startsWith(prefix)) return line.substring(prefix.length()).replace("\"", "");
        }
        return "";
    }

    @Test
    void retriesReuseAnActiveBuildAndRebuildAfterFailure() throws Exception {
        Map<String, Object> documents = discovery();
        try (var cluster = mockCluster(documents)) {
            String initial = render(false, true);
            String runner = cronJobImage(initial);
            String tag = runner.substring(runner.lastIndexOf('/') + 1);
            String builds = "/apis/build.openshift.io/v1/namespaces/default/";
            String recipe = builds + "buildconfigs/ef-smoke-rb";
            documents.put(recipe, Map.of("kind", "BuildConfig", "apiVersion", "build.openshift.io/v1",
                    "metadata", Map.of("name", "ef-smoke-rb", "labels", Map.of("app.kubernetes.io/instance", "smoke")),
                    "status", Map.of("lastVersion", 2),
                    "spec", Map.of("output", Map.of("to", Map.of("name", tag)))));
            String build = builds + "builds/ef-smoke-rb-2";
            documents.put(build, buildWithPhase("Running"));
            String retry = render(false, true);
            assertFalse(retry.contains("dockerfilePath: deploy/runner/Containerfile.source"));
            assertTrue(retry.contains("pre-upgrade"));
            assertTrue(retry.contains("--help"));
            assertEquals(runner, cronJobImage(retry));
            assertTrue(render(false, false, "refresh.runnerBuild.gitURI=https://git.example.org/other.git")
                    .contains("Another runner build is still in progress"));

            documents.put(build, buildWithPhase("Failed"));
            assertTrue(render(false, true).contains("dockerfilePath: deploy/runner/Containerfile.source"));
            documents.put("/apis/image.openshift.io/v1/namespaces/default/imagestreamtags/" + tag,
                    Map.of("kind", "ImageStreamTag", "apiVersion", "image.openshift.io/v1",
                            "metadata", Map.of("name", tag), "image", Map.of("metadata", Map.of("name", "sha256:" + "f".repeat(64)))));
            String cached = render(false, true);
            assertFalse(cached.contains("dockerfilePath: deploy/runner/Containerfile.source"));
            assertTrue(cached.contains("--help"));
        }
    }

    private static Map<String, Object> buildWithPhase(String phase) {
        return Map.of("kind", "Build", "apiVersion", "build.openshift.io/v1",
                "metadata", Map.of("name", "ef-smoke-rb-2"), "status", Map.of("phase", phase));
    }

    @Test
    void bootstrapAndUpgradePreserveTheLiveReleaseAndHpaCount() throws Exception {
        Map<String, Object> documents = discovery();
        try (var cluster = mockCluster(documents)) {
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
                String service = workload(upgraded, "Deployment", "name: service");
                assertTrue(service.contains("name: ENTITYFACTS_NG_DUMP_VERSION"));
                assertTrue(service.contains("fieldPath: metadata.annotations['mbuechner.github.io/release']"));
                assertEquals(3L, upgraded.lines().map(String::strip)
                        .filter("app.kubernetes.io/name: entityfacts"::equals).count());
                assertTrue(upgraded.contains("secretName: \"legacy-download\""));
                assertTrue(upgraded.contains("volumeName: ef-smoke-dumps-data"));
                String cache = workload(upgraded, "PersistentVolumeClaim", "name: ef-smoke-cache");
                assertTrue(cache.contains("storageClassName: legacy"), cache);
                assertTrue(cache.contains("volumeName: ef-smoke-cache-data"), cache);
                assertStorageRequest(upgraded, "ef-smoke-cache", "20Gi");
                assertStorageRequest(upgraded, "ef-smoke-dumps", "80Gi");
                assertMounts(upgraded, "ef-smoke-dumps");
            }
            String changedClass = render(true, false, "refresh.storage.dumps.accessMode=ReadWriteOnce",
                    "refresh.storage.cache.storageClassName=other");
            assertTrue(changedClass.contains("cache PVC cannot change storage class"), changedClass);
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
        }
    }

    private AutoCloseable mockCluster(Map<String, Object> documents) throws IOException {
        var api = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        api.createContext("/", exchange -> {
            try (exchange) {
                Object document = documents.get(exchange.getRequestURI().getPath());
                int status = document == null ? 404 : 200;
                if (document instanceof Map<?, ?> resource && "Status".equals(resource.get("kind"))) {
                    status = (int) resource.get("code");
                }
                if (document == null) document = Map.of("kind", "Status", "apiVersion", "v1", "status", "Failure",
                        "reason", "NotFound", "message", "not found", "code", status);
                byte[] body = JSON.writeValueAsBytes(document);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(status, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        api.start();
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
        return () -> api.stop(0);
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
        var command = new ArrayList<>(List.of("helm", "template", "smoke", CHART.toString(),
                "--dry-run=server", "--disable-openapi-validation", "--kubeconfig", temp.resolve("kubeconfig").toString(),
                "--set", "autoscaling.enabled=" + hpa, "--set", "replicaCount=3"));
        for (String setting : extraSettings) command.addAll(List.of("--set", setting));
        return runHelm(command, expectSuccess);
    }

    private String runHelm(List<String> command, boolean expectSuccess) throws IOException, InterruptedException {
        Path output = temp.resolve("rendered.yaml");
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
        Map.of("v1", List.of("Service", "ServiceAccount", "PersistentVolumeClaim", "Pod", "LimitRange"),
                "apps/v1", List.of("Deployment"), "batch/v1", List.of("CronJob"),
                "autoscaling/v2", List.of("HorizontalPodAutoscaler"), "rbac.authorization.k8s.io/v1", List.of("Role", "RoleBinding"),
                "build.openshift.io/v1", List.of("BuildConfig", "Build"),
                "image.openshift.io/v1", List.of("ImageStream", "ImageStreamTag"))
                .forEach((group, kinds) -> {
                    if (group.contains("/")) {
                        String[] parts = group.split("/");
                        var version = Map.of("groupVersion", group, "version", parts[1]);
                        groups.add(Map.of("name", parts[0], "versions", List.of(version), "preferredVersion", version));
                    }
                    var resources = kinds.stream().map(k -> Map.of("name", k.toLowerCase(Locale.ROOT) + "s",
                            "kind", k, "namespaced", true, "verbs", List.of("get", "list"))).toList();
                    paths.put((group.equals("v1") ? "/api/" : "/apis/") + group, Map.of("kind", "APIResourceList",
                            "apiVersion", "v1", "groupVersion", group, "resources", resources));
                });
        paths.put("/apis", Map.of("kind", "APIGroupList", "apiVersion", "v1", "groups", groups));
        paths.put(LIMIT_RANGES, limitRangeList());
        return paths;
    }
}
