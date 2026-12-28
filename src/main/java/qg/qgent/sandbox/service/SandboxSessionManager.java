package qg.qgent.sandbox.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import qg.qgent.common.web.ApiException;
import qg.qgent.project.storage.ProjectDirectoryService;
import qg.qgent.sandbox.config.SandboxProperties;
import qg.qgent.sandbox.dto.SandboxExecutionContext;
import qg.qgent.sandbox.execution.service.CommandExecutionService;
import qg.qgent.sandbox.filesystem.service.WorkspacePathResolver;
import qg.qgent.sandbox.metrics.SandboxMetrics;
import qg.qgent.sandbox.runtime.SandboxAllocation;
import qg.qgent.workspace.entity.WorkspaceEntity;
import qg.qgent.workspace.mapper.WorkspaceMapper;
import qg.qgent.workspace.service.WorkspaceService;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * 管理工作区的写租约，并按需为持有租约的根 AgentRun 准备沙箱。
 * 写文件只需要工作区租约，容器命令在租约之上再准备沙箱；读工具不进入此层。
 */
@Slf4j
@Service
public class SandboxSessionManager {

    private final SandboxService sandboxes;
    private final ProjectDirectoryService projectDirectories;
    private final CommandExecutionService executions;
    private final SandboxProperties properties;
    private final WorkspaceMapper workspaceMapper;
    private final SandboxMetrics metrics;
    private final Map<Long, Long> leases = new ConcurrentHashMap<>();
    private final Map<Long, SandboxSession> sessions = new ConcurrentHashMap<>();
    private final Map<Long, ReentrantLock> workspaceLocks = new ConcurrentHashMap<>();
    private final Map<Long, ReentrantReadWriteLock> projectLocks = new ConcurrentHashMap<>();

    public SandboxSessionManager(
        SandboxService sandboxes,
        ProjectDirectoryService projectDirectories,
        CommandExecutionService executions,
        SandboxProperties properties,
        WorkspaceMapper workspaceMapper) {
        this(sandboxes, projectDirectories, executions, properties, workspaceMapper, SandboxMetrics.noop());
    }

    @Autowired
    public SandboxSessionManager(
        SandboxService sandboxes,
        ProjectDirectoryService projectDirectories,
        CommandExecutionService executions,
        SandboxProperties properties,
        WorkspaceMapper workspaceMapper,
        SandboxMetrics metrics) {
        this.sandboxes = sandboxes;
        this.projectDirectories = projectDirectories;
        this.executions = executions;
        this.properties = properties;
        this.workspaceMapper = workspaceMapper;
        this.metrics = metrics;
        this.metrics.bindActiveSessions(leases::size);
    }

    /**
     * 为根 AgentRun 取得工作区独占写租约，不启动沙箱容器。
     */
    public void acquireLease(Long agentRunId, Long projectId, Long workspaceId) {
        acquireLocked(agentRunId, projectId, workspaceId, false);
    }

    public SandboxSession acquire(Long agentRunId, Long projectId, Long workspaceId) {
        return acquireLocked(agentRunId, projectId, workspaceId, true);
    }

    private SandboxSession acquireLocked(Long agentRunId, Long projectId, Long workspaceId, boolean withSandbox) {
        long startNanos = System.nanoTime();
        var projectLock = projectLock(projectId).readLock();
        if (!projectLock.tryLock()) {
            metrics.recordAcquire("lease_conflict", System.nanoTime() - startNanos);
            throw leaseConflict("Project workspaces are being cleaned up");
        }
        try {
            ReentrantLock workspaceLock = lock(workspaceId);
            if (!workspaceLock.tryLock()) {
                metrics.recordAcquire("lease_conflict", System.nanoTime() - startNanos);
                throw leaseConflict("Workspace is currently being initialized or released");
            }
            try {
                Long owner = leases.get(workspaceId);
                if (owner != null && !owner.equals(agentRunId)) {
                    metrics.recordAcquire("lease_conflict", System.nanoTime() - startNanos);
                    throw leaseConflict("Workspace is currently being modified by another AgentRun");
                }
                SandboxSession existing = sessions.get(workspaceId);
                if ((!withSandbox && owner != null) || existing != null) {
                    metrics.recordAcquire("reused", System.nanoTime() - startNanos);
                    return existing;
                }

                WorkspaceEntity workspace = requireWorkspace(projectId, workspaceId);
                if (owner == null) prepareDirectory(workspace);

                String storageKey = WorkspaceService.storageKey(workspace);
                SandboxAllocation sandbox = findWarmSandbox(storageKey);
                if (sandbox != null) {
                    sandboxes.renew(sandbox.getId(), null);
                    metrics.recordAcquire("reused", System.nanoTime() - startNanos);
                } else {
                    if (withSandbox) {
                        sandbox = sandboxes.create(
                            UUID.randomUUID(), agentRunId, storageKey, properties.getImageProfile());
                    }
                    metrics.recordAcquire("created", System.nanoTime() - startNanos);
                }
                SandboxSession session = null;
                if (sandbox != null) {
                    session = new SandboxSession(agentRunId, workspaceId, sandbox.getId(), storageKey);
                    sessions.put(workspaceId, session);
                }
                leases.put(workspaceId, agentRunId);
                return session;
            } catch (RuntimeException exception) {
                if (!(exception instanceof ApiException api && "WORKSPACE_WRITE_LEASE_HELD".equals(api.code()))) {
                    metrics.recordAcquire("error", System.nanoTime() - startNanos);
                }
                throw exception;
            } finally {
                workspaceLock.unlock();
            }
        } finally {
            projectLock.unlock();
        }
    }

    private SandboxAllocation findWarmSandbox(String storageKey) {
        SandboxAllocation warm = null;
        for (SandboxAllocation candidate : sandboxes.forWorkspace(storageKey)) {
            if (sandboxes.isExpired(candidate, false)
                || !properties.getImageProfile().equals(candidate.getImageProfile())
                || !sandboxes.isRunning(candidate)) {
                executions.destroySandbox(candidate.getId());
            } else if (warm == null) {
                warm = candidate;
            } else {
                executions.destroySandbox(candidate.getId());
            }
        }
        return warm;
    }

    /**
     * 返回指定 Workspace 的当前会话；不存在时抛错，供 Sandbox 工具在调用工具前断言。
     */
    public SandboxSession require(Long workspaceId) {
        SandboxSession session = sessions.get(workspaceId);
        if (session == null) {
            throw new IllegalStateException("no sandbox session for workspace " + workspaceId);
        }
        return session;
    }

    /**
     * Stops only commands recorded against the given AgentRun and waits for their worker bodies to exit.
     */
    public void stopExecutionsByAgentRun(Long agentRunId) {
        if (agentRunId != null) executions.stopAndAwaitByAgentRun(agentRunId);
    }

    /**
     * Requests cancellation for one AgentRun without blocking its caller on command completion.
     */
    public void cancelExecutionsByAgentRun(Long agentRunId) {
        if (agentRunId != null) executions.cancelByAgentRun(agentRunId);
    }

    public <T> T withSession(Long workspaceId, Function<SandboxSession, T> operation) {
        ReentrantLock workspaceLock = lock(workspaceId);
        workspaceLock.lock();
        try {
            SandboxSession session = require(workspaceId);
            Long rootRunId = SandboxExecutionContext.currentRootRunId();
            if (rootRunId != null && !rootRunId.equals(session.agentRunId())) {
                throw leaseConflict("Workspace is now held by another AgentRun");
            }
            return operation.apply(session);
        } finally {
            workspaceLock.unlock();
        }
    }

    /** Stop the root run's commands and descendants before handing the workspace to another run. */
    public void release(Long workspaceId, Long agentRunId) {
        ReentrantLock workspaceLock = lock(workspaceId);
        workspaceLock.lock();
        boolean interrupted = Thread.interrupted();
        try {
            if (!holdsWriteLease(workspaceId, agentRunId)) return;
            SandboxSession session = sessions.get(workspaceId);
            if (session != null) {
                try {
                    executions.drainSandbox(session.sandboxId());
                    sandboxes.renew(session.sandboxId(), null);
                } catch (RuntimeException exception) {
                    log.warn("sandbox drain failed sandboxId={}", session.sandboxId(), exception);
                    // Keep the write lease until scheduled cleanup reclaims the unsafe container.
                    SandboxAllocation unsafe = sandboxes.find(session.sandboxId()).orElse(null);
                    if (unsafe != null) {
                        unsafe.setStatus(SandboxAllocation.DRAIN_FAILED);
                        return;
                    }
                }
                sessions.remove(workspaceId);
            }
            leases.remove(workspaceId);
        } finally {
            workspaceLock.unlock();
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    /**
     * 返回指定工作区当前是否存在写租约。
     */
    public boolean hasWriteLease(Long workspaceId) {
        return workspaceId != null && leases.containsKey(workspaceId);
    }

    /**
     * 返回指定工作区的写租约是否仍由该 AgentRun 持有。
     */
    public boolean holdsWriteLease(Long workspaceId, Long agentRunId) {
        return workspaceId != null
            && agentRunId != null
            && agentRunId.equals(leases.get(workspaceId));
    }

    /**
     * 返回指定工作区的沙箱会话与写租约是否仍由该 AgentRun 持有。
     */
    public boolean holdsSandbox(Long workspaceId, Long agentRunId) {
        if (workspaceId == null || agentRunId == null) {
            return false;
        }
        SandboxSession session = sessions.get(workspaceId);
        return session != null
            && agentRunId.equals(session.agentRunId())
            && agentRunId.equals(leases.get(workspaceId));
    }

    public boolean reclaimExpired(UUID sandboxId) {
        SandboxAllocation candidate = sandboxes.find(sandboxId).orElse(null);
        if (candidate == null) return false;
        Long workspaceId = WorkspacePathResolver.workspaceId(candidate.getWorkspaceStorageKey());
        ReentrantLock workspaceLock = lock(workspaceId);
        workspaceLock.lock();
        try {
            SandboxAllocation current = sandboxes.find(sandboxId).orElse(null);
            if (current == null || !sandboxes.isExpired(current, hasWriteLease(workspaceId))) return false;
            discard(sandboxId);
            sessions.computeIfPresent(workspaceId, (id, session) ->
                session.sandboxId().equals(sandboxId) ? null : session);
            if (SandboxAllocation.DRAIN_FAILED.equals(current.getStatus())) leases.remove(workspaceId);
            // At maximum lifetime the root run still owns the workspace and may create a new sandbox.
            return true;
        } finally {
            workspaceLock.unlock();
        }
    }

    private void discard(UUID sandboxId) {
        try {
            executions.destroySandbox(sandboxId);
        } catch (RuntimeException exception) {
            metrics.recordReclaimed("destroy_error");
            throw exception;
        }
    }

    /**
     * Repository removal affects every worktree and the shared Git directory in the project.
     * Block new leases until the caller's filesystem and database changes are complete.
     */
    public <T> T withIdleProject(Long projectId, Supplier<T> operation) {
        var projectLock = projectLock(projectId).writeLock();
        if (!projectLock.tryLock()) throw leaseConflict("项目工作区正在使用中");
        boolean unlockAfterTransaction = false;
        try {
            List<WorkspaceEntity> workspaces = workspaceMapper.selectList(
                Wrappers.<WorkspaceEntity>lambdaQuery()
                    .eq(WorkspaceEntity::getProjectId, projectId)
                    .orderByAsc(WorkspaceEntity::getId));
            if (workspaces.stream().anyMatch(workspace -> hasWriteLease(workspace.getId()))) {
                throw leaseConflict("项目工作区正在使用中");
            }
            for (WorkspaceEntity workspace : workspaces) {
                ReentrantLock workspaceLock = lock(workspace.getId());
                workspaceLock.lock();
                try {
                    String storageKey = WorkspaceService.storageKey(workspace);
                    for (SandboxAllocation sandbox : sandboxes.forWorkspace(storageKey)) {
                        discard(sandbox.getId());
                    }
                    if (sandboxes.isWorkspaceInUse(storageKey)) {
                        throw leaseConflict("项目工作区仍有沙箱正在使用");
                    }
                } finally {
                    workspaceLock.unlock();
                }
            }
            if (TransactionSynchronizationManager.isSynchronizationActive()) {
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public void afterCompletion(int status) {
                        projectLock.unlock();
                    }
                });
                unlockAfterTransaction = true;
            }
            return operation.get();
        } finally {
            if (!unlockAfterTransaction) projectLock.unlock();
        }
    }

    @Scheduled(fixedDelayString = "${sandbox.lease-renew-interval:10s}")
    void renewActiveLeases() {
        sessions.forEach((workspaceId, session) -> {
            ReentrantLock workspaceLock = lock(workspaceId);
            if (!workspaceLock.tryLock()) return;
            try {
                if (sessions.get(workspaceId) == session) sandboxes.renew(session.sandboxId(), null);
            } catch (RuntimeException exception) {
                log.warn("sandbox lease renew failed workspaceId={}", workspaceId, exception);
            } finally {
                workspaceLock.unlock();
            }
        });
    }

    private WorkspaceEntity requireWorkspace(Long projectId, Long workspaceId) {
        WorkspaceEntity workspace = workspaceMapper.selectActiveById(workspaceId);
        if (workspace == null || !projectId.equals(workspace.getProjectId()))
            throw new IllegalArgumentException("工作区不存在");
        return workspace;
    }

    private void prepareDirectory(WorkspaceEntity workspace) {
        projectDirectories.workspace(
            workspace.getProjectId(), WorkspaceService.directoryName(workspace));
    }

    private ReentrantLock lock(Long workspaceId) {
        return workspaceLocks.computeIfAbsent(workspaceId, ignored -> new ReentrantLock());
    }

    private ReentrantReadWriteLock projectLock(Long projectId) {
        return projectLocks.computeIfAbsent(projectId, ignored -> new ReentrantReadWriteLock());
    }

    private static ApiException leaseConflict(String message) {
        return new ApiException(HttpStatus.CONFLICT, "WORKSPACE_WRITE_LEASE_HELD", message);
    }
}
