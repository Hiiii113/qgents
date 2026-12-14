package qg.qgent.harness.runtime;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import qg.qgent.harness.entity.FailureCode;
import qg.qgent.harness.metrics.HarnessMetrics;
import qg.qgent.harness.model.ModelClient;
import qg.qgent.harness.model.ModelFailureException;
import qg.qgent.harness.model.ModelMessage;
import qg.qgent.harness.tool.ToolCallback;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.net.URI;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * 所有 Agent 共用的循环：工具结果回给模型，普通文本结束本次运行。
 */
@Component
public class AgentLoop {
    public static final int DEFAULT_MAX_ROUNDS = 100;
    private static final Logger log = LoggerFactory.getLogger(AgentLoop.class);
    private static final Duration CANCELLATION_CHECK_INTERVAL = Duration.ofMillis(100);
    // 截断的工具调用参数不完整，执行只会得到误导性错误；先让模型自己缩小一步再重试。
    private static final int MAX_TRUNCATION_RECOVERIES = 2;
    private static final String TRUNCATION_RECOVERY_GUIDE =
        "Your previous response was truncated at max_tokens, so its incomplete tool calls were discarded and not executed. "
            + "Split large edits or outputs into smaller steps and retry (for example, break edit_file changes into smaller edits instead of writing an entire large file in one call).";
    // 部分正文仍要交付，但必须让用户知道回答被输出上限截断了。
    static final String TRUNCATED_TEXT_MARKER = "\n\n…（本次回复因输出长度上限被截断，内容可能不完整）";
    private final ModelClient model;
    private final ToolCallExecutor toolCalls;
    private final HarnessMetrics metrics;
    private final int maxRounds;
    private final Duration modelCallTimeout;
    private final int contextSoftBudgetChars;
    private final int contextKeepRecentRounds;
    private final int contextFoldIntervalRounds;

    public AgentLoop(
        ModelClient model,
        ObjectMapper json,
        int maxParallelToolCalls,
        Duration modelCallTimeout) {
        this(model, json, DEFAULT_MAX_ROUNDS, maxParallelToolCalls, modelCallTimeout);
    }

    public AgentLoop(
        ModelClient model,
        ObjectMapper json,
        int maxRounds,
        int maxParallelToolCalls,
        Duration modelCallTimeout) {
        this(model, json, HarnessMetrics.noop(), maxRounds, maxParallelToolCalls, modelCallTimeout);
    }

    public AgentLoop(
        ModelClient model,
        ObjectMapper json,
        HarnessMetrics metrics,
        int maxRounds,
        int maxParallelToolCalls,
        Duration modelCallTimeout) {
        this(
            model,
            json,
            metrics,
            maxRounds,
            maxParallelToolCalls,
            modelCallTimeout,
            ContextBudget.DEFAULT_SOFT_BUDGET_CHARS,
            ContextBudget.DEFAULT_KEEP_RECENT_ROUNDS,
            ContextBudget.DEFAULT_FOLD_INTERVAL_ROUNDS);
    }

    AgentLoop(
        ModelClient model,
        ObjectMapper json,
        int maxRounds,
        int maxParallelToolCalls,
        Duration modelCallTimeout,
        int contextSoftBudgetChars,
        int contextKeepRecentRounds,
        int contextFoldIntervalRounds) {
        this(
            model,
            json,
            HarnessMetrics.noop(),
            maxRounds,
            maxParallelToolCalls,
            modelCallTimeout,
            contextSoftBudgetChars,
            contextKeepRecentRounds,
            contextFoldIntervalRounds);
    }

    @Autowired
    public AgentLoop(
        ModelClient model,
        ObjectMapper json,
        HarnessMetrics metrics,
        @Value("${app.agent.max-rounds:100}") int maxRounds,
        @Value("${app.agent.max-parallel-tool-calls:4}") int maxParallelToolCalls,
        @Value("${app.agent.model-call-timeout:5m}") Duration modelCallTimeout,
        @Value("${app.agent.context.soft-budget-chars:120000}") int contextSoftBudgetChars,
        @Value("${app.agent.context.keep-recent-rounds:6}") int contextKeepRecentRounds,
        @Value("${app.agent.context.fold-interval-rounds:4}") int contextFoldIntervalRounds) {
        this.model = model;
        this.metrics = metrics;
        this.toolCalls = new ToolCallExecutor(json, maxParallelToolCalls, metrics);
        if (maxRounds < 1) throw new IllegalArgumentException("max-rounds 必须大于 0");
        if (modelCallTimeout.isZero() || modelCallTimeout.isNegative())
            throw new IllegalArgumentException("model-call-timeout 必须大于 0");
        // 配置错误在启动期就暴露，不等到第一段运行中途。
        ContextBudget.validate(
            contextSoftBudgetChars, contextKeepRecentRounds, contextFoldIntervalRounds);
        this.maxRounds = maxRounds;
        this.modelCallTimeout = modelCallTimeout;
        this.contextSoftBudgetChars = contextSoftBudgetChars;
        this.contextKeepRecentRounds = contextKeepRecentRounds;
        this.contextFoldIntervalRounds = contextFoldIntervalRounds;
    }

    /**
     * Creates a reusable, independent model conversation for a delegated child run.
     */
    public Conversation conversation(String systemPrompt, List<ModelMessage> initialHistory) {
        return new Conversation(systemPrompt, initialHistory);
    }

    /**
     * 逐轮调用模型，将工具结果加入历史；取消、轮次耗尽或模型异常回复时停止。
     */
    public Result run(
        Long runId,
        String systemPrompt,
        List<ModelMessage> initialHistory,
        Supplier<List<ToolCallback>> availableTools,
        BooleanSupplier cancelled) {
        return run(
            runId,
            conversation(systemPrompt, initialHistory),
            availableTools,
            cancelled,
            UpdateSource.NONE,
            RunStreamSink.NONE);
    }

    /**
     * Continues a saved conversation, retaining earlier user, assistant, and tool messages.
     */
    public Result run(
        Long runId,
        Conversation conversation,
        Supplier<List<ToolCallback>> availableTools,
        BooleanSupplier cancelled) {
        return run(runId, conversation, availableTools, cancelled, UpdateSource.NONE);
    }

    /**
     * Runs a conversation that can receive asynchronous completion notices from delegated work.
     */
    public Result run(
        Long runId,
        Conversation conversation,
        Supplier<List<ToolCallback>> availableTools,
        BooleanSupplier cancelled,
        UpdateSource updates) {
        return run(runId, conversation, availableTools, cancelled, updates, RunStreamSink.NONE);
    }

    public String modelName() {
        return model.modelName();
    }

    /**
     * 运行一段对话，并把可展示的正文和工具阶段同步给实时层。
     */
    public Result run(
        Long runId,
        Conversation conversation,
        Supplier<List<ToolCallback>> availableTools,
        BooleanSupplier cancelled,
        UpdateSource updates,
        RunStreamSink sink) {
        long loopStartNanos = System.nanoTime();
        AtomicReference<Long> firstTokenMs = new AtomicReference<>();
        ModelClient.Usage totalUsage = ModelClient.Usage.ZERO;
        long modelTimeMs = 0;
        long toolTimeMs = 0;
        int totalToolCalls = 0;
        int failedToolCalls = 0;
        int truncationRecoveries = 0;
        int currentRound = 0;
        // 折叠间隔状态每段运行独立：续接的子对话不会沿用上一段运行的间隔。
        ContextBudget budget =
            new ContextBudget(
                contextSoftBudgetChars, contextKeepRecentRounds, contextFoldIntervalRounds);
        try {
            for (int round = 1; round <= maxRounds; round++) {
                currentRound = round;
                if (Thread.currentThread().isInterrupted() || cancelled.getAsBoolean()) {
                    return new Result(
                        false,
                        "Agent 运行已取消",
                        round - 1,
                        snapshot(totalUsage, firstTokenMs.get(), modelTimeMs, toolTimeMs, totalToolCalls, failedToolCalls));
                }
                conversation.appendAll(updates.drain());
                foldHistoryIfOverBudget(runId, conversation, budget, round);
                List<ToolCallback> tools = availableTools.get();
                Map<String, ToolCallback> callbacks = new LinkedHashMap<>();
                for (ToolCallback tool : tools) {
                    if (callbacks.putIfAbsent(tool.name(), tool) != null) {
                        throw new IllegalArgumentException("重复工具名：" + tool.name());
                    }
                }
                List<ModelMessage> messages = new ArrayList<>();
                messages.add(new ModelMessage.SystemMessage(conversation.systemPrompt()));
                messages.addAll(conversation.history());
                sink.roundStarted();
                ModelClient.Reply reply;
                java.util.concurrent.atomic.AtomicReference<Long> roundFirstTokenMs =
                    new java.util.concurrent.atomic.AtomicReference<>();
                long modelStartNanos = System.nanoTime();
                ModelCall call;
                try {
                    call =
                        callModel(
                            request(tools, messages),
                            sink,
                            cancelled,
                            loopStartNanos,
                            modelStartNanos,
                            firstTokenMs,
                            roundFirstTokenMs);
                } catch (RuntimeException exception) {
                    long modelElapsedNanos = System.nanoTime() - modelStartNanos;
                    modelTimeMs += Math.max(0L, modelElapsedNanos / 1_000_000L);
                    metrics.recordLlmCall(modelName(), "error", modelElapsedNanos, null);
                    throw exception;
                }
                long modelElapsedNanos = System.nanoTime() - modelStartNanos;
                modelTimeMs += Math.max(0L, modelElapsedNanos / 1_000_000L);
                if (call.failureCode() != null) {
                    metrics.recordLlmCall(
                        modelName(),
                        call.failureCode() == FailureCode.UPSTREAM_TIMEOUT ? "timeout" : "error",
                        modelElapsedNanos,
                        null);
                    return new Result(
                        false,
                        failureText(call.failureCode()),
                        round,
                        snapshot(totalUsage, firstTokenMs.get(), modelTimeMs, toolTimeMs, totalToolCalls, failedToolCalls),
                        call.failureCode());
                }
                reply = call.reply();
                if (roundFirstTokenMs.get() != null) {
                    metrics.recordLlmTtft(modelName(), roundFirstTokenMs.get());
                }
                if (reply != null) {
                    totalUsage = totalUsage.plus(reply.usage());
                }
                if (Thread.currentThread().isInterrupted() || cancelled.getAsBoolean()) {
                    metrics.recordLlmCall(
                        modelName(), "cancelled", modelElapsedNanos, reply == null ? null : reply.usage());
                    return new Result(
                        false,
                        "Agent 运行已取消",
                        round,
                        snapshot(totalUsage, firstTokenMs.get(), modelTimeMs, toolTimeMs, totalToolCalls, failedToolCalls));
                }
                if (reply == null || reply.message() == null) {
                    metrics.recordLlmCall(
                        modelName(), "empty", modelElapsedNanos, reply == null ? null : reply.usage());
                    return new Result(
                        false,
                        "模型没有返回有效回复",
                        round,
                        snapshot(totalUsage, firstTokenMs.get(), modelTimeMs, toolTimeMs, totalToolCalls, failedToolCalls),
                        FailureCode.AGENT_FAILURE);
                }
                ModelMessage.AssistantMessage assistant = reply.message();
                if ("length".equalsIgnoreCase(reply.finishReason())) {
                    metrics.recordLlmCall(modelName(), "truncated", modelElapsedNanos, reply.usage());
                    String text = assistant.text();
                    if (assistant.toolCalls().isEmpty() && text != null && !text.isBlank()) {
                        conversation.append(assistant);
                        // 截断的部分正文照常交付，但显式标记，避免用户误以为回答完整。
                        return new Result(
                            true,
                            text + TRUNCATED_TEXT_MARKER,
                            round,
                            snapshot(totalUsage, firstTokenMs.get(), modelTimeMs, toolTimeMs, totalToolCalls, failedToolCalls));
                    }
                    if (truncationRecoveries >= MAX_TRUNCATION_RECOVERIES) {
                        return new Result(
                            false,
                            "模型回复连续被截断（已重试 " + MAX_TRUNCATION_RECOVERIES + " 次），请缩小问题范围后重试",
                            round,
                            snapshot(totalUsage, firstTokenMs.get(), modelTimeMs, toolTimeMs, totalToolCalls, failedToolCalls),
                            FailureCode.AGENT_FAILURE);
                    }
                    truncationRecoveries++;
                    conversation.append(new ModelMessage.UserMessage(TRUNCATION_RECOVERY_GUIDE));
                    continue;
                }
                // 正常轮次说明截断已恢复；计数只统计“连续”截断，失败文案才准确。
                truncationRecoveries = 0;
                if (assistant.toolCalls().isEmpty()) {
                    String text = assistant.text();
                    if (text == null || text.isBlank()) {
                        metrics.recordLlmCall(modelName(), "empty", modelElapsedNanos, reply.usage());
                        return new Result(
                            false,
                            "模型返回了空回复",
                            round,
                            snapshot(totalUsage, firstTokenMs.get(), modelTimeMs, toolTimeMs, totalToolCalls, failedToolCalls),
                            FailureCode.AGENT_FAILURE);
                    }
                    metrics.recordLlmCall(modelName(), "ok", modelElapsedNanos, reply.usage());
                    conversation.append(assistant);
                    List<ModelMessage> arrivedBeforeWait = updates.drain();
                    conversation.appendAll(arrivedBeforeWait);
                    List<ModelMessage> completedWork = updates.awaitNext();
                    if (Thread.currentThread().isInterrupted() || cancelled.getAsBoolean()) {
                        return new Result(
                            false,
                            "Agent 运行已取消",
                            round,
                            snapshot(totalUsage, firstTokenMs.get(), modelTimeMs, toolTimeMs, totalToolCalls, failedToolCalls));
                    }
                    if (!arrivedBeforeWait.isEmpty() || !completedWork.isEmpty()) {
                        conversation.appendAll(completedWork);
                        continue;
                    }
                    if (round < maxRounds) {
                        List<ModelMessage> lateUpdates = updates.tryFinishOrDrain();
                        if (Thread.currentThread().isInterrupted() || cancelled.getAsBoolean()) {
                            return new Result(
                                false,
                                "Agent 运行已取消",
                                round,
                                snapshot(totalUsage, firstTokenMs.get(), modelTimeMs, toolTimeMs, totalToolCalls, failedToolCalls));
                        }
                        if (!lateUpdates.isEmpty()) {
                            conversation.appendAll(lateUpdates);
                            continue;
                        }
                    }
                    return new Result(
                        true,
                        text,
                        round,
                        snapshot(totalUsage, firstTokenMs.get(), modelTimeMs, toolTimeMs, totalToolCalls, failedToolCalls));
                }
                metrics.recordLlmCall(modelName(), "ok", modelElapsedNanos, reply.usage());
                conversation.append(assistant);
                long toolStartNanos = System.nanoTime();
                ToolCallExecutor.Result results;
                try {
                    results =
                        toolCalls.execute(
                            runId, assistant.toolCalls(), callbacks, cancelled, sink);
                } finally {
                    // 工具执行抛异常时也要计入已经花掉的工具时间。
                    toolTimeMs += elapsedMs(toolStartNanos);
                }
                totalToolCalls += results.totalCalls();
                failedToolCalls += results.failedCalls();
                if (results.cancelled()) {
                    return new Result(
                        false,
                        "Agent 运行已取消",
                        round,
                        snapshot(totalUsage, firstTokenMs.get(), modelTimeMs, toolTimeMs, totalToolCalls, failedToolCalls));
                }
                conversation.append(new ModelMessage.ToolResponseMessage(results.responses()));
                // 图片必须在完整工具结果之后追加，且只在确实还有下一轮模型调用时发送。
                if (round < maxRounds) conversation.appendAll(conversation.takeStagedImages());
            }
            return new Result(
                false,
                "Agent 已达到最大调用轮次（" + maxRounds + "），请缩小问题范围后重试",
                maxRounds,
                snapshot(totalUsage, firstTokenMs.get(), modelTimeMs, toolTimeMs, totalToolCalls, failedToolCalls),
                FailureCode.AGENT_FAILURE);
        } catch (RuntimeException exception) {
            if (exception instanceof LoopFailure) throw exception;
            // 未分类异常也带上已执行轮次和已产生的用量，调用方才能在异常路径结算。
            throw new LoopFailure(
                new Result(
                    false,
                    null,
                    currentRound,
                    snapshot(totalUsage, firstTokenMs.get(), modelTimeMs, toolTimeMs, totalToolCalls, failedToolCalls),
                    FailureCode.AGENT_FAILURE),
                exception);
        } finally {
            conversation.clearStagedImages();
        }
    }

    /**
     * 超预算时批量折叠较早的大型工具结果；折叠没有带来变化就不记轮次，也不改写历史。
     */
    private void foldHistoryIfOverBudget(
        Long runId, Conversation conversation, ContextBudget budget, int round) {
        List<ModelMessage> history = conversation.history();
        long estimated = ContextBudget.estimateChars(conversation.systemPrompt(), history);
        if (!budget.due(round, estimated)) return;
        List<ModelMessage> folded = budget.fold(history);
        if (folded == history) return;
        conversation.replaceHistory(folded);
        budget.markFolded(round);
        log.debug(
            "context folded runId={} round={} charsBefore={} charsAfter={}",
            runId,
            round,
            estimated,
            ContextBudget.estimateChars(conversation.systemPrompt(), folded));
    }

    private static Metrics snapshot(
        ModelClient.Usage usage,
        Long ttftMs,
        long modelTimeMs,
        long toolTimeMs,
        int toolCalls,
        int failedToolCalls) {
        return new Metrics(
            usage.promptTokens(),
            usage.completionTokens(),
            usage.cachedTokens(),
            usage.reasoningTokens(),
            ttftMs,
            modelTimeMs,
            toolTimeMs,
            toolCalls,
            failedToolCalls);
    }

    private static long elapsedMs(long startNanos) {
        return Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
    }

    private ModelClient.Request request(List<ToolCallback> tools, List<ModelMessage> messages) {
        return new ModelClient.Request(
            messages,
            tools.stream()
                .map(tool -> new ModelClient.ToolDefinition(
                    tool.name(), tool.description(), tool.inputSchema()))
                .toList());
    }

    /**
     * 一轮模型调用：上游可重试失败且本轮尚未输出正文时，同一轮只重试一次。
     */
    private ModelCall callModel(
        ModelClient.Request request,
        RunStreamSink sink,
        BooleanSupplier cancelled,
        long loopStartNanos,
        long modelStartNanos,
        AtomicReference<Long> firstTokenMs,
        AtomicReference<Long> roundFirstTokenMs) {
        AtomicBoolean emitted = new AtomicBoolean();
        try {
            return new ModelCall(
                chat(
                    request,
                    sink,
                    cancelled,
                    loopStartNanos,
                    modelStartNanos,
                    firstTokenMs,
                    roundFirstTokenMs,
                    emitted),
                null);
        } catch (RuntimeException exception) {
            FailureCode code = failureCode(exception);
            if (code == null) throw exception;
            if (!code.upstreamRetryable() || emitted.get() || stopped(cancelled)) {
                return new ModelCall(null, code);
            }
            try {
                return new ModelCall(
                    chat(
                        request,
                        sink,
                        cancelled,
                        loopStartNanos,
                        modelStartNanos,
                        firstTokenMs,
                        roundFirstTokenMs,
                        emitted),
                    null);
            } catch (RuntimeException retryException) {
                FailureCode retryCode = failureCode(retryException);
                if (retryCode == null) throw retryException;
                return new ModelCall(null, retryCode);
            }
        }
    }

    private static FailureCode failureCode(RuntimeException exception) {
        if (exception instanceof ModelFailureException modelFailure) return modelFailure.code();
        if (exception instanceof ModelCallTimeoutException) return FailureCode.UPSTREAM_TIMEOUT;
        return null;
    }

    private static String failureText(FailureCode code) {
        return switch (code) {
            case UPSTREAM_RATE_LIMITED -> "模型服务限流，请稍后重试";
            case UPSTREAM_SERVER_ERROR -> "模型服务暂时不可用，请稍后重试";
            case UPSTREAM_TIMEOUT -> "模型调用超时，请稍后重试";
            case AGENT_FAILURE -> "Agent 执行失败，请稍后重试";
        };
    }

    private static boolean stopped(BooleanSupplier cancelled) {
        return Thread.currentThread().isInterrupted() || cancelled.getAsBoolean();
    }

    /**
     * 消费模型流：正文增量交给实时层，聚合后的助手消息与结束原因由模型客户端给出。
     */
    private ModelClient.Reply chat(
        ModelClient.Request request,
        RunStreamSink sink,
        BooleanSupplier cancelled,
        long loopStartNanos,
        long modelStartNanos,
        AtomicReference<Long> firstTokenMs,
        AtomicReference<Long> roundFirstTokenMs,
        AtomicBoolean emitted) {
        Mono<Long> cancellation = Flux.interval(CANCELLATION_CHECK_INTERVAL)
            .filter(tick -> cancelled.getAsBoolean())
            .next();
        return model.stream(
                request,
                text -> {
                    if (text != null && !text.isEmpty()) {
                        firstTokenMs.compareAndSet(null, elapsedMs(loopStartNanos));
                        roundFirstTokenMs.compareAndSet(null, elapsedMs(modelStartNanos));
                        emitted.set(true);
                    }
                    // 思考内容不进正文流；取消后立即停止推送。
                    if (!cancelled.getAsBoolean()) sink.delta(text);
                })
            // 约束的是整轮调用，不会被新分片重置。
            .timeout(modelCallTimeout, Mono.error(ModelCallTimeoutException::new))
            .takeUntilOther(cancellation)
            .block();
    }

    private record ModelCall(ModelClient.Reply reply, FailureCode failureCode) {}

    private static final class ModelCallTimeoutException extends RuntimeException {}

    public record Metrics(
        long promptTokens,
        long completionTokens,
        long cachedTokens,
        long reasoningTokens,
        Long ttftMs,
        long modelTimeMs,
        long toolTimeMs,
        int toolCalls,
        int failedToolCalls) {
        public static final Metrics ZERO = new Metrics(0, 0, 0, 0, null, 0, 0, 0, 0);

        public Metrics plus(Metrics other) {
            if (other == null) return this;
            return new Metrics(
                promptTokens + other.promptTokens,
                completionTokens + other.completionTokens,
                cachedTokens + other.cachedTokens,
                reasoningTokens + other.reasoningTokens,
                ttftMs != null ? ttftMs : other.ttftMs,
                modelTimeMs + other.modelTimeMs,
                toolTimeMs + other.toolTimeMs,
                toolCalls + other.toolCalls,
                failedToolCalls + other.failedToolCalls);
        }
    }

    public record Result(boolean success, String text, int rounds, Metrics metrics, FailureCode failureCode) {
        public Result {
            metrics = metrics == null ? Metrics.ZERO : metrics;
        }

        public Result(boolean success, String text, int rounds) {
            this(success, text, rounds, Metrics.ZERO, null);
        }

        public Result(boolean success, String text, int rounds, Metrics metrics) {
            this(success, text, rounds, metrics, null);
        }

        // 耗时与用量属于运行观测数据，不参与结果值相等性比较。
        @Override
        public boolean equals(Object other) {
            if (this == other) return true;
            if (!(other instanceof Result that)) return false;
            return success == that.success
                && rounds == that.rounds
                && failureCode == that.failureCode
                && java.util.Objects.equals(text, that.text);
        }

        @Override
        public int hashCode() {
            return java.util.Objects.hash(success, text, rounds, failureCode);
        }
    }

    /**
     * Supplies child completion messages to the main loop without polling storage.
     */
    public interface UpdateSource {
        UpdateSource NONE =
            new UpdateSource() {
                public List<ModelMessage> drain() {
                    return List.of();
                }

                public List<ModelMessage> awaitNext() {
                    return List.of();
                }
            };

        List<ModelMessage> drain();

        List<ModelMessage> awaitNext();

        /**
         * 准备结束运行时原子检查是否还有并发到达的更新；无更新时可由实现方提交“进入收尾”状态。
         */
        default List<ModelMessage> tryFinishOrDrain() {
            return drain();
        }
    }

    /**
     * A conversation can be resumed during the current root run without copying another agent's history.
     */
    public static final class Conversation {
        private final String systemPrompt;
        private final List<ModelMessage> history;
        private final List<StagedImage> stagedImages = new ArrayList<>();

        private Conversation(String systemPrompt, List<ModelMessage> initialHistory) {
            this.systemPrompt = systemPrompt;
            this.history = new ArrayList<>(initialHistory);
        }

        public synchronized void addUserMessage(String text) {
            history.add(new ModelMessage.UserMessage(text));
        }

        /**
         * 图片暂存在各自会话中，由 loop 在工具结果之后追加。
         */
        public synchronized void stageImage(String attachmentId, String fileName, URI imageUri) {
            stagedImages.add(new StagedImage(attachmentId, fileName, imageUri));
        }

        private synchronized List<ModelMessage> takeStagedImages() {
            if (stagedImages.isEmpty()) return List.of();
            StringBuilder text =
                new StringBuilder(
                    "<staged_images source=\"read_attachment\">\n"
                        + "Images read via read_attachment, attached in tool call order:\n");
            List<URI> images = new ArrayList<>();
            for (StagedImage image : stagedImages) {
                text.append("- attachment ").append(image.attachmentId());
                if (image.fileName() != null && !image.fileName().isBlank()) {
                    text.append(' ').append(image.fileName());
                }
                text.append('\n');
                images.add(image.imageUri());
            }
            text.append("</staged_images>");
            stagedImages.clear();
            return List.of(new ModelMessage.UserMessage(text.toString(), images));
        }

        private synchronized void clearStagedImages() {
            stagedImages.clear();
        }

        private record StagedImage(String attachmentId, String fileName, URI imageUri) {
        }

        private String systemPrompt() {
            return systemPrompt;
        }

        private synchronized List<ModelMessage> history() {
            return List.copyOf(history);
        }

        private synchronized void append(ModelMessage message) {
            history.add(message);
        }

        private synchronized void appendAll(List<ModelMessage> messages) {
            history.addAll(messages);
        }

        /**
         * 软预算折叠后整体替换历史；折叠只改工具结果正文，工具调用对应关系由折叠逻辑保证。
         */
        private synchronized void replaceHistory(List<ModelMessage> messages) {
            history.clear();
            history.addAll(messages);
        }
    }
}
