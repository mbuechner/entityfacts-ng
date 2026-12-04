/*
 * SPDX-License-Identifier: Apache-2.0
 * Project contact: Michael Büchner, Deutsche Digitale Bibliothek (https://github.com/mbuechner)
 * Project development assisted by OpenAI Codex (GPT-6).
 */
package io.github.mbuechner.entityfacts.ng.service.entity;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

import com.spotify.sparkey.SparkeyReader;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.http.ETag;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.CrossOrigin;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/** Serves the local JSON-LD context and the original records and validators from the snapshot. */
@RestController
@CrossOrigin("*")
final class EntityController {
    private static final MediaType JSON_LD = MediaType.parseMediaType("application/ld+json");

    private final SparkeyReader reader;
    private final CacheControl cacheControl;
    private final byte[] context;

    EntityController(SparkeyReader reader, @Value("${entityfacts-ng.max-age-seconds}") int maxAgeSeconds,
                     @Value("classpath:context/v1/entityfacts.jsonld") Resource context) throws IOException {
        if (maxAgeSeconds < 0) throw new IllegalArgumentException("Negative HTTP max-age");
        this.reader = reader;
        this.cacheControl = CacheControl.maxAge(Duration.ofSeconds(maxAgeSeconds)).cachePublic();
        this.context = context.getContentAsByteArray();
    }

    /**
     * Supplies a public explanation for an entity request that reached MVC without an ID.
     * @param request carries the problem to the container's error renderer
     * @param response receives HTTP 400 for GET and HEAD
     * @throws IOException if the container cannot send the error
     */
    @GetMapping("/")
    void missingIdentifier(HttpServletRequest request, HttpServletResponse response) throws IOException {
        var problem = ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST,
                "The GND identifier (IDN) is missing. Supply it in the request path, for example /118577166.");
        request.setAttribute(ProblemDetail.class.getName(), problem);
        response.sendError(problem.getStatus());
    }

    /**
     * Serves the versioned context referenced by dumps exported with this service's public base URL.
     * @return the bytes of the versioned context document packaged with the service
     */
    @GetMapping("/context/v1/entityfacts.jsonld")
    ResponseEntity<byte[]> context() {
        return ResponseEntity.ok().contentType(JSON_LD).body(context);
    }

    /**
     * Looks up the stored validator before reading a record. HEAD and successful cache
     * revalidation therefore avoid loading the JSON-LD payload.
     * @param id bare GND identifier from the path
     * @param method GET or HEAD
     * @param ifMatch optional precondition for an existing representation
     * @param ifNoneMatch optional list of validators supplied by a cache
     * @return a cacheable response carrying the weak ETag, with a body only for a fresh GET
     * @throws ResponseStatusException for an unknown ID or a failed precondition
     * @throws IOException if Sparkey fails or a validator points to a missing value
     */
    @GetMapping("/{id:[A-Za-z0-9-]+}")
    ResponseEntity<byte[]> get(@PathVariable("id") String id, HttpMethod method,
            @RequestHeader(name = HttpHeaders.IF_MATCH, required = false) String ifMatch,
            @RequestHeader(name = HttpHeaders.IF_NONE_MATCH, required = false) String ifNoneMatch) throws IOException {
        String stored = reader.getAsString("etag:" + id);
        if (stored == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        // The shared weak tag validates equivalent identity and gzip responses. Only * satisfies If-Match.
        if (ifMatch != null && !ifMatch.trim().equals("*")) {
            throw new ResponseStatusException(HttpStatus.PRECONDITION_FAILED);
        }

        String etag = "W/" + stored;
        boolean notModified = matches(ifNoneMatch, etag);
        var response = ResponseEntity.status(notModified ? HttpStatus.NOT_MODIFIED : HttpStatus.OK)
                .eTag(etag).cacheControl(cacheControl).varyBy(HttpHeaders.ACCEPT_ENCODING);
        if (notModified) return response.build();
        response.contentType(JSON_LD);
        if (HttpMethod.HEAD.equals(method)) return response.build();

        byte[] bytes = reader.getAsByteArray(id.getBytes(StandardCharsets.US_ASCII));
        if (bytes == null) throw new IOException("Sparkey value missing for an existing ETag: " + id);
        return response.body(bytes);
    }

    private static boolean matches(String ifNoneMatch, String etag) {
        if (ifNoneMatch == null) return false;
        ETag current = ETag.create(etag);
        return ETag.parse(ifNoneMatch).stream().anyMatch(tag -> tag.isWildcard() || current.compare(tag, false));
    }
}
