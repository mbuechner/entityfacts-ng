/*
 * SPDX-License-Identifier: Apache-2.0
 * Project contact: Michael Büchner, Deutsche Digitale Bibliothek (https://github.com/mbuechner)
 * Project development assisted by OpenAI Codex (GPT-6).
 */
package io.github.mbuechner.entityfacts.ng.service.dump;

import java.io.IOException;
import java.util.Map;

import com.samskivert.mustache.Mustache;
import com.samskivert.mustache.Template;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.View;

import static java.nio.charset.StandardCharsets.UTF_8;

/** Renders the public dump directory with an HTML-escaping Mustache template compiled at startup. */
@Component
final class DumpListingView implements View {
    private final Template template;

    DumpListingView(@Value("classpath:templates/dumps.mustache") Resource resource) throws IOException {
        this.template = Mustache.compiler().compile(resource.getContentAsString(UTF_8));
    }

    /**
     * Reports the same content length for GET and HEAD. The listing must be reloaded after a
     * publication because a dump can appear, disappear, or change between requests.
     */
    @Override
    public void render(Map<String, ?> model, HttpServletRequest request, HttpServletResponse response)
            throws IOException {
        byte[] html = template.execute(model).getBytes(UTF_8);
        response.setContentType("text/html;charset=UTF-8");
        response.setHeader("Content-Language", "en");
        response.setHeader("Cache-Control", "no-store");
        response.setContentLength(html.length);
        if (!request.getMethod().equals("HEAD")) {
            response.getOutputStream().write(html);
        }
    }
}
