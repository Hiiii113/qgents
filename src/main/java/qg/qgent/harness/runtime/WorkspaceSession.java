package qg.qgent.harness.runtime;

import qg.qgent.harness.service.AgentRunService;
import qg.qgent.sandbox.service.SandboxSessionManager;
import qg.qgent.workspace.entity.WorkspaceEntity;
import qg.qgent.workspace.service.WorkSession;
import qg.qgent.workspace.service.WorkspaceService;

import java.util.function.Consumer;

/**
 * 一次 Agent 对话的工作区会话：当前选择由单个对话独占，沙箱会话由根运行持有、跨子 Agent 复用。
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
        return workspaceId;
    }

    @Override
    public Long ensure() {
        return ensure(null);
    }

    @Override
    public Long ensure(Long requestedWorkspaceId) {
        synchronized (work.environmentLock) {
            if (work.isCancelled() || execution.isStopRequested()) {
                throw new IllegalStateException("Agent 运行已取消");
            }
            Long effectiveWorkspaceId = requestedWorkspaceId;
            if (effectiveWorkspaceId == null) {
                effectiveWorkspaceId = workspaceId();
            }
            if (effectiveWorkspaceId == null) {
                effectiveWorkspaceId =
                    workspaces.ensureForTopic(work.projectId, work.topicId).getId();
                bindConversation(effectiveWorkspaceId);
            }
            WorkspaceEntity workspace = workspaces.require(work.projectId, effectiveWorkspaceId);
            if (!effectiveWorkspaceId.equals(execution.run.getWorkspaceId())) {
                execution.run.setWorkspaceId(effectiveWorkspaceId);
                runs.save(execution.run);
            }
            if (work.openedWorkspaces.add(effectiveWorkspaceId)) {
                try {
                    sessions.acquire(work.rootRunId, work.projectId, effectiveWorkspaceId);
                } catch (RuntimeException exception) {
                    work.openedWorkspaces.remove(effectiveWorkspaceId);
                    throw exception;
                }
            }
            onWorkspaceChanged.accept(workspace);
            return effectiveWorkspaceId;
        }
    }

    @Override
    public void select(Long workspaceId) {
        WorkspaceEntity workspace = workspaces.require(work.projectId, workspaceId);
        synchronized (this) {
            this.workspaceId = workspaceId;
        }
        execution.run.setWorkspaceId(workspaceId);
        runs.save(execution.run);
        onWorkspaceChanged.accept(workspace);
    }

    private synchronized void bindConversation(Long workspaceId) {
        if (this.workspaceId == null) {
            this.workspaceId = workspaceId;
        }
    }
}
