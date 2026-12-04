/*
 * SPDX-License-Identifier: Apache-2.0
 * Project contact: Michael Büchner, Deutsche Digitale Bibliothek (https://github.com/mbuechner)
 * Project development assisted by OpenAI Codex (GPT-6).
 */
/**
 * Reads and decodes the PICA+ records used by both dump stages.
 *
 * <p>{@link io.github.mbuechner.entityfacts.ng.pica.Catmir} and
 * {@link io.github.mbuechner.entityfacts.ng.pica.PicaFileSource} handle their respective HTTP and file
 * record boundaries. Both deliver one record at a time through
 * {@link io.github.mbuechner.entityfacts.ng.pica.PicaSource}. The
 * {@link io.github.mbuechner.entityfacts.ng.pica.RecordDecoder} extracts the type and GND identifier
 * used to select records, and retains the original PICA+ text and ordered events for the two outputs.
 */
package io.github.mbuechner.entityfacts.ng.pica;
