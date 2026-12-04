/*
 * SPDX-License-Identifier: Apache-2.0
 * Project contact: Michael Büchner, Deutsche Digitale Bibliothek (https://github.com/mbuechner)
 * Project development assisted by OpenAI Codex (GPT-6).
 */
package io.github.mbuechner.entityfacts.ng.refresh.image;

import java.io.IOException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;
import java.util.jar.JarFile;

/** Prepares the JARs embedded in the runner image at build time. */
public final class RunnerImage {
    private RunnerImage() {}

    /**
     * Checks the service version before stripping other platforms' native libraries from the exporter copy.
     * @param args exporter JAR, SQLite platform directory, Snappy platform directory, service JAR, service version
     * @throws IOException if a JAR cannot be updated or lacks the requested version or platform
     */
    public static void main(String[] args) throws IOException {
        if (args.length != 5) {
            throw new IllegalArgumentException("Expected dump JAR, SQLite target, Snappy target, service JAR and version");
        }
        verifyServiceVersion(Path.of(args[3]), args[4]);
        try (var jar = FileSystems.newFileSystem(Path.of(args[0]))) {
            keepTarget(jar.getPath("/org/sqlite/native"), args[1], "sqlitejdbc");
            keepTarget(jar.getPath("/org/xerial/snappy/native"), args[2], "snappyjava");
        }
    }

    private static void verifyServiceVersion(Path serviceJar, String version) throws IOException {
        try (var jar = new JarFile(serviceJar.toFile())) {
            var entry = jar.getJarEntry("META-INF/maven/io.github.mbuechner.entityfacts.ng/entityfacts-ng-service/pom.properties");
            if (entry == null) throw new IOException("Missing service Maven descriptor");
            var properties = new Properties();
            try (var stream = jar.getInputStream(entry)) {
                properties.load(stream);
            }
            if (!version.equals(properties.getProperty("version"))) throw new IOException("Service JAR version mismatch");
        }
    }

    private static void keepTarget(Path root, String target, String library) throws IOException {
        Path keep = root.resolve(target);
        if (!Files.isRegularFile(keep.resolve(System.mapLibraryName(library)))) {
            throw new IOException("Missing " + library + " for image platform " + target);
        }
        try (var files = Files.walk(root)) {
            // Preserve documentation and other resources at the native root.
            for (Path file : files.filter(Files::isRegularFile).toList()) {
                if (!file.getParent().equals(root) && !file.startsWith(keep)) Files.delete(file);
            }
        }
    }
}
