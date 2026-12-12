package qg.qgent.chat.tool;

import org.springframework.http.HttpStatus;
import qg.qgent.chat.service.ChatHistoryService;
import qg.qgent.common.web.ApiException;
import qg.qgent.harness.tool.ParallelTool;
import qg.qgent.harness.tool.Tool;
import qg.qgent.harness.tool.ToolErrors;
import qg.qgent.harness.tool.ToolParam;
import qg.qgent.harness.tool.ToolResult;


/** 当前会话的历史检索。 */
public final class ChatHistorySearchTool {
    private final ChatHistoryService history;
    private final Long actor;
    private final Long projectId;
    private final Long groupId;

    public ChatHistorySearchTool(ChatHistoryService history, Long actor, Long projectId, Long groupId) {
        this.history = history;
        this.actor = actor;
        this.projectId = projectId;
        this.groupId = groupId;
    }

    @ParallelTool
    @Tool(name = "search_chat_history", description = "按非空关键词检索当前会话聊天记录；按 limit 返回摘要（每条 200 字），全文用 read_chat_message；truncated 为 true 表示命中超过 limit 未全部返回。")
    public ToolResult searchChatHistory(
        @ToolParam(description = "非空检索关键词") String query,
        @ToolParam(description = "最大命中数，默认 10、最多 50", required = false) Integer limit) {
        if (query == null || query.isBlank())
            return ToolResult.error("CHAT_HISTORY_QUERY_REQUIRED", "search_chat_history 需要非空 query");
        return ToolErrors.call("CHAT_HISTORY_UNAVAILABLE", "聊天记录检索失败", () -> {
            Long source = groupId;
            int count = Math.max(1, Math.min(limit == null ? 10 : limit, 50));
            ChatHistoryService.SearchResult search =
                history.searchChatHistory(actor, projectId, source, query, count);
            ToolResult result = ToolResult.ok();
            result.put("group", source.toString());
            result.put("messages", ChatToolOutput.digest(search.messages(), count));
            if (search.truncated()) result.put("truncated", true);
            return result;
        });
    }

    @ParallelTool
    @Tool(name = "read_chat_message", description = "按消息 ID 读取当前会话的全文及 replyToId。")
    public ToolResult readChatMessage(
        @ToolParam(description = "消息 ID，来自上下文、检索结果或 replyToId") String messageId) {
        return ToolErrors.call("CHAT_HISTORY_UNAVAILABLE", "聊天消息读取失败", () -> {
            Long id = parseId(messageId, "MESSAGE_ID_INVALID", "messageId 必须是消息 ID");
            Long source = groupId;
            ToolResult result = ToolResult.ok();
            result.put("group", source.toString());
            result.put("message", history.readChatMessage(actor, projectId, source, id));
            return result;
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
