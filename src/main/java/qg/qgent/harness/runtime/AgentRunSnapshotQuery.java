package qg.qgent.harness.runtime;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;
import qg.qgent.agent.entity.AgentEntity;
import qg.qgent.agent.mapper.AgentMapper;
import qg.qgent.chat.service.TopicService;
import qg.qgent.harness.dto.AgentPlanResponse;
import qg.qgent.harness.dto.AgentRunSnapshot;
import qg.qgent.harness.dto.ExecutionStep;
import qg.qgent.harness.dto.ExecutionStepStatus;
import qg.qgent.harness.dto.PlanStep;
import qg.qgent.harness.dto.PlanStepStatus;
import qg.qgent.harness.dto.RunWorkspace;
import qg.qgent.harness.entity.AgentRunEntity;
import qg.qgent.harness.entity.AgentRunToolEntity;
import qg.qgent.harness.entity.RunStatus;
import qg.qgent.harness.mapper.AgentRunMapper;
import qg.qgent.harness.mapper.AgentRunToolMapper;
import qg.qgent.harness.service.AgentPlanService;
import qg.qgent.harness.service.AgentRunService;
import qg.qgent.project.service.ProjectAccessService;
import qg.qgent.workspace.entity.WorkspaceEntity;
import qg.qgent.workspace.mapper.WorkspaceMapper;

final class AgentRunSnapshotQuery {
    private final AgentRunMapper runs;
    private final AgentRunToolMapper toolRuns;
    private final TopicService topics;
    private final AgentMapper agents;
    private final WorkspaceMapper workspaces;
    private final ProjectAccessService access;
    private final AgentPlanService plans;

    AgentRunSnapshotQuery(
        AgentRunMapper runs,
        AgentRunToolMapper toolRuns,
        TopicService topics,
        AgentMapper agents,
        WorkspaceMapper workspaces,
        ProjectAccessService access,
        AgentPlanService plans) {
        this.runs = runs;
        this.toolRuns = toolRuns;
        this.topics = topics;
        this.agents = agents;
        this.workspaces = workspaces;
        this.access = access;
        this.plans = plans;
    }

    /**
     * 会话（Topic 或私聊）内最近的根运行快照，用于刷新、断线恢复与面板打开。
     */
    List<AgentRunSnapshot> recentRuns(
        Long projectId, Long topicId, Long userId, int limit, boolean activeOnly,
        Function<Long, LiveSnapshot> liveSnapshot) {
        topics.requireTopicMember(projectId, topicId, userId);
        List<AgentRunEntity> roots = runs.selectRecentRoots(projectId, topicId, activeOnly, limit);
        if (roots.isEmpty()) {
            return List.of();
        }
        boolean isAdmin = access.isProjectAdmin(projectId, userId);
        Map<Long, AgentEntity> agentsById = loadAgents(roots);
        Map<Long, LiveSnapshot> liveById = new HashMap<>();
        for (AgentRunEntity root : roots) {
            LiveSnapshot state = liveSnapshot.apply(root.getId());
            if (state != null) liveById.put(root.getId(), state);
        }
        DbActiveContext dbContext = loadDbActiveContext(roots, liveById.keySet());
        return roots.stream()
            .map(root -> snapshot(
                root, userId, isAdmin, agentsById.get(root.getAgentId()), liveById.get(root.getId()), dbContext))
            .toList();
    }

    private AgentRunSnapshot snapshot(
        AgentRunEntity run,
        Long userId,
        boolean isAdmin,
        AgentEntity agent,
        LiveSnapshot state,
        DbActiveContext dbContext) {
        RunStatus status = run.getStatus();
        int round = 0;
        long revision = 0L;
        PlanAdoption adoption = PlanAdoption.NONE;
        RunWorkspace workspace = null;
        List<ExecutionStep> steps = List.of();
        long promptTokens = orZero(run.getPromptTokens());
        long cachedTokens = orZero(run.getCachedTokens());

        if (state != null) {
            round = state.round();
            revision = state.revision();
            if (status == RunStatus.RUNNING && state.status() == RunStatus.CANCELLING) {
                status = state.status();
            }
            if (isActive(status)) {
                adoption = state.planAdoption();
                workspace = state.workspace();
                steps = state.steps();
                promptTokens = state.promptTokens();
                cachedTokens = state.cachedTokens();
            }
        } else if (isActive(status)) {
            steps = dbContext.stepsFor(run);
            workspace = dbContext.workspaceFor(run);
            adoption = dbContext.planAdoptionFor(run, plans);
        }

        double hitRate = promptTokens > 0 ? (double) cachedTokens / promptTokens : 0.0;
        boolean canCancel = AgentRunService.canCancel(run, userId, isAdmin);
        return new AgentRunSnapshot(
            run.getId().toString(),
            null,
            run.getId().toString(),
            id(run.getProjectId()),
            id(run.getTopicId()),
            id(run.getAgentId()),
            agentName(agent, run.getAgentId()),
            agentAvatar(agent),
            id(run.getTriggerMessageId()),
            id(run.getCreatedBy()),
            canCancel,
            status.name(),
            run.getFailureCode() == null ? null : run.getFailureCode().name(),
            round,
            rounds(run),
            promptTokens,
            cachedTokens,
            hitRate,
            revision,
            activity(status, steps),
            adoption.adopted(),
            adoption.currentStep(),
            adoption.completedCount(),
            adoption.totalCount(),
            workspace,
            steps,
            run.getResult(),
            iso(run.getCreatedAt()),
            iso(run.getFinishedAt()));
    }

    private DbActiveContext loadDbActiveContext(List<AgentRunEntity> roots, Set<Long> liveIds) {
        List<AgentRunEntity> activeDbRoots =
            roots.stream()
                .filter(r -> isActive(r.getStatus()) && !liveIds.contains(r.getId()))
                .toList();
        if (activeDbRoots.isEmpty()) {
            return DbActiveContext.EMPTY;
        }
        List<Long> rootIds = activeDbRoots.stream().map(AgentRunEntity::getId).toList();
        List<AgentRunEntity> children = runs.selectChildrenByParentIds(rootIds);
        Map<Long, List<AgentRunEntity>> childrenByRoot = new HashMap<>();
        Map<Long, AgentRunEntity> runById = new HashMap<>();
        for (AgentRunEntity root : activeDbRoots) {
            runById.put(root.getId(), root);
        }
        for (AgentRunEntity child : children) {
            runById.put(child.getId(), child);
            childrenByRoot.computeIfAbsent(child.getParentRunId(), ignored -> new ArrayList<>()).add(child);
        }
        List<Long> allRunIds = new ArrayList<>(runById.keySet());
        List<AgentRunToolEntity> toolRows = toolRuns.byRunIds(allRunIds);
        Map<Long, List<AgentRunToolEntity>> toolsByRoot = new HashMap<>();
        for (AgentRunToolEntity row : toolRows) {
            AgentRunEntity owner = runById.get(row.getRunId());
            if (owner == null) {
                continue;
            }
            Long rootId = owner.getParentRunId() == null ? owner.getId() : owner.getParentRunId();
            toolsByRoot.computeIfAbsent(rootId, ignored -> new ArrayList<>()).add(row);
        }
        Set<Long> workspaceIds = new HashSet<>();
        for (AgentRunEntity run : runById.values()) {
            if (run.getWorkspaceId() != null) {
                workspaceIds.add(run.getWorkspaceId());
            }
        }
        Map<Long, WorkspaceEntity> workspacesById = Map.of();
        if (!workspaceIds.isEmpty()) {
            workspacesById = workspaces.selectBatchIds(workspaceIds).stream()
                .collect(Collectors.toMap(WorkspaceEntity::getId, Function.identity()));
        }
        return new DbActiveContext(runById, childrenByRoot, toolsByRoot, workspacesById);
    }

    private Map<Long, AgentEntity> loadAgents(List<AgentRunEntity> roots) {
        Set<Long> ids = roots.stream().map(AgentRunEntity::getAgentId).filter(Objects::nonNull).collect(Collectors.toSet());
        if (ids.isEmpty()) {
            return Map.of();
        }
        return agents.selectBatchIds(ids).stream()
            .collect(Collectors.toMap(AgentEntity::getId, Function.identity()));
    }

    RunWorkspace resolveWorkspace(Long workspaceId) {
        if (workspaceId == null) {
            return null;
        }
        return RunWorkspace.of(workspaces.selectById(workspaceId));
    }

    static String activity(RunStatus status, List<ExecutionStep> steps) {
        if (status == RunStatus.CANCELLING) {
            return "正在停止…";
        }
        if (status != RunStatus.RUNNING) {
            return null;
        }
        String latestRunning = null;
        for (ExecutionStep step : steps) {
            if (step.status() == ExecutionStepStatus.RUNNING) {
                latestRunning = step.summary();
            }
        }
        return latestRunning != null ? latestRunning : "正在工作";
    }

    static boolean isActive(RunStatus status) {
        return status == RunStatus.RUNNING || status == RunStatus.CANCELLING;
    }

    static String stepId(Long runId, String toolCallId) {
        return runId + ":" + toolCallId;
    }

    static String agentName(AgentEntity agent, Long agentId) {
        if (agent != null && agent.getName() != null && !agent.getName().isBlank()) {
            return agent.getName();
        }
        return agentId == null ? "Agent" : "Agent " + agentId;
    }

    static String agentAvatar(AgentEntity agent) {
        return agent == null ? null : agent.getAvatarUrl();
    }

    static int rounds(AgentRunEntity run) {
        return run.getRounds() == null ? 0 : run.getRounds();
    }

    static long orZero(Long value) {
        return value == null ? 0L : value;
    }

    static double cacheHitRate(AgentRunEntity run) {
        long prompt = orZero(run.getPromptTokens());
        long cached = orZero(run.getCachedTokens());
        return prompt > 0 ? (double) cached / prompt : 0.0;
    }

    static String id(Long value) {
        return value == null ? null : value.toString();
    }

    static String iso(LocalDateTime value) {
        return value == null ? null : value.toInstant(ZoneOffset.UTC).toString();
    }

    record LiveSnapshot(
        RunStatus status,
        int round,
        long revision,
        PlanAdoption planAdoption,
        RunWorkspace workspace,
        List<ExecutionStep> steps,
        long promptTokens,
        long cachedTokens) {}

    record PlanAdoption(
        boolean adopted, String currentStep, int completedCount, int totalCount) {
        static final PlanAdoption NONE = new PlanAdoption(false, null, 0, 0);

        static PlanAdoption of(AgentPlanResponse plan) {
            if (plan.steps().isEmpty()) return NONE;
            String currentStep = plan.steps().stream()
                .filter(s -> s.status() == PlanStepStatus.IN_PROGRESS)
                .map(PlanStep::content)
                .findFirst()
                .orElse(null);
            return new PlanAdoption(true, currentStep, plan.completedCount(), plan.totalCount());
        }
    }

    private static final class DbActiveContext {
        private static final DbActiveContext EMPTY =
            new DbActiveContext(Map.of(), Map.of(), Map.of(), Map.of());

        private final Map<Long, AgentRunEntity> runById;
        private final Map<Long, List<AgentRunEntity>> childrenByRoot;
        private final Map<Long, List<AgentRunToolEntity>> toolsByRoot;
        private final Map<Long, WorkspaceEntity> workspacesById;

        DbActiveContext(
            Map<Long, AgentRunEntity> runById,
            Map<Long, List<AgentRunEntity>> childrenByRoot,
            Map<Long, List<AgentRunToolEntity>> toolsByRoot,
            Map<Long, WorkspaceEntity> workspacesById) {
            this.runById = runById;
            this.childrenByRoot = childrenByRoot;
            this.toolsByRoot = toolsByRoot;
            this.workspacesById = workspacesById;
        }

        List<ExecutionStep> stepsFor(AgentRunEntity root) {
            List<AgentRunToolEntity> rows = toolsByRoot.get(root.getId());
            if (rows == null || rows.isEmpty()) {
                return List.of();
            }
            List<ExecutionStep> steps = new ArrayList<>(rows.size());
            int seq = 1;
            for (AgentRunToolEntity row : rows) {
                AgentRunEntity owner = runById.getOrDefault(row.getRunId(), root);
                ExecutionStepStatus stepStatus = ToolStepSummary.stepStatus(row.getState(), owner.getStatus());
                steps.add(
                    new ExecutionStep(
                        stepId(row.getRunId(), row.getToolCallId()),
                        seq++,
                        ToolStepSummary.summary(row.getTool(), row.getInput(), stepStatus),
                        stepStatus,
                        !root.getId().equals(row.getRunId()),
                        iso(row.getStartedAt()),
                        iso(row.getFinishedAt())));
            }
            return steps;
        }

        RunWorkspace workspaceFor(AgentRunEntity root) {
            Long workspaceId = root.getWorkspaceId();
            if (workspaceId == null) {
                List<AgentRunEntity> children = childrenByRoot.getOrDefault(root.getId(), List.of());
                for (int i = children.size() - 1; i >= 0; i--) {
                    if (children.get(i).getWorkspaceId() != null) {
                        workspaceId = children.get(i).getWorkspaceId();
                        break;
                    }
                }
            }
            if (workspaceId == null) {
                return null;
            }
            WorkspaceEntity entity = workspacesById.get(workspaceId);
            if (entity != null) {
                return RunWorkspace.of(entity);
            }
            return new RunWorkspace(workspaceId.toString(), "工作区 #" + workspaceId);
        }

        PlanAdoption planAdoptionFor(AgentRunEntity root, AgentPlanService planService) {
            List<AgentRunToolEntity> rows = toolsByRoot.get(root.getId());
            boolean updatedInRun =
                rows != null
                    && rows.stream()
                        .anyMatch(
                            r ->
                                root.getId().equals(r.getRunId())
                                    && "update_plan".equals(r.getTool())
                                    && "ok".equalsIgnoreCase(r.getState()));
            if (!updatedInRun) {
                return PlanAdoption.NONE;
            }
            return PlanAdoption.of(
                planService.currentPlan(root.getProjectId(), root.getTopicId(), root.getAgentId()));
        }
    }
}
