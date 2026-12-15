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
import qg.qgent.harness.tool.ToolOutput;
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
        ToolOutput result = tool.sendDirectMessage("  我会先检查配置，再修改代码并跑测试。 ");

        assertThat(result.isOk()).isTrue();
        assertThat(result.text()).contains("messageId=99", "seq=3").doesNotContain("\"ok\"");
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

        ToolOutput result = tool.sendDirectMessage("   ");

        assertThat(result.isFailed()).isTrue();
        assertThat(result.errorCode()).isEqualTo("INVALID_ARGUMENT");
        assertThat(result.text()).doesNotContain("\"ok\"");
        verify(messages, never()).replyInConversation(any(), any(), any());
    }
}
