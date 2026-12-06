/*
 * SPDX-License-Identifier: Apache-2.0
 * Project contact: Michael Büchner, Deutsche Digitale Bibliothek (https://github.com/mbuechner)
 * Project development assisted by OpenAI Codex (GPT-6).
 */
package io.github.mbuechner.entityfacts.ng.service.dump;

import java.io.IOException;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.AccessDeniedException;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.NoSuchFileException;
import java.nio.file.NotDirectoryException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpRange;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Controller;
import org.springframework.util.StreamUtils;
import org.springframework.web.bind.annotation.CrossOrigin;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.ModelAndView;
import org.springframework.web.util.UriUtils;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardOpenOption.READ;

/** Lists and streams published JSON-LD files from the top level of the mounted dump directory. */
@Controller
@CrossOrigin("*")
final class DumpController {
    private static final String PUBLISHED_PREFIX = "authorities-gnd_entityfacts_";
    private static final DateTimeFormatter PUBLISHED_NAME = DateTimeFormatter
            .ofPattern("'" + PUBLISHED_PREFIX + "'uuuuMMdd-HHmmss'.ndjson.gz'", Locale.ROOT)
            .withResolverStyle(ResolverStyle.STRICT);
    private static final DateTimeFormatter DISPLAY_TIME = DateTimeFormatter
            .ofPattern("uuuu-MM-dd HH:mm:ss", Locale.ROOT).withZone(ZoneOffset.UTC);

    private final Path directory;
    private final DumpListingView listingView;

    DumpController(@Value("${entityfacts-ng.dumps}") Path directory, DumpListingView listingView) {
        this.directory = directory.toAbsolutePath().normalize();
        this.listingView = listingView;
    }

    /**
     * Opens a visible, regular dump file once for the lifetime of the response. The publisher
     * can atomically replace its directory entry while an older download is still in progress.
     * @param name decoded file name from the public download route
     * @param request supplies method and optional Range and If-Range headers
     * @param response receives download headers and, for GET, the selected bytes
     * @throws IOException if the file or client connection fails during transfer
     */
    @GetMapping("/dumps/{name}")
    void download(@PathVariable String name, HttpServletRequest request, HttpServletResponse response)
            throws IOException {
        response.setHeader("Cache-Control", "no-store");
        if (!isDumpName(name)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        try {
            Path file = directory.resolve(name);
            if (!directory.equals(file.getParent()) || publicAttributes(file) == null) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND);
            }
            // Repeat the no-follow check at open time in case the entry changed since the listing check.
            try (var channel = FileChannel.open(file, READ, NOFOLLOW_LINKS)) {
                writeDownload(request, response, channel, name);
            }
        } catch (NoSuchFileException | InvalidPathException e) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, null, e);
        } catch (AccessDeniedException | NotDirectoryException e) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, null, e);
        }
    }

    private static boolean isDumpName(String name) {
        if (name.isEmpty() || name.charAt(0) == '.' || name.indexOf('/') >= 0 || name.indexOf('\\') >= 0
                || name.chars().anyMatch(Character::isISOControl)) return false;
        String lower = name.toLowerCase(Locale.ROOT);
        return lower.endsWith(".jsonld") || lower.endsWith(".ndjson")
                || lower.endsWith(".jsonld.gz") || lower.endsWith(".ndjson.gz");
    }

    private static BasicFileAttributes publicAttributes(Path file) throws IOException {
        try {
            var attributes = Files.readAttributes(file, BasicFileAttributes.class, NOFOLLOW_LINKS);
            return attributes.isRegularFile() && !Files.isHidden(file) ? attributes : null;
        } catch (NoSuchFileException removed) {
            return null;
        }
    }

    /**
     * Reads the current directory on each request. URLs are encoded as URI components before the
     * view escapes them for HTML.
     * @param request distinguishes the directory URL from its slashless alias
     * @return file names, links, timestamps and sizes, sorted by name
     */
    @GetMapping({"/dumps/", "/dumps"})
    ModelAndView listing(HttpServletRequest request) {
        // Relative links retain the public path prefix even if a reverse proxy strips it upstream.
        String base = request.getRequestURI().endsWith("/") ? "./" : "dumps/";
        var files = new ArrayList<DumpFile>();
        DumpFile legacy = null;
        try (var entries = Files.newDirectoryStream(directory)) {
            for (Path entry : entries) {
                String name = entry.getFileName().toString();
                if (!isDumpName(name)) continue;
                var attributes = publicAttributes(entry);
                if (attributes == null) continue;
                var file = listedFile(name, base, attributes);
                if (name.equals("entityfacts.ndjson.gz")) legacy = file;
                else files.add(file);
            }
            if (legacy != null && !hasTimestampedLink(directory.resolve(legacy.name()), files)) files.add(legacy);
        } catch (NoSuchFileException ignored) {
            // Local installations may not have generated a dump yet.
        } catch (IOException | DirectoryIteratorException e) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, null, e);
        }
        files.sort(Comparator.comparing(DumpFile::name));
        return new ModelAndView(listingView, Map.of("files", files, "hasFiles", !files.isEmpty()));
    }

    private boolean hasTimestampedLink(Path legacy, List<DumpFile> files) throws IOException {
        for (DumpFile file : files) {
            if (file.fileTime()) continue;
            try {
                if (Files.isSameFile(legacy, directory.resolve(file.name()))) return true;
            } catch (NoSuchFileException removed) {
                // A concurrent publication can remove the directory entry after the scan.
            }
        }
        return false;
    }

    private static DumpFile listedFile(String name, String base, BasicFileAttributes attributes) {
        String href = base + UriUtils.encode(name, UTF_8);
        if (name.startsWith(PUBLISHED_PREFIX)) {
            try {
                var time = LocalDateTime.parse(name, PUBLISHED_NAME).toInstant(ZoneOffset.UTC);
                return new DumpFile(name, href, time, false, attributes.size());
            } catch (DateTimeParseException ignored) {
                // A custom name may share the prefix without carrying a valid release timestamp.
            }
        }
        return new DumpFile(name, href, attributes.lastModifiedTime().toInstant(), true, attributes.size());
    }

    /** One visible download. Files without a timestamped release name show their modification time. */
    private record DumpFile(String name, String href, Instant timestamp, boolean fileTime, long bytes) {
        private static final List<String> SIZE_UNITS = List.of("KiB", "MiB", "GiB", "TiB", "PiB", "EiB");

        String displayTime() {
            return DISPLAY_TIME.format(timestamp);
        }

        String displaySize() {
            if (bytes < 1024) return bytes + " B";
            double size = bytes / 1024.0;
            int unit = 0;
            while (size >= 1024 && unit < SIZE_UNITS.size() - 1) {
                size /= 1024;
                unit++;
            }
            return String.format(Locale.ROOT, "%.1f %s", size, SIZE_UNITS.get(unit));
        }
    }

    private static void writeDownload(HttpServletRequest request, HttpServletResponse response,
                                      FileChannel file, String name) throws IOException {
        boolean head = request.getMethod().equals("HEAD");
        long size = file.size();
        long start = 0;
        long end = size - 1;
        response.setHeader("Accept-Ranges", "bytes");
        var headers = request.getHeaders("Range");
        String range = headers.hasMoreElements() ? headers.nextElement() : "";
        // Without a validator, If-Range requests receive the complete current file. Multiple ranges are optional.
        if (!head && request.getHeader("If-Range") == null && !headers.hasMoreElements() && range.indexOf(',') < 0
                && range.regionMatches(true, 0, "bytes=", 0, 6)) {
            try {
                List<HttpRange> ranges = HttpRange.parseRanges("bytes=" + range.substring(6));
                if (ranges.isEmpty()) throw new IllegalArgumentException("Empty byte range");
                start = ranges.getFirst().getRangeStart(size);
                end = ranges.getFirst().getRangeEnd(size);
                if (start > end) throw new IllegalArgumentException("Unsatisfiable byte range");
            } catch (IllegalArgumentException ex) {
                response.setHeader("Content-Range", "bytes */" + size);
                throw new ResponseStatusException(HttpStatus.REQUESTED_RANGE_NOT_SATISFIABLE, null, ex);
            }
            response.setStatus(HttpServletResponse.SC_PARTIAL_CONTENT);
            response.setHeader("Content-Range", "bytes " + start + "-" + end + "/" + size);
        }
        String lower = name.toLowerCase(Locale.ROOT);
        response.setContentType(lower.endsWith(".gz") ? "application/gzip"
                : lower.endsWith(".jsonld") ? "application/ld+json" : "application/x-ndjson");
        if (lower.endsWith(".jsonld")) {
            // Ordinary entity responses share this MIME type and use Tomcat's gzip negotiation.
            response.setHeader("Content-Encoding", "identity");
        }
        response.setHeader("Content-Disposition", ContentDisposition.attachment().filename(name, UTF_8).build().toString());
        response.setHeader("X-Content-Type-Options", "nosniff");
        response.setContentLengthLong(end - start + 1);
        if (!head && size > 0) {
            file.position(start);
            StreamUtils.copyRange(Channels.newInputStream(file), response.getOutputStream(), 0, end - start);
        }
    }
}
