package qg.qgent.chat.mapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Types;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import qg.qgent.chat.dto.MessageSendRequest;
import qg.qgent.chat.entity.MessageEntity;
import qg.qgent.chat.service.MessageService;
import qg.qgent.chat.service.MessageViews;
import qg.qgent.chat.service.TopicService;
import qg.qgent.common.web.ApiException;
import qg.qgent.notification.service.NotificationService;
import qg.qgent.realtime.service.EventService;
import qg.qgent.support.IsolatedMysql;
import qg.qgent.user.mapper.UserMapper;

class MessageTypeMysqlIntegrationTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static IsolatedMysql database;

    @BeforeAll
    static void openDatabase() throws Exception {
        database = new IsolatedMysql(MessageMapper.class, TopicMapper.class);
        database.seedPlanMembers();
    }

    @AfterAll
    static void closeDatabase() throws Exception {
        if (database != null) {
            database.close();
        }
    }

    @Test
    void insertsAndReadsEveryAllowedMessageType() throws Exception {
        MessageMapper messages = database.mapper(MessageMapper.class);
        List<MessageEntity> inserted =
                List.of(
                        insertMessage(messages, 1L, "TEXT", "USER", 1L, "{\"text\":\"hello\"}"),
                        insertMessage(
                                messages,
                                2L,
                                "IMAGE",
                                "USER",
                                1L,
                                "{\"attachmentId\":\"11\"}"),
                        insertMessage(
                                messages,
                                3L,
                                "FILE",
                                "USER",
                                1L,
                                "{\"attachmentId\":\"12\"}"),
                        insertMessage(
                                messages,
                                4L,
                                "SYSTEM",
                                "SYSTEM",
                                null,
                                "{\"text\":\"joined\"}"));

        for (MessageEntity expected : inserted) {
            MessageEntity stored = messages.selectById(expected.getId());
            assertThat(stored).isNotNull();
            assertThat(stored.getMessageType()).isEqualTo(expected.getMessageType());
            assertThat(stored.getSenderType()).isEqualTo(expected.getSenderType());
            assertThat(stored.getAuthorUserId()).isEqualTo(expected.getAuthorUserId());
            assertThat(JSON.readTree(stored.getContent()))
                    .isEqualTo(JSON.readTree(expected.getContent()));
        }
    }

    @Test
    void rejectsUnsupportedMessageTypesAtDatabaseLayer() {
        assertThatThrownBy(() -> insertRawMessage(10L, "CODE", "USER", 1L))
                .isInstanceOf(SQLException.class)
                .hasMessageContaining("chk_message_type");
        assertThatThrownBy(() -> insertRawMessage(11L, "UNKNOWN", "USER", 1L))
                .isInstanceOf(SQLException.class)
                .hasMessageContaining("chk_message_type");
    }

    @Test
    void keepsSenderConstraintCompatibleWithMessageTypeConstraint() {
        assertThatThrownBy(() -> insertRawMessage(12L, "TEXT", "SYSTEM", null))
                .isInstanceOf(SQLException.class)
                .hasMessageContaining("chk_message_sender");
    }

    @Test
    void messageServiceRejectsCodeBeforeWritingToMysql() {
        MessageMapper messages = database.mapper(MessageMapper.class);
        long rowsBefore = messages.selectCount(null);
        MessageService service =
                new MessageService(
                        messages,
                        database.mapper(TopicMapper.class),
                        mock(DirectConversationMapper.class),
                        mock(UserMapper.class),
                        mock(TopicService.class),
                        JSON,
                        mock(EventService.class),
                        mock(NotificationService.class),
                        mock(MessageViews.class),
                        mock(ApplicationEventPublisher.class));
        MessageSendRequest request = new MessageSendRequest();
        request.setType("CODE");
        request.setContent(Map.of("language", "java", "code", "return 42;"));

        assertThatThrownBy(() -> service.send(1L, 1L, 1L, request))
                .isInstanceOfSatisfying(
                        ApiException.class,
                        error -> assertThat(error.code()).isEqualTo("MESSAGE_TYPE_INVALID"));
        assertThat(messages.selectCount(null)).isEqualTo(rowsBefore);
    }

    private static MessageEntity insertMessage(
            MessageMapper messages,
            long sequenceNo,
            String messageType,
            String senderType,
            Long authorUserId,
            String content) {
        MessageEntity message = new MessageEntity();
        message.setTopicId(1L);
        message.setSequenceNo(sequenceNo);
        message.setMessageType(messageType);
        message.setSenderType(senderType);
        message.setAuthorUserId(authorUserId);
        message.setContent(content);
        messages.insert(message);
        return message;
    }

    private static void insertRawMessage(
            long sequenceNo, String messageType, String senderType, Long authorUserId)
            throws SQLException {
        try (Connection connection = database.openConnection();
                PreparedStatement statement =
                        connection.prepareStatement(
                                """
                                INSERT INTO messages(
                                    topic_id,
                                    sequence_no,
                                    sender_type,
                                    author_user_id,
                                    message_type,
                                    content
                                ) VALUES (?, ?, ?, ?, ?, ?)
                                """)) {
            statement.setLong(1, 1L);
            statement.setLong(2, sequenceNo);
            statement.setString(3, senderType);
            if (authorUserId == null) {
                statement.setNull(4, Types.BIGINT);
            } else {
                statement.setLong(4, authorUserId);
            }
            statement.setString(5, messageType);
            statement.setString(6, "{\"text\":\"probe\"}");
            statement.executeUpdate();
        }
    }
}
