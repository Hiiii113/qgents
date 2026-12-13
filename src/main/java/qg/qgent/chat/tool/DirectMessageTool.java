package qg.qgent.chat.tool;

import qg.qgent.chat.dto.MessageResponse;
import qg.qgent.chat.dto.MessageSendRequest;
import qg.qgent.chat.service.MessageService;
import qg.qgent.harness.tool.Tool;
import qg.qgent.harness.tool.ToolErrors;
import qg.qgent.harness.tool.ToolParam;
import qg.qgent.harness.tool.ToolResult;

import java.util.Map;

/**
 * 根运行在当前私聊会话内主动发送消息的工具（如大型任务开始时的简短概述），发送后继续当前运行。
 */
public final class DirectMessageTool {
    private final MessageService messages;
    private final Long conversationId;
    private final Long agentId;

    public DirectMessageTool(MessageService messages, Long conversationId, Long agentId) {
        this.messages = messages;
        this.conversationId = conversationId;
        this.agentId = agentId;
    }

    @Tool(
        name = "send_direct_message",
        description =
            "在当前私聊发送一条完整消息并继续当前运行（例如大型任务开始时的简短目标与做法概述）。私聊不支持提及，不用于 Topic 或子 Agent。")
    public ToolResult sendDirectMessage(
        @ToolParam(description = "要展示给用户的消息正文") String text) {
        if (text == null || text.isBlank()) {
            return ToolResult.error("INVALID_ARGUMENT", "消息内容不能为空");
        }
        return ToolErrors.call("DIRECT_MESSAGE_FAILED", "发送私聊消息失败", () -> {
            MessageSendRequest request = new MessageSendRequest();
            request.setType("TEXT");
            request.setContent(Map.of("text", text.trim()));
            MessageResponse sent = messages.replyInConversation(agentId, conversationId, request);
            ToolResult result = ToolResult.ok();
            if (sent != null) {
                result.put("messageId", sent.getId());
                result.put("sequence", sent.getSequence());
            }
            return result;
        });
    }
}
