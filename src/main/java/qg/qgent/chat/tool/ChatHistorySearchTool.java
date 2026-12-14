package qg.qgent.chat.tool;

import org.springframework.http.HttpStatus;
import qg.qgent.chat.service.ChatHistoryService;
import qg.qgent.common.web.ApiException;
import qg.qgent.harness.tool.ParallelTool;
import qg.qgent.harness.tool.Tool;
import qg.qgent.harness.tool.ToolErrors;
import qg.qgent.harness.tool.ToolOutput;
import qg.qgent.harness.tool.ToolParam;

/** 当前会话的历史检索。 */
public final class ChatHistorySearchTool {
    private final ChatHistoryService history;
    private final Long actor;
    private final Long projectId;
    private final Long topicId;

    public ChatHistorySearchTool(ChatHistoryService history, Long actor, Long projectId, Long topicId) {
        this.history = history;
        this.actor = actor;
        this.projectId = projectId;
        this.topicId = topicId;
    }

    @ParallelTool
    @Tool(
        name = "search_chat_history",
        description =
            "Search messages in the current conversation by keyword. "
                + "Returns excerpts (up to 200 chars each); call read_chat_message with messageId for full text.")
    public ToolOutput searchChatHistory(
        @ToolParam(description = "Non-blank search keyword") String query,
        @ToolParam(description = "Max results (default 10, max 50)", required = false) Integer limit) {
        if (query == null || query.isBlank()) {
            return ToolOutput.error("CHAT_HISTORY_QUERY_REQUIRED", "query must not be blank");
        }
        return ToolErrors.execute("CHAT_HISTORY_UNAVAILABLE", "Failed to search chat history", () -> {
            int count = Math.max(1, Math.min(limit == null ? 10 : limit, 50));
            ChatHistoryService.SearchResult search =
                history.searchChatHistory(actor, projectId, topicId, query, count);
            return ToolOutput.ok(
                ChatToolOutput.formatSearch(topicId, search.messages(), count, search.truncated()));
        });
    }

    @ParallelTool
    @Tool(
        name = "read_chat_message",
        description =
            "Read the full text, replyToId, and attachment reference of a message in the current conversation by messageId.")
    public ToolOutput readChatMessage(
        @ToolParam(description = "Message ID from context, search_chat_history, or replyToId")
        String messageId) {
        return ToolErrors.execute("CHAT_HISTORY_UNAVAILABLE", "Failed to read chat message", () -> {
            Long id = parseId(messageId, "MESSAGE_ID_INVALID", "messageId must be a numeric message ID");
            var message = history.readChatMessage(actor, projectId, topicId, id);
            return ToolOutput.ok(ChatToolOutput.formatMessage(topicId, message));
        });
    }

    private Long parseId(String value, String code, String message) {
        try {
            return Long.valueOf(value);
        } catch (NumberFormatException exception) {
            throw new ApiException(HttpStatus.BAD_REQUEST, code, message);
        }
    }
}
