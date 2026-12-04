/*
 * SPDX-License-Identifier: Apache-2.0
 * Project contact: Michael Büchner, Deutsche Digitale Bibliothek (https://github.com/mbuechner)
 * Project development assisted by OpenAI Codex (GPT-6).
 */
package io.github.mbuechner.entityfacts.ng.service.health;

import org.springframework.boot.actuate.endpoint.ApiVersion;
import org.springframework.boot.actuate.endpoint.SecurityContext;
import org.springframework.boot.actuate.endpoint.web.WebServerNamespace;
import org.springframework.boot.health.actuate.endpoint.HealthEndpointWebExtension;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.CrossOrigin;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/** Exposes Actuator's liveness and readiness groups on the public server port for cluster probes. */
@RestController
@RequestMapping("/health")
@CrossOrigin("*")
class HealthController {
    private final HealthEndpointWebExtension health;

    HealthController(HealthEndpointWebExtension health) {
        this.health = health;
    }

    /** @return the liveness group's HTTP status without a response body */
    @GetMapping("/live")
    ResponseEntity<Void> live() {
        return probe("liveness");
    }

    /** @return the readiness status, including access to the local Sparkey snapshot */
    @GetMapping("/ready")
    ResponseEntity<Void> ready() {
        return probe("readiness");
    }

    private ResponseEntity<Void> probe(String group) {
        int status = health.health(ApiVersion.LATEST, WebServerNamespace.SERVER, SecurityContext.NONE, group).getStatus();
        var httpStatus = HttpStatusCode.valueOf(status);
        // Route a failed probe through normal HTTP error reporting without exposing Actuator details.
        if (httpStatus.isError()) throw new ResponseStatusException(httpStatus);
        return ResponseEntity.status(httpStatus).cacheControl(CacheControl.noStore()).build();
    }
}
