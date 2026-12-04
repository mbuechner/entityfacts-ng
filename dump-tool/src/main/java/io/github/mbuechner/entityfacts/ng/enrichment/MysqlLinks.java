/*
 * SPDX-License-Identifier: Apache-2.0
 * Project contact: Michael Büchner, Deutsche Digitale Bibliothek (https://github.com/mbuechner)
 * Project development assisted by OpenAI Codex (GPT-6).
 */
package io.github.mbuechner.entityfacts.ng.enrichment;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Reads image, homepage and same-as links from the MySQL {@code facts} table.
 * A join on {@code sources} supplies attribution for the mapping. Each nonempty batch
 * uses one parameterized query whose placeholders match the number of GND identifiers.
 */
public final class MysqlLinks implements BatchEnrichment.LodLookup {
    private final Connection connection;
    private final EnrichmentStatistics statistics;

    /**
     * Uses one connection for successive batch queries.
     * @param connection open MySQL connection owned and closed by the caller
     */
    public MysqlLinks(Connection connection) {
        this(connection, new EnrichmentStatistics());
    }

    /**
     * Records completed queries for the current dump.
     * @param connection open MySQL connection owned and closed by the caller
     * @param statistics counters shared with the dump reporter
     */
    public MysqlLinks(Connection connection, EnrichmentStatistics statistics) {
        this.connection = connection;
        this.statistics = statistics;
    }

    @Override
    public List<BatchEnrichment.Link> find(List<String> gndIds) throws SQLException {
        if (gndIds.isEmpty()) {
            return List.of();
        }
        String query = """
                SELECT facts.gndid, facts.relation, facts.content,
                       sources.idstr, sources.collection, sources.sourcename, sources.iconurl
                FROM facts JOIN sources ON facts.datasource = sources.idstr
                WHERE facts.relation IN (205, 227, 330) AND facts.gndid IN (%s)
                ORDER BY facts.gndid, facts.relation, facts.content
                """.formatted(String.join(",", Collections.nCopies(gndIds.size(), "?")));
        var links = new ArrayList<BatchEnrichment.Link>();
        try (var statement = connection.prepareStatement(query)) {
            // Connector/J streams forward-only results with this fetch size. Avoid buffering each row twice.
            statement.setFetchSize(Integer.MIN_VALUE);
            for (int i = 0; i < gndIds.size(); i++) {
                statement.setString(i + 1, gndIds.get(i));
            }
            try (var rows = statement.executeQuery()) {
                while (rows.next()) {
                    links.add(new BatchEnrichment.Link(rows.getString(1), rows.getInt(2), rows.getString(3),
                            rows.getString(4), rows.getString(5), rows.getString(6), rows.getString(7)));
                }
            }
        }
        statistics.mysqlQueryCompleted(links.size());
        return links;
    }
}
