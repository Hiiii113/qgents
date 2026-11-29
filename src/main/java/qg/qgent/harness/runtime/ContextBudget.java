package qg.qgent.harness.runtime;

import qg.qgent.harness.model.ModelMessage;

import java.util.ArrayList;
import java.util.List;

/**
 * 长任务的输入软预算：只有累计输入超过软预算时，才低频批量折叠较早轮次的大型工具结果。
 * <p>
 * 折叠只替换工具结果正文，不动助手消息里的工具调用、思考内容和用户指令，
 * 因此 toolCallId 与 AssistantMessage.toolCalls 的对应关系、reasoning_content 协议都保持不变。
 * 折叠后即使仍超预算，也要隔够轮次再试，避免每轮改写历史让前缀缓存失效。
 */
final class ContextBudget {
    static final int DEFAULT_SOFT_BUDGET_CHARS = 120_000;
    static final int DEFAULT_KEEP_RECENT_ROUNDS = 6;
    static final int DEFAULT_FOLD_INTERVAL_ROUNDS = 4;
    // 较小的工具结果折叠收益有限，保留原文，模型不必为重读再花一轮。
    private static final int MIN_FOLDABLE_CHARS = 400;

    private final int softBudgetChars;
    private final int keepRecentRounds;
    private final int foldIntervalRounds;
    // 本段运行最近一次折叠的轮次；0 表示尚未折叠。
    private int lastFoldRound;

    ContextBudget(int softBudgetChars, int keepRecentRounds, int foldIntervalRounds) {
        validate(softBudgetChars, keepRecentRounds, foldIntervalRounds);
        this.softBudgetChars = softBudgetChars;
        this.keepRecentRounds = keepRecentRounds;
        this.foldIntervalRounds = foldIntervalRounds;
    }

    static void validate(int softBudgetChars, int keepRecentRounds, int foldIntervalRounds) {
        if (softBudgetChars < 0)
            throw new IllegalArgumentException("context.soft-budget-chars 不能为负");
        if (keepRecentRounds < 1)
            throw new IllegalArgumentException("context.keep-recent-rounds 必须大于 0");
        if (foldIntervalRounds < 1)
            throw new IllegalArgumentException("context.fold-interval-rounds 必须大于 0");
    }

    boolean enabled() {
        return softBudgetChars > 0;
    }

    /**
     * 超过软预算且距上次折叠已满间隔才折叠；0 预算表示关闭折叠。
     */
    boolean due(int round, long estimatedChars) {
        if (!enabled() || estimatedChars <= softBudgetChars) return false;
        return lastFoldRound == 0 || round - lastFoldRound >= foldIntervalRounds;
    }

    void markFolded(int round) {
        lastFoldRound = round;
    }

    /**
     * 一次请求的输入字符估算：system 与历史正文都计入，工具参数和结果不忽略。
     */
    static long estimateChars(String systemPrompt, List<ModelMessage> history) {
        long total = systemPrompt == null ? 0L : systemPrompt.length();
        for (ModelMessage message : history) {
            total += messageChars(message);
        }
        return total;
    }

    /**
     * 折叠较早轮次里的大型工具结果；不足保留轮数或没有可折叠内容时原样返回同一列表。
     */
    List<ModelMessage> fold(List<ModelMessage> history) {
        int boundary = recentBoundary(history);
        if (boundary <= 0) return history;
        List<ModelMessage> folded = new ArrayList<>(history.size());
        boolean changed = false;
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
                compacted.add(
                    new ModelMessage.ToolResponse(
                        response.id(), response.name(), placeholder(data.length())));
                changed = true;
            }
            folded.add(new ModelMessage.ToolResponseMessage(compacted));
        }
        return changed ? List.copyOf(folded) : history;
    }

    /**
     * 保留最近 keepRecentRounds 轮：返回保留区起点的助手消息下标，之前的才能折叠。
     */
    private int recentBoundary(List<ModelMessage> history) {
        int seen = 0;
        for (int index = history.size() - 1; index >= 0; index--) {
            if (history.get(index) instanceof ModelMessage.AssistantMessage) {
                if (++seen >= keepRecentRounds) return index;
            }
        }
        return 0;
    }

    private static String placeholder(int originalChars) {
        return "…（较早结果已折叠：原 "
            + originalChars
            + " 字符，需要时请重新调用工具获取）";
    }

    private static long messageChars(ModelMessage message) {
        return switch (message) {
            case ModelMessage.SystemMessage system -> length(system.text());
            case ModelMessage.UserMessage user -> length(user.text());
            case ModelMessage.AssistantMessage assistant -> {
                long total = length(assistant.text()) + length(assistant.reasoningContent());
                for (ModelMessage.ToolCall call : assistant.toolCalls()) {
                    total += length(call.name()) + length(call.arguments());
                }
                yield total;
            }
            case ModelMessage.ToolResponseMessage responses -> {
                long total = 0;
                for (ModelMessage.ToolResponse response : responses.responses()) {
                    total += length(response.name()) + length(response.responseData());
                }
                yield total;
            }
        };
    }

    private static int length(String text) {
        return text == null ? 0 : text.length();
    }
}
