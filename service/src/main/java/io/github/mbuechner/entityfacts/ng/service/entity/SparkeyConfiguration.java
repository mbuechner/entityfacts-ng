/*
 * SPDX-License-Identifier: Apache-2.0
 * Project contact: Michael Büchner, Deutsche Digitale Bibliothek (https://github.com/mbuechner)
 * Project development assisted by OpenAI Codex (GPT-6).
 */
package io.github.mbuechner.entityfacts.ng.service.entity;

import java.io.IOException;
import java.nio.file.Path;

import com.spotify.sparkey.Sparkey;
import com.spotify.sparkey.SparkeyReader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Opens one shared reader for the immutable index in this image and checks it for readiness. */
@Configuration(proxyBeanMethods = false)
class SparkeyConfiguration {
    private static final Logger LOG = LoggerFactory.getLogger(SparkeyConfiguration.class);

    /**
     * Checks the two published files before opening the reader. Both headers must identify
     * the same log and its recorded end must fit within the files on disk.
     * @param snapshot directory containing {@code records.spi} and {@code records.spl}
     * @return the reader that Spring closes on shutdown
     * @throws IOException if a file is unreadable, incomplete, or belongs to a different snapshot
     */
    @Bean(destroyMethod = "close")
    SparkeyReader reader(@Value("${entityfacts-ng.snapshot}") Path snapshot) throws IOException {
        var index = snapshot.resolve("records.spi").toFile();
        var data = snapshot.resolve("records.spl").toFile();
        if (!index.isFile() || !data.isFile() || !index.canRead() || !data.canRead()) {
            throw new IOException("Sparkey snapshot requires readable records.spi and records.spl files: " + snapshot);
        }
        var indexHeader = Sparkey.getIndexHeader(index);
        var logHeader = Sparkey.getLogHeader(data);
        if (indexHeader.getFileIdentifier() != logHeader.getFileIdentifier()
                || indexHeader.getDataEnd() != logHeader.getDataEnd()) {
            throw new IOException("Sparkey index and log do not belong to the same snapshot: " + snapshot);
        }
        if (data.length() < logHeader.getDataEnd() || index.length() < indexHeader.size() + indexHeader.getHashLength()) {
            throw new IOException("Truncated Sparkey snapshot: " + snapshot);
        }
        var reader = Sparkey.open(index);
        LOG.info("Opened Sparkey snapshot {} ({})", snapshot.toAbsolutePath().normalize(), logHeader.getCompressionType());
        return reader;
    }

    /**
     * Samples one existing key at startup, keeping each subsequent probe to one index lookup.
     * An empty snapshot is valid once its headers have been checked.
     * @param reader shared reader used by entity requests
     * @return the local data contributor to the readiness group
     */
    @Bean
    HealthIndicator sparkeyHealthIndicator(SparkeyReader reader) {
        byte[] key = reader.getIndexHeader().getNumEntries() == 0 ? null : reader.iterator().next().getKey();
        return () -> {
            try {
                return key == null || reader.getAsEntry(key) != null ? Health.up().build() : Health.down().build();
            } catch (IOException | RuntimeException e) {
                return Health.down(e).build();
            }
        };
    }
}
