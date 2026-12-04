/*
 * SPDX-License-Identifier: Apache-2.0
 * Project contact: Michael Büchner, Deutsche Digitale Bibliothek (https://github.com/mbuechner)
 * Project development assisted by OpenAI Codex (GPT-6).
 */
package io.github.mbuechner.entityfacts.ng.pica;

import java.io.Closeable;
import java.io.IOException;

/**
 * Sequential source of raw PICA+ records. A source consumes the transport's record
 * separators and preserves the fields, subfields and embedded newlines of each record.
 * The caller owns the source and should close it, including after stopping at a record limit.
 */
@FunctionalInterface
public interface PicaSource extends Closeable {
    /**
     * Reads through the end of one record.
     *
     * @return the raw record for {@link RecordDecoder#decode(String)}, or {@code null} at end of input
     * @throws IOException if the input cannot be read or a record is malformed or too large
     */
    String next() throws IOException;

    /**
     * Releases resources owned by the source. In-memory sources can use the default implementation.
     *
     * @throws IOException if closing the input fails
     */
    @Override
    default void close() throws IOException {}
}
