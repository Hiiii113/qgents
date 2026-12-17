package qg.qgent.mcp.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.github.benmanes.caffeine.cache.Ticker;
import io.modelcontextprotocol.spec.McpSchema;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import qg.qgent.mcp.service.McpOperations.CredentialVersion;

class McpCatalogCacheTest {
    private static final CredentialVersion VERSION = new CredentialVersion(7L, 1);

    @Test
    void expiredGenerationStateIsReclaimedAndRejectsStaleBackfill() {
        AtomicLong nanos = new AtomicLong();
        McpCatalogCache cache =
            new McpCatalogCache(Duration.ofMinutes(3), 8, nanos::get);

        long first = cache.generation(1L);
        cache.put(1L, VERSION, first, List.of(tool("one")));
        nanos.addAndGet(Duration.ofMinutes(4).toNanos());

        cache.put(1L, VERSION, first, List.of(tool("stale")));
        long refreshed = cache.generation(1L);

        assertThat(refreshed).isNotEqualTo(first);
        assertThat(cache.get(1L, VERSION, first)).isEmpty();
        assertThat(cache.get(1L, VERSION, refreshed)).isEmpty();
    }

    @Test
    void invalidationChangesGenerationAndEpochTogether() {
        McpCatalogCache cache =
            new McpCatalogCache(Duration.ofMinutes(3), 8, Ticker.systemTicker());
        long generation = cache.generation(1L);
        long epoch = cache.invalidationEpoch();
        cache.put(1L, VERSION, generation, List.of(tool("old")));

        cache.invalidate(1L);

        assertThat(cache.generation(1L)).isNotEqualTo(generation);
        assertThat(cache.invalidationEpoch()).isGreaterThan(epoch);
        assertThat(cache.get(1L, VERSION, generation)).isEmpty();
    }

    private McpSchema.Tool tool(String name) {
        return McpSchema.Tool.builder(name, Map.of("type", "object")).build();
    }
}
