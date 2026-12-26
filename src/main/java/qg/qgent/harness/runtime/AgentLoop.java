package qg.qgent.harness.runtime;

import static qg.qgent.harness.runtime.RunMetricsCollector.elapsedMs;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import qg.qgent.harness.entity.FailureCode;
import qg.qgent.harness.metrics.HarnessMetrics;
import qg.qgent.harness.model.ModelClient;
import qg.qgent.harness.model.ModelMessage;
import qg.qgent.harness.model.ModelMessage.AssistantMessage;
import qg.qgent.harness.tool.ToolCallback;

import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * 所有 Agent 共用的循环：工具结果回给模型，普通文本结束本次运行。
 */
@Component
public class AgentLoop {
    // 部分正文仍要交付，但必须让用户知道回答被输出上限截断了。
    static final String TRUNCATED_TEXT_MARKER = "\n\n…（本次回复因输出长度上限被截断，内容可能不完整）";
    private final ModelClient model;
    private final ToolCallExecutor toolCalls;
    private final HarnessMetrics metrics;
    private final int maxRounds;
    private final Duration modelCallTimeout;

    public AgentLoop(
        ModelClient model,
        HarnessMetrics metrics,
        @Value("${app.agent.max-rounds:100}") int maxRounds,
        @Value("${app.agent.max-parallel-tool-calls:4}") int maxParallelToolCalls,
        @Value("${app.agent.model-call-timeout:5m}") Duration modelCallTimeout) {
        this.model = model;
        this.metrics = metrics;
        this.toolCalls = new ToolCallExecutor(maxParallelToolCalls, metrics);
        if (maxRounds < 1) throw new IllegalArgumentException("max-rounds 必须大于 0");
        if (modelCallTimeout.isZero() || modelCallTimeout.isNegative())
            throw new IllegalArgumentException("model-call-timeout 必须大于 0");
        this.maxRounds = maxRounds;
        this.modelCallTimeout = modelCallTimeout;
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
            runId, conversation(systemPrompt, initialHistory), availableTools, cancelled, UpdateSource.NONE, RunStreamSink.NONE);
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
        RunMetricsCollector runMetrics = new RunMetricsCollector();
        AgentModelRound modelRound = new AgentModelRound(
            runId, model, this::modelName, metrics, modelCallTimeout, conversation, sink, cancelled, runMetrics);
        int currentRound = 0;
        try {
            for (int round = 1; round <= maxRounds; round++) {
                currentRound = round;
                if (stopped(cancelled)) {
                    return cancelledResult(round - 1, runMetrics);
                }
                conversation.appendAll(updates.drain());
                List<ToolCallback> tools = availableTools.get();
                Map<String, ToolCallback> callbacks = new LinkedHashMap<>();
                for (ToolCallback tool : tools) {
                    if (callbacks.putIfAbsent(tool.name(), tool) != null) {
                        throw new IllegalArgumentException("重复工具名：" + tool.name());
                    }
                }
                AgentModelRound.Outcome outcome = modelRound.run(round, toolDefinitions(tools));
                if (outcome.terminalResult() != null) {
                    return outcome.terminalResult();
                }
                AssistantMessage assistant = outcome.assistant();
                if (assistant == null) {
                    continue;
                }
                if (assistant.toolCalls().isEmpty()) {
                    List<ModelMessage> arrivedBeforeWait = updates.drain();
                    conversation.appendAll(arrivedBeforeWait);
                    List<ModelMessage> completedWork = updates.awaitNext();
                    if (stopped(cancelled)) {
                        return cancelledResult(round, runMetrics);
                    }
                    if (!arrivedBeforeWait.isEmpty() || !completedWork.isEmpty()) {
                        conversation.appendAll(completedWork);
                        continue;
                    }
                    if (round < maxRounds) {
                        List<ModelMessage> lateUpdates = updates.tryFinishOrDrain();
                        if (stopped(cancelled)) {
                            return cancelledResult(round, runMetrics);
                        }
                        if (!lateUpdates.isEmpty()) {
                            conversation.appendAll(lateUpdates);
                            continue;
                        }
                    }
                    return new Result(true, assistant.text(), round, runMetrics.snapshot());
                }
                long toolStartNanos = System.nanoTime();
                ToolCallExecutor.Result results;
                try {
                    results =
                        toolCalls.execute(
                            runId, assistant.toolCalls(), callbacks, cancelled, sink);
                } finally {
                    // 工具执行抛异常时也要计入已经花掉的工具时间。
                    runMetrics.addToolMs(elapsedMs(toolStartNanos));
                }
                runMetrics.addTools(results.totalCalls(), results.failedCalls());
                if (results.cancelled()) {
                    return cancelledResult(round, runMetrics);
                }
                conversation.append(new ModelMessage.ToolResponseMessage(results.responses()));
                // 图片必须在完整工具结果之后追加，且只在确实还有下一轮模型调用时发送。
                if (round < maxRounds) conversation.appendAll(conversation.takeStagedImages());
            }
            return new Result(
                false,
                "Agent 已达到最大调用轮次（" + maxRounds + "），请缩小问题范围后重试",
                maxRounds,
                runMetrics.snapshot(),
                FailureCode.AGENT_FAILURE);
        } catch (RuntimeException exception) {
            if (exception instanceof LoopFailure) throw exception;
            // 未分类异常也带上已执行轮次和已产生的用量，调用方才能在异常路径结算。
            throw new LoopFailure(
                new Result(false, null, currentRound, runMetrics.snapshot(), FailureCode.AGENT_FAILURE),
                exception);
        } finally {
            conversation.clearStagedImages();
        }
    }

    static Result cancelledResult(int rounds, RunMetricsCollector runMetrics) {
        return new Result(false, "Agent 运行已取消", rounds, runMetrics.snapshot());
    }

    private static List<ModelClient.ToolDefinition> toolDefinitions(List<ToolCallback> tools) {
        return tools.stream()
            .map(tool -> new ModelClient.ToolDefinition(
                tool.name(), tool.description(), tool.inputSchema()))
            .toList();
    }

    static boolean stopped(BooleanSupplier cancelled) {
        return Thread.currentThread().isInterrupted() || cancelled.getAsBoolean();
    }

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
        private final StagedImages stagedImages = new StagedImages();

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
            stagedImages.add(attachmentId, fileName, imageUri);
        }

        private synchronized List<ModelMessage> takeStagedImages() {
            return stagedImages.takeMessage();
        }

        private synchronized void clearStagedImages() {
            stagedImages.clear();
        }

        String systemPrompt() {
            return systemPrompt;
        }

        synchronized List<ModelMessage> history() {
            return List.copyOf(history);
        }

        synchronized void append(ModelMessage message) {
            history.add(message);
        }

        private synchronized void appendAll(List<ModelMessage> messages) {
            history.addAll(messages);
        }

        /**
         * 软预算折叠后整体替换历史；折叠只改工具结果正文，工具调用对应关系由折叠逻辑保证。
         */
        synchronized void replaceHistory(List<ModelMessage> messages) {
            history.clear();
            history.addAll(messages);
        }
    }
}
