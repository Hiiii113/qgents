package qg.qgent.chat.service;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import org.junit.jupiter.api.Test;
import qg.qgent.chat.entity.MessageEntity;
import qg.qgent.chat.mapper.MessageMapper;
import qg.qgent.common.web.ApiException;
import qg.qgent.support.TestIds;

class ChatHistoryServiceTest {
    private final MessageMapper messages = mock(MessageMapper.class);
    private final TopicService groups = mock(TopicService.class);
    private final ChatHistoryService service =
            new ChatHistoryService(messages, groups, new ObjectMapper());

    @Test
    void textAndAttachmentsUseTheirStructuredContent() {
        Long group = TestIds.next();
        MessageEntity message = new MessageEntity();
        message.setId(TestIds.next());
        message.setTopicId(group);
        message.setMessageType("TEXT");
        message.setContent("{\"text\":\"```java\\nreturn 42;\\n```\"}");
        when(messages.selectById(message.getId())).thenReturn(message);
        assertThat(
                        service.readChatMessage(
                                        TestIds.next(), TestIds.next(), group, message.getId())
                                .getText())
                .isEqualTo("```java\nreturn 42;\n```");

        String attachmentId = Long.toString(TestIds.next());
        message.setMessageType("IMAGE");
        message.setContent(
                "{\"attachmentId\":\""
                        + attachmentId
                        + "\",\"name\":\"photo.png\","
                        + "\"mediaType\":\"image/png\",\"size\":2048}");
        var context =
                service.readChatMessage(TestIds.next(), TestIds.next(), group, message.getId());
        assertThat(context.getAttachmentId()).isEqualTo(attachmentId);
        assertThat(context.getFileName()).isEqualTo("photo.png");
        assertThat(context.getMediaType()).isEqualTo("image/png");
        assertThat(context.getSize()).isEqualTo(2048L);
        assertThat(context.getText()).isEmpty();
    }

    @Test
    void readingMessagePreservesFullBodyAndReplyRelationship() {
        Long actor = TestIds.next(), project = TestIds.next(), group = TestIds.next();
        Long id = TestIds.next(), original = TestIds.next();
        MessageEntity message = new MessageEntity();
        message.setId(id);
        message.setTopicId(group);
        message.setReplyToMessageId(original);
        message.setMessageType("TEXT");
        message.setContent("{\"text\":\"" + "需求".repeat(500) + "\"}");
        when(messages.selectById(id)).thenReturn(message);
        var result = service.readChatMessage(actor, project, group, id);
        assertThat(result.getId()).isEqualTo(id.toString());
        assertThat(result.getReplyToId()).isEqualTo(original.toString());
        assertThat(result.getText()).isEqualTo("需求".repeat(500));
        verify(groups).requireTopicMember(project, group, actor);
    }

    @Test
    void agentMessagesExposeTheirOwnSenderId() {
        Long group = TestIds.next(), agentId = TestIds.next();
        MessageEntity message = new MessageEntity();
        message.setId(TestIds.next());
        message.setTopicId(group);
        message.setMessageType("TEXT");
        message.setSenderType("AGENT");
        message.setSenderAgentId(agentId);
        message.setContent("{\"text\":\"好的\"}");
        when(messages.selectById(message.getId())).thenReturn(message);

        var context =
                service.readChatMessage(TestIds.next(), TestIds.next(), group, message.getId());

        assertThat(context.getSenderType()).isEqualTo("AGENT");
        assertThat(context.getSenderId()).isEqualTo(agentId.toString());
    }

    @Test
    void corruptedContentFailsWithMessageId() {
        Long id = TestIds.next();
        MessageEntity message = new MessageEntity();
        message.setId(id);
        message.setTopicId(TestIds.next());
        message.setMessageType("TEXT");
        message.setContent("{not json");
        when(messages.selectById(id)).thenReturn(message);

        assertThatThrownBy(() ->
                        service.readChatMessage(
                                TestIds.next(), TestIds.next(), message.getTopicId(), id))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(id.toString())
                .hasCauseInstanceOf(Exception.class);
    }

    @Test
    void searchFetchesOneExtraMatchToMarkClippingAndKeepsTheLimitBounded() {
        Long actor = TestIds.next(), project = TestIds.next(), group = TestIds.next();
        List<MessageEntity> matches =
                List.of(
                        message(TestIds.next(), group),
                        message(TestIds.next(), group),
                        message(TestIds.next(), group));
        when(messages.searchByQuery(project, List.of(group), "登录", 3)).thenReturn(matches);

        var clipped = service.searchChatHistory(actor, project, group, " 登录 ", 2);

        assertThat(clipped.messages()).hasSize(2);
        assertThat(clipped.truncated()).isTrue();
        when(messages.searchByQuery(project, List.of(group), "登录", 11)).thenReturn(matches);

        var complete = service.searchChatHistory(actor, project, group, "登录", 10);

        assertThat(complete.messages()).hasSize(3);
        assertThat(complete.truncated()).isFalse();
        verify(groups, times(2)).requireTopicMember(project, group, actor);
    }

    @Test
    void messageFromAnotherTopicIsNotReturned() {
        Long id = TestIds.next();
        MessageEntity message = new MessageEntity();
        message.setTopicId(TestIds.next());
        when(messages.selectById(id)).thenReturn(message);
        assertThatThrownBy(() ->
                        service.readChatMessage(TestIds.next(), TestIds.next(), TestIds.next(), id))
                .isInstanceOf(ApiException.class);
    }

    private MessageEntity message(Long id, Long group) {
        MessageEntity message = new MessageEntity();
        message.setId(id);
        message.setTopicId(group);
        message.setMessageType("TEXT");
        message.setSenderType("USER");
        message.setContent("{\"text\":\"命中\"}");
        return message;
    }
}
