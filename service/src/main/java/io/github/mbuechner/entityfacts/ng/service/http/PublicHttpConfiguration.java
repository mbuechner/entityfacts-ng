/*
 * SPDX-License-Identifier: Apache-2.0
 * Project contact: Michael Büchner, Deutsche Digitale Bibliothek (https://github.com/mbuechner)
 * Project development assisted by OpenAI Codex (GPT-6).
 */
package io.github.mbuechner.entityfacts.ng.service.http;

import java.io.IOException;
import java.util.List;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.apache.catalina.Lifecycle;
import org.apache.catalina.core.StandardHost;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.tomcat.TomcatContextCustomizer;
import org.springframework.boot.webmvc.autoconfigure.WebMvcRegistrations;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.http.server.ServletServerHttpResponse;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsUtils;
import org.springframework.web.cors.DefaultCorsProcessor;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

/**
 * Completes the CORS settings on public GET controllers for HEAD and OPTIONS and installs the
 * host-level problem renderer. Browsers can inspect validators and byte ranges on both
 * successful reads and error responses.
 */
@Configuration(proxyBeanMethods = false)
class PublicHttpConfiguration implements WebMvcConfigurer, WebMvcRegistrations {
    static final String ALLOWED_METHODS = "GET, HEAD, OPTIONS";
    static final List<String> EXPOSED_HEADERS = List.of("ETag", "Accept-Ranges", "Content-Range",
            DumpVersion.VERSION_HEADER, DumpVersion.TIMESTAMP_HEADER);

    /** @return the metadata shared by the version endpoint and all response headers */
    @Bean
    DumpVersion dumpVersion(@Value("${entityfacts-ng.dump-version}") String release) {
        return DumpVersion.from(release);
    }

    /** @return the Tomcat host customization that also handles failures before MVC dispatch */
    @Bean
    TomcatContextCustomizer problemReports(DumpVersion dump) {
        return context -> {
            var host = (StandardHost) context.getParent();
            host.getPipeline().addValve(new HttpAccessLogValve());
            host.setErrorReportValveClass(ProblemReportValve.class.getName());
            // Install after Boot's fallback error valve, once all context customizers have run.
            host.addLifecycleListener(event -> {
                if (Lifecycle.BEFORE_START_EVENT.equals(event.getType())) {
                    host.getPipeline().addValve(new ProblemReportValve(dump));
                }
            });
        };
    }

    /** Applies the controller read policy to the methods Spring supplies implicitly. */
    @Override
    public void addCorsMappings(CorsRegistry registry) {
        registry.addMapping("/**").allowedMethods("HEAD", "OPTIONS")
                .exposedHeaders(EXPOSED_HEADERS.toArray(String[]::new));
    }

    /**
     * Keeps Spring's origin and method checks while routing a rejected preflight through the
     * same container error handling as the actual request.
     * @return the handler mapping used by Spring MVC
     */
    @Override
    public RequestMappingHandlerMapping getRequestMappingHandlerMapping() {
        var mappings = new RequestMappingHandlerMapping();
        mappings.setCorsProcessor(new DefaultCorsProcessor() {
            @Override
            public boolean processRequest(CorsConfiguration config, HttpServletRequest request,
                    HttpServletResponse response) throws IOException {
                if (CorsUtils.isPreFlightRequest(request)) {
                    // Keep the servlet container from advertising additional methods after MVC dispatch.
                    response.setHeader("Allow", ALLOWED_METHODS);
                }
                return super.processRequest(config, request, response);
            }

            @Override
            protected void rejectRequest(ServerHttpResponse response) throws IOException {
                // Use the same RFC 9457 response for a rejected preflight and a controller error.
                ((ServletServerHttpResponse) response).getServletResponse().sendError(HttpServletResponse.SC_FORBIDDEN);
            }
        });
        return mappings;
    }
}
