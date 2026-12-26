package qg.qgent.harness.runtime;

import qg.qgent.harness.entity.AgentRunEntity;
import qg.qgent.harness.entity.RunStatus;
import qg.qgent.harness.metrics.HarnessMetrics;
import qg.qgent.harness.service.AgentRunService;
import qg.qgent.harness.tool.ToolCallback;
import qg.qgent.harness.tool.ToolOutput;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

/**
 * 根运行派发的子 Agent：启动、续接、查询和停止；收尾顺序由 {@link RunLifecycle} 统一。
 */
final class ChildRuns {
    private final AgentRunService runs;
    private final RunLifecycle lifecycle;
    private final BooleanSupplier rootCancelled;
    private final ChildRunRegistry registry;
    private final ChildRunWorker worker;

    ChildRuns(
        Long rootRunId,
        int limit,
        Executor executor,
        AgentRunService runs,
        RunLifecycle lifecycle,
        BooleanSupplier rootCancelled,
        AgentLoop loop,
        Function<Execution, List<ToolCallback>> tools,
        Function<AgentRunEntity, RunStreamSink> sinks) {
        this(rootRunId, limit, executor, runs, lifecycle, rootCancelled, loop, tools, sinks,
            HarnessMetrics.noop());
    }

    ChildRuns(
        Long rootRunId,
        int limit,
        Executor executor,
        AgentRunService runs,
        RunLifecycle lifecycle,
        BooleanSupplier rootCancelled,
        AgentLoop loop,
        Function<Execution, List<ToolCallback>> tools,
        Function<AgentRunEntity, RunStreamSink> sinks,
        HarnessMetrics metrics) {
        this.runs = runs;
        this.lifecycle = lifecycle;
        this.rootCancelled = rootCancelled;
        this.registry = new ChildRunRegistry(limit, rootCancelled);
        this.worker = new ChildRunWorker(executor, runs, lifecycle, rootCancelled, loop, tools, sinks, metrics);
    }

    ToolOutput start(
        AgentRunEntity parent,
        String instruction,
        Long workspaceId,
        Function<String, AgentLoop.Conversation> conversation) {
        if (!registry.hasCapacity()) {
            return ToolOutput.error(
                "SUBAGENT_LIMIT_REACHED",
                "Concurrent subagent limit reached; wait for or reuse an existing subagent");
        }
        AgentRunEntity run = runs.startChild(parent, instruction, workspaceId);
        Execution child = new Execution(run, conversation.apply(instruction), workspaceId);
        if (!reserve(child)) {
            runs.finish(run, RunStatus.FAILED, "同时运行的子 Agent 已达到上限", 0);
            return ToolOutput.error(
                "SUBAGENT_LIMIT_REACHED",
                "Concurrent subagent limit reached; wait for or reuse an existing subagent");
        }
        if (!worker.submit(child)) {
            return queueFull();
        }
        return ToolOutput.ok("Started subagent (runId=" + run.getId() + ").");
    }

    /**
     * 忙碌时排入同一对话，已结束时续接原对话。
     */
    ToolOutput handoff(String runId, String message) {
        if (message == null || message.isBlank()) {
            return ToolOutput.error("INVALID_ARGUMENT", "message must not be blank");
        }
        if (rootCancelled.getAsBoolean()) {
            return ToolOutput.error("RUN_CANCELLED", "Root run is stopping; cannot message subagent");
        }
        Execution child = require(runId);
        synchronized (child) {
            if (child.isFinishing()) {
                return ToolOutput.error("SUBAGENT_BUSY", "Subagent is finishing; retry shortly");
            }
            if (child.isBusy()) {
                if (child.isStopRequested()) {
                    return ToolOutput.error(
                        "SUBAGENT_BUSY",
                        "Subagent is stopping; wait until it finishes before resuming");
                }
                child.enqueueMessage(message);
                return accepted(runId, true);
            }
            if (!reserveContinuation(child)) {
                return ToolOutput.error("SUBAGENT_LIMIT_REACHED", "Concurrent subagent limit reached");
            }
            child.resumeConversation(message);
            try {
                runs.resume(child.run, message);
            } catch (RuntimeException failure) {
                registry.failSettlement(child, failure);
                throw failure;
            }
            if (!worker.submit(child)) {
                return queueFull();
            }
            return accepted(runId, false);
        }
    }

    ToolOutput waitFor(String runId, int waitSeconds) {
        return status(runId, require(runId).await(waitSeconds, TimeUnit.SECONDS) == null);
    }

    /**
     * 读取状态；非等待读取同时清掉该子 Agent 的完成通知。
     */
    ToolOutput status(String runId, boolean waiting) {
        return registry.status(require(runId), waiting);
    }

    ToolOutput stop(String runId) {
        Execution child = require(runId);
        lifecycle.cancelled(child.run);
        if (child.isBusy()) {
            return ToolOutput.ok("Stop requested for subagent (runId=" + runId + ", stopping).");
        }
        return ToolOutput.ok("Subagent is already stopped (runId=" + runId + ").");
    }

    /**
     * 根运行取消或失败时停止全部子 Agent，并取消它们仍在运行的命令。
     */
    void cancelAll() {
        registry.cancelAll(child -> lifecycle.cancelled(child.run));
    }

    Execution require(String runId) {
        Execution child = execution(parseId(runId));
        if (child == null) {
            throw new IllegalArgumentException("Subagent does not belong to the current root run");
        }
        return child;
    }

    Execution execution(Long runId) {
        return registry.execution(runId);
    }

    boolean cancelled(Long runId) {
        return rootCancelled.getAsBoolean() || execution(runId).isStopRequested();
    }

    boolean consumeNotification(Long childRunId) {
        return registry.consumeNotification(childRunId);
    }

    AgentLoop.UpdateSource updates() {
        return registry;
    }

    AgentLoop.UpdateSource updates(Execution child) {
        return ChildRunWorker.updates(child);
    }

    boolean awaitIdle() {
        return registry.awaitIdle();
    }

    void failSettlement(Execution child, Throwable failure) {
        registry.failSettlement(child, failure);
    }

    void close() {
        registry.close();
    }

    AgentLoop.Metrics totalMetrics() {
        return registry.totalMetrics();
    }

    boolean reserve(Execution child) {
        return registry.reserve(child);
    }

    boolean reserveContinuation(Execution child) {
        return registry.reserveContinuation(child);
    }

    boolean requestStop(Execution child) {
        return registry.requestStop(child);
    }

    boolean markCommandsCancelled(Long runId) {
        return registry.markCommandsCancelled(runId);
    }

    boolean publishFinish(Execution child) {
        return registry.publishFinish(child);
    }

    private static ToolOutput queueFull() {
        return ToolOutput.error("SUBAGENT_QUEUE_FULL", "Subagent execution queue is full; retry later");
    }

    private static ToolOutput accepted(String runId, boolean queued) {
        if (queued) {
            return ToolOutput.ok("Queued message for running subagent (runId=" + runId + ").");
        }
        return ToolOutput.ok("Resumed subagent with message (runId=" + runId + ").");
    }

    private static Long parseId(String value) {
        try {
            return Long.valueOf(value == null ? "" : value);
        } catch (IllegalArgumentException exception) {
            throw new IllegalArgumentException("Invalid subagent runId");
        }
    }

    /**
     * 子 Agent 的对话、工具集与停止状态；由本模块独占。
     */
    static final class Execution {
        final AgentRunEntity run;
        final AgentLoop.Conversation conversation;
        final Long initialWorkspaceId;
        private final ArrayDeque<String> messages = new ArrayDeque<>();
        private CompletableFuture<AgentRunEntity> completion = new CompletableFuture<>();
        private volatile Thread worker;
        private volatile boolean busy;
        private volatile boolean stopRequested;
        private boolean reservationHeld;
        private boolean finishing;
        private boolean turnFinished;

        Execution(
            AgentRunEntity run,
            AgentLoop.Conversation conversation,
            Long selectedWorkspace) {
            this.run = run;
            this.conversation = conversation;
            this.initialWorkspaceId = selectedWorkspace;
        }

        boolean isBusy() {
            return busy;
        }

        boolean isStopRequested() {
            return stopRequested;
        }

        synchronized boolean isFinishing() {
            return finishing;
        }

        synchronized void schedule() {
            busy = true;
            stopRequested = false;
            finishing = false;
            turnFinished = false;
        }

        synchronized boolean beginWorker() {
            if (!busy || stopRequested || Thread.currentThread().isInterrupted()) return false;
            worker = Thread.currentThread();
            return true;
        }

        synchronized void enqueueMessage(String message) {
            if (message != null && !message.isBlank()) messages.addLast(message);
        }

        synchronized List<String> drainMessages() {
            if (messages.isEmpty()) return List.of();
            List<String> result = new ArrayList<>(messages);
            messages.clear();
            return result;
        }

        synchronized void resumeConversation(String message) {
            stopRequested = false;
            if (message != null && !message.isBlank()) conversation.addUserMessage(message);
            completion = new CompletableFuture<>();
        }

        void requestStop() {
            stopRequested = true;
            Thread active = worker;
            if (active != null) active.interrupt();
        }

        synchronized void holdReservation() {
            reservationHeld = true;
        }

        synchronized boolean releaseReservation() {
            if (!reservationHeld) return false;
            reservationHeld = false;
            return true;
        }

        synchronized boolean beginFinishing() {
            if (turnFinished || finishing) return false;
            finishing = true;
            return true;
        }

        synchronized void finishTurn(Throwable failure) {
            finishing = false;
            turnFinished = true;
            busy = false;
            worker = null;
            if (failure == null) completion.complete(run);
            else completion.completeExceptionally(failure);
            notifyAll();
        }

        AgentRunEntity await(long timeout, TimeUnit unit) {
            try {
                return completion().get(timeout, unit);
            } catch (TimeoutException exception) {
                return null;
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                return null;
            } catch (ExecutionException exception) {
                throw new IllegalStateException("等待子 Agent 失败", exception.getCause());
            }
        }

        private synchronized CompletableFuture<AgentRunEntity> completion() {
            return completion;
        }
    }
}
