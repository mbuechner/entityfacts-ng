/*
 * SPDX-License-Identifier: Apache-2.0
 * Project contact: Michael Büchner, Deutsche Digitale Bibliothek (https://github.com/mbuechner)
 * Project development assisted by OpenAI Codex (GPT-6).
 */
package io.github.mbuechner.entityfacts.ng.service.http;

import java.io.IOException;
import java.net.URI;
import java.util.Arrays;
import java.util.Objects;

import jakarta.servlet.ServletException;
import org.apache.catalina.connector.Request;
import org.apache.catalina.connector.Response;
import org.apache.catalina.valves.ErrorReportValve;
import org.springframework.boot.json.JsonWriter;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;

/** Identifies the responding snapshot and renders RFC 9457 errors, including those reported by Tomcat itself. */
public final class ProblemReportValve extends ErrorReportValve {
    private static final URI ABOUT_BLANK = URI.create("about:blank");
    private static final JsonWriter<ProblemDetail> JSON = JsonWriter.of(members -> {
        members.add("type", problem -> Objects.requireNonNullElse(problem.getType(), ABOUT_BLANK).toString());
        members.add("title", ProblemDetail::getTitle);
        members.add("status", ProblemDetail::getStatus);
        members.add("detail", ProblemDetail::getDetail);
        members.addMapEntries(ProblemDetail::getProperties).whenNotNull();
    });
    private final DumpVersion dump;

    ProblemReportValve(DumpVersion dump) {
        this.dump = dump;
    }

    /** Adds metadata before downstream code may commit a response or begin a streaming download. */
    @Override
    public void invoke(Request request, Response response) throws IOException, ServletException {
        dump.addHeaders(response);
        super.invoke(request, response);
    }

    /**
     * Writes an English problem document while the response is still available for an error
     * report. HEAD carries the length of the corresponding document and an empty body.
     * @param request connector request that failed
     * @param response response carrying the error status
     * @param cause original failure, which can contain private server details
     */
    @Override
    protected void report(Request request, Response response, Throwable cause) {
        int status = response.getStatus();
        if (status < 400 || response.getContentWritten() > 0 || !response.setErrorReported()) return;
        // A known method disabled here is 405. A method the server cannot implement is 501.
        if (status == 405 && Arrays.stream(HttpMethod.values()).noneMatch(method -> method.matches(request.getMethod()))) {
            status = HttpStatus.NOT_IMPLEMENTED.value();
            response.setStatus(status);
        }

        byte[] body = JSON.write(problemFor(status, request)).toByteArray();
        response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        response.setHeader("Content-Language", "en");
        response.setHeader("Cache-Control", "no-store");
        // Connector errors precede MVC routing. Tomcat may also reset headers on a 500.
        dump.addHeaders(response);
        response.setHeader("Access-Control-Allow-Origin", "*");
        response.setHeader("Access-Control-Expose-Headers", String.join(", ", PublicHttpConfiguration.EXPOSED_HEADERS));
        if (status == 405) response.setHeader("Allow", PublicHttpConfiguration.ALLOWED_METHODS);
        if (status == 406) response.addHeader(HttpHeaders.VARY, HttpHeaders.ACCEPT);
        response.setContentLength(body.length);
        if ("HEAD".equals(request.getMethod())) return;
        try {
            response.getOutputStream().write(body);
        } catch (IOException disconnected) {
            // The connection can close while the error response is being written.
            containerLog.debug("Could not write HTTP problem response", disconnected);
        }
    }

    private static ProblemDetail problemFor(int status, Request request) {
        // A controller may supply a public problem. Connector errors have no such attribute.
        if (request.getAttribute(ProblemDetail.class.getName()) instanceof ProblemDetail supplied
                && supplied.getStatus() == status) {
            return supplied;
        }
        var problem = ProblemDetail.forStatus(status);
        if (problem.getTitle() == null) problem.setTitle("HTTP Error");
        // Tomcat's messages and exceptions can contain private details.
        problem.setDetail(switch (status) {
            case 400 -> "The HTTP request is invalid.";
            case 403 -> "Access to this resource is forbidden.";
            case 404 -> "No resource was found at this path.";
            case 405 -> "This endpoint supports GET, HEAD and OPTIONS.";
            case 406 -> "No available representation matches the Accept header.";
            case 412 -> "The selected representation does not satisfy the If-Match condition.";
            case 416 -> "The requested byte range cannot be served.";
            case 503 -> "The service is temporarily unavailable.";
            default -> "The server could not process the request.";
        });
        return problem;
    }
}
