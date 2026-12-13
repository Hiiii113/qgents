package qg.qgent.harness.runtime;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import qg.qgent.chat.service.TopicService;
import qg.qgent.harness.dto.AgentRunSnapshot;
import qg.qgent.harness.entity.AgentRunEntity;
import qg.qgent.harness.entity.AgentRunToolEntity;
import qg.qgent.harness.entity.RunStatus;
import qg.qgent.harness.mapper.AgentRunMapper;
import qg.qgent.harness.mapper.AgentRunToolMapper;
import qg.qgent.realtime.service.RealtimeHub;
import qg.qgent.realtime.websocket.RealtimeFrame;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 一次 Agent 运行的可展示进度。
 * <p>
 * 正文增量只保存在当前进程，按 120ms/200 字聚合后经 WebSocket 推送给Topic 成员，不写数据库；
 * 工具明细仅写入 {@code agent_run_tools}，前端只接收映射后的动态状态文案。
 * 正文重启后不可恢复，以数据库终态和最终消息为准。
 */
@Service
public class AgentStreamService {
    private static final Logger log = LoggerFactory.getLogger(AgentStreamService.class);

    // 正文增量聚合：最多 120ms 或 200 字发一帧，避免逐 token 推送。
    private static final long FLUSH_INTERVAL_MS = 120;
    private static final int FLUSH_CHARS = 200;
    // Topic 成员推送目标缓存：每条增量都查库会成为热点，短暂缓存足以覆盖成员变动。
    private static final long MEMBER_CACHE_MS = 10_000;
    private static final int TOOL_NAME_LIMIT = 64;
    private static final int ERROR_CODE_LIMIT = 64;
    // 工具入参与结果只保留前 2000 字，截断时末尾加省略号。
    private static final int TOOL_TEXT_LIMIT = 2000;

    private final AgentRunMapper runs;
    private final AgentRunToolMapper toolRuns;
    private final TopicService groups;
    private final RealtimeHub realtime;
    private final Map<Long, LiveRun> live = new ConcurrentHashMap<>();
    // 根运行生命周期内的 seq/round 计数器：子运行结束后续接也不重置。
    private final Map<Long, RootStream> roots = new ConcurrentHashMap<>();
    private final Map<Long, TopicMembers> groupMembers = new ConcurrentHashMap<>();

    public AgentStreamService(
        AgentRunMapper runs,
        AgentRunToolMapper toolRuns,
        TopicService groups,
        RealtimeHub realtime) {
        this.runs = runs;
        this.toolRuns = toolRuns;
        this.groups = groups;
        this.realtime = realtime;
    }

    /**
     * 注册运行的实时状态，并以即将开始的轮次广播开始事件。
     */
    public RunStreamSink sink(AgentRunEntity run) {
        RootStream root = roots.computeIfAbsent(rootRunId(run), ignored -> new RootStream());
        LiveRun state = live.computeIfAbsent(run.getId(), ignored -> new LiveRun(run, root));
        beginRound(state);
        return new Sink(state, true);
    }

    /**
     * 发布即将开始的这一轮；loop 的第一次 roundStarted 不再重复递增。
     */
    private void beginRound(LiveRun state) {
        synchronized (state) {
            if (state.closed) return;
            flush(state, true);
            int round = state.root.round(state.run.getId()).incrementAndGet();
            state.round = round;
            state.runningTools.clear();
            state.segments.add(new Segment(round));
            long revision = state.root.revision(state.run.getId()).incrementAndGet();
            emit(state, "agent-run.updated", updatedPayload(state, state.status, revision));
        }
        drainFrames(state);
    }

    /**
     * Topic 内最近的运行（含子运行），用于刷新与断线恢复。
     */
    public List<AgentRunSnapshot> recentRuns(
        Long projectId, Long topicId, Long userId, int limit) {
        groups.requireTopicMember(projectId, topicId, userId);
        List<AgentRunEntity> found =
            runs.selectList(
                    Wrappers.<AgentRunEntity>lambdaQuery()
                        .eq(AgentRunEntity::getProjectId, projectId)
                        .eq(AgentRunEntity::getTopicId, topicId)
                        .orderByDesc(AgentRunEntity::getCreatedAt)
                        .last("LIMIT " + limit));
        return found.stream().map(this::snapshot).toList();
    }

    /**
     * 必须在 state 的监视器内调用；把缓冲正文追加到当前分段并按需发一帧。
     *
     * @return 本次是否入队了 delta 帧，调用方据此决定锁外推送
     */
    private boolean flush(LiveRun state, boolean force) {
        if (state.pending.isEmpty()) return false;
        long now = System.currentTimeMillis();
        if (!force
            && state.pending.length() < FLUSH_CHARS
            && now - state.lastFlushAt < FLUSH_INTERVAL_MS) {
            return false;
        }
        String text = state.pending.toString();
        state.pending.setLength(0);
        state.lastFlushAt = now;
        if (state.segments.isEmpty()) state.segments.add(new Segment(state.round));
        state.segments.getLast().text.append(text);
        long sequence = state.root.seq(state.run.getId()).incrementAndGet();
        long revision = state.root.revision(state.run.getId()).incrementAndGet();
        Map<String, Object> payload = basePayload(state.run);
        payload.put("status", state.status.name());
        payload.put("round", state.round);
        payload.put("seq", sequence);
        payload.put("revision", revision);
        payload.put("text", text);
        emit(state, "agent-run.delta", payload);
        return true;
    }

    private Map<String, Object> updatedPayload(
        LiveRun state, RunStatus status, long revision) {
        Map<String, Object> payload = basePayload(state.run);
        payload.put("status", status.name());
        payload.put("round", state.round);
        payload.put("rounds", rounds(state.run));
        payload.put("revision", revision);
        payload.put("activity", activity(state, status));
        return payload;
    }

    /**
     * 发布已持久化的状态变化，取消请求也能立即更新在线客户端。
     */
    public void statusChanged(Long runId, RunStatus status) {
        LiveRun state = live.get(runId);
        if (state == null) return;
        synchronized (state) {
            if (state.closed || state.status == status) return;
            state.status = status;
            long revision = state.root.revision(runId).incrementAndGet();
            emit(state, "agent-run.updated", updatedPayload(state, status, revision));
        }
        drainFrames(state);
    }

    /**
     * 必须在 state 监视器内调用：按 revision 顺序入队，锁外按同一顺序推送。
     */
    private void emit(LiveRun state, String type, Map<String, Object> payload) {
        state.pendingFrames.add(new PendingFrame(type, payload));
    }

    /**
     * 同一运行的事件串行广播，避免并行工具通知反序；不持有 state 锁做 IO。
     */
    private void drainFrames(LiveRun state) {
        synchronized (state.frameLock) {
            while (true) {
                PendingFrame frame;
                synchronized (state) {
                    frame = state.pendingFrames.poll();
                    if (frame == null) return;
                }
                broadcast(state.run, frame.type(), frame.payload());
            }
        }
    }

    /**
     * 推送给该 Topic在线成员；帧结构与项目级实时事件一致，resourceId 为运行 ID。
     */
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

    /**
     * Topic 成员推送目标；解析失败时沿用上一批缓存，推送问题不能影响 Agent 运行。
     */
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

    private Map<String, Object> basePayload(AgentRunEntity run) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("runId", run.getId().toString());
        payload.put("parentRunId", id(run.getParentRunId()));
        payload.put("rootRunId", id(rootRunId(run)));
        payload.put("projectId", run.getProjectId().toString());
        payload.put("topicId", run.getTopicId().toString());
        payload.put("agentId", run.getAgentId().toString());
        payload.put("triggerMessageId", id(run.getTriggerMessageId()));
        return payload;
    }

    private AgentRunSnapshot snapshot(AgentRunEntity run) {
        LiveRun state = live.get(run.getId());
        RootStream root = roots.get(rootRunId(run));
        int round = root == null ? 0 : root.roundValue(run.getId());
        long revision = root == null ? 0 : root.revisionValue(run.getId());
        long seq = root == null ? 0 : root.seqValue(run.getId());
        List<AgentRunSnapshot.Segment> segments = List.of();
        RunStatus status = run.getStatus();
        String activity = activity(null, status);
        if (state != null) {
            // 与 segments 在同一把锁内取版本号，避免迟到的快照把已有正文改回空。
            synchronized (state) {
                round = state.round;
                revision = state.root.revisionValue(run.getId());
                seq = state.root.seqValue(run.getId());
                segments = segments(state);
                if (status == RunStatus.RUNNING && state.status == RunStatus.CANCELLING) {
                    status = state.status;
                }
                activity = activity(state, status);
            }
        }
        return new AgentRunSnapshot(
            run.getId().toString(),
            id(run.getParentRunId()),
            id(rootRunId(run)),
            id(run.getProjectId()),
            id(run.getTopicId()),
            id(run.getAgentId()),
            id(run.getTriggerMessageId()),
            status.name(),
            run.getFailureCode() == null ? null : run.getFailureCode().name(),
            round,
            rounds(run),
            run.getPromptTokens(),
            run.getCachedTokens(),
            run.cacheHitRate(),
            seq,
            revision,
            segments,
            activity,
            run.getResult(),
            iso(run.getCreatedAt()),
            iso(run.getFinishedAt()));
    }

    private List<AgentRunSnapshot.Segment> segments(LiveRun state) {
        List<AgentRunSnapshot.Segment> result = new ArrayList<>(state.segments.size());
        for (Segment segment : state.segments) {
            if (!segment.text.isEmpty()) {
                result.add(new AgentRunSnapshot.Segment(segment.round, segment.text.toString()));
            }
        }
        return result;
    }

    private static String activity(LiveRun state, RunStatus status) {
        if (status == RunStatus.CANCELLING) return "正在停止…";
        if (status != RunStatus.RUNNING) return null;
        if (state == null || state.runningTools.isEmpty()) return "正在思考…";
        return toolActivity(state.runningTools.lastEntry().getValue());
    }

    private static String toolActivity(String tool) {
        if (tool.startsWith("github_")) return "正在访问 GitHub…";
        return switch (tool) {
            case "run_command" -> "running command…";
            case "read_memory", "search_chat_history", "read_chat_message" -> "正在查找记忆…";
            case "edit_memory", "write_memory" -> "正在更新记忆…";
            case "read_file", "read_attachment", "activate_skill" -> "正在查看文件…";
            case "write_file", "edit_file" -> "正在修改文件…";
            case "list_workspaces", "prepare_workspace", "use_workspace" -> "正在准备工作区…";
            default -> "正在思考…";
        };
    }

    private int rounds(AgentRunEntity run) {
        return run.getRounds() == null ? 0 : run.getRounds();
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

    private static Long rootRunId(AgentRunEntity run) {
        return run.getParentRunId() == null ? run.getId() : run.getParentRunId();
    }

    private static String id(Long value) {
        return value == null ? null : value.toString();
    }

    private static String iso(LocalDateTime value) {
        return value == null ? null : value.toInstant(ZoneOffset.UTC).toString();
    }

    /**
     * 同一根运行共享的单调计数器。
     */
    private static final class RootStream {
        private final Map<Long, AtomicInteger> rounds = new ConcurrentHashMap<>();
        private final Map<Long, AtomicLong> sequences = new ConcurrentHashMap<>();
        private final Map<Long, AtomicLong> revisions = new ConcurrentHashMap<>();

        AtomicInteger round(Long runId) {
            return rounds.computeIfAbsent(runId, ignored -> new AtomicInteger());
        }

        int roundValue(Long runId) {
            AtomicInteger value = rounds.get(runId);
            return value == null ? 0 : value.get();
        }

        AtomicLong seq(Long runId) {
            return sequences.computeIfAbsent(runId, ignored -> new AtomicLong());
        }

        long seqValue(Long runId) {
            AtomicLong value = sequences.get(runId);
            return value == null ? 0 : value.get();
        }

        AtomicLong revision(Long runId) {
            return revisions.computeIfAbsent(runId, ignored -> new AtomicLong());
        }

        long revisionValue(Long runId) {
            AtomicLong value = revisions.get(runId);
            return value == null ? 0 : value.get();
        }
    }

    /**
     * 单个运行的正文缓冲与轮次；运行结束后从 live 中移除，工具明细以库为准。
     */
    private static final class LiveRun {
        private final AgentRunEntity run;
        private final Long rootRunId;
        private final RootStream root;
        private final List<Segment> segments = new ArrayList<>();
        private final StringBuilder pending = new StringBuilder();
        private final LinkedHashMap<String, String> runningTools = new LinkedHashMap<>();
        private RunStatus status;
        private final Object frameLock = new Object();
        private final java.util.ArrayDeque<PendingFrame> pendingFrames =
            new java.util.ArrayDeque<>();
        private volatile int round;
        private long lastFlushAt = System.currentTimeMillis();
        private volatile boolean closed;

        LiveRun(AgentRunEntity run, RootStream root) {
            this.run = run;
            this.status = run.getStatus();
            this.rootRunId = rootRunId(run);
            this.root = root;
        }
    }

    private static final class Segment {
        private final int round;
        private final StringBuilder text = new StringBuilder();

        Segment(int round) {
            this.round = round;
        }
    }

    private record PendingFrame(String type, Map<String, Object> payload) {
    }

    private record TopicMembers(Set<Long> userIds, long loadedAt) {
    }

    private final class Sink implements RunStreamSink {
        private final LiveRun state;
        // sink 建立时已为第一次模型调用预留轮次，loop 的首个 roundStarted 不再重复发布。
        private boolean roundOpened;

        Sink(LiveRun state, boolean roundOpened) {
            this.state = state;
            this.roundOpened = roundOpened;
        }

        public void roundStarted() {
            synchronized (state) {
                if (state.closed) return;
                if (roundOpened) {
                    roundOpened = false;
                    return;
                }
            }
            beginRound(state);
        }

        public void delta(String text) {
            if (text == null || text.isEmpty()) return;
            boolean emitted;
            synchronized (state) {
                if (state.closed) return;
                state.pending.append(text);
                emitted = flush(state, false);
            }
            if (emitted) drainFrames(state);
        }

        public void toolStarted(String toolCallId, String toolName, String input) {
            if (state.closed) return;
            int round = state.round;
            String text = truncate(input);
            AgentRunToolEntity row = new AgentRunToolEntity();
            row.setRunId(state.run.getId());
            row.setToolCallId(toolCallId);
            row.setTool(toolName(toolName));
            row.setRound(round);
            row.setState(AgentRunToolEntity.STATE_RUNNING);
            row.setInput(text);
            row.setStartedAt(LocalDateTime.now(ZoneOffset.UTC));
            // 工具明细仅落库，实时事件只包含动态状态。
            toolRuns.insert(row);
            synchronized (state) {
                if (state.closed) return;
                state.pending.setLength(0);
                state.segments.getLast().text.setLength(0);
                state.runningTools.put(toolCallId, toolName);
                long revision = state.root.revision(state.run.getId()).incrementAndGet();
                Map<String, Object> payload = updatedPayload(state, state.status, revision);
                payload.put("clearText", true);
                emit(state, "agent-run.updated", payload);
            }
            drainFrames(state);
        }

        public void toolFinished(
            String toolCallId,
            String toolName,
            String toolState,
            String errorCode,
            String output) {
            String text = truncate(output);
            // 运行已结束也要结算，保留工具的真实结果。
            toolRuns.finish(
                state.run.getId(),
                toolCallId,
                toolState,
                errorCode(errorCode),
                text,
                LocalDateTime.now(ZoneOffset.UTC));
            if (state.closed) return;
            synchronized (state) {
                if (state.closed) return;
                String previous = activity(state, state.status);
                state.runningTools.remove(toolCallId);
                if (!Objects.equals(previous, activity(state, state.status))) {
                    long revision = state.root.revision(state.run.getId()).incrementAndGet();
                    emit(state, "agent-run.updated", updatedPayload(state, state.status, revision));
                }
            }
            drainFrames(state);
        }

        public void finished() {
            synchronized (state) {
                if (state.closed) return;
                flush(state, true);
                state.closed = true;
                long revision = state.root.revision(state.run.getId()).incrementAndGet();
                emit(
                    state,
                    "agent-run.updated",
                    updatedPayload(state, state.run.getStatus(), revision));
            }
            live.remove(state.run.getId(), state);
            drainFrames(state);
            if (state.run.getParentRunId() == null) {
                roots.remove(state.rootRunId, state.root);
            }
        }

    }
}
