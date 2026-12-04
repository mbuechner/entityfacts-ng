/*
 * SPDX-License-Identifier: Apache-2.0
 * Project contact: Michael Büchner, Deutsche Digitale Bibliothek (https://github.com/mbuechner)
 * Project development assisted by OpenAI Codex (GPT-6).
 */
package io.github.mbuechner.entityfacts.ng.mapping;

import java.net.URI;
import java.net.URISyntaxException;

/**
 * Public HTTP namespace for Entity Facts documents and their JSON-LD context.
 * @param base absolute HTTP(S) URL with a trailing slash
 */
public record DocumentUris(String base) {
    /** Published namespace used when a deployment supplies no override. */
    public static final DocumentUris DEFAULT = new DocumentUris("https://hub.culturegraph.org/entityfacts/");
    /** Path of the shared JSON-LD context, relative to the document base. */
    public static final String CONTEXT_PATH = "context/v1/entityfacts.jsonld";

    /**
     * Validates the public URL and treats its path as a directory, with or without a final slash.
     * @param base public HTTP(S) URL supplied by the deployment
     */
    public DocumentUris {
        URI uri;
        try {
            uri = new URI(base);
        } catch (URISyntaxException e) {
            throw invalidBase();
        }
        if (!("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))
                || uri.getHost() == null || uri.getPort() > 65535 || uri.getRawUserInfo() != null
                || uri.getRawQuery() != null || uri.getRawFragment() != null) {
            throw invalidBase();
        }
        base = uri.normalize().toASCIIString();
        if (!base.endsWith("/")) base += "/";
    }

    private static IllegalArgumentException invalidBase() {
        return new IllegalArgumentException("BASE_URL (--base-url) requires an absolute HTTP or HTTPS URL "
                + "without credentials, query or fragment");
    }

    /**
     * Resolves the shared JSON-LD context in this document namespace.
     * @return absolute URL emitted in the {@code @context} field
     */
    public String context() {
        return base + CONTEXT_PATH;
    }
}
