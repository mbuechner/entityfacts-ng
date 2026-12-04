/*
 * SPDX-License-Identifier: Apache-2.0
 * Project contact: Michael Büchner, Deutsche Digitale Bibliothek (https://github.com/mbuechner)
 * Project development assisted by OpenAI Codex (GPT-6).
 */
/**
 * Applies the Entity Facts mapping rules to PICA and enrichment events.
 * {@link io.github.mbuechner.entityfacts.ng.mapping.RecordTransformer} loads
 * {@code /gnd_type_splitter.xml} and the four entry scripts under {@code /v1/}.
 * Each script includes the rules for its GND type and the shared JSON-LD header,
 * image, and link rules through XInclude.
 */
package io.github.mbuechner.entityfacts.ng.mapping;
