/*
 * SPDX-License-Identifier: Apache-2.0
 * Project contact: Michael Büchner, Deutsche Digitale Bibliothek (https://github.com/mbuechner)
 * Project development assisted by OpenAI Codex (GPT-6).
 */
package io.github.mbuechner.entityfacts.ng.enrichment;

import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Uses JDBC proxies to check the bound parameters and row-to-GND-ID mapping of a batched link
 * lookup.
 */
class MysqlLinksTest {
    @Test
    void bindsAllIdsInOneQueryAndReadsTheIdFromEachReturnedRow() throws Exception {
        Object[][] table = {
                {"200", 227, "https://example.org/2", "X", "Collection", "Source", null},
                {"100", 205, "A.jpg", "Y", "Images", "Commons", "icon"}
        };
        var index = new AtomicInteger(-1);
        ResultSet rows = stub(ResultSet.class, (proxy, method, args) -> switch (method.getName()) {
            case "next" -> index.incrementAndGet() < table.length;
            case "getInt", "getString" -> table[index.get()][(int) args[0] - 1];
            case "close" -> null;
            default -> throw new AssertionError(method);
        });
        var boundIds = new ArrayList<String>();
        var executions = new AtomicInteger();
        PreparedStatement statement = stub(PreparedStatement.class, (proxy, method, args) -> switch (method.getName()) {
            case "setString" -> {
                assertEquals(boundIds.size() + 1, args[0]);
                boundIds.add((String) args[1]);
                yield null;
            }
            case "executeQuery" -> {
                executions.incrementAndGet();
                yield rows;
            }
            case "setFetchSize", "close" -> null;
            default -> throw new AssertionError(method);
        });
        Connection connection = stub(Connection.class, (proxy, method, args) -> {
            assertEquals("prepareStatement", method.getName());
            assertTrue(((String) args[0]).contains("facts.gndid IN (?,?)"));
            return statement;
        });
        var statistics = new EnrichmentStatistics();
        var lookup = new MysqlLinks(connection, statistics);
        assertTrue(lookup.find(List.of()).isEmpty());
        assertEquals(List.of(
                new BatchEnrichment.Link("200", 227, "https://example.org/2", "X", "Collection", "Source", null),
                new BatchEnrichment.Link("100", 205, "A.jpg", "Y", "Images", "Commons", "icon")),
                lookup.find(List.of("100", "200")));
        assertEquals(List.of("100", "200"), boundIds);
        assertEquals(1, executions.get());
        assertEquals(1, statistics.snapshot().mysqlQueries());
        assertEquals(2, statistics.snapshot().mysqlRows());
    }

    private static <T> T stub(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler));
    }
}
