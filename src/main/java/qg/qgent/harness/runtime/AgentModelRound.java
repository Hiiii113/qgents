package qg.qgent.harness.runtime;

import static qg.qgent.harness.runtime.AgentLoop.cancelledResult;
import static qg.qgent.harness.runtime.AgentLoop.stopped;
import static qg.qgent.harness.runtime.RunMetricsCollector.elapsedMs;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import qg.qgent.harness.entity.FailureCode;
import qg.qgent.harness.metrics.HarnessMetrics;
import qg.qgent.harness.model.ModelClient;
import qg.qgent.harness.model.ModelFailureException;
import qg.qgent.harness.model.ModelMessage;
import qg.qgent.harness.model.ModelMessage.AssistantMessage;
import qg.qgent.harness.runtime.AgentLoop.Conversation;
import qg.qgent.harness.runtime.AgentLoop.Result;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * 同一段运行内的模型轮次、上下文预算与恢复。续接对话时重新建立预算和用量锚点。
 */
final class AgentModelRound {
    private static final Logger log = LoggerFactory.getLogger(AgentLoop.class);
    // 截断的工具调用参数不完整，执行只会得到误导性错误；先让模型自己缩小一步再重试。
    private static final int MAX_TRUNCATION_RECOVERIES = 2;
    private static final String TRUNCATION_RECOVERY_GUIDE =
        "<recovery_notice source=\"runtime\">\n"
            + "Your previous response was truncated at max_tokens, so its incomplete tool calls were discarded and not executed. "
            + "Split large edits or outputs into smaller steps and retry (for example, break edit_file changes into smaller edits instead of writing an entire large file in one call).\n"
            + "</recovery_notice>";

    private final Long runId;
    private final ModelClient model;
    private final Supplier<String> modelName;
    private final HarnessMetrics metrics;
    private final Duration modelCallTimeout;
    private final Conversation conversation;
    private final RunStreamSink sink;
    private final BooleanSupplier cancelled;
    private final RunMetricsCollector runMetrics;
    private final ContextBudget budget;
    private int truncationRecoveries;

    AgentModelRound(
        Long runId,
        ModelClient model,
        Supplier<String> modelName,
        HarnessMetrics metrics,
        Duration modelCallTimeout,
        Conversation conversation,
        RunStreamSink sink,
        BooleanSupplier cancelled,
        RunMetricsCollector runMetrics) {
        this.runId = runId;
        this.model = model;
        this.modelName = modelName;
        this.metrics = metrics;
        this.modelCallTimeout = modelCallTimeout;
        this.conversation = conversation;
        this.sink = sink;
        this.cancelled = cancelled;
        this.runMetrics = runMetrics;
        this.budget = new ContextBudget(model.contextWindow());
    }

    Outcome run(int round, List<ModelClient.ToolDefinition> toolDefinitions) {
        ContextBudget.FoldOutcome foldOutcome = foldHistoryIfOverBudget(round, toolDefinitions);
        if (foldOutcome.tokensAfter() >= budget.thresholdTokens(ContextBudget.COMPACT_THRESHOLD)) {
            CompactionOutcome compaction = compactHistory(round, "threshold", toolDefinitions);
            if (compaction.terminalResult() != null) {
                return Outcome.finished(compaction.terminalResult());
            }
        }
        List<ModelMessage> sentHistory = conversation.history();
        sink.roundStarted();
        AtomicReference<Long> roundFirstTokenMs = new AtomicReference<>();
        MainModelOutcome mainCall =
            callMainModelWithOverflowRecovery(round, sentHistory, toolDefinitions, roundFirstTokenMs);
        if (mainCall.terminalResult() != null) {
            return Outcome.finished(mainCall.terminalResult());
        }
        long elapsedNanos = mainCall.elapsedNanos();
        ModelClient.Reply reply = mainCall.reply();
        if (roundFirstTokenMs.get() != null) {
            metrics.recordLlmTtft(modelName.get(), roundFirstTokenMs.get());
        }
        if (reply != null) {
            runMetrics.addUsage(reply.usage());
            reportUsage(reply.usage());
            budget.recordModelReply(conversation.systemPrompt(), mainCall.sentHistory(), toolDefinitions, reply);
        }
        if (stopped(cancelled)) {
            metrics.recordLlmCall(
                modelName.get(), "cancelled", elapsedNanos, reply == null ? null : reply.usage());
            return Outcome.finished(cancelledResult(round, runMetrics));
        }
        if (reply == null || reply.message() == null) {
            metrics.recordLlmCall(
                modelName.get(), "empty", elapsedNanos, reply == null ? null : reply.usage());
            return Outcome.finished(
                new Result(false, "模型没有返回有效回复", round, runMetrics.snapshot(), FailureCode.AGENT_FAILURE));
        }
        if ("length".equalsIgnoreCase(reply.finishReason())) {
            metrics.recordLlmCall(modelName.get(), "truncated", elapsedNanos, reply.usage());
            return recoverTruncation(round, reply.message());
        }

        // 正常轮次说明截断已恢复；计数只统计“连续”截断，失败文案才准确。
        truncationRecoveries = 0;
        AssistantMessage assistant = reply.message();
        if (assistant.toolCalls().isEmpty() && (assistant.text() == null || assistant.text().isBlank())) {
            metrics.recordLlmCall(modelName.get(), "empty", elapsedNanos, reply.usage());
            return Outcome.finished(
                new Result(false, "模型返回了空回复", round, runMetrics.snapshot(), FailureCode.AGENT_FAILURE));
        }
        metrics.recordLlmCall(modelName.get(), "ok", elapsedNanos, reply.usage());
        conversation.append(assistant);
        return new Outcome(assistant, null);
    }

    private Outcome recoverTruncation(int round, AssistantMessage assistant) {
        String text = assistant.text();
        if (assistant.toolCalls().isEmpty() && text != null && !text.isBlank()) {
            conversation.append(assistant);
            return Outcome.finished(
                new Result(true, text + AgentLoop.TRUNCATED_TEXT_MARKER, round, runMetrics.snapshot()));
        }
        if (truncationRecoveries >= MAX_TRUNCATION_RECOVERIES) {
            return Outcome.finished(
                new Result(
                    false,
                    "模型回复连续被截断（已重试 " + MAX_TRUNCATION_RECOVERIES + " 次），请缩小问题范围后重试",
                    round,
                    runMetrics.snapshot(),
                    FailureCode.AGENT_FAILURE));
        }
        truncationRecoveries++;
        conversation.append(new ModelMessage.UserMessage(TRUNCATION_RECOVERY_GUIDE));
        return Outcome.RETRY;
    }

    record Outcome(AssistantMessage assistant, Result terminalResult) {
        private static final Outcome RETRY = new Outcome(null, null);

        private static Outcome finished(Result result) {
            return new Outcome(null, result);
        }
    }

    /**
     * 达到上下文窗口 80% 时批量折叠较早的大型工具结果；折叠没有带来变化就不记轮次，也不改写历史。
     */
    private ContextBudget.FoldOutcome foldHistoryIfOverBudget(
        int round,
        List<ModelClient.ToolDefinition> toolDefinitions) {
        ContextBudget.FoldOutcome outcome =
            budget.foldIfDue(round, conversation.systemPrompt(), conversation.history(), toolDefinitions);
        if (outcome.folded()) {
            conversation.replaceHistory(outcome.history());
            log.debug(
                "context folded runId={} round={} tokensBefore={} tokensAfter={} window={}",
                runId,
                round,
                outcome.tokensBefore(),
                outcome.tokensAfter(),
                budget.contextWindow());
        }
        return outcome;
    }

    /**
     * 调用当前模型把最近 6 轮之前的历史压缩为单条内存摘要；无可压缩历史时不发起调用。
     */
    private CompactionOutcome compactHistory(
        int round,
        String trigger,
        List<ModelClient.ToolDefinition> toolDefinitions) {
        List<ModelMessage> currentHistory = conversation.history();
        Optional<ContextCompactor.Plan> maybePlan =
            ContextCompactor.prepare(currentHistory, budget.recentBoundary(currentHistory));
        if (maybePlan.isEmpty()) {
            return CompactionOutcome.notCompactable();
        }
        ContextCompactor.Plan plan = maybePlan.get();
        long tokensBefore =
            budget.estimateTokens(conversation.systemPrompt(), currentHistory, toolDefinitions);
        // 摘要不向实时正文流推送，也不改写面向用户的首字延迟。
        ModelCallAttempt attempt =
            timedModelCall(
                plan.toRequest(budget.contextWindow()),
                RunStreamSink.NONE,
                null);
        ModelCall call = attempt.call();
        long elapsedNanos = attempt.elapsedNanos();
        if (call.failureCode() != null) {
            metrics.recordLlmCall(
                modelName.get(),
                call.failureCode() == FailureCode.UPSTREAM_TIMEOUT ? "timeout" : "error",
                elapsedNanos,
                null);
            String reason =
                call.contextLengthExceeded()
                    ? "上下文长度超出模型上限，压缩历史失败，请缩小问题范围后重试"
                    : failureText(call.failureCode());
            return CompactionOutcome.failed(
                new Result(false, reason, round, runMetrics.snapshot(), call.failureCode()));
        }
        ModelClient.Reply reply = call.reply();
        if (reply != null) {
            runMetrics.addUsage(reply.usage());
            reportUsage(reply.usage());
        }
        if (stopped(cancelled)) {
            metrics.recordLlmCall(
                modelName.get(), "cancelled", elapsedNanos, reply == null ? null : reply.usage());
            return CompactionOutcome.failed(cancelledResult(round, runMetrics));
        }
        String summaryText = reply == null || reply.message() == null ? null : reply.message().text();
        boolean truncated = reply != null && "length".equalsIgnoreCase(reply.finishReason());
        if (truncated || summaryText == null || summaryText.isBlank()) {
            metrics.recordLlmCall(
                modelName.get(),
                truncated ? "truncated" : "empty",
                elapsedNanos,
                reply == null ? null : reply.usage());
            return CompactionOutcome.failed(
                new Result(
                    false,
                    "上下文压缩未生成有效摘要，请缩小问题范围后重试",
                    round,
                    runMetrics.snapshot(),
                    FailureCode.AGENT_FAILURE));
        }
        metrics.recordLlmCall(modelName.get(), "ok", elapsedNanos, reply.usage());
        List<ModelMessage> compacted = plan.apply(summaryText);
        conversation.replaceHistory(compacted);
        budget.resetAnchor();
        long tokensAfter =
            budget.estimateTokens(conversation.systemPrompt(), compacted, toolDefinitions);
        log.debug(
            "context compacted runId={} round={} trigger={} tokensBefore={} tokensAfter={} window={}",
            runId,
            round,
            trigger,
            tokensBefore,
            tokensAfter,
            budget.contextWindow());
        return CompactionOutcome.succeeded();
    }

    /**
     * 主模型调用；当上游明确报上下文长度超限时尝试压缩旧历史并重试一次，不可压缩或再次失败则明确终止。
     */
    private MainModelOutcome callMainModelWithOverflowRecovery(
        int round,
        List<ModelMessage> initialSentHistory,
        List<ModelClient.ToolDefinition> toolDefinitions,
        AtomicReference<Long> roundFirstTokenMs) {
        ModelCallAttempt first =
            executeMainModelCall(initialSentHistory, toolDefinitions, roundFirstTokenMs);
        ModelCall call = first.call();
        if (call.failureCode() == null) {
            return MainModelOutcome.succeeded(call.reply(), initialSentHistory, first.elapsedNanos());
        }
        metrics.recordLlmCall(
            modelName.get(),
            call.failureCode() == FailureCode.UPSTREAM_TIMEOUT ? "timeout" : "error",
            first.elapsedNanos(),
            null);
        if (!call.contextLengthExceeded()) {
            return MainModelOutcome.failed(
                new Result(
                    false,
                    failureText(call.failureCode()),
                    round,
                    runMetrics.snapshot(),
                    call.failureCode()));
        }
        if (stopped(cancelled)) {
            return MainModelOutcome.failed(cancelledResult(round, runMetrics));
        }
        if (call.emitted()) {
            return MainModelOutcome.failed(
                new Result(
                    false,
                    "上下文长度超出模型上限，请缩小问题范围后重试",
                    round,
                    runMetrics.snapshot(),
                    FailureCode.AGENT_FAILURE));
        }
        CompactionOutcome compaction = compactHistory(round, "overflow", toolDefinitions);
        if (compaction.terminalResult() != null) {
            return MainModelOutcome.failed(compaction.terminalResult());
        }
        if (!compaction.compacted()) {
            return MainModelOutcome.failed(
                new Result(
                    false,
                    "上下文长度超出模型上限，且无可继续压缩的历史，请缩小问题范围后重试",
                    round,
                    runMetrics.snapshot(),
                    FailureCode.AGENT_FAILURE));
        }
        List<ModelMessage> retriedHistory = conversation.history();
        ModelCallAttempt retry =
            executeMainModelCall(retriedHistory, toolDefinitions, roundFirstTokenMs);
        ModelCall retryCall = retry.call();
        if (retryCall.failureCode() != null) {
            metrics.recordLlmCall(
                modelName.get(),
                retryCall.failureCode() == FailureCode.UPSTREAM_TIMEOUT ? "timeout" : "error",
                retry.elapsedNanos(),
                null);
            String reason =
                retryCall.contextLengthExceeded()
                    ? "上下文长度超出模型上限，压缩历史并重试后仍超限，请缩小问题范围后重试"
                    : failureText(retryCall.failureCode());
            return MainModelOutcome.failed(
                new Result(false, reason, round, runMetrics.snapshot(), retryCall.failureCode()));
        }
        return MainModelOutcome.succeeded(retryCall.reply(), retriedHistory, retry.elapsedNanos());
    }

    private ModelCallAttempt executeMainModelCall(
        List<ModelMessage> sentHistory,
        List<ModelClient.ToolDefinition> toolDefinitions,
        AtomicReference<Long> roundFirstTokenMs) {
        List<ModelMessage> messages = new ArrayList<>(sentHistory.size() + 1);
        messages.add(new ModelMessage.SystemMessage(conversation.systemPrompt()));
        messages.addAll(sentHistory);
        return timedModelCall(
            new ModelClient.Request(messages, toolDefinitions),
            sink,
            roundFirstTokenMs);
    }

    private ModelCallAttempt timedModelCall(
        ModelClient.Request request,
        RunStreamSink sink,
        AtomicReference<Long> roundFirstTokenMs) {
        long modelStartNanos = System.nanoTime();
        try {
            ModelCall call = callModel(request, sink, modelStartNanos, roundFirstTokenMs);
            long elapsedNanos = System.nanoTime() - modelStartNanos;
            runMetrics.addModelNanos(elapsedNanos);
            return new ModelCallAttempt(call, elapsedNanos);
        } catch (RuntimeException exception) {
            long elapsedNanos = System.nanoTime() - modelStartNanos;
            runMetrics.addModelNanos(elapsedNanos);
            metrics.recordLlmCall(modelName.get(), "error", elapsedNanos, null);
            throw exception;
        }
    }

    private ModelCall callModel(
        ModelClient.Request request,
        RunStreamSink sink,
        long modelStartNanos,
        AtomicReference<Long> roundFirstTokenMs) {
        AtomicBoolean emitted = new AtomicBoolean();
        try {
            ModelClient.Reply reply = model.stream(
                request,
                text -> {
                    if (stopped(cancelled)) return;
                    emitted.set(true);
                    if (roundFirstTokenMs != null) {
                        runMetrics.recordFirstToken();
                        roundFirstTokenMs.compareAndSet(null, elapsedMs(modelStartNanos));
                    }
                    sink.delta(text);
                },
                cancelled,
                modelCallTimeout);
            return new ModelCall(reply, null, false, emitted.get());
        } catch (CancellationException cancellation) {
            if (!stopped(cancelled)) throw cancellation;
            return new ModelCall(null, null, false, emitted.get());
        } catch (ModelFailureException failure) {
            return new ModelCall(null, failure.code(), failure.isContextLengthExceeded(), emitted.get());
        }
    }

    private void reportUsage(ModelClient.Usage usage) {
        if (usage == null) {
            return;
        }
        if (usage.promptTokens() > 0 || usage.cachedTokens() > 0) {
            sink.usageRecorded(usage.promptTokens(), usage.cachedTokens());
        }
    }

    private static String failureText(FailureCode code) {
        return switch (code) {
            case UPSTREAM_RATE_LIMITED -> "模型服务限流，请稍后重试";
            case UPSTREAM_SERVER_ERROR -> "模型服务暂时不可用，请稍后重试";
            case UPSTREAM_TIMEOUT -> "模型调用超时，请稍后重试";
            case AGENT_FAILURE -> "Agent 执行失败，请稍后重试";
        };
    }

    private record ModelCall(
        ModelClient.Reply reply,
        FailureCode failureCode,
        boolean contextLengthExceeded,
        boolean emitted) {}

    private record ModelCallAttempt(ModelCall call, long elapsedNanos) {}

    private record MainModelOutcome(
        ModelClient.Reply reply,
        List<ModelMessage> sentHistory,
        long elapsedNanos,
        Result terminalResult) {
        private static MainModelOutcome succeeded(
            ModelClient.Reply reply, List<ModelMessage> sentHistory, long elapsedNanos) {
            return new MainModelOutcome(reply, sentHistory, elapsedNanos, null);
        }

        private static MainModelOutcome failed(Result terminalResult) {
            return new MainModelOutcome(null, List.of(), 0L, terminalResult);
        }
    }

    private record CompactionOutcome(boolean compacted, Result terminalResult) {
        private static CompactionOutcome succeeded() {
            return new CompactionOutcome(true, null);
        }

        private static CompactionOutcome notCompactable() {
            return new CompactionOutcome(false, null);
        }

        private static CompactionOutcome failed(Result terminalResult) {
            return new CompactionOutcome(false, terminalResult);
        }
    }

}
