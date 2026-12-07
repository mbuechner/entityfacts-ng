/*
 * SPDX-License-Identifier: Apache-2.0
 * Project contact: Michael Büchner, Deutsche Digitale Bibliothek (https://github.com/mbuechner)
 * Project development assisted by OpenAI Codex (GPT-6).
 */
package io.github.mbuechner.entityfacts.ng.service.dump;

import java.io.IOException;
import java.util.List;
import java.util.Map;

import com.samskivert.mustache.Mustache;
import com.samskivert.mustache.Template;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Component;

import static java.nio.charset.StandardCharsets.UTF_8;

/** Renders the public dump directory with an HTML-escaping Mustache template compiled at startup. */
@Component
final class DumpListingView {
    private final Template template;

    DumpListingView(@Value("classpath:templates/dumps.mustache") Resource resource) throws IOException {
        this.template = Mustache.compiler().compile(resource.getContentAsString(UTF_8));
    }

    byte[] render(List<?> files) {
        return template.execute(Map.of("files", files, "hasFiles", !files.isEmpty())).getBytes(UTF_8);
    }
}
