package qg.qgent.harness.runtime;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import qg.qgent.agent.entity.AgentEntity;
import qg.qgent.agent.mapper.AgentMapper;
import qg.qgent.chat.service.TopicService;
import qg.qgent.harness.dto.AgentPlanResponse;
import qg.qgent.harness.dto.AgentRunSnapshot;
import qg.qgent.harness.dto.RunWorkspace;
import qg.qgent.harness.entity.AgentRunEntity;
import qg.qgent.harness.entity.AgentRunToolEntity;
import qg.qgent.harness.entity.RunStatus;
import qg.qgent.harness.mapper.AgentRunMapper;
import qg.qgent.harness.mapper.AgentRunToolMapper;
import qg.qgent.harness.service.AgentPlanService;
import qg.qgent.harness.runtime.AgentRunSnapshotQuery.LiveSnapshot;
import qg.qgent.project.service.ProjectAccessService;
import qg.qgent.realtime.service.RealtimeHub;
import qg.qgent.realtime.websocket.RealtimeFrame;
import qg.qgent.workspace.entity.WorkspaceEntity;
import qg.qgent.workspace.mapper.WorkspaceMapper;

import static qg.qgent.harness.runtime.AgentRunSnapshotQuery.agentAvatar;
import static qg.qgent.harness.runtime.AgentRunSnapshotQuery.agentName;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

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

    private static final int TOOL_NAME_LIMIT = 64;
    private static final int ERROR_CODE_LIMIT = 64;
    // 工具入参与结果只保留前 2000 字，截断时末尾加省略号。
    private static final int TOOL_TEXT_LIMIT = 2000;

    private final AgentRunToolMapper toolRuns;
    private final TopicService topics;
    private final RealtimeHub realtime;
    private final AgentMapper agents;
    private final AgentRunSnapshotQuery snapshots;
    private final Map<Long, AgentRunStreamState> live = new ConcurrentHashMap<>();

    public AgentStreamService(
        AgentRunMapper runs,
        AgentRunToolMapper toolRuns,
        TopicService topics,
        RealtimeHub realtime,
        AgentMapper agents,
        WorkspaceMapper workspaces,
        ProjectAccessService access,
        AgentPlanService plans) {
        this.toolRuns = toolRuns;
        this.topics = topics;
        this.realtime = realtime;
        this.agents = agents;
        this.snapshots = new AgentRunSnapshotQuery(runs, toolRuns, topics, agents, workspaces, access, plans);
    }

    /**
     * 注册运行的实时状态；根运行广播开始事件，子运行将其工具步骤聚合到所属根运行。
     */
    public RunStreamSink sink(AgentRunEntity run) {
        if (run.getParentRunId() != null) {
            return new ChildSink(run);
        }
        AgentEntity agent = agents.selectById(run.getAgentId());
        RunWorkspace initialWorkspace = snapshots.resolveWorkspace(run.getWorkspaceId());
        AgentRunStreamState state =
            live.computeIfAbsent(
                run.getId(),
                ignored -> new AgentRunStreamState(
                    run, agentName(agent, run.getAgentId()), agentAvatar(agent), initialWorkspace));
        if (state.beginRound()) {
            state.drainUpdates(this::broadcast);
        }
        return new RootSink(state);
    }

    /**
     * 通知根运行实际使用或切换了工作区；未使用工作区时不调用。
     */
    public void workspaceChanged(Long rootRunId, WorkspaceEntity workspace) {
        if (rootRunId == null || workspace == null) {
            return;
        }
        AgentRunStreamState state = live.get(rootRunId);
        if (state != null && state.changeWorkspace(RunWorkspace.of(workspace))) {
            state.drainUpdates(this::broadcast);
        }
    }

    /**
     * 通知根运行本轮已通过 update_plan 采用、更新或清空计划。
     */
    public void planUpdated(Long rootRunId, AgentPlanResponse plan) {
        if (rootRunId == null) {
            return;
        }
        AgentRunStreamState state = live.get(rootRunId);
        if (state != null && state.updatePlan(plan)) {
            state.drainUpdates(this::broadcast);
        }
    }

    /**
     * 发布已持久化的状态变化（仅根运行），取消请求也能立即更新在线客户端。
     */
    public void statusChanged(Long runId, RunStatus status) {
        AgentRunStreamState state = live.get(runId);
        if (state != null && state.changeStatus(status)) {
            state.drainUpdates(this::broadcast);
        }
    }

    public List<AgentRunSnapshot> recentRuns(Long projectId, Long topicId, Long userId, int limit) {
        return recentRuns(projectId, topicId, userId, limit, false);
    }

    /**
     * 会话（Topic 或私聊）内最近的根运行快照，用于刷新、断线恢复与面板打开。
     */
    public List<AgentRunSnapshot> recentRuns(
        Long projectId, Long topicId, Long userId, int limit, boolean activeOnly) {
        return snapshots.recentRuns(projectId, topicId, userId, limit, activeOnly, this::liveSnapshot);
    }

    private LiveSnapshot liveSnapshot(Long runId) {
        AgentRunStreamState state = live.get(runId);
        return state == null ? null : state.snapshot();
    }

    private void broadcast(AgentRunEntity run, Map<String, Object> payload) {
        realtime.broadcastToUsers(
            topicMembers(run.getTopicId()),
            RealtimeFrame.of(
                "agent-run.updated", "project", run.getProjectId().toString(),
                run.getTopicId().toString(), null, run.getId().toString(), payload));
    }

    private Set<Long> topicMembers(Long topicId) {
        try {
            return topics.memberUserIds(topicId);
        } catch (DataAccessException failure) {
            log.warn("agent run fan-out members unavailable, topicId={}", topicId, failure);
            return Set.of();
        }
    }

    private void insertToolRun(
        Long runId, int round, String toolCallId, String name, String input, LocalDateTime now) {
        AgentRunToolEntity row = new AgentRunToolEntity();
        row.setRunId(runId);
        row.setToolCallId(toolCallId);
        row.setTool(toolName(name));
        row.setRound(round);
        row.setState(AgentRunToolEntity.STATE_RUNNING);
        row.setInput(truncate(input));
        row.setStartedAt(now);
        toolRuns.insert(row);
    }

    // 运行已结束也要结算，保留工具的真实结果。
    private void finishToolRun(
        Long runId, String toolCallId, String state, String code, String output, LocalDateTime now) {
        toolRuns.finish(runId, toolCallId, state, errorCode(code), truncate(output), now);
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

    private final class RootSink implements RunStreamSink {
        private final AgentRunStreamState state;
        private boolean roundOpened = true;

        RootSink(AgentRunStreamState state) {
            this.state = state;
        }

        @Override
        public void roundStarted() {
            synchronized (state) {
                if (state.isClosed()) {
                    return;
                }
                if (roundOpened) {
                    roundOpened = false;
                    return;
                }
            }
            if (state.beginRound()) {
                state.drainUpdates(AgentStreamService.this::broadcast);
            }
        }

        @Override
        public void delta(String text) {}

        @Override
        public void usageRecorded(long promptTokens, long cachedTokens) {
            if (state.isClosed()) {
                return;
            }
            if (state.addUsage(promptTokens, cachedTokens)) {
                state.drainUpdates(AgentStreamService.this::broadcast);
            }
        }

        @Override
        public void toolStarted(String toolCallId, String toolName, String input) {
            if (state.isClosed()) {
                return;
            }
            LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
            insertToolRun(state.run().getId(), state.round(), toolCallId, toolName, input, now);
            if (state.startStep(state.run().getId(), toolCallId, toolName, input, false, now)) {
                state.drainUpdates(AgentStreamService.this::broadcast);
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
            finishToolRun(state.run().getId(), toolCallId, toolState, errorCode, output, now);
            if (state.isClosed()) {
                return;
            }
            if (state.finishStep(state.run().getId(), toolCallId, toolState, now)) {
                state.drainUpdates(AgentStreamService.this::broadcast);
            }
        }

        @Override
        public void finished() {
            if (state.close()) {
                live.remove(state.run().getId(), state);
                state.drainUpdates(AgentStreamService.this::broadcast);
            }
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
        public void delta(String text) {}

        @Override
        public void usageRecorded(long promptTokens, long cachedTokens) {
            AgentRunStreamState root = live.get(child.getParentRunId());
            if (root != null && root.addUsage(promptTokens, cachedTokens)) {
                root.drainUpdates(AgentStreamService.this::broadcast);
            }
        }

        @Override
        public void toolStarted(String toolCallId, String toolName, String input) {
            LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
            insertToolRun(child.getId(), Math.max(1, round.get()), toolCallId, toolName, input, now);
            AgentRunStreamState root = live.get(child.getParentRunId());
            if (root != null && root.startStep(child.getId(), toolCallId, toolName, input, true, now)) {
                root.drainUpdates(AgentStreamService.this::broadcast);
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
            finishToolRun(child.getId(), toolCallId, toolState, errorCode, output, now);
            AgentRunStreamState root = live.get(child.getParentRunId());
            if (root != null && root.finishStep(child.getId(), toolCallId, toolState, now)) {
                root.drainUpdates(AgentStreamService.this::broadcast);
            }
        }

        @Override
        public void finished() {
            AgentRunStreamState root = live.get(child.getParentRunId());
            if (root != null && child.getStatus() != RunStatus.SUCCEEDED
                && root.settleChildSteps(child.getId(), child.getStatus())) {
                root.drainUpdates(AgentStreamService.this::broadcast);
            }
        }
    }
}
