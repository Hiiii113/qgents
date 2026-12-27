package qg.qgent.harness.runtime;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import qg.qgent.harness.entity.AgentRunEntity;
import qg.qgent.harness.entity.FailureCode;
import qg.qgent.harness.entity.RunStatus;
import qg.qgent.harness.metrics.HarnessMetrics;
import qg.qgent.harness.model.ModelMessage;
import qg.qgent.harness.model.ModelMessage.UserMessage;
import qg.qgent.harness.runtime.ChildRuns.Execution;
import qg.qgent.harness.service.AgentRunService;
import qg.qgent.harness.tool.ToolCallback;

import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

/**
 * 调度子 Agent 的模型循环，结算轮次与用量。
 */
final class ChildRunWorker {
    private static final Logger log = LoggerFactory.getLogger(ChildRunWorker.class);

    private final Executor executor;
    private final AgentRunService runs;
    private final RunLifecycle lifecycle;
    private final BooleanSupplier rootCancelled;
    private final AgentLoop loop;
    private final Function<Execution, List<ToolCallback>> tools;
    private final Function<AgentRunEntity, RunStreamSink> sinks;
    private final HarnessMetrics metrics;

    ChildRunWorker(
        Executor executor,
        AgentRunService runs,
        RunLifecycle lifecycle,
        BooleanSupplier rootCancelled,
        AgentLoop loop,
        Function<Execution, List<ToolCallback>> tools,
        Function<AgentRunEntity, RunStreamSink> sinks,
        HarnessMetrics metrics) {
        this.executor = executor;
        this.runs = runs;
        this.lifecycle = lifecycle;
        this.rootCancelled = rootCancelled;
        this.loop = loop;
        this.tools = tools;
        this.sinks = sinks;
        this.metrics = metrics;
    }

    boolean submit(Execution child) {
        FutureTask<Void> task =
            new FutureTask<>(() -> {
                runChild(child);
                return null;
            });
        child.schedule();
        try {
            executor.execute(task);
            return true;
        } catch (RejectedExecutionException exception) {
            finish(child, RunStatus.FAILED, "子 Agent 执行队列已满，请稍后重试", 0, null);
            return false;
        }
    }

    private void runChild(Execution child) {
        long startNanos = metrics.runStarted(false);
        RunStatus observedStatus = RunStatus.FAILED;
        int totalRounds = 0;
        try {
            if (!child.beginWorker()) {
                observedStatus = finish(child, RunStatus.CANCELLED, "子 Agent 已停止", 0, null);
                return;
            }
            RunStreamSink sink = null;
            try {
                sink = sinks.apply(child.run);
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
                    observedStatus = finishClaimed(child, finishStatus, finishResult, totalRounds, sink);
                    return;
                }
            } catch (RuntimeException exception) {
                child.run.setFailureCode(FailureCode.AGENT_FAILURE);
                observedStatus =
                    rootCancelled.getAsBoolean() || child.isStopRequested()
                        ? RunStatus.CANCELLED
                        : RunStatus.FAILED;
                observedStatus = finish(child, observedStatus, failure(exception), totalRounds, sink);
            }
        } finally {
            metrics.runFinished(
                false,
                observedStatus,
                loop.modelName(),
                totalRounds,
                startNanos);
        }
    }

    private RunStatus finish(
        Execution child,
        RunStatus status,
        String result,
        int rounds,
        RunStreamSink sink) {
        if (!child.beginFinishing()) return child.run.getStatus();
        return finishClaimed(child, status, result, rounds, sink);
    }

    private RunStatus finishClaimed(
        Execution child, RunStatus status, String result, int rounds, RunStreamSink sink) {
        Integer previousRounds = child.run.getRounds();
        try {
            try {
                status = lifecycle.finish(child.run, status, result, rounds);
            } catch (RuntimeException exception) {
                log.warn("Retrying child run settlement, runId={}", child.run.getId(), exception);
                child.run.setRounds(previousRounds);
                child.run.setFailureCode(FailureCode.AGENT_FAILURE);
                status = lifecycle.finish(child.run, RunStatus.FAILED, failure(exception), rounds);
            }
        } catch (RuntimeException | Error failure) {
            log.error("Child run settlement failed, runId={}", child.run.getId(), failure);
            child.run.setStatus(RunStatus.FAILED);
            child.run.setFailureCode(FailureCode.AGENT_FAILURE);
            lifecycle.failChildSettlement(child, failure);
            status = RunStatus.FAILED;
        }
        if (sink != null) {
            try {
                sink.finished();
            } catch (RuntimeException failure) {
                log.warn("Child run stream finalization failed, runId={}", child.run.getId(), failure);
            }
        }
        return status;
    }

    static AgentLoop.UpdateSource updates(Execution child) {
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

    private static String failure(RuntimeException exception) {
        String message = exception.getMessage();
        return "Agent 执行失败：" + (message == null || message.isBlank() ? "请稍后重试" : message);
    }
}
