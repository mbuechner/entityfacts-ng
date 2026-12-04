/*
 * SPDX-License-Identifier: Apache-2.0
 * Project contact: Michael Büchner, Deutsche Digitale Bibliothek (https://github.com/mbuechner)
 * Project development assisted by OpenAI Codex (GPT-6).
 */
/**
 * Adds external data to Entity Facts mappings. For each batch of selected GND records,
 * {@link io.github.mbuechner.entityfacts.ng.enrichment.MysqlLinks} looks up LOD links and source
 * attribution. Image links supply the titles for
 * {@link io.github.mbuechner.entityfacts.ng.enrichment.CommonsImages}, which can reuse credits and
 * licenses from a local {@link io.github.mbuechner.entityfacts.ng.enrichment.SqliteCommonsMetadataCache}.
 * {@link io.github.mbuechner.entityfacts.ng.enrichment.BatchEnrichment} turns these answers into
 * Metafacture events for each record.
 */
package io.github.mbuechner.entityfacts.ng.enrichment;
