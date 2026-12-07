/*
 * SPDX-License-Identifier: Apache-2.0
 * Project contact: Michael Büchner, Deutsche Digitale Bibliothek (https://github.com/mbuechner)
 * Project development assisted by OpenAI Codex (GPT-6).
 */
package io.github.mbuechner.entityfacts.ng.service.http;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ETag;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** Evaluates GET and HEAD entity-tag conditions after a current representation has been selected. */
public final class ReadPreconditions {
    private ReadPreconditions() {}

    /**
     * The service publishes either weak validators or no validator. In both cases only a wildcard
     * can satisfy If-Match. If-None-Match uses weak comparison and may span multiple header lines.
     */
    public static boolean notModified(HttpServletRequest request, String weakETag) {
        String ifMatch = request.getHeader(HttpHeaders.IF_MATCH);
        if (ifMatch != null && !ifMatch.trim().equals("*")) {
            throw new ResponseStatusException(HttpStatus.PRECONDITION_FAILED);
        }
        var candidates = request.getHeaders(HttpHeaders.IF_NONE_MATCH);
        if (!candidates.hasMoreElements()) return false;
        var current = weakETag == null ? null : ETag.create(weakETag);
        while (candidates.hasMoreElements()) {
            if (ETag.parse(candidates.nextElement()).stream()
                    .anyMatch(tag -> tag.isWildcard() || current != null && current.compare(tag, false))) return true;
        }
        return false;
    }
}
