/*
 * SPDX-License-Identifier: Apache-2.0
 * Project contact: Michael Büchner, Deutsche Digitale Bibliothek (https://github.com/mbuechner)
 * Project development assisted by OpenAI Codex (GPT-6).
 */
package io.github.mbuechner.entityfacts.ng.service.dump;

import java.io.EOFException;
import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipException;

import com.spotify.sparkey.SparkeyReader;
import io.github.mbuechner.entityfacts.ng.io.GzipInputStream;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.core.ObjectReadContext;
import tools.jackson.core.json.JsonFactory;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/** Counts exported records, including rows whose GND identifier occurs more than once. */
@Component
public final class DumpRecordCounts {
    private static final JsonFactory JSON = JsonFactory.builder().build();
    private final long snapshot;
    private final Path archive;
    private final Map<Path, CachedCount> counts = new HashMap<>();

    DumpRecordCounts(SparkeyReader reader, @Value("${entityfacts-ng.dumps}") Path directory,
                     @Value("${entityfacts-ng.dump-version}") String release) {
        // The exporter appends exactly two values per source row: the payload and its ETag.
        snapshot = reader.getLogHeader().getNumPuts() / 2;
        archive = release.isEmpty() ? null : directory.resolve("releases").resolve(release).resolve("entityfacts.ndjson.gz");
    }

    /** @return the number of records in the source dump of this replica */
    public long snapshot() {
        return snapshot;
    }

    /** Returns null when a file contains malformed data or changes while its records are counted. */
    public Long records(Path file, BasicFileAttributes attributes) throws IOException {
        String name = file.getFileName().toString().toLowerCase(Locale.ROOT);
        boolean gzip = name.endsWith(".gz");
        boolean ndjson = name.endsWith(".ndjson") || name.endsWith(".ndjson.gz");
        var version = new FileVersion(attributes);
        CachedCount cached;
        synchronized (counts) {
            cached = counts.get(file);
            if (cached == null || !cached.version.equals(version)) {
                cached = new CachedCount(version);
                counts.put(file, cached);
            }
        }
        // Only requests for the same file version share its potentially long first scan.
        synchronized (cached) {
            if (!cached.complete) {
                Long count = count(file, attributes, gzip, ndjson);
                var after = Files.readAttributes(file, BasicFileAttributes.class, NOFOLLOW_LINKS);
                if (!after.isRegularFile() || !version.equals(new FileVersion(after))) return null;
                cached.value = count;
                cached.complete = true;
            }
            return cached.value;
        }
    }

    void retainFiles(Set<Path> visible) {
        synchronized (counts) {
            counts.keySet().retainAll(visible);
        }
    }

    private Long count(Path file, BasicFileAttributes attributes, boolean gzip, boolean ndjson) throws IOException {
        if (gzip && ndjson && matchesArchive(file, attributes)) return snapshot;
        try (var raw = Files.newInputStream(file, NOFOLLOW_LINKS);
             var input = gzip ? new GzipInputStream(raw) : raw;
             var parser = JSON.createParser(ObjectReadContext.empty(), input)) {
            return ndjson ? ndjsonCount(parser) : jsonLdCount(parser);
        } catch (JacksonException invalid) {
            if (invalid.getCause() instanceof IOException io && !(io instanceof EOFException || io instanceof ZipException)) {
                throw io;
            }
            return null;
        } catch (EOFException | ZipException invalid) {
            return null;
        }
    }

    private boolean matchesArchive(Path file, BasicFileAttributes fileAttributes) throws IOException {
        if (archive == null) return false;
        try {
            var archived = Files.readAttributes(archive, BasicFileAttributes.class, NOFOLLOW_LINKS);
            if (!archived.isRegularFile()) return false;
            return archived.fileKey() == null || fileAttributes.fileKey() == null
                    ? Files.isSameFile(file, archive) : archived.fileKey().equals(fileAttributes.fileKey());
        } catch (NoSuchFileException | AccessDeniedException unavailable) {
            // The public hard link can remain readable when the private archive is inaccessible.
            return false;
        }
    }

    private record FileVersion(Object key, FileTime created, FileTime modified, long size) {
        FileVersion(BasicFileAttributes attributes) {
            this(attributes.fileKey(), attributes.creationTime(), attributes.lastModifiedTime(), attributes.size());
        }
    }

    private static final class CachedCount {
        final FileVersion version;
        Long value;
        boolean complete;

        CachedCount(FileVersion version) {
            this.version = version;
        }
    }

    private static Long ndjsonCount(JsonParser parser) {
        long count = 0;
        int previousLine = 0;
        while (parser.nextToken() != null) {
            int line = parser.currentTokenLocation().getLineNr();
            if (!parser.hasToken(JsonToken.START_OBJECT) || line == previousLine) return null;
            parser.skipChildren();
            if (parser.currentTokenLocation().getLineNr() != line) return null;
            previousLine = line;
            count++;
        }
        return count;
    }

    private static Long jsonLdCount(JsonParser parser) {
        JsonToken first = parser.nextToken();
        Long count;
        if (first == JsonToken.START_ARRAY) {
            count = arrayCount(parser);
        } else if (first == JsonToken.START_OBJECT) {
            count = 1L;
            while (parser.nextName() != null) {
                boolean graph = "@graph".equals(parser.currentName());
                JsonToken value = parser.nextToken();
                if (graph && value == JsonToken.START_ARRAY) {
                    count = arrayCount(parser);
                    if (count == null) return null;
                } else {
                    if (graph && value != JsonToken.START_OBJECT) return null;
                    parser.skipChildren();
                }
            }
        } else {
            return null;
        }
        return parser.nextToken() == null ? count : null;
    }

    private static Long arrayCount(JsonParser parser) {
        long count = 0;
        while (parser.nextToken() != JsonToken.END_ARRAY) {
            if (!parser.hasToken(JsonToken.START_OBJECT)) return null;
            parser.skipChildren();
            count++;
        }
        return count;
    }
}
