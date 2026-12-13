package qg.qgent.harness.runtime;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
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
import qg.qgent.project.service.ProjectAccessService;
import qg.qgent.realtime.service.RealtimeHub;
import qg.qgent.realtime.websocket.RealtimeFrame;
import qg.qgent.workspace.entity.WorkspaceEntity;
import qg.qgent.workspace.mapper.WorkspaceMapper;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 一次 Agent 根运行的可展示进度与实时事件出口。
 * <p>
 * 过渡正文不进入聊天消息流（不再发送 agent-run.delta）；工具明细写入 {@code agent_run_tools}，
 * 面向前端仅广播简短可读的执行步骤摘要、实际工作区与本轮计划采用状态。子 Agent 不另占工作条，
 * 其工具执行步骤聚合到所属根运行。
 */
@Service
public class AgentStreamService {
    private static final Logger log = LoggerFactory.getLogger(AgentStreamService.class);

    // Topic 成员推送目标缓存：每条事件都查库会成为热点，短暂缓存足以覆盖成员变动。
    private static final long MEMBER_CACHE_MS = 10_000;
    private static final int TOOL_NAME_LIMIT = 64;
    private static final int ERROR_CODE_LIMIT = 64;
    // 工具入参与结果只保留前 2000 字，截断时末尾加省略号。
    private static final int TOOL_TEXT_LIMIT = 2000;

    private final AgentRunMapper runs;
    private final AgentRunToolMapper toolRuns;
    private final TopicService groups;
    private final RealtimeHub realtime;
    private final AgentMapper agents;
    private final WorkspaceMapper workspaces;
    private final ProjectAccessService access;
    private final AgentPlanService plans;
    private final Map<Long, LiveRun> live = new ConcurrentHashMap<>();
    private final Map<Long, TopicMembers> groupMembers = new ConcurrentHashMap<>();

    public AgentStreamService(
        AgentRunMapper runs,
        AgentRunToolMapper toolRuns,
        TopicService groups,
        RealtimeHub realtime) {
        this(runs, toolRuns, groups, realtime, null, null, null, null);
    }

    @Autowired
    public AgentStreamService(
        AgentRunMapper runs,
        AgentRunToolMapper toolRuns,
        TopicService groups,
        RealtimeHub realtime,
        AgentMapper agents,
        WorkspaceMapper workspaces,
        ProjectAccessService access,
        AgentPlanService plans) {
        this.runs = runs;
        this.toolRuns = toolRuns;
        this.groups = groups;
        this.realtime = realtime;
        this.agents = agents;
        this.workspaces = workspaces;
        this.access = access;
        this.plans = plans;
    }

    /**
     * 注册运行的实时状态；根运行广播开始事件，子运行将其工具步骤聚合到所属根运行。
     */
    public RunStreamSink sink(AgentRunEntity run) {
        if (run.getParentRunId() != null) {
            return new ChildSink(run);
        }
        AgentEntity agent = agents == null ? null : agents.selectById(run.getAgentId());
        RunWorkspace initialWorkspace = resolveWorkspace(run.getWorkspaceId());
        LiveRun state =
            live.computeIfAbsent(
                run.getId(),
                ignored -> new LiveRun(run, agentName(agent, run.getAgentId()), agentAvatar(agent), initialWorkspace));
        beginRound(state);
        return new RootSink(state, true);
    }

    /**
     * 通知根运行实际使用或切换了工作区；未使用工作区时不调用。
     */
    public void workspaceChanged(Long rootRunId, WorkspaceEntity workspace) {
        if (rootRunId == null || workspace == null) {
            return;
        }
        LiveRun state = live.get(rootRunId);
        if (state == null) {
            return;
        }
        RunWorkspace next = RunWorkspace.of(workspace);
        boolean changed;
        synchronized (state) {
            if (state.closed || Objects.equals(state.workspace, next)) {
                return;
            }
            state.workspace = next;
            long revision = state.revision.incrementAndGet();
            emit(state, "agent-run.updated", updatedPayload(state, state.status, revision));
            changed = true;
        }
        if (changed) {
            drainFrames(state);
        }
    }

    /**
     * 通知根运行本轮已通过 update_plan 采用、更新或清空计划。
     */
    public void planUpdated(Long rootRunId, AgentPlanResponse plan) {
        if (rootRunId == null) {
            return;
        }
        LiveRun state = live.get(rootRunId);
        if (state == null) {
            return;
        }
        synchronized (state) {
            if (state.closed) {
                return;
            }
            applyPlan(state, plan);
            long revision = state.revision.incrementAndGet();
            emit(state, "agent-run.updated", updatedPayload(state, state.status, revision));
        }
        drainFrames(state);
    }

    /**
     * 发布已持久化的状态变化（仅根运行），取消请求也能立即更新在线客户端。
     */
    public void statusChanged(Long runId, RunStatus status) {
        LiveRun state = live.get(runId);
        if (state == null) {
            return;
        }
        synchronized (state) {
            if (state.closed || state.status == status) {
                return;
            }
            state.status = status;
            long revision = state.revision.incrementAndGet();
            emit(state, "agent-run.updated", updatedPayload(state, status, revision));
        }
        drainFrames(state);
    }

    public List<AgentRunSnapshot> recentRuns(Long projectId, Long topicId, Long userId, int limit) {
        return recentRuns(projectId, topicId, userId, limit, false);
    }

    /**
     * 会话（Topic 或私聊）内最近的根运行快照，用于刷新、断线恢复与面板打开。
     */
    public List<AgentRunSnapshot> recentRuns(
        Long projectId, Long topicId, Long userId, int limit, boolean activeOnly) {
        groups.requireTopicMember(projectId, topicId, userId);
        List<AgentRunEntity> roots = runs.selectRecentRoots(projectId, topicId, activeOnly, limit);
        if (roots == null || roots.isEmpty()) {
            return List.of();
        }
        boolean isAdmin = access != null && access.isProjectAdmin(projectId, userId);
        Map<Long, AgentEntity> agentsById = loadAgents(roots);
        DbActiveContext dbContext = loadDbActiveContext(roots);
        return roots.stream()
            .map(root -> snapshot(root, userId, isAdmin, agentsById.get(root.getAgentId()), dbContext))
            .toList();
    }

    private void beginRound(LiveRun state) {
        synchronized (state) {
            if (state.closed) {
                return;
            }
            state.round = state.roundCounter.incrementAndGet();
            long revision = state.revision.incrementAndGet();
            emit(state, "agent-run.updated", updatedPayload(state, state.status, revision));
        }
        drainFrames(state);
    }

    private void onStepStarted(
        LiveRun state,
        Long stepRunId,
        String toolCallId,
        String toolName,
        String rawInput,
        boolean fromSubagent,
        LocalDateTime startedAt) {
        String stepId = stepId(stepRunId, toolCallId);
        String summary = ToolStepSummary.summary(toolName, rawInput);
        String startedIso = iso(startedAt);
        synchronized (state) {
            if (state.closed) {
                return;
            }
            MutableStep existing = state.steps.get(stepId);
            if (existing != null && existing.status.isTerminal()) {
                return;
            }
            if (existing == null) {
                state.steps.put(
                    stepId,
                    new MutableStep(
                        stepId,
                        stepRunId,
                        state.nextStepSequence++,
                        summary,
                        ExecutionStepStatus.RUNNING,
                        fromSubagent,
                        startedIso,
                        null));
            }
            long revision = state.revision.incrementAndGet();
            emit(state, "agent-run.updated", updatedPayload(state, state.status, revision));
        }
        drainFrames(state);
    }

    private void onStepFinished(
        LiveRun state,
        Long stepRunId,
        String toolCallId,
        String toolState,
        LocalDateTime finishedAt) {
        String stepId = stepId(stepRunId, toolCallId);
        ExecutionStepStatus nextStatus = ToolStepSummary.fromToolState(toolState);
        String finishedIso = iso(finishedAt);
        synchronized (state) {
            if (state.closed) {
                return;
            }
            MutableStep step = state.steps.get(stepId);
            if (step == null || step.status.isTerminal()) {
                return;
            }
            step.status = nextStatus;
            step.finishedAt = finishedIso;
            long revision = state.revision.incrementAndGet();
            emit(state, "agent-run.updated", updatedPayload(state, state.status, revision));
        }
        drainFrames(state);
    }

    private void settleChildRunningSteps(LiveRun state, Long childRunId, RunStatus childStatus) {
        ExecutionStepStatus fallback =
            childStatus == RunStatus.CANCELLED
                ? ExecutionStepStatus.CANCELLED
                : ExecutionStepStatus.UNKNOWN;
        String finishedIso = iso(LocalDateTime.now(ZoneOffset.UTC));
        boolean changed = false;
        synchronized (state) {
            if (state.closed) {
                return;
            }
            for (MutableStep step : state.steps.values()) {
                if (childRunId.equals(step.runId) && !step.status.isTerminal()) {
                    step.status = fallback;
                    step.finishedAt = finishedIso;
                    changed = true;
                }
            }
            if (changed) {
                long revision = state.revision.incrementAndGet();
                emit(state, "agent-run.updated", updatedPayload(state, state.status, revision));
            }
        }
        if (changed) {
            drainFrames(state);
        }
    }

    private void applyPlan(LiveRun state, AgentPlanResponse plan) {
        if (plan == null || plan.steps() == null || plan.steps().isEmpty()) {
            state.planAdopted = false;
            state.currentPlanStep = null;
            state.planCompletedCount = 0;
            state.planTotalCount = 0;
            return;
        }
        state.planAdopted = true;
        state.currentPlanStep =
            plan.steps().stream()
                .filter(s -> s.status() == PlanStepStatus.IN_PROGRESS)
                .map(PlanStep::content)
                .findFirst()
                .orElse(null);
        state.planCompletedCount = plan.completedCount();
        state.planTotalCount = plan.totalCount();
    }

    private Map<String, Object> updatedPayload(LiveRun state, RunStatus status, long revision) {
        boolean active = isActive(status);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("runId", state.run.getId().toString());
        payload.put("parentRunId", null);
        payload.put("rootRunId", state.run.getId().toString());
        payload.put("projectId", state.run.getProjectId().toString());
        payload.put("topicId", state.run.getTopicId().toString());
        payload.put("agentId", state.run.getAgentId().toString());
        payload.put("agentName", state.agentName);
        payload.put("agentAvatarUrl", state.agentAvatarUrl);
        payload.put("triggerMessageId", id(state.run.getTriggerMessageId()));
        payload.put("createdBy", id(state.run.getCreatedBy()));
        payload.put("status", status.name());
        payload.put(
            "failureCode",
            state.run.getFailureCode() == null ? null : state.run.getFailureCode().name());
        payload.put("round", state.round);
        payload.put("rounds", rounds(state.run));
        payload.put("promptTokens", orZero(state.run.getPromptTokens()));
        payload.put("cachedTokens", orZero(state.run.getCachedTokens()));
        payload.put("cacheHitRate", cacheHitRate(state.run));
        payload.put("revision", revision);
        payload.put("activity", active ? liveActivity(state, status) : null);
        payload.put("planAdopted", active && state.planAdopted);
        payload.put("currentPlanStep", active && state.planAdopted ? state.currentPlanStep : null);
        payload.put("planCompletedCount", active && state.planAdopted ? state.planCompletedCount : 0);
        payload.put("planTotalCount", active && state.planAdopted ? state.planTotalCount : 0);
        payload.put("workspace", active ? workspaceMap(state.workspace) : null);
        payload.put("steps", active ? stepMaps(snapshotSteps(state)) : List.of());
        payload.put("result", state.run.getResult());
        payload.put("createdAt", iso(state.run.getCreatedAt()));
        payload.put("finishedAt", iso(state.run.getFinishedAt()));
        return payload;
    }

    private AgentRunSnapshot snapshot(
        AgentRunEntity run,
        Long userId,
        boolean isAdmin,
        AgentEntity agent,
        DbActiveContext dbContext) {
        LiveRun state = live.get(run.getId());
        RunStatus status = run.getStatus();
        int round = 0;
        long revision = 0L;
        String agentName = agentName(agent, run.getAgentId());
        String agentAvatarUrl = agentAvatar(agent);
        String activity = null;
        boolean planAdopted = false;
        String currentPlanStep = null;
        int planCompletedCount = 0;
        int planTotalCount = 0;
        RunWorkspace workspace = null;
        List<ExecutionStep> steps = List.of();

        if (state != null) {
            synchronized (state) {
                round = state.round;
                revision = state.revision.get();
                if (status == RunStatus.RUNNING && state.status == RunStatus.CANCELLING) {
                    status = state.status;
                }
                if (isActive(status)) {
                    activity = liveActivity(state, status);
                    planAdopted = state.planAdopted;
                    currentPlanStep = planAdopted ? state.currentPlanStep : null;
                    planCompletedCount = planAdopted ? state.planCompletedCount : 0;
                    planTotalCount = planAdopted ? state.planTotalCount : 0;
                    workspace = state.workspace;
                    steps = snapshotSteps(state);
                }
            }
        } else if (isActive(status)) {
            steps = dbContext.stepsFor(run);
            activity = dbActivity(status, steps);
            workspace = dbContext.workspaceFor(run);
            PlanAdoption adoption = dbContext.planAdoptionFor(run, plans);
            planAdopted = adoption.adopted();
            currentPlanStep = adoption.currentStep();
            planCompletedCount = adoption.completedCount();
            planTotalCount = adoption.totalCount();
        }

        boolean canCancel = isAdmin || (userId != null && userId.equals(run.getCreatedBy()));
        return new AgentRunSnapshot(
            run.getId().toString(),
            null,
            run.getId().toString(),
            id(run.getProjectId()),
            id(run.getTopicId()),
            id(run.getAgentId()),
            agentName,
            agentAvatarUrl,
            id(run.getTriggerMessageId()),
            id(run.getCreatedBy()),
            canCancel,
            status.name(),
            run.getFailureCode() == null ? null : run.getFailureCode().name(),
            round,
            rounds(run),
            orZero(run.getPromptTokens()),
            orZero(run.getCachedTokens()),
            cacheHitRate(run),
            revision,
            activity,
            planAdopted,
            currentPlanStep,
            planCompletedCount,
            planTotalCount,
            workspace,
            steps,
            run.getResult(),
            iso(run.getCreatedAt()),
            iso(run.getFinishedAt()));
    }

    private DbActiveContext loadDbActiveContext(List<AgentRunEntity> roots) {
        List<AgentRunEntity> activeDbRoots =
            roots.stream()
                .filter(r -> isActive(r.getStatus()) && !live.containsKey(r.getId()))
                .toList();
        if (activeDbRoots.isEmpty()) {
            return DbActiveContext.EMPTY;
        }
        List<Long> rootIds = activeDbRoots.stream().map(AgentRunEntity::getId).toList();
        List<AgentRunEntity> children = runs.selectChildrenByParentIds(rootIds);
        if (children == null) {
            children = List.of();
        }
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
        List<AgentRunToolEntity> toolRows = allRunIds.isEmpty() ? List.of() : toolRuns.byRunIds(allRunIds);
        if (toolRows == null) {
            toolRows = List.of();
        }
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
        if (!workspaceIds.isEmpty() && workspaces != null) {
            List<WorkspaceEntity> loaded = workspaces.selectBatchIds(workspaceIds);
            if (loaded != null) {
                workspacesById =
                    loaded.stream().collect(Collectors.toMap(WorkspaceEntity::getId, Function.identity()));
            }
        }
        return new DbActiveContext(runById, childrenByRoot, toolsByRoot, workspacesById);
    }

    private Map<Long, AgentEntity> loadAgents(List<AgentRunEntity> roots) {
        if (agents == null || roots.isEmpty()) {
            return Map.of();
        }
        Set<Long> ids = roots.stream().map(AgentRunEntity::getAgentId).filter(Objects::nonNull).collect(Collectors.toSet());
        if (ids.isEmpty()) {
            return Map.of();
        }
        List<AgentEntity> found = agents.selectBatchIds(ids);
        if (found == null) {
            return Map.of();
        }
        return found.stream().collect(Collectors.toMap(AgentEntity::getId, Function.identity()));
    }

    private RunWorkspace resolveWorkspace(Long workspaceId) {
        if (workspaceId == null || workspaces == null) {
            return null;
        }
        return RunWorkspace.of(workspaces.selectById(workspaceId));
    }

    private void emit(LiveRun state, String type, Map<String, Object> payload) {
        state.pendingFrames.add(new PendingFrame(type, payload));
    }

    private void drainFrames(LiveRun state) {
        synchronized (state.frameLock) {
            while (true) {
                PendingFrame frame;
                synchronized (state) {
                    frame = state.pendingFrames.poll();
                    if (frame == null) {
                        return;
                    }
                }
                broadcast(state.run, frame.type(), frame.payload());
            }
        }
    }

    private void broadcast(AgentRunEntity run, String type, Map<String, Object> payload) {
        realtime.broadcastToUsers(
            members(run.getTopicId()),
            RealtimeFrame.of(
                type,
                "project",
                run.getProjectId().toString(),
                run.getTopicId().toString(),
                null,
                null,
                run.getId().toString(),
                payload));
    }

    private Set<Long> members(Long topicId) {
        long now = System.currentTimeMillis();
        TopicMembers cached = groupMembers.get(topicId);
        if (cached != null && now - cached.loadedAt() < MEMBER_CACHE_MS) {
            return cached.userIds();
        }
        Set<Long> resolved;
        try {
            Set<Long> userIds = groups.memberUserIds(topicId);
            resolved = userIds == null ? Set.of() : Set.copyOf(userIds);
        } catch (RuntimeException failure) {
            log.warn(
                "agent run fan-out members unavailable, topicId={}: {}",
                topicId,
                failure.getMessage());
            return cached == null ? Set.of() : cached.userIds();
        }
        groupMembers.put(topicId, new TopicMembers(resolved, now));
        return resolved;
    }

    private static List<ExecutionStep> snapshotSteps(LiveRun state) {
        if (state.steps.isEmpty()) {
            return List.of();
        }
        List<ExecutionStep> result = new ArrayList<>(state.steps.size());
        for (MutableStep step : state.steps.values()) {
            result.add(step.toImmutable());
        }
        return result;
    }

    private static List<Map<String, Object>> stepMaps(List<ExecutionStep> steps) {
        if (steps.isEmpty()) {
            return List.of();
        }
        List<Map<String, Object>> list = new ArrayList<>(steps.size());
        for (ExecutionStep step : steps) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("stepId", step.stepId());
            item.put("sequence", step.sequence());
            item.put("summary", step.summary());
            item.put("status", step.status().name());
            item.put("fromSubagent", step.fromSubagent());
            item.put("startedAt", step.startedAt());
            item.put("finishedAt", step.finishedAt());
            list.add(item);
        }
        return list;
    }

    private static Map<String, Object> workspaceMap(RunWorkspace workspace) {
        if (workspace == null) {
            return null;
        }
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("workspaceId", workspace.workspaceId());
        map.put("name", workspace.name());
        map.put("isDefault", workspace.isDefault());
        return map;
    }

    private static String liveActivity(LiveRun state, RunStatus status) {
        if (status == RunStatus.CANCELLING) {
            return "正在停止…";
        }
        if (status != RunStatus.RUNNING) {
            return null;
        }
        String latestRunning = null;
        for (MutableStep step : state.steps.values()) {
            if (step.status == ExecutionStepStatus.RUNNING) {
                latestRunning = step.summary;
            }
        }
        return latestRunning != null ? latestRunning : "正在工作";
    }

    private static String dbActivity(RunStatus status, List<ExecutionStep> steps) {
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

    private static boolean isActive(RunStatus status) {
        return status == RunStatus.RUNNING || status == RunStatus.CANCELLING;
    }

    private static String stepId(Long runId, String toolCallId) {
        return runId + ":" + toolCallId;
    }

    private static String agentName(AgentEntity agent, Long agentId) {
        if (agent != null && agent.getName() != null && !agent.getName().isBlank()) {
            return agent.getName();
        }
        return agentId == null ? "Agent" : "Agent " + agentId;
    }

    private static String agentAvatar(AgentEntity agent) {
        return agent == null ? null : agent.getAvatarUrl();
    }

    private static int rounds(AgentRunEntity run) {
        return run.getRounds() == null ? 0 : run.getRounds();
    }

    private static long orZero(Long value) {
        return value == null ? 0L : value;
    }

    private static double cacheHitRate(AgentRunEntity run) {
        long prompt = orZero(run.getPromptTokens());
        long cached = orZero(run.getCachedTokens());
        return prompt > 0 ? (double) cached / prompt : 0.0;
    }

    private static String toolName(String name) {
        return name != null && name.length() > TOOL_NAME_LIMIT
            ? name.substring(0, TOOL_NAME_LIMIT)
            : name;
    }

    private static String errorCode(String code) {
        if (code == null || code.isBlank()) return null;
        String stripped = code.strip();
        return stripped.length() > ERROR_CODE_LIMIT
            ? stripped.substring(0, ERROR_CODE_LIMIT)
            : stripped;
    }

    private static String truncate(String text) {
        return text == null || text.length() <= TOOL_TEXT_LIMIT
            ? text
            : text.substring(0, TOOL_TEXT_LIMIT) + "…";
    }

    private static String id(Long value) {
        return value == null ? null : value.toString();
    }

    private static String iso(LocalDateTime value) {
        return value == null ? null : value.toInstant(ZoneOffset.UTC).toString();
    }

    private record PendingFrame(String type, Map<String, Object> payload) {
    }

    private record TopicMembers(Set<Long> userIds, long loadedAt) {
    }

    private record PlanAdoption(
        boolean adopted, String currentStep, int completedCount, int totalCount) {
        private static final PlanAdoption NONE = new PlanAdoption(false, null, 0, 0);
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
                steps.add(
                    new ExecutionStep(
                        stepId(row.getRunId(), row.getToolCallId()),
                        seq++,
                        ToolStepSummary.summary(row.getTool(), row.getInput()),
                        ToolStepSummary.stepStatus(row.getState(), owner.getStatus()),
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
            return new RunWorkspace(workspaceId.toString(), "工作区 #" + workspaceId, false);
        }

        PlanAdoption planAdoptionFor(AgentRunEntity root, AgentPlanService planService) {
            if (planService == null) {
                return PlanAdoption.NONE;
            }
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
            AgentPlanResponse current =
                planService.currentPlan(root.getProjectId(), root.getTopicId(), root.getAgentId());
            if (current == null || current.steps() == null || current.steps().isEmpty()) {
                return PlanAdoption.NONE;
            }
            String currentStep =
                current.steps().stream()
                    .filter(s -> s.status() == PlanStepStatus.IN_PROGRESS)
                    .map(PlanStep::content)
                    .findFirst()
                    .orElse(null);
            return new PlanAdoption(
                true, currentStep, current.completedCount(), current.totalCount());
        }
    }

    private static final class MutableStep {
        private final String stepId;
        private final Long runId;
        private final int sequence;
        private final String summary;
        private ExecutionStepStatus status;
        private final boolean fromSubagent;
        private final String startedAt;
        private String finishedAt;

        MutableStep(
            String stepId,
            Long runId,
            int sequence,
            String summary,
            ExecutionStepStatus status,
            boolean fromSubagent,
            String startedAt,
            String finishedAt) {
            this.stepId = stepId;
            this.runId = runId;
            this.sequence = sequence;
            this.summary = summary;
            this.status = status;
            this.fromSubagent = fromSubagent;
            this.startedAt = startedAt;
            this.finishedAt = finishedAt;
        }

        ExecutionStep toImmutable() {
            return new ExecutionStep(
                stepId, sequence, summary, status, fromSubagent, startedAt, finishedAt);
        }
    }

    private static final class LiveRun {
        private final AgentRunEntity run;
        private final String agentName;
        private final String agentAvatarUrl;
        private final AtomicInteger roundCounter = new AtomicInteger();
        private final AtomicLong revision = new AtomicLong();
        private final LinkedHashMap<String, MutableStep> steps = new LinkedHashMap<>();
        private final Object frameLock = new Object();
        private final ArrayDeque<PendingFrame> pendingFrames = new ArrayDeque<>();
        private int nextStepSequence = 1;
        private RunStatus status;
        private RunWorkspace workspace;
        private boolean planAdopted;
        private String currentPlanStep;
        private int planCompletedCount;
        private int planTotalCount;
        private volatile int round;
        private volatile boolean closed;

        LiveRun(
            AgentRunEntity run,
            String agentName,
            String agentAvatarUrl,
            RunWorkspace workspace) {
            this.run = run;
            this.agentName = agentName;
            this.agentAvatarUrl = agentAvatarUrl;
            this.status = run.getStatus();
            this.workspace = workspace;
        }
    }

    private final class RootSink implements RunStreamSink {
        private final LiveRun state;
        private boolean roundOpened;

        RootSink(LiveRun state, boolean roundOpened) {
            this.state = state;
            this.roundOpened = roundOpened;
        }

        @Override
        public void roundStarted() {
            synchronized (state) {
                if (state.closed) {
                    return;
                }
                if (roundOpened) {
                    roundOpened = false;
                    return;
                }
            }
            beginRound(state);
        }

        @Override
        public void delta(String text) {
            // 过渡正文不进入聊天消息流，消息仅通过消息工具或最终回复整条投递。
        }

        @Override
        public void toolStarted(String toolCallId, String toolName, String input) {
            if (state.closed) {
                return;
            }
            LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
            AgentRunToolEntity row = new AgentRunToolEntity();
            row.setRunId(state.run.getId());
            row.setToolCallId(toolCallId);
            row.setTool(toolName(toolName));
            row.setRound(state.round);
            row.setState(AgentRunToolEntity.STATE_RUNNING);
            row.setInput(truncate(input));
            row.setStartedAt(now);
            toolRuns.insert(row);
            onStepStarted(state, state.run.getId(), toolCallId, toolName, input, false, now);
        }

        @Override
        public void toolFinished(
            String toolCallId,
            String toolName,
            String toolState,
            String errorCode,
            String output) {
            LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
            // 运行已结束也要结算，保留工具的真实结果。
            toolRuns.finish(
                state.run.getId(),
                toolCallId,
                toolState,
                errorCode(errorCode),
                truncate(output),
                now);
            if (state.closed) {
                return;
            }
            onStepFinished(state, state.run.getId(), toolCallId, toolState, now);
        }

        @Override
        public void finished() {
            synchronized (state) {
                if (state.closed) {
                    return;
                }
                state.closed = true;
                state.status = state.run.getStatus();
                long revision = state.revision.incrementAndGet();
                emit(state, "agent-run.updated", updatedPayload(state, state.run.getStatus(), revision));
            }
            live.remove(state.run.getId(), state);
            drainFrames(state);
        }
    }

    private final class ChildSink implements RunStreamSink {
        private final AgentRunEntity child;
        private final AtomicInteger round = new AtomicInteger(0);

        ChildSink(AgentRunEntity child) {
            this.child = child;
        }

        @Override
        public void roundStarted() {
            round.incrementAndGet();
        }

        @Override
        public void delta(String text) {
            // 子 Agent 不推送流式正文。
        }

        @Override
        public void toolStarted(String toolCallId, String toolName, String input) {
            LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
            AgentRunToolEntity row = new AgentRunToolEntity();
            row.setRunId(child.getId());
            row.setToolCallId(toolCallId);
            row.setTool(toolName(toolName));
            row.setRound(Math.max(1, round.get()));
            row.setState(AgentRunToolEntity.STATE_RUNNING);
            row.setInput(truncate(input));
            row.setStartedAt(now);
            toolRuns.insert(row);
            LiveRun root = live.get(child.getParentRunId());
            if (root != null) {
                onStepStarted(root, child.getId(), toolCallId, toolName, input, true, now);
            }
        }

        @Override
        public void toolFinished(
            String toolCallId,
            String toolName,
            String toolState,
            String errorCode,
            String output) {
            LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
            // 运行已结束也要结算，保留工具的真实结果。
            toolRuns.finish(
                child.getId(),
                toolCallId,
                toolState,
                errorCode(errorCode),
                truncate(output),
                now);
            LiveRun root = live.get(child.getParentRunId());
            if (root != null) {
                onStepFinished(root, child.getId(), toolCallId, toolState, now);
            }
        }

        @Override
        public void finished() {
            LiveRun root = live.get(child.getParentRunId());
            if (root != null && child.getStatus() != RunStatus.SUCCEEDED) {
                settleChildRunningSteps(root, child.getId(), child.getStatus());
            }
        }
    }
}
