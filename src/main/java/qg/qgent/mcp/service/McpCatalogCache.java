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
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 项目共享 MCP 工具目录的短时本地缓存。
 * <p>
 * 缓存键包含连接、凭证与配置代次；失效时推进代次，使并发发现中的旧目录无法在失效后回填为当前结果。
 */
@Component
public class McpCatalogCache {
    private static final int LOCK_COUNT = 64;
    private final Cache<CatalogKey, List<McpSchema.Tool>> entries;
    private final Cache<Long, Long> generations;
    private final Object[] locks = new Object[LOCK_COUNT];
    private final AtomicLong nextGeneration = new AtomicLong();
    private final AtomicLong invalidationEpoch = new AtomicLong();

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
        Arrays.setAll(locks, ignored -> new Object());
        entries =
            Caffeine.newBuilder()
                .expireAfterWrite(ttl)
                .maximumSize(maxSize)
                .ticker(ticker)
                .build();
        generations =
            Caffeine.newBuilder()
                .expireAfterWrite(ttl)
                .maximumSize(maxSize)
                .ticker(ticker)
                .build();
    }

    long generation(long serverId) {
        synchronized (lockFor(serverId)) {
            Long current = generations.getIfPresent(serverId);
            if (current == null) {
                current = nextGeneration.incrementAndGet();
                generations.put(serverId, current);
            }
            return current;
        }
    }

    Optional<Catalog> get(long serverId, CredentialVersion version, long generation) {
        synchronized (lockFor(serverId)) {
            Long current = generations.getIfPresent(serverId);
            if (current == null || current != generation) {
                return Optional.empty();
            }
            List<McpSchema.Tool> tools =
                entries.getIfPresent(key(serverId, version, generation));
            if (tools == null) {
                return Optional.empty();
            }
            return Optional.of(new Catalog(version, tools));
        }
    }

    void put(long serverId, CredentialVersion version, long generation, List<McpSchema.Tool> tools) {
        synchronized (lockFor(serverId)) {
            Long current = generations.getIfPresent(serverId);
            if (current == null || current != generation) {
                return;
            }
            entries.put(key(serverId, version, generation), List.copyOf(tools));
        }
    }

    long invalidationEpoch() {
        return invalidationEpoch.get();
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

    public void invalidate(long serverId) {
        synchronized (lockFor(serverId)) {
            generations.put(serverId, nextGeneration.incrementAndGet());
            entries.asMap().keySet().removeIf(key -> key.serverId() == serverId);
            invalidationEpoch.incrementAndGet();
        }
    }

    private CatalogKey key(long serverId, CredentialVersion version, long generation) {
        return new CatalogKey(serverId, version.id(), version.revision(), generation);
    }

    private Object lockFor(long serverId) {
        return locks[(Long.hashCode(serverId) & Integer.MAX_VALUE) % locks.length];
    }

    private record CatalogKey(long serverId, long credentialId, long revision, long generation) {}
}
