/*
 * SPDX-License-Identifier: Apache-2.0
 * Project contact: Michael Büchner, Deutsche Digitale Bibliothek (https://github.com/mbuechner)
 * Project development assisted by OpenAI Codex (GPT-6).
 */
package io.github.mbuechner.entityfacts.ng.cli;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

import org.apache.commons.cli.CommandLine;
import org.apache.commons.cli.Option;
import io.github.mbuechner.entityfacts.ng.enrichment.CommonsImages;
import io.github.mbuechner.entityfacts.ng.mapping.DocumentUris;
import io.github.mbuechner.entityfacts.ng.pica.RecordDecoder;

/**
 * Resolves raw configuration values before {@link DumpOptions} validates a run. In ascending
 * priority the layers are the built-in defaults, the working directory's {@code .env}, legacy {@code ENTITYFACTS_}
 * aliases, {@code ENTITYFACTS_NG_} aliases, direct environment variables and command-line options. Each layer
 * selects an input as a unit so that a local file can override a configured CATMIR URL.
 */
final class DumpSettings {
    /**
     * Keeps the winning value and its source together when a higher-priority layer replaces it.
     * @param value raw text to be validated for the selected job
     * @param origin configuration layer shown in the startup report
     */
    private record Setting(String value, String origin) {}

    private static final Map<String, String> DEFAULTS = Map.of(
            "BASE_URL", DocumentUris.DEFAULT.base(),
            "FORMAT", "ndjson",
            "PICA_EXCLUDE_STATUS", String.join(",", RecordDecoder.DEFAULT_EXCLUDED_STATUSES),
            "STRICT_JSON_VALIDATION", "true",
            "SPARKEY_SNAPPY", "true");

    private final Map<String, Setting> values;

    private DumpSettings(Map<String, Setting> values) {
        this.values = values;
    }

    /**
     * Reads the UTF-8 configuration file if present, then applies the process environment and
     * command line. Repeated {@code --ids} options contribute to the same selection.
     *
     * @param command parsed CLI options
     * @param environment process variables keyed by their environment names
     * @param defaultFile path of the optional {@code .env} file
     * @return the effective raw values, before conversion to typed options
     * @throws IOException if the file cannot be read or contains a malformed assignment
     */
    static DumpSettings load(CommandLine command, Map<String, String> environment, Path defaultFile) throws IOException {
        var arguments = new HashMap<String, String>();
        for (Option option : command.getOptions()) {
            String key = key(option);
            String value = option.getValue("true"); // A boolean switch without a value turns it on.
            if (key.equals("IDS")) {
                arguments.merge(key, value, (previous, next) -> previous + "," + next);
            } else {
                arguments.put(key, value);
            }
        }

        var values = new HashMap<String, Setting>();
        overlay(values, DEFAULTS, "default");
        if (!Files.notExists(defaultFile)) overlay(values, readFile(defaultFile), ".env");

        var aliases = new HashMap<String, String>();
        var ngAliases = new HashMap<String, String>();
        var process = new HashMap<String, String>();
        for (Option option : DumpCli.options()) {
            if (!option.hasArg()) continue;
            String key = key(option);
            if (!key.startsWith("DATABASE_") && !key.startsWith("COMMONS_")) {
                putEnvironmentValue(aliases, key, environment.get("ENTITYFACTS_" + key));
                putEnvironmentValue(ngAliases, key, environment.get("ENTITYFACTS_NG_" + key));
            }
            putEnvironmentValue(process, key, environment.get(key));
        }
        overlay(values, aliases, "environment (ENTITYFACTS_)");
        overlay(values, ngAliases, "environment (ENTITYFACTS_NG_)");
        overlay(values, process, "environment");
        overlay(values, arguments, "command line");
        String format = values.get("FORMAT").value().toLowerCase(Locale.ROOT);
        boolean indexDump = format.equals("sparkey");
        if (!values.containsKey("CATMIR_URL")) {
            values.putIfAbsent("INPUT", new Setting(indexDump ? "gnd-auswahl.ndjson.gz" : "gnd-auswahl.pica.gz", "default"));
        }
        values.putIfAbsent("NUM_RECORDS", new Setting(indexDump ? "-1" : "500", "default"));
        String defaultOutput = switch (format) {
            case "pica" -> "gnd-auswahl.pica.gz";
            case "sparkey" -> "gnd-auswahl.sparkey";
            case "array" -> "gnd-auswahl.json.gz";
            default -> "gnd-auswahl.ndjson.gz";
        };
        values.putIfAbsent("OUTPUT", new Setting(defaultOutput, "default"));
        return new DumpSettings(values);
    }

    private static void putEnvironmentValue(Map<String, String> target, String key, String value) {
        if (value != null && (!value.isBlank() || allowsEmptyValue(key))) target.put(key, value);
    }

    private static boolean allowsEmptyValue(String key) {
        // Empty values disable cache persistence or status exclusions and can represent credentials.
        return key.equals("COMMONS_CACHE_PATH") || key.equals("PICA_EXCLUDE_STATUS") || key.startsWith("DATABASE_");
    }

    private static String key(Option option) {
        return option.getLongOpt().replace('-', '_').toUpperCase(Locale.ROOT);
    }

    private static void overlay(Map<String, Setting> values, Map<String, String> overrides, String origin) {
        // INPUT and CATMIR_URL select the same setting. Choose both candidates from the highest layer.
        if (overrides.containsKey("INPUT") || overrides.containsKey("CATMIR_URL")) {
            values.remove("INPUT");
            values.remove("CATMIR_URL");
        }
        overrides.forEach((key, value) -> values.put(key, new Setting(value, origin)));
    }

    /**
     * Reads assignments in file order. Matching outer quotes delimit a literal value.
     * Embedded {@code #}, {@code =} and backslashes are data.
     *
     * @param file UTF-8 configuration file
     * @return the assignments from this layer, to be applied together for source selection
     * @throws IOException if a line lacks a key or assignment separator, or reading fails
     */
    private static Map<String, String> readFile(Path file) throws IOException {
        var values = new HashMap<String, String>();
        try (var reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            int lineNumber = 0;
            String line;
            while ((line = reader.readLine()) != null) {
                if (++lineNumber == 1 && line.startsWith("\uFEFF")) line = line.substring(1);
                String entry = line.strip();
                if (entry.isEmpty() || entry.startsWith("#")) continue;
                int equals = entry.indexOf('=');
                if (equals < 1) throw new IOException("Invalid assignment in " + file + ", line " + lineNumber);
                String key = entry.substring(0, equals).strip();
                String value = entry.substring(equals + 1).strip();
                if (value.length() >= 2 && ((value.startsWith("\"") && value.endsWith("\""))
                        || (value.startsWith("'") && value.endsWith("'")))) {
                    value = value.substring(1, value.length() - 1);
                }
                if (value.isBlank() && !allowsEmptyValue(key)) {
                    values.remove(key);
                } else {
                    values.put(key, value);
                }
            }
        }
        return values;
    }

    /**
     * Looks up a setting by its environment key, preserving explicitly allowed empty values.
     *
     * @param key configuration key such as {@code COMMONS_CACHE_PATH}
     * @param fallback value to use when the setting is absent, which may be {@code null}
     * @return the effective value or the supplied fallback
     */
    String get(String key, String fallback) {
        Setting setting = values.get(key);
        return setting == null ? fallback : setting.value();
    }

    /**
     * Identifies the configuration layer that supplied the effective value.
     *
     * @param key configuration key such as {@code NUM_RECORDS}
     * @return the source label for diagnostics, or {@code default} when the key is absent
     */
    String origin(String key) {
        Setting setting = values.get(key);
        return setting == null ? "default" : setting.origin();
    }

    /**
     * Reads a setting that must be present for the selected operation, such as a database credential.
     *
     * @param key configuration key
     * @return the configured value, including an explicitly empty password
     * @throws IllegalArgumentException if the setting is absent
     */
    String required(String key) {
        String value = get(key, null);
        if (value == null) throw new IllegalArgumentException(key + " is missing");
        return value;
    }

    /**
     * Reads an integer within inclusive bounds. Both the configured value and the default must
     * fit the bounds when selected.
     *
     * @param key configuration key
     * @param fallback integer to use when the setting is absent
     * @param min smallest permitted value
     * @param max largest permitted value
     * @return the validated integer
     * @throws IllegalArgumentException if the selected value is malformed or out of range
     */
    int integer(String key, int fallback, int min, int max) {
        String raw = get(key, null);
        try {
            int value = raw == null ? fallback : Integer.parseInt(raw);
            if (value >= min && value <= max) return value;
        } catch (NumberFormatException ignored) {
            // Report the setting and allowed range for both syntax and range errors.
        }
        throw new IllegalArgumentException(key + " must be an integer between " + min + " and " + max);
    }

    /**
     * Reads a case-insensitive {@code true} or {@code false} setting.
     *
     * @param key configuration key
     * @return the configured flag, or {@code false} when absent
     * @throws IllegalArgumentException if the setting contains any other value
     */
    boolean flag(String key) {
        String value = get(key, "false");
        if ("true".equalsIgnoreCase(value)) return true;
        if ("false".equalsIgnoreCase(value)) return false;
        throw new IllegalArgumentException(key + " must be true or false");
    }

    /**
     * Resolves the limits for Commons HTTP requests when online enrichment starts. Each request
     * accepts up to 50 titles. Retry delays use seconds and the maximum must cover the initial delay.
     *
     * @return batch size, request interval, timeout and retry settings for the client
     * @throws IllegalArgumentException if any value is malformed or outside the supported limits
     */
    CommonsImages.Settings commonsHttp() {
        var defaults = CommonsImages.Settings.DEFAULTS;
        int initial = integer("COMMONS_RETRY_INITIAL_SECONDS", defaults.retryInitialSeconds(), 1, Integer.MAX_VALUE);
        return new CommonsImages.Settings(
                integer("COMMONS_BATCH_SIZE", defaults.batchSize(), 1, 50),
                integer("COMMONS_MIN_INTERVAL_MS", defaults.minIntervalMs(), 0, Integer.MAX_VALUE),
                integer("COMMONS_TIMEOUT_SECONDS", defaults.timeoutSeconds(), 1, Integer.MAX_VALUE),
                integer("COMMONS_MAX_RETRIES", defaults.maxRetries(), 0, Integer.MAX_VALUE),
                initial, integer("COMMONS_RETRY_MAX_SECONDS", defaults.retryMaxSeconds(), initial, Integer.MAX_VALUE));
    }
}
