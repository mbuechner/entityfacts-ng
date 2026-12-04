/*
 * SPDX-License-Identifier: Apache-2.0
 * Project contact: Michael Büchner, Deutsche Digitale Bibliothek (https://github.com/mbuechner)
 * Project development assisted by OpenAI Codex (GPT-6).
 */
/*
 * Field parsing loop adapted from Metafacture's PicaDecoder (9.1.0).
 * Copyright 2016, 2019 Christoph Böhme and others
 *
 * Licensed under the Apache License, Version 2.0 the "License";
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.metafacture.biblio.pica;

import java.util.regex.Pattern;

import org.metafacture.framework.MissingIdException;
import org.metafacture.framework.StreamReceiver;

/**
 * Parses normalized PICA+ using Metafacture's field parser. This adapter shares its
 * package because the parser state and context are package-private in metafacture-biblio.
 * Each sequential dump owns one adapter.
 */
public final class DumpPicaDecoder {
    // Metafacture 9.1's ID pattern without its ".*\n" alternative. Without a line feed
    // that alternative can rescan the remaining input at every possible starting offset.
    private static final Pattern SINGLE_LINE_ID = Pattern.compile(
            "(?:^|[\\x1d\\x1e])(?:003@|203@(?:/..+)?|107F) {1,2}\\x1f0([^\\x1d-\\x1f]*)");

    private final PicaParserContext fields = new PicaParserContext();
    private PicaDecoder multiline;

    /** Creates parser state for one sequential stream of records. */
    public DumpPicaDecoder() {}

    /**
     * Emits one record with the default Metafacture parser settings. An empty record, including
     * one consisting only of spaces or tabs, produces no events.
     * @param record normalized PICA+ text with native field and subfield separators
     * @param receiver destination for the record, field and value events
     * @throws MissingIdException if a nonblank record lacks a recognized identifier
     */
    public void process(String record, StreamReceiver receiver) {
        if (record.indexOf('\n') >= 0) {
            // The upstream multiline expression has its own ID match order.
            if (multiline == null) multiline = new PicaDecoder();
            multiline.setReceiver(receiver);
            try {
                multiline.process(record);
            } finally {
                multiline.setReceiver(null);
                multiline.resetStream();
            }
            return;
        }

        var id = SINGLE_LINE_ID.matcher(record);
        if (!id.find()) {
            if (record.chars().allMatch(ch -> ch == ' ' || ch == '\t')) return;
            throw new MissingIdException("Record has no id");
        }
        fields.setReceiver(receiver);
        try {
            receiver.startRecord(id.group(1));
            PicaParserState state = PicaParserState.FIELD_NAME;
            for (int i = 0; i < record.length(); i++) {
                state = state.parseChar(record.charAt(i), fields, true);
            }
            state.endOfInput(fields);
            receiver.endRecord();
        } finally {
            fields.setReceiver(null);
            fields.reset();
        }
    }
}
