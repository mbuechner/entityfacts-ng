/*
 * SPDX-License-Identifier: Apache-2.0
 * Project contact: Michael Büchner, Deutsche Digitale Bibliothek (https://github.com/mbuechner)
 * Project development assisted by OpenAI Codex (GPT-6).
 */
package io.github.mbuechner.entityfacts.ng.service;

import java.util.Locale;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.webmvc.autoconfigure.error.ErrorMvcAutoConfiguration;

/**
 * Starts the read-only HTTP service with its local Sparkey snapshot and public dump directory.
 * The embedded Tomcat host renders errors so early connector failures use the same RFC 9457
 * format as errors raised by Spring MVC controllers.
 */
@SpringBootApplication(proxyBeanMethods = false, exclude = ErrorMvcAutoConfiguration.class)
public class EntityFactsNgService {
    /**
     * Selects English diagnostics for the process before any Spring components start.
     * @param args Spring Boot command-line options, including the snapshot and dump paths
     */
    public static void main(String[] args) {
        Locale.setDefault(Locale.ENGLISH);
        SpringApplication.run(EntityFactsNgService.class, args);
    }
}
