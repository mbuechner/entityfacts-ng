/*
 * SPDX-License-Identifier: Apache-2.0
 * Project contact: Michael Büchner, Deutsche Digitale Bibliothek (https://github.com/mbuechner)
 * Project development assisted by OpenAI Codex (GPT-6).
 */
package io.github.mbuechner.entityfacts.ng.service.http;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.json.JsonWriter;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.CrossOrigin;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/** Reports the dataset release of the replica that handles the request. */
@RestController
@CrossOrigin("*")
final class DumpVersionController {
    private final byte[] document;

    DumpVersionController(DumpVersion dump) {
        JsonWriter<DumpVersion> json = JsonWriter.of(members -> {
            members.add("version", DumpVersion::version);
            members.add("timestamp", DumpVersion::timestamp);
        });
        document = dump.version() == null ? null : json.write(dump).toByteArray();
    }

    /** @return snapshot identity and UTC release time of the responding replica */
    @GetMapping("/version")
    ResponseEntity<byte[]> version(HttpServletRequest request) {
        if (document == null) {
            var problem = ProblemDetail.forStatusAndDetail(HttpStatus.SERVICE_UNAVAILABLE,
                    "No dump version was recorded for this snapshot.");
            request.setAttribute(ProblemDetail.class.getName(), problem);
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        }
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).cacheControl(CacheControl.noStore()).body(document);
    }
}
