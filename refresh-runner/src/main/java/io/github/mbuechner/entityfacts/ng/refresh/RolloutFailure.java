/*
 * SPDX-License-Identifier: Apache-2.0
 * Project contact: Michael Büchner, Deutsche Digitale Bibliothek (https://github.com/mbuechner)
 * Project development assisted by OpenAI Codex (GPT-6).
 */
package io.github.mbuechner.entityfacts.ng.refresh;

import java.io.IOException;

/** A confirmed rollout failure warrants a rollback. API outages leave the journal open. */
public final class RolloutFailure extends IOException {
    /**
     * Signals an observed rollout failure that permits the journal to initiate a rollback.
     * @param message reason reported by the rollout monitor
     */
    public RolloutFailure(String message) {
        super(message);
    }
}
