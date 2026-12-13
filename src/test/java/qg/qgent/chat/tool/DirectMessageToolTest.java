package qg.qgent.chat.tool;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import qg.qgent.chat.dto.MessageResponse;
import qg.qgent.chat.dto.MessageSendRequest;
import qg.qgent.chat.service.MessageService;
import qg.qgent.harness.tool.ToolResult;
import qg.qgent.support.TestIds;

class DirectMessageToolTest {

    @Test
    void sendsCompleteTextMessageIntoCurrentDirectConversationWithoutMentions() {
        MessageService messages = mock(MessageService.class);
        Long conversationId = TestIds.next(), agentId = TestIds.next();
        MessageResponse response = new MessageResponse();
        response.setId("99");
        response.setSequence(3L);
        when(messages.replyInConversation(eq(agentId), eq(conversationId), any())).thenReturn(response);

        DirectMessageTool tool = new DirectMessageTool(messages, conversationId, agentId);
        ToolResult result = tool.sendDirectMessage("  我会先检查配置，再修改代码并跑测试。 ");

        assertThat(result.get("ok")).isEqualTo(true);
        assertThat(result.get("messageId")).isEqualTo("99");
        assertThat(result.get("sequence")).isEqualTo(3L);
        ArgumentCaptor<MessageSendRequest> sent = ArgumentCaptor.forClass(MessageSendRequest.class);
        verify(messages).replyInConversation(eq(agentId), eq(conversationId), sent.capture());
        assertThat(sent.getValue().getType()).isEqualTo("TEXT");
        assertThat(sent.getValue().getContent()).containsEntry("text", "我会先检查配置，再修改代码并跑测试。");
        assertThat(sent.getValue().getMentions()).isNullOrEmpty();
    }

    @Test
    void rejectsBlankMessageWithoutCallingMessageService() {
        MessageService messages = mock(MessageService.class);
        DirectMessageTool tool = new DirectMessageTool(messages, TestIds.next(), TestIds.next());

        ToolResult result = tool.sendDirectMessage("   ");

        assertThat(result.get("ok")).isEqualTo(false);
        assertThat(result.get("errorCode")).isEqualTo("INVALID_ARGUMENT");
        verify(messages, never()).replyInConversation(any(), any(), any());
    }
}
