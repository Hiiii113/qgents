package qg.qgent.harness.runtime;

import qg.qgent.harness.entity.AgentRunEntity;
import qg.qgent.harness.entity.FailureCode;
import qg.qgent.harness.entity.RunStatus;
import qg.qgent.harness.metrics.HarnessMetrics;
import qg.qgent.harness.model.ModelMessage;
import qg.qgent.harness.model.ModelMessage.UserMessage;
import qg.qgent.harness.service.AgentRunService;
import qg.qgent.harness.tool.ToolCallback;
import qg.qgent.harness.tool.ToolOutput;

import java.util.*;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

/**
 * 根运行派发的子 Agent。
 * <p>
 * 容量、排队、续接、停止和完成通知全部在这一个状态机里；收尾顺序由 {@link RunLifecycle} 统一。
 * 根运行只提供取消信号、子 Agent 的工具集和对话工厂。
 */
final class ChildRuns {
    // 注入父 Agent 历史的结果上限（含截断标记）；完整结果仍保存在子运行记录里。
    private static final int NOTIFIED_RESULT_LIMIT = 4000;
    private static final String NOTIFIED_RESULT_TRUNCATED =
        "\n...[truncated; full result saved in subagent run record]";

    private final Long rootRunId;
    private final int limit;
    private final Executor executor;
    private final AgentRunService runs;
    private final RunLifecycle lifecycle;
    private final BooleanSupplier rootCancelled;
    private final AgentLoop loop;
    private final Function<Execution, List<ToolCallback>> tools;
    private final Function<AgentRunEntity, RunStreamSink> sinks;
    private final HarnessMetrics metrics;

    private final Map<Long, Execution> children = new ConcurrentHashMap<>();
    private final Set<Long> cancelledCommands = ConcurrentHashMap.newKeySet();

    private final Object lock = new Object();
    private final Map<Long, ModelMessage> notifications = new LinkedHashMap<>();
    // 与 notifications 同一把锁，保证最终通知与“没有活动子 Agent”同时可见。
    private int active;
    private volatile boolean closing;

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
        this(
            rootRunId,
            limit,
            executor,
            runs,
            lifecycle,
            rootCancelled,
            loop,
            tools,
            sinks,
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
        this.rootRunId = rootRunId;
        this.limit = limit;
        this.executor = executor;
        this.runs = runs;
        this.lifecycle = lifecycle;
        this.rootCancelled = rootCancelled;
        this.loop = loop;
        this.tools = tools;
        this.sinks = sinks;
        this.metrics = metrics;
    }

    ToolOutput start(
        AgentRunEntity parent,
        String instruction,
        Long workspaceId,
        Function<String, AgentLoop.Conversation> conversation) {
        if (!hasCapacity()) {
            return ToolOutput.error(
                "SUBAGENT_LIMIT_REACHED",
                "Concurrent subagent limit reached; wait for or reuse an existing subagent");
        }
        AgentRunEntity run = runs.startChild(parent, instruction, workspaceId);
        if (loop.modelName() != null && !loop.modelName().isBlank()) {
            run.setModelName(loop.modelName());
            runs.save(run);
        }
        Execution child = new Execution(run, conversation.apply(instruction), workspaceId);
        if (!reserve(child)) {
            runs.finish(run, RunStatus.FAILED, "同时运行的子 Agent 已达到上限", 0);
            return ToolOutput.error(
                "SUBAGENT_LIMIT_REACHED",
                "Concurrent subagent limit reached; wait for or reuse an existing subagent");
        }
        try {
            submit(child);
        } catch (RejectedExecutionException exception) {
            finish(child, RunStatus.FAILED, "子 Agent 执行队列已满，请稍后重试", 0, null);
            return ToolOutput.error(
                "SUBAGENT_QUEUE_FULL", "Subagent execution queue is full; retry later");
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
            runs.resume(child.run, message);
            try {
                submit(child);
            } catch (RejectedExecutionException exception) {
                finish(child, RunStatus.FAILED, "子 Agent 执行队列已满，请稍后重试", 0, null);
                return ToolOutput.error(
                    "SUBAGENT_QUEUE_FULL", "Subagent execution queue is full; retry later");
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
        Execution child = require(runId);
        if (!waiting) consumeNotification(child.run.getId());
        StringBuilder out = new StringBuilder();
        out.append("Subagent ")
            .append(child.run.getId())
            .append(" status=")
            .append(child.run.getStatus().name());
        if (waiting) {
            out.append(" (still running; call wait_subagent again to continue waiting)");
        }
        // 反复查询与完成通知使用同一上限，避免重复注入超大子结果。
        String bounded = boundedResult(child.run.getResult());
        if (!bounded.isEmpty()) {
            out.append('\n').append(bounded);
        } else {
            out.append('.');
        }
        return ToolOutput.ok(out.toString());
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
        children.values().forEach(child -> lifecycle.cancelled(child.run));
        synchronized (lock) {
            lock.notifyAll();
        }
    }

    Execution require(String runId) {
        Execution child = children.get(parseId(runId));
        if (child == null) {
            throw new IllegalArgumentException("Subagent does not belong to the current root run");
        }
        return child;
    }

    Execution execution(Long runId) {
        return children.get(runId);
    }

    boolean cancelled(Long runId) {
        return rootCancelled.getAsBoolean() || execution(runId).isStopRequested();
    }

    boolean consumeNotification(Long childRunId) {
        synchronized (lock) {
            return notifications.remove(childRunId) != null;
        }
    }

    /**
     * 根 loop 接收子 Agent 完成通知，等待期间不轮询存储。
     */
    AgentLoop.UpdateSource updates() {
        return new AgentLoop.UpdateSource() {
            public List<ModelMessage> drain() {
                return drainNotifications();
            }

            public List<ModelMessage> awaitNext() {
                synchronized (lock) {
                    while (notifications.isEmpty()
                        && active > 0
                        && !closing
                        && !rootCancelled.getAsBoolean()) {
                        try {
                            lock.wait();
                        } catch (InterruptedException exception) {
                            Thread.currentThread().interrupt();
                            return List.of();
                        }
                    }
                }
                return drainNotifications();
            }
        };
    }

    AgentLoop.UpdateSource updates(Execution child) {
        return new AgentLoop.UpdateSource() {
            public List<ModelMessage> drain() {
                return child.drainMessages().stream()
                    .<ModelMessage>map(UserMessage::new)
                    .toList();
            }

            public List<ModelMessage> awaitNext() {
                return List.of();
            }
        };
    }

    /**
     * 根运行收尾：等待全部子 Agent 结算。
     */
    void awaitIdle() {
        boolean interrupted = false;
        synchronized (lock) {
            while (active > 0) {
                try {
                    lock.wait();
                } catch (InterruptedException exception) {
                    interrupted = true;
                }
            }
        }
        if (interrupted) Thread.currentThread().interrupt();
    }

    void close() {
        closing = true;
        synchronized (lock) {
            lock.notifyAll();
        }
    }

    /**
     * 汇总所有子运行的用量和耗时，供根运行结算时一并记账。
     */
    AgentLoop.Metrics totalMetrics() {
        AgentLoop.Metrics sum = AgentLoop.Metrics.ZERO;
        for (Execution child : children.values()) {
            AgentRunEntity run = child.run;
            sum =
                sum.plus(
                    new AgentLoop.Metrics(
                        run.getPromptTokens() == null ? 0L : run.getPromptTokens(),
                        run.getCompletionTokens() == null ? 0L : run.getCompletionTokens(),
                        run.getCachedTokens() == null ? 0L : run.getCachedTokens(),
                        run.getReasoningTokens() == null ? 0L : run.getReasoningTokens(),
                        null,
                        run.getModelTimeMs() == null ? 0L : run.getModelTimeMs(),
                        run.getToolTimeMs() == null ? 0L : run.getToolTimeMs(),
                        run.getToolCalls() == null ? 0 : run.getToolCalls(),
                        run.getFailedToolCalls() == null ? 0 : run.getFailedToolCalls()));
        }
        return sum;
    }

    boolean reserve(Execution child) {
        synchronized (child) {
            synchronized (lock) {
                if (!hasCapacity()) return false;
                active++;
                child.holdReservation();
                children.put(child.run.getId(), child);
                return true;
            }
        }
    }

    boolean reserveContinuation(Execution child) {
        synchronized (child) {
            synchronized (lock) {
                if (!hasCapacity()) return false;
                active++;
                child.holdReservation();
                cancelledCommands.remove(child.run.getId());
                return true;
            }
        }
    }

    private boolean hasCapacity() {
        synchronized (lock) {
            return !closing && !rootCancelled.getAsBoolean() && active < limit;
        }
    }

    boolean requestStop(Execution child) {
        synchronized (lock) {
            if (!child.isBusy() || child.isStopRequested()) return false;
            child.requestStop();
            return true;
        }
    }

    boolean markCommandsCancelled(Long runId) {
        return cancelledCommands.add(runId);
    }

    private void submit(Execution child) {
        java.util.concurrent.FutureTask<Void> task =
            new java.util.concurrent.FutureTask<>(() -> {
                runChild(child);
                return null;
            });
        child.schedule();
        executor.execute(task);
    }

    private void runChild(Execution child) {
        long startNanos = metrics.runStarted(false);
        RunStatus observedStatus = RunStatus.FAILED;
        int totalRounds = 0;
        try {
            if (!child.beginWorker()) {
                observedStatus = RunStatus.CANCELLED;
                finish(child, RunStatus.CANCELLED, "子 Agent 已停止", 0, null);
                return;
            }
            RunStreamSink sink = sinks.apply(child.run);
            try {
                while (true) {
                    AgentLoop.Result result = null;
                    RuntimeException failure = null;
                    try {
                        result =
                            loop.run(
                                child.run.getId(),
                                child.conversation,
                                () -> tools.apply(child),
                                () -> rootCancelled.getAsBoolean() || child.isStopRequested(),
                                updates(child),
                                sink);
                        totalRounds += result.rounds();
                        child.run.addMetrics(result.metrics(), loop.modelName());
                        child.run.setFailureCode(result.success() ? null : result.failureCode());
                    } catch (RuntimeException exception) {
                        failure = exception;
                        // 未分类异常同样结算已执行轮次与累计用量：最昂贵的失败也要有账单。
                        if (exception instanceof LoopFailure loopFailure) {
                            AgentLoop.Result settled = loopFailure.snapshot();
                            totalRounds += settled.rounds();
                            child.run.addMetrics(settled.metrics(), loop.modelName());
                        }
                    }
                    RunStatus finishStatus;
                    String finishResult;
                    synchronized (child) {
                        String pending =
                            child.drainMessages().stream()
                                .reduce((first, next) -> first + "\n\n" + next)
                                .orElse(null);
                        if (!rootCancelled.getAsBoolean()
                            && !child.isStopRequested()
                            && pending != null) {
                            child.conversation.addUserMessage(pending);
                            runs.resume(child.run, pending);
                            continue;
                        }
                        finishStatus =
                            rootCancelled.getAsBoolean() || child.isStopRequested()
                                ? RunStatus.CANCELLED
                                : failure == null && result.success()
                                  ? RunStatus.SUCCEEDED
                                  : RunStatus.FAILED;
                        finishResult = failure == null ? result.text() : failure(failure);
                        if (failure != null) child.run.setFailureCode(FailureCode.AGENT_FAILURE);
                        if (!child.beginFinishing()) {
                            observedStatus = finishStatus;
                            break;
                        }
                    }
                    observedStatus = lifecycle.finish(child.run, finishStatus, finishResult, totalRounds);
                    sink.finished();
                    return;
                }
            } catch (RuntimeException exception) {
                child.run.setFailureCode(FailureCode.AGENT_FAILURE);
                observedStatus =
                    rootCancelled.getAsBoolean() || child.isStopRequested()
                        ? RunStatus.CANCELLED
                        : RunStatus.FAILED;
                finish(child, observedStatus, failure(exception), totalRounds, sink);
            }
        } finally {
            metrics.runFinished(
                false,
                child.run.getStatus() != null ? child.run.getStatus() : observedStatus,
                loop.modelName(),
                totalRounds,
                startNanos);
        }
    }

    private void finish(
        Execution child,
        RunStatus status,
        String result,
        int rounds,
        RunStreamSink sink) {
        synchronized (child) {
            if (!child.beginFinishing()) return;
        }
        lifecycle.finish(child.run, status, result, rounds);
        if (sink != null) sink.finished();
    }

    boolean publishFinish(Execution child) {
        synchronized (child) {
            synchronized (lock) {
                if ((rootCancelled.getAsBoolean() || child.isStopRequested())
                    && child.run.getStatus() != RunStatus.CANCELLED) {
                    return false;
                }
                notifications.put(
                    child.run.getId(),
                    new UserMessage(
                        "<subagent_notification source=\"subagent\" run_id=\""
                            + child.run.getId()
                            + "\" status=\""
                            + child.run.getStatus()
                            + "\">\nSubagent "
                            + child.run.getId()
                            + " finished with status "
                            + child.run.getStatus()
                            + ".\nResult:\n"
                            + boundedResult(child.run.getResult())
                            + "\n</subagent_notification>"));
                if (child.releaseReservation()) active--;
                child.finishTurn(child.run);
                lock.notifyAll();
                return true;
            }
        }
    }

    /**
     * 只截断注入父 Agent 历史或状态读取的那份结果；子运行记录保留完整正文。
     */
    private static String boundedResult(String result) {
        if (result == null) return "";
        if (result.length() <= NOTIFIED_RESULT_LIMIT) return result;
        int cut = NOTIFIED_RESULT_LIMIT - NOTIFIED_RESULT_TRUNCATED.length();
        // 不劈开 UTF-16 代理对（emoji 等），否则父历史里会留下半个字符。
        if (Character.isHighSurrogate(result.charAt(cut - 1))
            && Character.isLowSurrogate(result.charAt(cut))) {
            cut--;
        }
        return result.substring(0, cut) + NOTIFIED_RESULT_TRUNCATED;
    }

    private List<ModelMessage> drainNotifications() {
        synchronized (lock) {
            if (notifications.isEmpty()) return List.of();
            List<ModelMessage> result = new ArrayList<>(notifications.values());
            notifications.clear();
            return result;
        }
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

    private static String failure(RuntimeException exception) {
        String message = exception.getMessage();
        return "Agent 执行失败：" + (message == null || message.isBlank() ? "请稍后重试" : message);
    }

    /**
     * 子 Agent 的对话、工具集与停止状态；由本模块独占。
     */
    static final class Execution {
        final AgentRunEntity run;
        final AgentLoop.Conversation conversation;
        final Long initialWorkspaceId;
        private final java.util.ArrayDeque<String> messages = new java.util.ArrayDeque<>();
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

        synchronized void finishTurn(AgentRunEntity result) {
            finishing = false;
            turnFinished = true;
            busy = false;
            worker = null;
            completion.complete(result);
            notifyAll();
        }

        AgentRunEntity await(long timeout, TimeUnit unit) {
            try {
                return completion().get(timeout, unit);
            } catch (java.util.concurrent.TimeoutException exception) {
                return null;
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                return null;
            } catch (java.util.concurrent.ExecutionException exception) {
                throw new IllegalStateException("等待子 Agent 失败", exception.getCause());
            }
        }

        private synchronized CompletableFuture<AgentRunEntity> completion() {
            return completion;
        }
    }
}
