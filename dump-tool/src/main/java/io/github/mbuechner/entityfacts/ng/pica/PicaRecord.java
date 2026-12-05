/*
 * SPDX-License-Identifier: Apache-2.0
 * Project contact: Michael Büchner, Deutsche Digitale Bibliothek (https://github.com/mbuechner)
 * Project development assisted by OpenAI Codex (GPT-6).
 */
package io.github.mbuechner.entityfacts.ng.pica;

import org.metafacture.javaintegration.EventList.Event;

import java.util.List;

/**
 * One decoded record, with its source text retained for PICA+ export and its Metafacture
 * events retained for replay after batch enrichment.
 *
 * @param raw original record text with its transport framing removed
 * @param type first two characters of {@code 002@ $0}, for example {@code Tp} for {@code Tp3}
 * @param gndId identifier from {@code 007K $0}, possibly absent or empty
 * @param excludedByStatus whether any {@code 008@ $a} matches the decoder's exclusion list
 * @param events field and subfield events in source order for mapping, or an empty list for raw PICA selection
 */
public record PicaRecord(String raw, String type, String gndId, boolean excludedByStatus, List<Event> events) {
    /**
     * @return the status filter result, which identifies redirects and deletions with the default decoder
     * @deprecated Use {@link #excludedByStatus()} when evaluating a selection.
     */
    @Deprecated
    public boolean redirectOrDeletion() {
        return excludedByStatus;
    }

    /**
     * Checks whether Entity Facts has a mapping for this type. The person mapping also handles families.
     *
     * @return true for persons and families, geographic entities, organisations and events
     */
    public boolean supported() {
        return switch (type) {
            case "Tp", "Tg", "Tb", "Tf" -> true;
            default -> false;
        };
    }
}
