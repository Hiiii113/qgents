package qg.qgent.mcp.service;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Ticker;
import io.modelcontextprotocol.spec.McpSchema;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import qg.qgent.mcp.service.McpOperations.Catalog;
import qg.qgent.mcp.service.McpOperations.CredentialVersion;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 项目共享 MCP 工具目录的短时本地缓存。
 * <p>
 * 缓存键包含连接、凭证与配置代次；失效时推进代次，使并发发现中的旧目录无法在失效后回填为当前结果。
 */
@Component
public class McpCatalogCache {
    private final Cache<CatalogKey, List<McpSchema.Tool>> entries;
    private final ConcurrentMap<Long, AtomicLong> generations = new ConcurrentHashMap<>();

    @Autowired
    public McpCatalogCache(
        @Value("${app.mcp.catalog-cache.ttl:3m}") Duration ttl,
        @Value("${app.mcp.catalog-cache.max-size:256}") long maxSize) {
        this(ttl, maxSize, Ticker.systemTicker());
    }

    McpCatalogCache(Duration ttl, long maxSize, Ticker ticker) {
        Objects.requireNonNull(ticker, "ticker");
        if (ttl == null || ttl.isZero() || ttl.isNegative()) {
            throw new IllegalArgumentException("MCP catalog cache TTL must be positive");
        }
        if (maxSize < 1) {
            throw new IllegalArgumentException("MCP catalog cache size must be positive");
        }
        entries =
            Caffeine.newBuilder()
                .expireAfterWrite(ttl)
                .maximumSize(maxSize)
                .ticker(ticker)
                .build();
    }

    long generation(long serverId) {
        return generationCounter(serverId).get();
    }

    Optional<Catalog> get(long serverId, CredentialVersion version, long generation) {
        List<McpSchema.Tool> tools =
            entries.getIfPresent(key(serverId, version, generation));
        if (tools == null) {
            return Optional.empty();
        }
        if (generation != generation(serverId)) {
            return Optional.empty();
        }
        return Optional.of(new Catalog(version, tools));
    }

    void put(long serverId, CredentialVersion version, long generation, List<McpSchema.Tool> tools) {
        if (generation != generation(serverId)) {
            return;
        }
        entries.put(key(serverId, version, generation), List.copyOf(tools));
    }

    void invalidateAfterMutation(long serverId) {
        invalidate(serverId);
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(
                new TransactionSynchronization() {
                    @Override
                    public void afterCommit() {
                        invalidate(serverId);
                    }
                });
        }
    }

    void invalidate(long serverId) {
        generationCounter(serverId).incrementAndGet();
        entries.asMap().keySet().removeIf(key -> key.serverId() == serverId);
    }

    private CatalogKey key(long serverId, CredentialVersion version, long generation) {
        return new CatalogKey(serverId, version.id(), version.revision(), generation);
    }

    private AtomicLong generationCounter(long serverId) {
        return generations.computeIfAbsent(serverId, ignored -> new AtomicLong());
    }

    private record CatalogKey(long serverId, long credentialId, long revision, long generation) {}
}
