package qg.qgent.chat.tool;

import qg.qgent.chat.dto.MessageResponse;
import qg.qgent.chat.dto.MessageSendRequest;
import qg.qgent.chat.service.MessageService;
import qg.qgent.harness.tool.Tool;
import qg.qgent.harness.tool.ToolErrors;
import qg.qgent.harness.tool.ToolOutput;
import qg.qgent.harness.tool.ToolParam;

import java.util.Map;
import java.util.StringJoiner;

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
            "Send a message in the current direct chat and continue running (e.g., a brief overview for a complex task). "
                + "Direct chats do not support mentions. Not for Topics or subagents.")
    public ToolOutput sendDirectMessage(
        @ToolParam(description = "Message text to send to the user") String text) {
        if (text == null || text.isBlank()) {
            return ToolOutput.error("INVALID_ARGUMENT", "text must not be blank");
        }
        return ToolErrors.execute("DIRECT_MESSAGE_FAILED", "Failed to send direct message", () -> {
            MessageSendRequest request = new MessageSendRequest();
            request.setType("TEXT");
            request.setContent(Map.of("text", text.trim()));
            MessageResponse sent = messages.replyInConversation(agentId, conversationId, request);
            if (sent == null) {
                return ToolOutput.ok("Sent direct message.");
            }
            StringJoiner meta = new StringJoiner(", ");
            if (sent.getId() != null && !sent.getId().isBlank()) meta.add("messageId=" + sent.getId());
            if (sent.getSequence() != null) meta.add("seq=" + sent.getSequence());
            return ToolOutput.ok(
                meta.length() == 0
                    ? "Sent direct message."
                    : "Sent direct message (" + meta + ").");
        });
    }
}
