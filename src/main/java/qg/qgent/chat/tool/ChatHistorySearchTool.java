package qg.qgent.chat.tool;

import org.springframework.http.HttpStatus;
import qg.qgent.chat.service.ChatHistoryService;
import qg.qgent.chat.service.CrossGroupAccessService;
import qg.qgent.common.web.ApiException;
import qg.qgent.harness.tool.ParallelTool;
import qg.qgent.harness.tool.Tool;
import qg.qgent.harness.tool.ToolErrors;
import qg.qgent.harness.tool.ToolParam;
import qg.qgent.harness.tool.ToolResult;

import java.util.LinkedHashMap;
import java.util.Map;

/** 当前群与经权限校验的跨群检索。 */
public final class ChatHistorySearchTool {
    private final ChatHistoryService history;
    private final CrossGroupAccessService access;
    private final Long actor;
    private final Long projectId;
    private final Long groupId;
    private final Long agentId;

    public ChatHistorySearchTool(ChatHistoryService history, CrossGroupAccessService access,
                                 Long actor, Long projectId, Long groupId, Long agentId) {
        this.history = history;
        this.access = access;
        this.actor = actor;
        this.projectId = projectId;
        this.groupId = groupId;
        this.agentId = agentId;
    }

    @ParallelTool
    @Tool(name = "list_groups", description = "列出项目内其他群 ID、名称与跨群可读状态及原因。不可读时按 reason 如实说明，不得猜测或复述该群内容。")
    public ToolResult listGroups() {
        var groups = access.otherGroups(projectId, groupId, actor, agentId).stream().map(checked -> {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", checked.id());
            item.put("title", checked.title());
            item.put("readable", checked.denial() == null);
            if (checked.denial() != null) item.put("reason", checked.denial().name());
            return item;
        }).toList();
        ToolResult result = ToolResult.ok();
        result.put("groups", groups);
        return result;
    }

    @ParallelTool
    @Tool(name = "search_chat_history", description = "按非空关键词检索聊天记录；省略 groupId 搜当前会话，指定则须提问用户和 Agent 都属于目标群。按 limit 返回摘要（每条 200 字），全文用 read_chat_message；truncated 为 true 表示命中超过 limit 未全部返回。")
    public ToolResult searchChatHistory(
        @ToolParam(description = "非空检索关键词") String query,
        @ToolParam(description = "目标群 ID，省略搜当前会话", required = false) String groupId,
        @ToolParam(description = "最大命中数，默认 10、最多 50", required = false) Integer limit) {
        if (query == null || query.isBlank())
            return ToolResult.error("CHAT_HISTORY_QUERY_REQUIRED", "search_chat_history 需要非空 query");
        return ToolErrors.call("CHAT_HISTORY_UNAVAILABLE", "聊天记录检索失败", () -> {
            Long source = source(groupId);
            ToolResult denial = denial(source, groupId);
            if (denial != null) return denial;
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
    @Tool(name = "read_chat_message", description = "按消息 ID 读取全文及 replyToId。省略 groupId 读当前会话；指定时经跨群权限校验，消息必须属于目标群。")
    public ToolResult readChatMessage(
        @ToolParam(description = "消息 ID，来自上下文、检索结果或 replyToId") String messageId,
        @ToolParam(description = "目标群 ID，省略读当前会话", required = false) String groupId) {
        return ToolErrors.call("CHAT_HISTORY_UNAVAILABLE", "聊天消息读取失败", () -> {
            Long id = parseId(messageId, "MESSAGE_ID_INVALID", "messageId 必须是消息 ID");
            Long source = source(groupId);
            ToolResult denial = denial(source, groupId);
            if (denial != null) return denial;
            ToolResult result = ToolResult.ok();
            result.put("group", source.toString());
            result.put("message", history.readChatMessage(actor, projectId, source, id));
            return result;
        });
    }

    private Long source(String requested) {
        if (requested != null) return parseId(requested, "GROUP_ID_INVALID", "groupId 必须是群 ID");
        if (groupId == null) throw new ApiException(HttpStatus.BAD_REQUEST, "CHAT_HISTORY_GROUP_REQUIRED", "当前运行未关联群聊，请指定 groupId");
        return groupId;
    }

    private Long parseId(String value, String code, String message) {
        try {
            return Long.valueOf(value);
        } catch (NumberFormatException exception) {
            throw new ApiException(HttpStatus.BAD_REQUEST, code, message);
        }
    }

    private ToolResult denial(Long source, String requested) {
        if (requested == null) return null;
        var denial = access.check(projectId, source, actor, agentId);
        if (denial == null) return null;
        return switch (denial) {
            case REQUESTER_NOT_IN_GROUP -> ToolResult.error(denial.name(), "提问用户不在目标群，不能透露该群内容");
            case AGENT_NOT_IN_GROUP -> ToolResult.error(denial.name(), "Agent 不在目标群，无法读取该群内容");
        };
    }
}
