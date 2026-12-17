package qg.qgent.chat.service;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.LocalDateTime;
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
        when(messages.searchByQuery(
                        project, List.of(group), "登录", true, null, null, null, false, 3))
                .thenReturn(matches);

        var clipped = service.searchChatHistory(actor, project, group, " 登录 ", null, null, 2);

        assertThat(clipped.messages()).hasSize(2);
        assertThat(clipped.truncated()).isTrue();
        when(messages.searchByQuery(
                        project, List.of(group), "登录", true, null, null, null, false, 11))
                .thenReturn(matches);

        var complete =
                service.searchChatHistory(actor, project, group, "登录", null, null, 10);

        assertThat(complete.messages()).hasSize(3);
        assertThat(complete.truncated()).isFalse();
        verify(groups, times(2)).requireTopicMember(project, group, actor);
    }

    @Test
    void dateRangeCoversWholeUtcDaysAndAllowsBlankQuery() {
        Long actor = TestIds.next(), project = TestIds.next(), group = TestIds.next();
        when(messages.searchByQuery(
                        project,
                        List.of(group),
                        null,
                        false,
                        null,
                        LocalDateTime.of(2026, 1, 1, 0, 0),
                        LocalDateTime.of(2026, 1, 3, 0, 0),
                        false,
                        11))
                .thenReturn(List.of());

        var result =
                service.searchChatHistory(
                        actor, project, group, "  ", "2026-01-01", "2026-01-02", 10);

        assertThat(result.messages()).isEmpty();
        assertThat(result.truncated()).isFalse();
    }

    @Test
    void isoRangeNormalizesOffsetsToUtcAndIncludesExactTimestampBounds() {
        Long actor = TestIds.next(), project = TestIds.next(), group = TestIds.next();
        when(messages.searchByQuery(
                        project,
                        List.of(group),
                        "登录",
                        true,
                        null,
                        LocalDateTime.of(2026, 1, 1, 2, 0),
                        LocalDateTime.of(2026, 1, 1, 3, 0),
                        true,
                        11))
                .thenReturn(List.of());

        var result =
                service.searchChatHistory(
                        actor,
                        project,
                        group,
                        "登录",
                        "2026-01-01T10:00:00+08:00",
                        "2026-01-01T03:00:00Z",
                        10);

        assertThat(result.messages()).isEmpty();
    }

    @Test
    void technicalTermsUseEscapedSubstringFallback() {
        Long actor = TestIds.next(), project = TestIds.next(), group = TestIds.next();
        when(messages.searchByQuery(
                        project,
                        List.of(group),
                        "50%_a!b",
                        false,
                        "%50!%!_a!!b%",
                        null,
                        null,
                        false,
                        11))
                .thenReturn(List.of());

        var result =
                service.searchChatHistory(actor, project, group, "50%_a!b", null, null, 10);

        assertThat(result.messages()).isEmpty();

        when(messages.searchByQuery(
                        project, List.of(group), "404", false, "%404%", null, null, false, 11))
                .thenReturn(List.of());

        assertThat(
                        service.searchChatHistory(
                                        actor, project, group, "404", null, null, 10)
                                .messages())
                .isEmpty();
    }

    @Test
    void rejectsMissingFiltersInvalidTimesAndReversedRanges() {
        Long actor = TestIds.next(), project = TestIds.next(), group = TestIds.next();

        assertThatThrownBy(
                        () ->
                                service.searchChatHistory(
                                        actor, project, group, " ", null, null, 10))
                .isInstanceOfSatisfying(
                        ApiException.class,
                        error -> assertThat(error.code()).isEqualTo("CHAT_SEARCH_QUERY_REQUIRED"));
        assertThatThrownBy(
                        () ->
                                service.searchChatHistory(
                                        actor, project, group, "登录", "2026-02-30", null, 10))
                .isInstanceOfSatisfying(
                        ApiException.class,
                        error -> assertThat(error.code()).isEqualTo("CHAT_SEARCH_TIME_INVALID"));
        assertThatThrownBy(
                        () ->
                                service.searchChatHistory(
                                        actor,
                                        project,
                                        group,
                                        "登录",
                                        "2026-01-02",
                                        "2026-01-01",
                                        10))
                .isInstanceOfSatisfying(
                        ApiException.class,
                        error ->
                                assertThat(error.code())
                                        .isEqualTo("CHAT_SEARCH_TIME_RANGE_INVALID"));
        assertThatThrownBy(
                        () ->
                                service.searchChatHistory(
                                        actor,
                                        project,
                                        group,
                                        "登录",
                                        "2026-01-01T12:00:00+08:00",
                                        "2026-01-01T03:59:59Z",
                                        10))
                .isInstanceOfSatisfying(
                        ApiException.class,
                        error ->
                                assertThat(error.code())
                                        .isEqualTo("CHAT_SEARCH_TIME_RANGE_INVALID"));
        verifyNoInteractions(messages);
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
