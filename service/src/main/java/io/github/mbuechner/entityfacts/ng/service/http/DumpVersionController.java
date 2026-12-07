/*
 * SPDX-License-Identifier: Apache-2.0
 * Project contact: Michael Büchner, Deutsche Digitale Bibliothek (https://github.com/mbuechner)
 * Project development assisted by OpenAI Codex (GPT-6).
 */
package io.github.mbuechner.entityfacts.ng.service.http;

import java.util.LinkedHashMap;

import io.github.mbuechner.entityfacts.ng.service.dump.DumpRecordCounts;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.json.JsonWriter;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.CrossOrigin;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/** Reports the dataset release of the replica that handles the request. */
@RestController
@CrossOrigin("*")
final class DumpVersionController {
    private final long recordCount;
    private final byte[] document;
    private final byte[] linkedDocument;

    DumpVersionController(DumpVersion dump, DumpRecordCounts counts) {
        recordCount = counts.snapshot();
        if (dump.version() == null) {
            document = null;
            linkedDocument = null;
            return;
        }
        var metadata = new LinkedHashMap<String, Object>();
        metadata.put("version", dump.version());
        metadata.put("timestamp", dump.timestamp());
        metadata.put("recordCount", recordCount);
        document = JsonWriter.standard().write(metadata).toByteArray();
        metadata.put("@type", DumpMetadata.DATASET_TYPES);
        metadata.put("@id", "#release-" + dump.version());
        linkedDocument = DumpMetadata.jsonLd(metadata);
    }

    /** @return snapshot identity, UTC release time and record count of the responding replica */
    @GetMapping("/version")
    ResponseEntity<byte[]> version(HttpServletRequest request, @RequestHeader HttpHeaders headers) {
        if (document == null) {
            var problem = ProblemDetail.forStatusAndDetail(HttpStatus.SERVICE_UNAVAILABLE,
                    "No dump version was recorded for this snapshot.");
            problem.setProperty("recordCount", recordCount);
            request.setAttribute(ProblemDetail.class.getName(), problem);
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        }
        var type = MetadataMediaTypes.select(headers, MediaType.APPLICATION_JSON, MetadataMediaTypes.JSON_LD);
        boolean notModified = ReadPreconditions.notModified(request, null);
        var response = ResponseEntity.status(notModified ? HttpStatus.NOT_MODIFIED : HttpStatus.OK)
                .varyBy(HttpHeaders.ACCEPT, HttpHeaders.ACCEPT_ENCODING).cacheControl(CacheControl.noStore());
        if (notModified) return response.build();
        return response.contentType(type).body(type.equals(MetadataMediaTypes.JSON_LD) ? linkedDocument : document);
    }
}
