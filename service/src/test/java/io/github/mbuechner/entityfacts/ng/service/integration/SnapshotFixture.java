/*
 * SPDX-License-Identifier: Apache-2.0
 * Project contact: Michael Büchner, Deutsche Digitale Bibliothek (https://github.com/mbuechner)
 * Project development assisted by OpenAI Codex (GPT-6).
 */
package io.github.mbuechner.entityfacts.ng.service.integration;

import java.nio.file.Path;

import com.spotify.sparkey.CompressionType;
import com.spotify.sparkey.Sparkey;

/** Separate writer process so its memory mappings are released on Windows before test cleanup. */
public final class SnapshotFixture {
    static final String ID = "4005728-8";
    static final String BODY = "{ \"@id\": \"https://d-nb.info/gnd/4005728-8\", \"preferredName\": \"Köln\" }";
    // A distinct stored validator catches accidental re-hashing or JSON reserialization in the service.
    static final String ETAG = "\"" + "abc123de".repeat(8) + "\"";
    static final String SECOND_ID = "118577166";
    static final String SECOND_BODY = "{\"@id\":\"https://d-nb.info/gnd/118577166\"}";
    static final String TAG_ONLY_ID = "9999999-0";

    /**
     * Writes records and independent validator entries for integration tests. One validator has
     * no matching record so the tests can observe whether a request actually loads the payload.
     * @param args output directory and Sparkey compression name ({@code NONE} or {@code SNAPPY})
     * @throws Exception if the writer cannot create the snapshot
     */
    public static void main(String[] args) throws Exception {
        var type = CompressionType.valueOf(args[1]);
        try (var writer = Sparkey.createNew(Path.of(args[0], "records").toFile(), type,
                type == CompressionType.SNAPPY ? 8192 : 0)) {
            // A repeated source row stays in the dump even though the index resolves its ID once.
            writer.put(ID, "{}");
            writer.put("etag:" + ID, "\"old\"");
            writer.put(ID, BODY);
            writer.put("etag:" + ID, ETAG);
            writer.put(SECOND_ID, SECOND_BODY);
            writer.put("etag:" + SECOND_ID, "\"" + "9".repeat(64) + "\"");
            // Deliberately incomplete pair. Only a request that accesses the body can fail.
            writer.put("etag:" + TAG_ONLY_ID, ETAG);
            writer.writeHash();
        }
    }

    private SnapshotFixture() {}
}
