/*
 * SPDX-License-Identifier: Apache-2.0
 * Project contact: Michael Büchner, Deutsche Digitale Bibliothek (https://github.com/mbuechner)
 * Project development assisted by OpenAI Codex (GPT-6).
 */
package io.github.mbuechner.entityfacts.ng.cli;

import java.time.OffsetDateTime;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/** Checks diagnostics captured from the executable JAR, including the last entry of a failed job. */
final class DumpLogAssertions {
    private static final Pattern ENTRY = Pattern.compile(
            "(\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}\\.\\d{3}(?:Z|[+-]\\d{2}:\\d{2})) (?:INFO|WARN|ERROR) (?:- )?(.+)");

    private DumpLogAssertions() {}

    static void assertTimestampedRun(String log) {
        var entries = log.lines().filter(line -> !line.isBlank() && !line.startsWith("WARNING: ")
                && !line.startsWith("Picked up JAVA_TOOL_OPTIONS:") && !line.startsWith("Picked up _JAVA_OPTIONS:")
                && !line.startsWith("NOTE: Picked up JDK_JAVA_OPTIONS:")).toList();
        assertFalse(entries.isEmpty(), log);
        int summaries = 0;
        for (String line : entries) {
            var entry = ENTRY.matcher(line);
            assertTrue(entry.matches(), line);
            OffsetDateTime.parse(entry.group(1));
            if (entry.group(2).startsWith("Total elapsed time:")) summaries++;
        }
        assertEquals(1, summaries, log);
        assertTrue(entries.getLast().matches("\\S+ INFO (?:- )?Total elapsed time: \\d{2,}:[0-5]\\d:[0-5]\\d\\.\\d{3}"), log);
    }
}
