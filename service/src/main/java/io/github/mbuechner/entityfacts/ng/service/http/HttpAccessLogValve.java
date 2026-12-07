/*
 * SPDX-License-Identifier: Apache-2.0
 * Project contact: Michael Büchner, Deutsche Digitale Bibliothek (https://github.com/mbuechner)
 * Project development assisted by OpenAI Codex (GPT-6).
 */
package io.github.mbuechner.entityfacts.ng.service.http;

import java.io.IOException;
import java.util.Objects;
import java.util.regex.Pattern;

import jakarta.servlet.ServletException;
import org.apache.catalina.AccessLog;
import org.apache.catalina.connector.Request;
import org.apache.catalina.connector.Response;
import org.apache.catalina.valves.ValveBase;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Publishes completed Tomcat requests, including connector errors, through Boot's ECS logger. */
final class HttpAccessLogValve extends ValveBase implements AccessLog {
    private static final Logger LOG = LoggerFactory.getLogger("entityfacts.access");
    private static final Pattern PATH_PARAMETERS = Pattern.compile(";[^/]*");
    private boolean requestAttributesEnabled = true;

    HttpAccessLogValve() {
        super(true);
    }

    @Override
    public void invoke(Request request, Response response) throws IOException, ServletException {
        getNext().invoke(request, response);
    }

    @Override
    public void log(Request request, Response response, long durationNanos) {
        if (!LOG.isInfoEnabled()) return;
        var event = LOG.atInfo().addKeyValue("event.dataset", "entityfacts.access")
                .addKeyValue("event.duration", durationNanos);
        if (request != null) {
            // RemoteIpValve sets this attribute after applying its configured proxy trust rules.
            Object client = requestAttributesEnabled ? request.getAttribute(REMOTE_ADDR_ATTRIBUTE) : null;
            String path = request.getRequestURI();
            // Servlet URL rewriting may carry a session ID as a path parameter on any segment.
            if (path != null && path.indexOf(';') >= 0) path = PATH_PARAMETERS.matcher(path).replaceAll("");
            event.addKeyValue("client.ip", Objects.toString(client, request.getRemoteAddr()))
                    .addKeyValue("http.request.method", request.getMethod())
                    .addKeyValue("url.path", path)
                    .addKeyValue("user_agent.original", request.getHeader("User-Agent"));
        }
        if (response != null) {
            event.addKeyValue("http.response.status_code", response.getStatus())
                    .addKeyValue("http.response.body.bytes", response.getBytesWritten(false));
        }
        event.log("HTTP request");
    }

    @Override
    public void setRequestAttributesEnabled(boolean enabled) {
        requestAttributesEnabled = enabled;
    }

    @Override
    public boolean getRequestAttributesEnabled() {
        return requestAttributesEnabled;
    }
}
