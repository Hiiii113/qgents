package qg.qgent.github.service;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Ticker;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import qg.qgent.github.service.GitHubItemService.IssueItem;
import qg.qgent.github.service.GitHubItemService.PullRequestItem;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

@Component
public class GitHubItemCache {
    private final Cache<Query, List<PullRequestItem>> pullRequests;
    private final Cache<Query, List<IssueItem>> issues;
    private final Object lock = new Object();
    private final Map<Object, Long> pendingLoads = new HashMap<>();

    public GitHubItemCache() {
        this(Ticker.systemTicker());
    }

    GitHubItemCache(Ticker ticker) {
        pullRequests = newCache(ticker);
        issues = newCache(ticker);
    }

    private static <T> Cache<Query, List<T>> newCache(Ticker ticker) {
        return Caffeine.newBuilder()
            .maximumSize(128)
            .expireAfterWrite(Duration.ofMinutes(3))
            .ticker(ticker)
            .build();
    }

    List<PullRequestItem> pullRequests(Query query, boolean refresh, Supplier<List<PullRequestItem>> fetch) {
        return load(pullRequests, query, refresh, fetch);
    }

    List<IssueItem> issues(Query query, boolean refresh, Supplier<List<IssueItem>> fetch) {
        return load(issues, query, refresh, fetch);
    }

    private <T> List<T> load(Cache<Query, List<T>> entries, Query query, boolean refresh, Supplier<List<T>> fetch) {
        var load = new Object();
        synchronized (lock) {
            if (!refresh) {
                var cached = entries.getIfPresent(query);
                if (cached != null) return cached;
            }
            pendingLoads.put(load, query.projectId());
        }

        List<T> fresh = null;
        try {
            fresh = List.copyOf(fetch.get());
            return fresh;
        } finally {
            synchronized (lock) {
                // 失效前开始的请求可能读到了旧导入关系，不能回填缓存。
                boolean stillCurrent = pendingLoads.remove(load) != null;
                if (stillCurrent && fresh != null) {
                    if (refresh) entries.put(query, fresh);
                    else entries.asMap().putIfAbsent(query, fresh);
                }
            }
        }
    }

    public void evictProject(Long projectId) {
        evictProjects(Set.of(projectId));
    }

    void evictProjects(Set<Long> projectIds) {
        if (projectIds.isEmpty()) return;
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    evict(projectIds);
                }
            });
        } else {
            evict(projectIds);
        }
    }

    private void evict(Set<Long> projectIds) {
        synchronized (lock) {
            pendingLoads.values().removeIf(projectIds::contains);
            pullRequests.asMap().keySet().removeIf(query -> projectIds.contains(query.projectId()));
            issues.asMap().keySet().removeIf(query -> projectIds.contains(query.projectId()));
        }
    }

    record Query(Long projectId, Long repositoryId, String state) {}
}
