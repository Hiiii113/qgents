package qg.qgent.sandbox.runtime;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * 模拟沙箱生命周期，供不使用 Docker 的测试使用。
 */
@Component
@ConditionalOnProperty(name = "sandbox.runtime", havingValue = "fake", matchIfMissing = true)
public class FakeContainerRuntime implements ContainerRuntime {
    private final ConcurrentMap<UUID, SandboxAllocation> allocations = new ConcurrentHashMap<>();

    @Override
    public SandboxAllocation create(SandboxAllocation allocation) {
        SandboxAllocation existing = allocations.putIfAbsent(allocation.getId(), allocation);
        if (existing != null) {
            throw new IllegalStateException("沙箱编号已经存在");
        }
        return allocation;
    }

    @Override
    public Optional<SandboxAllocation> find(UUID sandboxId) {
        return Optional.ofNullable(allocations.get(sandboxId));
    }

    @Override
    public List<SandboxAllocation> findAll() {
        return List.copyOf(allocations.values());
    }

    @Override
    public boolean isWorkspaceInUse(String workspaceStorageKey) {
        return allocations.values().stream()
            .anyMatch(item -> item.getWorkspaceStorageKey().equals(workspaceStorageKey));
    }

    @Override
    public boolean isRunning(SandboxAllocation allocation) {
        return allocations.containsKey(allocation.getId());
    }

    @Override
    public void stopProcesses(SandboxAllocation allocation) {}

    @Override
    public void recordActivity(SandboxAllocation allocation, Instant lastActiveAt, Instant expiresAt) {}

    @Override
    public void destroy(UUID sandboxId) {
        allocations.remove(sandboxId);
    }
}
