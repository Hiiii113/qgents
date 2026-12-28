package qg.qgent.harness.runtime;

import qg.qgent.harness.service.AgentRunService;
import qg.qgent.sandbox.dto.SandboxExecutionContext;
import qg.qgent.sandbox.service.SandboxSessionManager;
import qg.qgent.workspace.entity.WorkspaceEntity;
import qg.qgent.workspace.service.WorkSession;
import qg.qgent.workspace.service.WorkspaceService;

import java.util.function.Consumer;

/**
 * 一次 Agent 对话的工作区会话：当前选择由单个对话独占，写租约与沙箱由根运行持有、跨子 Agent 复用。
 * <p>
 * 新运行自动沿用会话已有的工作区，首次需要代码环境时才创建；运行取消时不再新建环境。
 */
final class WorkspaceSession implements WorkSession {
    private final WorkContext work;
    private final ChildRuns.Execution execution;
    private final WorkspaceService workspaces;
    private final SandboxSessionManager sessions;
    private final AgentRunService runs;
    private final Consumer<WorkspaceEntity> onWorkspaceChanged;
    private Long workspaceId;

    WorkspaceSession(
        WorkContext work,
        ChildRuns.Execution execution,
        WorkspaceService workspaces,
        SandboxSessionManager sessions,
        AgentRunService runs) {
        this(work, execution, workspaces, sessions, runs, ignored -> {});
    }

    WorkspaceSession(
        WorkContext work,
        ChildRuns.Execution execution,
        WorkspaceService workspaces,
        SandboxSessionManager sessions,
        AgentRunService runs,
        Consumer<WorkspaceEntity> onWorkspaceChanged) {
        this.work = work;
        this.execution = execution;
        this.workspaces = workspaces;
        this.sessions = sessions;
        this.runs = runs;
        this.onWorkspaceChanged = onWorkspaceChanged;
        this.workspaceId =
            execution.initialWorkspaceId != null
                ? execution.initialWorkspaceId
                : workspaces.findByTopic(work.projectId, work.topicId).map(WorkspaceEntity::getId).orElse(null);
    }

    @Override
    public synchronized Long workspaceId() {
        if (workspaceId == null) {
            workspaceId =
                workspaces
                    .findByTopic(work.projectId, work.topicId)
                    .map(WorkspaceEntity::getId)
                    .orElse(null);
        }
        return workspaceId;
    }

    @Override
    public Long readableWorkspaceId() {
        Long current = workspaceId();
        if (current == null) {
            return null;
        }
        WorkspaceEntity workspace = workspaces.require(work.projectId, current);
        onWorkspaceChanged.accept(workspace);
        return current;
    }

    @Override
    public Long ensure() {
        return prepare(null, true);
    }

    @Override
    public Long ensure(Long requestedWorkspaceId) {
        return prepare(requestedWorkspaceId, true);
    }

    @Override
    public Long ensureLease() {
        return prepare(null, false);
    }

    private Long prepare(Long requestedWorkspaceId, boolean withSandbox) {
        synchronized (work.environmentLock) {
            if (work.isCancelled() || execution.isStopRequested()) {
                throw new IllegalStateException("Agent 运行已取消");
            }
            Long selectedWorkspaceId = workspaceId();
            boolean selectsWorkspace =
                requestedWorkspaceId == null
                    || requestedWorkspaceId.equals(selectedWorkspaceId);
            Long effectiveWorkspaceId =
                requestedWorkspaceId == null ? selectedWorkspaceId : requestedWorkspaceId;
            if (effectiveWorkspaceId == null) {
                effectiveWorkspaceId =
                    workspaces.ensureForTopic(work.projectId, work.topicId).getId();
                bindConversation(effectiveWorkspaceId);
            }
            WorkspaceEntity workspace = workspaces.require(work.projectId, effectiveWorkspaceId);
            if (selectsWorkspace) {
                if (!effectiveWorkspaceId.equals(execution.run.getWorkspaceId())) {
                    runs.updateWorkspace(execution.run.getId(), effectiveWorkspaceId);
                    execution.run.setWorkspaceId(effectiveWorkspaceId);
                }
            }
            Long targetWorkspaceId = effectiveWorkspaceId;
            if (withSandbox) {
                // 清理任务可能已回收容器并清掉会话与租约，执行容器操作前确认当前运行仍持有沙箱，缺失时重取。
                // 失败时不从 openedWorkspaces 移除：本运行可能仍持有原租约，收尾时仍须释放。
                if (!work.openedWorkspaces.contains(targetWorkspaceId)
                    || !work.openedSandboxes.contains(targetWorkspaceId)
                    || !sessions.holdsSandbox(targetWorkspaceId, work.rootRunId)) {
                    sessions.acquire(work.rootRunId, work.projectId, targetWorkspaceId);
                }
                work.openedWorkspaces.add(targetWorkspaceId);
                work.openedSandboxes.add(targetWorkspaceId);
                SandboxExecutionContext.bindRootRun(work.rootRunId);
            } else {
                // 清理任务可能已回收容器并清掉租约，写前确认当前运行仍持有租约，缺失时重取。
                // 失败时不从 openedWorkspaces 移除：本运行可能仍持有原租约，收尾时仍须释放。
                if (!work.openedWorkspaces.contains(targetWorkspaceId)
                    || !sessions.holdsWriteLease(targetWorkspaceId, work.rootRunId)) {
                    sessions.acquireLease(work.rootRunId, work.projectId, targetWorkspaceId);
                }
                work.openedWorkspaces.add(targetWorkspaceId);
            }
            if (selectsWorkspace) {
                onWorkspaceChanged.accept(workspace);
            }
            return effectiveWorkspaceId;
        }
    }

    @Override
    public void select(Long workspaceId) {
        WorkspaceEntity workspace = workspaces.require(work.projectId, workspaceId);
        synchronized (this) {
            this.workspaceId = workspaceId;
        }
        runs.updateWorkspace(execution.run.getId(), workspaceId);
        execution.run.setWorkspaceId(workspaceId);
        onWorkspaceChanged.accept(workspace);
    }

    private synchronized void bindConversation(Long workspaceId) {
        if (this.workspaceId == null) {
            this.workspaceId = workspaceId;
        }
    }
}
