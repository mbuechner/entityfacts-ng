/*
 * SPDX-License-Identifier: Apache-2.0
 * Project contact: Michael Büchner, Deutsche Digitale Bibliothek (https://github.com/mbuechner)
 * Project development assisted by OpenAI Codex (GPT-6).
 */
/**
 * Drives export from a sequential {@link io.github.mbuechner.entityfacts.ng.pica.PicaSource}.
 * {@link io.github.mbuechner.entityfacts.ng.dump.DumpWriter} applies type and GND-ID filters, emits
 * a local PICA selection or batches matching records for enrichment and JSON-LD mapping.
 * Callers supply the source and destination and control their lifetimes.
 */
package io.github.mbuechner.entityfacts.ng.dump;
