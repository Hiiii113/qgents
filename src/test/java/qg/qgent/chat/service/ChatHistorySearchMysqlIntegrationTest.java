package qg.qgent.chat.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import qg.qgent.chat.dto.ContextMessage;
import qg.qgent.chat.entity.MessageEntity;
import qg.qgent.chat.entity.TopicEntity;
import qg.qgent.chat.mapper.MessageMapper;
import qg.qgent.chat.mapper.TopicMapper;
import qg.qgent.chat.tool.ChatHistorySearchTool;
import qg.qgent.project.entity.ProjectEntity;
import qg.qgent.project.mapper.ProjectMapper;
import qg.qgent.support.IsolatedMysql;
import qg.qgent.team.entity.TeamEntity;
import qg.qgent.team.mapper.TeamMapper;
import qg.qgent.user.entity.UserEntity;
import qg.qgent.user.mapper.UserMapper;

/** 真实 MySQL 8.4：生成列、ngram 全文索引、LIKE 回退与时间范围检索。 */
class ChatHistorySearchMysqlIntegrationTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    private static IsolatedMysql database;
    private static UserMapper users;
    private static TeamMapper teams;
    private static ProjectMapper projects;
    private static TopicMapper topics;
    private static MessageMapper messages;
    private static Long ownerId;
    private static Long projectId;
    private static ChatHistoryService history;

    @BeforeAll
    static void openDatabase() throws Exception {
        database =
            new IsolatedMysql(
                UserMapper.class,
                TeamMapper.class,
                ProjectMapper.class,
                TopicMapper.class,
                MessageMapper.class);
        users = database.mapper(UserMapper.class);
        teams = database.mapper(TeamMapper.class);
        projects = database.mapper(ProjectMapper.class);
        topics = database.mapper(TopicMapper.class);
        messages = database.mapper(MessageMapper.class);

        UserEntity owner = new UserEntity();
        owner.setEmail("search-owner@example.org");
        owner.setDisplayName("Owner");
        owner.setPasswordHash("unused");
        users.insert(owner);
        ownerId = owner.getId();

        TeamEntity team = new TeamEntity();
        team.setOwnerUserId(ownerId);
        team.setName("Search Team");
        teams.insert(team);

        ProjectEntity project = new ProjectEntity();
        project.setTeamId(team.getId());
        project.setCreatedBy(ownerId);
        project.setName("Search Project");
        projects.insert(project);
        projectId = project.getId();
        history = new ChatHistoryService(messages, mock(TopicService.class), JSON);
    }

    @AfterAll
    static void closeDatabase() throws Exception {
        if (database != null) {
            database.close();
        }
    }

    @Test
    void schemaStoresSearchTextWithNgramFulltextAndTimeIndex() throws Exception {
        try (Connection connection = database.openConnection()) {
            try (PreparedStatement statement =
                    connection.prepareStatement(
                        "SELECT DATA_TYPE, EXTRA FROM information_schema.COLUMNS "
                            + "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'messages' "
                            + "AND COLUMN_NAME = 'search_text'");
                 ResultSet result = statement.executeQuery()) {
                assertThat(result.next()).isTrue();
                assertThat(result.getString("DATA_TYPE")).isEqualTo("longtext");
                assertThat(result.getString("EXTRA")).contains("STORED GENERATED");
            }
            try (PreparedStatement statement =
                    connection.prepareStatement(
                        "SELECT INDEX_TYPE FROM information_schema.STATISTICS "
                            + "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'messages' "
                            + "AND INDEX_NAME = 'ft_msg_search_text'");
                 ResultSet result = statement.executeQuery()) {
                assertThat(result.next()).isTrue();
                assertThat(result.getString("INDEX_TYPE")).isEqualTo("FULLTEXT");
            }
            try (PreparedStatement statement =
                    connection.prepareStatement(
                        "SELECT GROUP_CONCAT(COLUMN_NAME ORDER BY SEQ_IN_INDEX) AS columns "
                            + "FROM information_schema.STATISTICS "
                            + "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'messages' "
                            + "AND INDEX_NAME = 'idx_msg_topic_created_at'");
                 ResultSet result = statement.executeQuery()) {
                assertThat(result.next()).isTrue();
                assertThat(result.getString("columns")).isEqualTo("topic_id,created_at");
            }
            try (Statement statement = connection.createStatement();
                 ResultSet result = statement.executeQuery("SHOW CREATE TABLE messages")) {
                assertThat(result.next()).isTrue();
                assertThat(result.getString(2)).containsIgnoringCase("WITH PARSER `ngram`");
            }
        }
    }

    @Test
    void searchesTextAndAttachmentNamesWithExactTechnicalFallbackAndTopicIsolation() {
        TopicEntity current = createTopic("当前会话");
        TopicEntity other = createTopic("其他会话");
        addTextMessage(current, 1, LocalDateTime.of(2026, 3, 1, 9, 0), "用户登录失败");
        addTextMessage(current, 2, LocalDateTime.of(2026, 3, 1, 9, 1), "用户登录成功");
        addMessage(
            current,
            3,
            LocalDateTime.of(2026, 3, 1, 9, 2),
            "FILE",
            Map.of(
                "attachmentId",
                "99",
                "name",
                "设计文档.pdf",
                "mediaType",
                "application/pdf",
                "size",
                128));
        addTextMessage(current, 4, LocalDateTime.of(2026, 3, 1, 9, 3), "404 error");
        addTextMessage(current, 6, LocalDateTime.of(2026, 3, 1, 9, 5), "fooXbar");
        addTextMessage(current, 7, LocalDateTime.of(2026, 3, 1, 9, 6), "foo_bar path");
        addTextMessage(current, 8, LocalDateTime.of(2026, 3, 1, 9, 7), "progress 500 done");
        addTextMessage(current, 9, LocalDateTime.of(2026, 3, 1, 9, 8), "progress 50% done");
        addTextMessage(current, 10, LocalDateTime.of(2026, 3, 1, 9, 9), "GET /api/v1/users");
        addTextMessage(current, 11, LocalDateTime.of(2026, 3, 1, 9, 10), "a\\b literal");
        addTextMessage(current, 12, LocalDateTime.of(2026, 3, 1, 9, 11), "ab without backslash");
        addTextMessage(current, 13, LocalDateTime.of(2026, 3, 1, 9, 12), "单字测试");
        addTextMessage(other, 1, LocalDateTime.of(2026, 3, 1, 9, 1), "用户登录隔离");

        assertThat(texts(search(current, "登录", null, null)))
            .containsExactly("用户登录成功", "用户登录失败");
        ContextMessage attachment = search(current, "设计", null, null).getFirst();
        assertThat(attachment.getFileName()).isEqualTo("设计文档.pdf");
        assertThat(texts(search(current, "404", null, null))).containsExactly("404 error");
        assertThat(texts(search(current, "foo_bar", null, null)))
            .containsExactly("foo_bar path");
        assertThat(texts(search(current, "50%", null, null)))
            .containsExactly("progress 50% done");
        assertThat(texts(search(current, "/api/v1", null, null)))
            .containsExactly("GET /api/v1/users");
        assertThat(texts(search(current, "a\\b", null, null)))
            .containsExactly("a\\b literal");
        assertThat(texts(search(current, "单", null, null))).containsExactly("单字测试");
    }

    @Test
    void dateRangeCoversWholeDaysAllowsTimeOnlySearchAndCombinesWithKeyword() {
        TopicEntity topic = createTopic("时间范围");
        addTextMessage(topic, 1, LocalDateTime.of(2026, 2, 1, 0, 0), "midnight start");
        addTextMessage(topic, 2, LocalDateTime.of(2026, 2, 1, 12, 0), "noon message");
        addTextMessage(topic, 3, LocalDateTime.of(2026, 2, 2, 0, 0), "next midnight");
        addTextMessage(topic, 4, LocalDateTime.of(2026, 2, 3, 0, 0), "excluded end midnight");

        ChatHistorySearchTool tool =
            new ChatHistorySearchTool(history, ownerId, projectId, topic.getId());
        var timeOnly =
            tool.searchChatHistory(null, "2026-02-01", "2026-02-02", 10);

        assertThat(timeOnly.isOk()).isTrue();
        assertThat(timeOnly.text())
            .contains(
                "conversation " + topic.getId(),
                "next midnight",
                "noon message",
                "midnight start")
            .doesNotContain("excluded end midnight");
        assertThat(
                timeOnly.text().indexOf("next midnight")
                    < timeOnly.text().indexOf("noon message")
                    && timeOnly.text().indexOf("noon message")
                        < timeOnly.text().indexOf("midnight start"))
            .isTrue();

        assertThat(
                texts(
                    history.searchChatHistory(
                        ownerId,
                        projectId,
                        topic.getId(),
                        null,
                        "2026-02-01T12:00:00Z",
                        "2026-02-01T12:00:00Z",
                        10)
                        .messages()))
            .containsExactly("noon message");
        assertThat(
                texts(
                    search(
                        topic,
                        "midnight",
                        "2026-02-01",
                        "2026-02-02")))
            .containsExactly("next midnight", "midnight start");
    }

    private List<ContextMessage> search(
        TopicEntity topic, String query, String startTime, String endTime) {
        return history
            .searchChatHistory(
                ownerId, projectId, topic.getId(), query, startTime, endTime, 50)
            .messages();
    }

    private static List<String> texts(List<ContextMessage> messages) {
        return messages.stream().map(ContextMessage::getText).toList();
    }

    private TopicEntity createTopic(String name) {
        TopicEntity topic = new TopicEntity();
        topic.setProjectId(projectId);
        topic.setCreatedBy(ownerId);
        topic.setDefaultTopic(false);
        topic.setKind(TopicEntity.KIND_TOPIC);
        topic.setName(name);
        topics.insert(topic);
        return topic;
    }

    private void addTextMessage(
        TopicEntity topic, long sequence, LocalDateTime createdAt, String text) {
        addMessage(topic, sequence, createdAt, "TEXT", Map.of("text", text));
    }

    private void addMessage(
        TopicEntity topic,
        long sequence,
        LocalDateTime createdAt,
        String messageType,
        Map<String, Object> content) {
        MessageEntity message = new MessageEntity();
        message.setTopicId(topic.getId());
        message.setSequenceNo(sequence);
        message.setAuthorUserId(ownerId);
        message.setSenderType("USER");
        message.setMessageType(messageType);
        try {
            message.setContent(JSON.writeValueAsString(content));
        } catch (Exception exception) {
            throw new IllegalStateException(exception);
        }
        message.setCreatedAt(createdAt);
        messages.insert(message);
    }
}
