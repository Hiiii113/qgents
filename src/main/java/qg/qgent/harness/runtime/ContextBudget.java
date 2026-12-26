package qg.qgent.harness.runtime;

import java.util.ArrayList;
import java.util.List;
import qg.qgent.harness.model.ModelClient;
import qg.qgent.harness.model.ModelMessage;

/**
 * 长任务的 Token 占用估算与旧工具输出折叠：
 * 结合最近一次模型回复的实际 promptTokens 与新增输入估算当前占用，避免重复计算；
 * 达到上下文窗口 80% 时批量折叠较早轮次的大型工具结果，保护最近 6 轮完整交互与工具调用配对。
 * <p>
 * 折叠只替换工具结果正文，不动助手消息里的工具调用、思考内容和用户指令；
 * 只有历史实际改变时才开始 4 轮冷却间隔，并按释放量重新评估占用供后续决策（如摘要压缩）使用。
 */
final class ContextBudget {
    static final double FOLD_THRESHOLD = 0.80;
    static final double COMPACT_THRESHOLD = 0.90;
    static final int KEEP_RECENT_ROUNDS = 6;
    static final int FOLD_INTERVAL_ROUNDS = 4;
    static final long IMAGE_TOKENS = 1_024L;
    // 较小的工具结果折叠收益有限，保留原文，模型不必为重读再花一轮。
    private static final int MIN_FOLDABLE_CHARS = 400;
    private static final long MESSAGE_OVERHEAD_TOKENS = 4L;
    private static final long TOOL_CALL_OVERHEAD_TOKENS = 6L;
    private static final long TOOL_DEFINITION_OVERHEAD_TOKENS = 8L;

    private final long contextWindow;
    // 本段运行最近一次实际改变历史的折叠轮次；0 表示尚未折叠。
    private int lastFoldRound;
    // 最近一次有效模型用量的锚点，用于避免对已计费前缀重复估算。
    private boolean anchored;
    private long anchoredPromptTokens;
    private long anchoredPrefixEstimate;
    private int anchoredHistorySize;
    private long anchoredToolsEstimate;
    private long lastCompletionTokens;
    private ModelMessage.AssistantMessage lastReplyAssistant;

    ContextBudget(long contextWindow) {
        if (contextWindow < 1) {
            throw new IllegalArgumentException("context-window 必须大于 0");
        }
        this.contextWindow = contextWindow;
    }

    long contextWindow() {
        return contextWindow;
    }

    long thresholdTokens(double ratio) {
        long percent = Math.round(ratio * 100.0);
        if (Math.abs(ratio * 100.0 - percent) < 1e-9) {
            return Math.max(1L, (contextWindow * percent + 99L) / 100L);
        }
        return Math.max(1L, (long) Math.ceil(contextWindow * ratio));
    }

    /**
     * 记录本轮实际发出的请求与模型回复用量，供下一轮以实际 promptTokens 为基准增量估算。
     */
    void recordModelReply(
        String systemPrompt,
        List<ModelMessage> sentHistory,
        List<ModelClient.ToolDefinition> sentTools,
        ModelClient.Reply reply) {
        if (reply == null || reply.usage() == null || reply.usage().promptTokens() <= 0) {
            return;
        }
        this.anchored = true;
        this.anchoredPromptTokens = reply.usage().promptTokens();
        this.anchoredToolsEstimate = estimateToolsTokens(sentTools);
        this.anchoredPrefixEstimate = estimateRequestTokens(systemPrompt, sentHistory, sentTools);
        this.anchoredHistorySize = sentHistory.size();
        this.lastCompletionTokens = Math.max(0L, reply.usage().completionTokens());
        this.lastReplyAssistant = reply.message();
    }

    /**
     * 清空用量锚点（用于摘要压缩等非增量历史改写后，重新按当前消息估算）。
     */
    void resetAnchor() {
        this.anchored = false;
        this.anchoredPromptTokens = 0L;
        this.anchoredPrefixEstimate = 0L;
        this.anchoredHistorySize = 0;
        this.anchoredToolsEstimate = 0L;
        this.lastCompletionTokens = 0L;
        this.lastReplyAssistant = null;
    }

    /**
     * 估算下一轮请求的 Token 占用：已有锚点时基于实际 promptTokens 叠加新增消息和工具定义变化，
     * 首次调用前（或无上游用量时）全量估算 system、历史消息、推理内容、图片与工具定义。
     */
    long estimateTokens(
        String systemPrompt,
        List<ModelMessage> history,
        List<ModelClient.ToolDefinition> tools) {
        if (!anchored || history.size() < anchoredHistorySize) {
            return estimateRequestTokens(systemPrompt, history, tools);
        }
        long toolsDelta = estimateToolsTokens(tools) - anchoredToolsEstimate;
        long newMessagesTokens = 0L;
        for (int index = anchoredHistorySize; index < history.size(); index++) {
            ModelMessage message = history.get(index);
            long estimated = estimateMessageTokens(message);
            if (index == anchoredHistorySize
                && lastReplyAssistant != null
                && message == lastReplyAssistant
                && lastCompletionTokens > 0) {
                newMessagesTokens += Math.max(lastCompletionTokens, estimated);
            } else {
                newMessagesTokens += estimated;
            }
        }
        return Math.max(0L, anchoredPromptTokens + toolsDelta + newMessagesTokens);
    }

    /**
     * 判断当前轮次是否达到 80% 折叠阈值且满足 4 轮间隔；实际折叠时更新锚点、记录轮次并重估占用。
     */
    FoldOutcome foldIfDue(
        int round,
        String systemPrompt,
        List<ModelMessage> history,
        List<ModelClient.ToolDefinition> tools) {
        long tokensBefore = estimateTokens(systemPrompt, history, tools);
        if (!due(round, tokensBefore)) {
            return new FoldOutcome(history, false, tokensBefore, tokensBefore);
        }
        FoldAttempt attempt = foldHistory(history);
        if (!attempt.changed()) {
            return new FoldOutcome(history, false, tokensBefore, tokensBefore);
        }
        adjustAnchorForFold(attempt.freedAnchoredTokens());
        lastFoldRound = round;
        long tokensAfter = estimateTokens(systemPrompt, attempt.history(), tools);
        return new FoldOutcome(attempt.history(), true, tokensBefore, tokensAfter);
    }

    /**
     * 保留最近 KEEP_RECENT_ROUNDS 轮完整交互：返回保留区起点的助手消息下标，之前的才能折叠或压缩。
     */
    int recentBoundary(List<ModelMessage> history) {
        int seen = 0;
        for (int index = history.size() - 1; index >= 0; index--) {
            if (history.get(index) instanceof ModelMessage.AssistantMessage) {
                if (++seen >= KEEP_RECENT_ROUNDS) return index;
            }
        }
        return 0;
    }

    private boolean due(int round, long estimatedTokens) {
        if (estimatedTokens < thresholdTokens(FOLD_THRESHOLD)) return false;
        return lastFoldRound == 0 || round - lastFoldRound >= FOLD_INTERVAL_ROUNDS;
    }

    private FoldAttempt foldHistory(List<ModelMessage> history) {
        int boundary = recentBoundary(history);
        if (boundary <= 0) {
            return new FoldAttempt(history, false, 0L);
        }
        List<ModelMessage> folded = new ArrayList<>(history.size());
        boolean changed = false;
        long freedAnchoredTokens = 0L;
        for (int index = 0; index < history.size(); index++) {
            ModelMessage message = history.get(index);
            if (index >= boundary
                || !(message instanceof ModelMessage.ToolResponseMessage responses)) {
                folded.add(message);
                continue;
            }
            List<ModelMessage.ToolResponse> compacted = new ArrayList<>(responses.responses().size());
            for (ModelMessage.ToolResponse response : responses.responses()) {
                String data = response.responseData();
                if (data == null || data.length() <= MIN_FOLDABLE_CHARS) {
                    compacted.add(response);
                    continue;
                }
                String replacement = placeholder(data.length());
                compacted.add(new ModelMessage.ToolResponse(response.id(), response.name(), replacement));
                changed = true;
                if (anchored && index < anchoredHistorySize) {
                    long freed =
                        Math.max(0L, estimateTextTokens(data) - estimateTextTokens(replacement));
                    freedAnchoredTokens += freed;
                }
            }
            folded.add(new ModelMessage.ToolResponseMessage(compacted));
        }
        return changed
            ? new FoldAttempt(List.copyOf(folded), true, freedAnchoredTokens)
            : new FoldAttempt(history, false, 0L);
    }

    private void adjustAnchorForFold(long freedAnchoredTokens) {
        if (!anchored || freedAnchoredTokens <= 0L) return;
        long effectiveFreed =
            anchoredPrefixEstimate > 0L && anchoredPromptTokens < anchoredPrefixEstimate
                ? Math.round(
                    freedAnchoredTokens
                        * ((double) anchoredPromptTokens / anchoredPrefixEstimate))
                : freedAnchoredTokens;
        anchoredPromptTokens = Math.max(0L, anchoredPromptTokens - effectiveFreed);
        anchoredPrefixEstimate = Math.max(0L, anchoredPrefixEstimate - freedAnchoredTokens);
    }

    static long estimateRequestTokens(
        String systemPrompt,
        List<ModelMessage> history,
        List<ModelClient.ToolDefinition> tools) {
        long total = 0L;
        if (systemPrompt != null && !systemPrompt.isEmpty()) {
            total += MESSAGE_OVERHEAD_TOKENS + estimateTextTokens(systemPrompt);
        }
        for (ModelMessage message : history) {
            total += estimateMessageTokens(message);
        }
        total += estimateToolsTokens(tools);
        return total;
    }

    static long estimateToolsTokens(List<ModelClient.ToolDefinition> tools) {
        if (tools == null || tools.isEmpty()) return 0L;
        long total = 0L;
        for (ModelClient.ToolDefinition tool : tools) {
            total +=
                TOOL_DEFINITION_OVERHEAD_TOKENS
                    + estimateTextTokens(tool.name())
                    + estimateTextTokens(tool.description())
                    + estimateTextTokens(tool.inputSchema().toString());
        }
        return total;
    }

    static long estimateMessageTokens(ModelMessage message) {
        return switch (message) {
            case ModelMessage.SystemMessage system ->
                MESSAGE_OVERHEAD_TOKENS + estimateTextTokens(system.text());
            case ModelMessage.UserMessage user ->
                MESSAGE_OVERHEAD_TOKENS
                    + estimateTextTokens(user.text())
                    + (long) user.images().size() * IMAGE_TOKENS;
            case ModelMessage.AssistantMessage assistant -> {
                long total =
                    MESSAGE_OVERHEAD_TOKENS
                        + estimateTextTokens(assistant.text())
                        + estimateTextTokens(assistant.reasoningContent());
                for (ModelMessage.ToolCall call : assistant.toolCalls()) {
                    total +=
                        TOOL_CALL_OVERHEAD_TOKENS
                            + estimateTextTokens(call.id())
                            + estimateTextTokens(call.name())
                            + estimateTextTokens(call.arguments());
                }
                yield total;
            }
            case ModelMessage.ToolResponseMessage responses -> {
                long total = 0L;
                for (ModelMessage.ToolResponse response : responses.responses()) {
                    total +=
                        MESSAGE_OVERHEAD_TOKENS
                            + estimateTextTokens(response.id())
                            + estimateTextTokens(response.name())
                            + estimateTextTokens(response.responseData());
                }
                yield total;
            }
        };
    }

    static long estimateTextTokens(String text) {
        if (text == null || text.isEmpty()) return 0L;
        long ascii = 0L;
        long nonAscii = 0L;
        for (int index = 0; index < text.length(); index++) {
            if (text.charAt(index) <= 0x7F) {
                ascii++;
            } else {
                nonAscii++;
            }
        }
        return (ascii + 3L) / 4L + nonAscii;
    }

    private static String placeholder(int originalChars) {
        return "[Earlier tool output folded: "
            + originalChars
            + " chars omitted; call the tool again if needed]";
    }

    private record FoldAttempt(List<ModelMessage> history, boolean changed, long freedAnchoredTokens) {}

    record FoldOutcome(
        List<ModelMessage> history, boolean folded, long tokensBefore, long tokensAfter) {}
}
