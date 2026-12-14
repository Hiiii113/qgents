package qg.qgent.chat.tool;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import qg.qgent.chat.dto.MessageResponse;
import qg.qgent.chat.dto.MessageSendRequest;
import qg.qgent.chat.dto.TopicMemberResponse;
import qg.qgent.chat.service.MessageService;
import qg.qgent.harness.tool.ToolOutput;
import qg.qgent.support.TestIds;

class TopicMessageToolTest {

    @Test
    void sendsPublicMessageWithValidatedMentionsAndReturnsConciseText() {
        MessageService messages = mock(MessageService.class);
        Long actorId = TestIds.next(), topicId = TestIds.next(), agentId = TestIds.next(), peerId = TestIds.next();
        MessageResponse response = new MessageResponse();
        response.setId("55");
        response.setSequence(9L);
        when(messages.sendAsAgent(eq(agentId), eq(topicId), eq(actorId), any())).thenReturn(response);

        TopicMessageTool tool = new TopicMessageTool(
            messages,
            () -> List.of(new TopicMemberResponse(peerId.toString(), "前端 Agent", null, null, "AGENT", null)),
            actorId,
            topicId,
            agentId);

        ToolOutput output = tool.sendTopicMessage(
            "  接口已就绪，请联调。 ",
            List.of(new TopicMessageTool.MentionTarget("agent", peerId.toString())));

        assertThat(output.isOk()).isTrue();
        assertThat(output.text()).contains("messageId=55", "seq=9").doesNotContain("\"ok\"");
        ArgumentCaptor<MessageSendRequest> sent = ArgumentCaptor.forClass(MessageSendRequest.class);
        verify(messages).sendAsAgent(eq(agentId), eq(topicId), eq(actorId), sent.capture());
        assertThat(sent.getValue().getContent()).containsEntry("text", "接口已就绪，请联调。");
        assertThat(sent.getValue().getMentions()).hasSize(1);
    }

    @Test
    void rejectsMentionOutsideCurrentTopicWithoutSending() {
        MessageService messages = mock(MessageService.class);
        Long actorId = TestIds.next(), topicId = TestIds.next(), agentId = TestIds.next();
        TopicMessageTool tool = new TopicMessageTool(messages, List::of, actorId, topicId, agentId);

        ToolOutput output = tool.sendTopicMessage(
            "通知外部成员",
            List.of(new TopicMessageTool.MentionTarget("USER", "999999")));

        assertThat(output.isFailed()).isTrue();
        assertThat(output.errorCode()).isEqualTo("MENTION_NOT_IN_TOPIC");
        assertThat(output.text()).contains("MENTION_NOT_IN_TOPIC").doesNotContain("\"ok\"");
        verify(messages, never()).sendAsAgent(any(), any(), any(), any());
    }
}
