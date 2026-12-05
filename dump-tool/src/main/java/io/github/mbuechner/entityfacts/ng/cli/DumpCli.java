/*
 * SPDX-License-Identifier: Apache-2.0
 * Project contact: Michael Büchner, Deutsche Digitale Bibliothek (https://github.com/mbuechner)
 * Project development assisted by OpenAI Codex (GPT-6).
 */
package io.github.mbuechner.entityfacts.ng.cli;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Collection;

import org.apache.commons.cli.CommandLine;
import org.apache.commons.cli.DefaultParser;
import org.apache.commons.cli.Option;
import org.apache.commons.cli.Options;
import org.apache.commons.cli.ParseException;
import org.apache.commons.cli.help.HelpFormatter;
import org.apache.commons.cli.help.TextHelpAppendable;

/**
 * Apache Commons CLI option definitions shared by argument parsing, help and environment lookup.
 * A long option such as {@code --commons-timeout-seconds} supplies the configuration key
 * {@code COMMONS_TIMEOUT_SECONDS} through {@link DumpSettings}.
 */
final class DumpCli {
    private static final Options OPTIONS = new Options()
            .addOption(argument(null, "input", "FILE", "Local PICA+ file or completed NDJSON dump for Sparkey (also accepts .gz)"))
            .addOption(argument(null, "catmir-url", "URL", "Download expanded CATMIR records using --format pica"))
            .addOption(toggle("catmir-prefetch", "Read and decompress the CATMIR stream while selecting records"))
            .addOption(argument("o", "output", "PATH", "Output file, - for stdout, or a new directory for Sparkey"))
            .addOption(argument(null, "format", "FORMAT", "ndjson (default), array, pica or sparkey (JSON-LD keyed by GND ID)"))
            .addOption(toggle("strict-json-validation", "Reject duplicate JSON field names in JSON-LD and Sparkey output (default: true)"))
            .addOption(toggle("sparkey-snappy", "Compress Sparkey data with Snappy (default: true)"))
            .addOption(argument("l", "language", "CODE", "Language for the mapping rules (default: de)"))
            .addOption(argument(null, "base-url", "URL", "Public HTTP(S) base URL for document IDs and the JSON-LD context"))
            .addOption(argument("n", "num-records", "N", "Write N matching records at most, or -1 for all (default: 500, -1 for Sparkey)"))
            .addOption(argument("i", "ids", "ID1,ID2", "Select only the specified GND IDs"))
            .addOption(argument(null, "pica-exclude-status", "CODES",
                    "Exclude records from PICA output by 008@ $a (comma-separated, default: u,d,zu,zd; empty: keep all statuses)"))
            .addOption(argument(null, "batch-size", "N", "Maximum number of records per enrichment batch (default: 1024)"))
            .addOption(argument(null, "dump-progress-interval-seconds", "SEC", "Report progress every N seconds (default: 30, use 0 for the final summary only)"))
            .addOption(argument(null, "database-url", "JDBC-URL", "MySQL connection URL for LOD enrichment"))
            .addOption(argument(null, "database-username", "NAME", "MySQL username"))
            .addOption(argument(null, "database-password", "PASSWORD", "MySQL password"))
            .addOption(argument(null, "commons-cache-path", "FILE", "SQLite file for Commons image metadata (use an empty value to disable the cache)"))
            .addOption(argument(null, "commons-cache-ttl-days", "DAYS", "Maximum image metadata age in days, with refreshes spread across the cycle (default: 30)"))
            .addOption(argument(null, "commons-cache-missing-ttl-days", "DAYS", "Days to cache confirmed missing images (default: 1)"))
            .addOption(argument(null, "commons-batch-size", "N", "Maximum image titles per Commons request (1 to 50)"))
            .addOption(argument(null, "commons-min-interval-ms", "MS", "Minimum interval between Commons requests in milliseconds"))
            .addOption(argument(null, "commons-timeout-seconds", "SEC", "Timeout for each Commons request in seconds"))
            .addOption(argument(null, "commons-max-retries", "N", "How many times to retry a failed Commons request"))
            .addOption(argument(null, "commons-retry-initial-seconds", "SEC", "Initial delay in seconds before retrying a Commons request"))
            .addOption(argument(null, "commons-retry-max-seconds", "SEC", "Maximum backoff between Commons attempts in seconds"))
            .addOption(toggle("offline", "Generate JSON-LD without external enrichment"))
            .addOption(toggle("gzip", "Compress NDJSON, array or PICA output with gzip (also enabled by a .gz output filename)"))
            .addOption(argument(null, "gzip-level", "0–9", "Output compression level (default: 6, download profile: 1 for speed)"))
            .addOption("h", "help", false, "Show this help");

    // Older launch commands passed this flag when record order was configurable.
    private static final Options ACCEPTED_OPTIONS = new Options().addOptions(OPTIONS)
            .addOption(null, "preserve-order", false, "Records are always written in input order");

    private DumpCli() {}

    /**
     * Supplies the option definitions used by {@link DumpSettings} to recognize environment keys.
     *
     * @return the option definitions used by the parser and the help formatter
     */
    static Collection<Option> options() {
        return OPTIONS.getOptions();
    }

    private static Option argument(String shortName, String longName, String value, String description) {
        return Option.builder(shortName).longOpt(longName).hasArg().argName(value).desc(description).get();
    }

    private static Option toggle(String name, String description) {
        return Option.builder().longOpt(name).hasArg().optionalArg(true).argName("true|false")
                .desc(description + " (enabled if no value is supplied)").get();
    }

    /**
     * Parses short and long option names with partial matching disabled.
     *
     * @param args command-line arguments passed to the executable
     * @return parsed options and their arguments, ready for configuration resolution
     * @throws IllegalArgumentException if an option is invalid or a positional argument is supplied
     */
    static CommandLine parse(String... args) {
        try {
            var parser = DefaultParser.builder().setAllowPartialMatching(false).get();
            CommandLine result = parser.parse(ACCEPTED_OPTIONS, args);
            if (!result.getArgList().isEmpty()) throw new IllegalArgumentException("Unexpected positional arguments");
            return result;
        } catch (ParseException e) {
            throw new IllegalArgumentException(e.getMessage(), e);
        }
    }

    /**
     * Formats the usage text from the same definitions used to parse a command.
     *
     * @return help for the executable JAR, including the available options
     * @throws UncheckedIOException if the formatter cannot write the usage text
     */
    static String help() {
        var result = new StringBuilder();
        var output = new TextHelpAppendable(result);
        output.setMaxWidth(100);
        var formatter = HelpFormatter.builder().setShowSince(false).setHelpAppendable(output).get();
        formatter.setSyntaxPrefix("Usage:");
        try {
            formatter.printHelp("java -jar entityfacts-ng-dump-tool.jar [options]",
                    "Reads .env in the working directory. Environment variables override matching .env entries.",
                    OPTIONS, null, false);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return result.toString();
    }
}
