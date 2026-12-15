package qg.qgent.harness.runtime;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import qg.qgent.harness.model.ModelClient;
import qg.qgent.harness.model.ModelMessage;

/**
 * 拆分可压缩的较早历史、构造独立英文摘要请求并重组当前运行内的内存历史。
 * <p>
 * 始终原样保留初始背景与用户任务（history[0]）以及最近 6 轮完整交互（含工具调用与结果配对），
 * 摘要只作为单条内存消息放在两者之间，不写入任何持久化记忆文件；再次压缩时合并旧摘要与新增旧历史。
 */
final class ContextCompactor {
    private static final String SUMMARY_OPEN_TAG = "<compacted_history>";
    private static final String SUMMARY_CLOSE_TAG = "</compacted_history>";
    private static final String SUMMARY_HEADER =
        "Summary of earlier rounds in this run (for reference while continuing the task):\n\n";
    private static final double COMPACTION_INPUT_RATIO = 0.70;
    private static final int TOOL_RESPONSE_TRIM_CHARS = 2_000;
    private static final int TASK_CONTEXT_TRIM_CHARS = 4_000;

    static final String SYSTEM_PROMPT =
        """
        You summarize earlier conversation history from an ongoing agent run so the agent can continue seamlessly without losing essential state.
        Produce a concise, factual summary in Markdown using these exact six section headings in order:
        ## Goal
        ## Constraints
        ## Progress
        ## Key Decisions
        ## Remaining Work
        ## Critical Context

        Rules:
        - Preserve the user's original task and any appended mentions or newly added requirements.
        - Keep exact file paths, identifiers, command/test verification evidence, and failure details needed to continue.
        - Clearly separate completed work from unfinished or remaining work.
        - When <previous_summary> is provided, merge it with <newly_aged_history> into one unified, up-to-date summary without duplicating obsolete entries.
        - Do not invent facts and do not call any tools. Output only the summary.
        """;

    private ContextCompactor() {}

    static Optional<Plan> prepare(List<ModelMessage> history, int recentBoundary) {
        if (history == null || history.size() <= 1 || recentBoundary <= 1) {
            return Optional.empty();
        }
        ModelMessage initial = history.get(0);
        String previousSummary = null;
        int agedStart = 1;
        if (history.get(1) instanceof ModelMessage.UserMessage candidate
            && candidate.images().isEmpty()
            && isSummaryMessage(candidate.text())) {
            previousSummary = extractSummaryBody(candidate.text());
            agedStart = 2;
        }
        if (recentBoundary <= agedStart) {
            return Optional.empty();
        }
        List<ModelMessage> aged = List.copyOf(history.subList(agedStart, recentBoundary));
        List<ModelMessage> recent = List.copyOf(history.subList(recentBoundary, history.size()));
        return Optional.of(new Plan(initial, previousSummary, aged, recent));
    }

    static boolean isSummaryMessage(String text) {
        if (text == null) return false;
        String trimmed = text.trim();
        return trimmed.startsWith(SUMMARY_OPEN_TAG) && trimmed.endsWith(SUMMARY_CLOSE_TAG);
    }

    private static String extractSummaryBody(String text) {
        String trimmed = text.trim();
        String inner =
            trimmed
                .substring(SUMMARY_OPEN_TAG.length(), trimmed.length() - SUMMARY_CLOSE_TAG.length())
                .trim();
        String headerTrimmed = SUMMARY_HEADER.trim();
        if (inner.startsWith(headerTrimmed)) {
            return inner.substring(headerTrimmed.length()).trim();
        }
        return inner;
    }

    private static String wrapSummary(String summaryText) {
        return SUMMARY_OPEN_TAG
            + "\n"
            + SUMMARY_HEADER
            + summaryText.trim()
            + "\n"
            + SUMMARY_CLOSE_TAG;
    }

    record Plan(
        ModelMessage initialMessage,
        String previousSummary,
        List<ModelMessage> agedMessages,
        List<ModelMessage> recentTail) {

        ModelClient.Request toRequest(long contextWindow) {
            long tokenBudget = Math.max(1_024L, (long) (contextWindow * COMPACTION_INPUT_RATIO));
            String taskContext = formatMessageText(initialMessage);
            String transcript = formatTranscript(agedMessages, Integer.MAX_VALUE);
            String userPrompt = buildUserPrompt(taskContext, previousSummary, transcript);
            long estimated =
                ContextBudget.estimateTextTokens(SYSTEM_PROMPT)
                    + ContextBudget.estimateTextTokens(userPrompt);
            if (estimated > tokenBudget) {
                transcript = formatTranscript(agedMessages, TOOL_RESPONSE_TRIM_CHARS);
                userPrompt = buildUserPrompt(taskContext, previousSummary, transcript);
                estimated =
                    ContextBudget.estimateTextTokens(SYSTEM_PROMPT)
                        + ContextBudget.estimateTextTokens(userPrompt);
            }
            if (estimated > tokenBudget && taskContext.length() > TASK_CONTEXT_TRIM_CHARS) {
                taskContext = trimMiddle(taskContext, TASK_CONTEXT_TRIM_CHARS);
                userPrompt = buildUserPrompt(taskContext, previousSummary, transcript);
            }
            return new ModelClient.Request(
                List.of(
                    new ModelMessage.SystemMessage(SYSTEM_PROMPT),
                    new ModelMessage.UserMessage(userPrompt)),
                List.of());
        }

        List<ModelMessage> apply(String summaryText) {
            List<ModelMessage> compacted = new ArrayList<>(recentTail.size() + 2);
            compacted.add(initialMessage);
            compacted.add(new ModelMessage.UserMessage(wrapSummary(summaryText)));
            compacted.addAll(recentTail);
            return List.copyOf(compacted);
        }
    }

    private static String buildUserPrompt(
        String taskContext, String previousSummary, String transcript) {
        StringBuilder prompt = new StringBuilder();
        prompt.append("<task_context>\n").append(taskContext).append("\n</task_context>\n\n");
        if (previousSummary != null && !previousSummary.isBlank()) {
            prompt.append("<previous_summary>\n")
                .append(previousSummary)
                .append("\n</previous_summary>\n\n");
            prompt.append("<newly_aged_history>\n")
                .append(transcript)
                .append("\n</newly_aged_history>\n\n");
            prompt.append(
                "Merge <previous_summary> and <newly_aged_history> into one updated summary using the six required sections.");
        } else {
            prompt.append("<history_to_summarize>\n")
                .append(transcript)
                .append("\n</history_to_summarize>\n\n");
            prompt.append("Summarize <history_to_summarize> into the six required sections.");
        }
        return prompt.toString();
    }

    private static String formatTranscript(List<ModelMessage> messages, int maxToolResponseChars) {
        StringBuilder out = new StringBuilder();
        for (int index = 0; index < messages.size(); index++) {
            if (index > 0) out.append("\n\n");
            ModelMessage message = messages.get(index);
            switch (message) {
                case ModelMessage.SystemMessage system ->
                    out.append("System:\n").append(safe(system.text()));
                case ModelMessage.UserMessage user -> {
                    out.append("User:\n").append(safe(user.text()));
                    if (!user.images().isEmpty()) {
                        out.append("\n[attached ")
                            .append(user.images().size())
                            .append(" image(s)]");
                    }
                }
                case ModelMessage.AssistantMessage assistant -> {
                    out.append("Assistant:");
                    if (assistant.text() != null && !assistant.text().isBlank()) {
                        out.append('\n').append(assistant.text());
                    }
                    for (ModelMessage.ToolCall call : assistant.toolCalls()) {
                        out.append("\n- Tool call ")
                            .append(call.name())
                            .append(" (id=")
                            .append(call.id())
                            .append("): ")
                            .append(trimIfNeeded(safe(call.arguments()), maxToolResponseChars));
                    }
                }
                case ModelMessage.ToolResponseMessage responses -> {
                    for (int i = 0; i < responses.responses().size(); i++) {
                        if (i > 0) out.append('\n');
                        ModelMessage.ToolResponse response = responses.responses().get(i);
                        out.append("Tool result ")
                            .append(response.name())
                            .append(" (id=")
                            .append(response.id())
                            .append("):\n")
                            .append(trimIfNeeded(safe(response.responseData()), maxToolResponseChars));
                    }
                }
            }
        }
        return out.toString();
    }

    private static String formatMessageText(ModelMessage message) {
        return switch (message) {
            case ModelMessage.SystemMessage system -> safe(system.text());
            case ModelMessage.UserMessage user -> safe(user.text());
            case ModelMessage.AssistantMessage assistant -> safe(assistant.text());
            case ModelMessage.ToolResponseMessage ignored -> "";
        };
    }

    private static String trimIfNeeded(String text, int maxChars) {
        if (text.length() <= maxChars) return text;
        return trimMiddle(text, maxChars);
    }

    private static String trimMiddle(String text, int maxChars) {
        int half = Math.max(100, maxChars / 2);
        return text.substring(0, half)
            + "\n[... "
            + (text.length() - half * 2)
            + " chars omitted for compaction ...]\n"
            + text.substring(text.length() - half);
    }

    private static String safe(String text) {
        return text == null ? "" : text;
    }
}
