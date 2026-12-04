/*
 * SPDX-License-Identifier: Apache-2.0
 * Project contact: Michael Büchner, Deutsche Digitale Bibliothek (https://github.com/mbuechner)
 * Project development assisted by OpenAI Codex (GPT-6).
 */
package io.github.mbuechner.entityfacts.ng.refresh.openshift;

import java.io.IOException;
import java.net.http.HttpRequest.BodyPublisher;
import java.net.http.HttpRequest.BodyPublishers;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.zip.ZipEncodingHelper;

/** Streams just the four service image inputs as a tar archive with a known 64-bit Content-Length. */
final class BinaryBuildContext {
    private static final String SERVICE_JAR = "service/target/entityfacts-ng-service.jar";

    private BinaryBuildContext() {}

    static BodyPublisher from(Path assets, Path snapshot) throws IOException {
        List<BodyPublisher> tar = new ArrayList<>();
        addFile(tar, assets.resolve("Containerfile"), "Containerfile");
        addFile(tar, assets.resolve(SERVICE_JAR), SERVICE_JAR);
        for (String file : List.of("records.spi", "records.spl")) {
            addFile(tar, snapshot.resolve(file), "data/entityfacts.sparkey/" + file);
        }
        // Two empty 512-byte records terminate the tar stream even when the last file is block-aligned.
        tar.add(BodyPublishers.ofByteArray(new byte[1024]));
        return BodyPublishers.concat(tar.toArray(BodyPublisher[]::new));
    }

    private static void addFile(List<BodyPublisher> parts, Path source, String entryName) throws IOException {
        if (!Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Missing " + entryName);
        var file = BodyPublishers.ofFile(source);
        parts.add(BodyPublishers.ofByteArray(tarHeader(entryName, file.contentLength())));
        parts.add(file);
        int padding = (int) ((512 - file.contentLength() % 512) % 512);
        if (padding != 0) parts.add(BodyPublishers.ofByteArray(new byte[padding]));
    }

    static byte[] tarHeader(String name, long size) throws IOException {
        var entry = new TarArchiveEntry(name);
        entry.setSize(size);
        entry.setModTime(0L);
        byte[] header = new byte[512];
        entry.writeEntryHeader(header, ZipEncodingHelper.getZipEncoding(StandardCharsets.UTF_8), true);
        return header;
    }
}
