package qg.qgent.harness.runtime;

import static qg.qgent.harness.runtime.AgentRunSnapshotQuery.*;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.BiConsumer;
import qg.qgent.harness.dto.AgentPlanResponse;
import qg.qgent.harness.dto.ExecutionStep;
import qg.qgent.harness.dto.ExecutionStepStatus;
import qg.qgent.harness.dto.RunWorkspace;
import qg.qgent.harness.entity.AgentRunEntity;
import qg.qgent.harness.entity.RunStatus;
import qg.qgent.harness.runtime.AgentRunSnapshotQuery.LiveSnapshot;
import qg.qgent.harness.runtime.AgentRunSnapshotQuery.PlanAdoption;

/** Owns one root run's live steps and revision-ordered updates. */
final class AgentRunStreamState {
    private final AgentRunEntity run;
    private final String agentName;
    private final String agentAvatarUrl;
    private final LinkedHashMap<String, MutableStep> steps = new LinkedHashMap<>();
    private final Object frameLock = new Object();
    private final ArrayDeque<Map<String, Object>> pendingUpdates = new ArrayDeque<>();
    private int nextStepSequence = 1;
    private long revision;
    private RunStatus status;
    private RunWorkspace workspace;
    private PlanAdoption planAdoption = PlanAdoption.NONE;
    private long livePromptTokens;
    private long liveCachedTokens;
    private volatile int round;
    private volatile boolean closed;

    AgentRunStreamState(
        AgentRunEntity run, String agentName, String agentAvatarUrl, RunWorkspace workspace) {
        this.run = run;
        this.agentName = agentName;
        this.agentAvatarUrl = agentAvatarUrl;
        this.status = run.getStatus();
        this.workspace = workspace;
        this.livePromptTokens = orZero(run.getPromptTokens());
        this.liveCachedTokens = orZero(run.getCachedTokens());
    }

    AgentRunEntity run() {
        return run;
    }

    int round() {
        return round;
    }

    boolean isClosed() {
        return closed;
    }

    synchronized boolean beginRound() {
        if (closed) {
            return false;
        }
        round++;
        enqueueUpdate(status);
        return true;
    }

    synchronized boolean changeWorkspace(RunWorkspace next) {
        if (closed || Objects.equals(workspace, next)) {
            return false;
        }
        workspace = next;
        enqueueUpdate(status);
        return true;
    }

    synchronized boolean updatePlan(AgentPlanResponse plan) {
        if (closed) {
            return false;
        }
        planAdoption = PlanAdoption.of(plan);
        enqueueUpdate(status);
        return true;
    }

    synchronized boolean changeStatus(RunStatus next) {
        if (closed || status == next) {
            return false;
        }
        status = next;
        enqueueUpdate(status);
        return true;
    }

    synchronized boolean close() {
        if (closed) {
            return false;
        }
        closed = true;
        status = run.getStatus();
        enqueueUpdate(run.getStatus());
        return true;
    }

    synchronized boolean addUsage(long promptTokens, long cachedTokens) {
        if (closed || (promptTokens <= 0 && cachedTokens <= 0)) {
            return false;
        }
        livePromptTokens += Math.max(0L, promptTokens);
        liveCachedTokens += Math.max(0L, cachedTokens);
        enqueueUpdate(status);
        return true;
    }

    synchronized LiveSnapshot snapshot() {
        return new LiveSnapshot(
            status,
            round,
            revision,
            planAdoption,
            workspace,
            snapshotSteps(),
            livePromptTokens,
            liveCachedTokens);
    }

    boolean startStep(
        Long stepRunId,
        String toolCallId,
        String toolName,
        String rawInput,
        boolean fromSubagent,
        LocalDateTime startedAt) {
        String stepId = stepId(stepRunId, toolCallId);
        ToolStepSummary.StepText text = ToolStepSummary.stepText(toolName, rawInput);
        String startedIso = iso(startedAt);
        synchronized (this) {
            if (closed) {
                return false;
            }
            MutableStep existing = steps.get(stepId);
            if (existing != null && existing.status.isTerminal()) {
                return false;
            }
            if (existing == null) {
                steps.put(
                    stepId,
                    new MutableStep(
                        stepId, stepRunId, nextStepSequence++, text,
                        ExecutionStepStatus.RUNNING, fromSubagent, startedIso, null));
            }
            enqueueUpdate(status);
            return true;
        }
    }

    boolean finishStep(Long stepRunId, String toolCallId, String toolState, LocalDateTime finishedAt) {
        String stepId = stepId(stepRunId, toolCallId);
        ExecutionStepStatus nextStatus = ToolStepSummary.fromToolState(toolState);
        String finishedIso = iso(finishedAt);
        synchronized (this) {
            if (closed) {
                return false;
            }
            MutableStep step = steps.get(stepId);
            if (step == null || step.status.isTerminal()) {
                return false;
            }
            step.status = nextStatus;
            step.finishedAt = finishedIso;
            enqueueUpdate(status);
            return true;
        }
    }

    boolean settleChildSteps(Long childRunId, RunStatus childStatus) {
        ExecutionStepStatus fallback =
            childStatus == RunStatus.CANCELLED
                ? ExecutionStepStatus.CANCELLED
                : ExecutionStepStatus.UNKNOWN;
        String finishedIso = iso(LocalDateTime.now(ZoneOffset.UTC));
        synchronized (this) {
            if (closed) {
                return false;
            }
            boolean changed = false;
            for (MutableStep step : steps.values()) {
                if (childRunId.equals(step.runId) && !step.status.isTerminal()) {
                    step.status = fallback;
                    step.finishedAt = finishedIso;
                    changed = true;
                }
            }
            if (changed) {
                enqueueUpdate(status);
            }
            return changed;
        }
    }

    // Serialize publishers while releasing the state lock before each broadcast.
    void drainUpdates(BiConsumer<AgentRunEntity, Map<String, Object>> publish) {
        synchronized (frameLock) {
            while (true) {
                Map<String, Object> payload;
                synchronized (this) {
                    payload = pendingUpdates.poll();
                    if (payload == null) {
                        return;
                    }
                }
                publish.accept(run, payload);
            }
        }
    }

    private void enqueueUpdate(RunStatus status) {
        pendingUpdates.add(updatedPayload(status, ++revision));
    }

    private Map<String, Object> updatedPayload(RunStatus status, long revision) {
        boolean active = isActive(status);
        PlanAdoption adoption = active ? planAdoption : PlanAdoption.NONE;
        List<ExecutionStep> steps = active ? snapshotSteps() : List.of();
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("runId", run.getId().toString());
        payload.put("parentRunId", null);
        payload.put("rootRunId", run.getId().toString());
        payload.put("projectId", run.getProjectId().toString());
        payload.put("topicId", run.getTopicId().toString());
        payload.put("agentId", run.getAgentId().toString());
        payload.put("agentName", agentName);
        payload.put("agentAvatarUrl", agentAvatarUrl);
        payload.put("triggerMessageId", id(run.getTriggerMessageId()));
        payload.put("createdBy", id(run.getCreatedBy()));
        payload.put("status", status.name());
        payload.put(
            "failureCode",
            run.getFailureCode() == null ? null : run.getFailureCode().name());
        long promptTokens = active ? livePromptTokens : orZero(run.getPromptTokens());
        long cachedTokens = active ? liveCachedTokens : orZero(run.getCachedTokens());
        double hitRate = promptTokens > 0 ? (double) cachedTokens / promptTokens : 0.0;
        payload.put("round", round);
        payload.put("rounds", rounds(run));
        payload.put("promptTokens", promptTokens);
        payload.put("cachedTokens", cachedTokens);
        payload.put("cacheHitRate", hitRate);
        payload.put("revision", revision);
        payload.put("activity", activity(status, steps));
        payload.put("planAdopted", adoption.adopted());
        payload.put("currentPlanStep", adoption.currentStep());
        payload.put("planCompletedCount", adoption.completedCount());
        payload.put("planTotalCount", adoption.totalCount());
        payload.put("workspace", active ? workspaceMap(workspace) : null);
        payload.put("steps", stepMaps(steps));
        payload.put("result", run.getResult());
        payload.put("createdAt", iso(run.getCreatedAt()));
        payload.put("finishedAt", iso(run.getFinishedAt()));
        return payload;
    }

    private List<ExecutionStep> snapshotSteps() {
        if (steps.isEmpty()) {
            return List.of();
        }
        List<ExecutionStep> result = new ArrayList<>(steps.size());
        for (MutableStep step : steps.values()) {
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
        return map;
    }

    private static final class MutableStep {
        private final String stepId;
        private final Long runId;
        private final int sequence;
        private final ToolStepSummary.StepText text;
        private ExecutionStepStatus status;
        private final boolean fromSubagent;
        private final String startedAt;
        private String finishedAt;

        MutableStep(
            String stepId,
            Long runId,
            int sequence,
            ToolStepSummary.StepText text,
            ExecutionStepStatus status,
            boolean fromSubagent,
            String startedAt,
            String finishedAt) {
            this.stepId = stepId;
            this.runId = runId;
            this.sequence = sequence;
            this.text = text;
            this.status = status;
            this.fromSubagent = fromSubagent;
            this.startedAt = startedAt;
            this.finishedAt = finishedAt;
        }

        ExecutionStep toImmutable() {
            return new ExecutionStep(
                stepId, sequence, text.forStatus(status), status, fromSubagent, startedAt, finishedAt);
        }
    }

}
