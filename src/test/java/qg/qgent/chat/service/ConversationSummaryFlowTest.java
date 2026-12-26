package qg.qgent.chat.service;

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import qg.qgent.agent.mapper.AgentMapper;
import qg.qgent.agent.service.AgentService;
import qg.qgent.attachment.mapper.AttachmentMapper;
import qg.qgent.attachment.service.AttachmentService;
import qg.qgent.attachment.storage.LocalAttachmentStorage;
import qg.qgent.chat.controller.DirectMessageController;
import qg.qgent.chat.controller.MessageController;
import qg.qgent.chat.controller.TopicController;
import qg.qgent.chat.mapper.*;
import qg.qgent.notification.mapper.NotificationMapper;
import qg.qgent.notification.service.NotificationService;
import qg.qgent.project.mapper.ProjectMapper;
import qg.qgent.project.mapper.ProjectMemberMapper;
import qg.qgent.project.service.ProjectAccessService;
import qg.qgent.realtime.service.EventService;
import qg.qgent.realtime.service.RealtimeHub;
import qg.qgent.support.HttpFlowFixture;
import qg.qgent.support.IsolatedMysql;
import qg.qgent.user.mapper.UserMapper;
import qg.qgent.user.mapper.UserTopicPreferenceMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class ConversationSummaryFlowTest {
    @Test
    void topicAndDirectSummariesFollowSendsAndIdempotentReads(@TempDir Path root) throws Exception {
        try (var db = new IsolatedMysql(); var web = new HttpFlowFixture(db)) {
            seed(db);
            var session = db.transactionalSession(ProjectMapper.class, ProjectMemberMapper.class, TopicMapper.class,
                TopicUserMapper.class, TopicAgentMapper.class, DirectConversationMapper.class, MessageMapper.class,
                TopicReadStateMapper.class, UserMapper.class, UserTopicPreferenceMapper.class, AgentMapper.class,
                NotificationMapper.class, AttachmentMapper.class);
            var projectRows = session.getMapper(ProjectMapper.class);
            var members = session.getMapper(ProjectMemberMapper.class);
            var topicRows = session.getMapper(TopicMapper.class);
            var topicUsers = session.getMapper(TopicUserMapper.class);
            var directRows = session.getMapper(DirectConversationMapper.class);
            var messageRows = session.getMapper(MessageMapper.class);
            var users = session.getMapper(UserMapper.class);
            var agentRows = session.getMapper(AgentMapper.class);
            var agents = new AgentService(agentRows);
            var access = new ProjectAccessService(projectRows, members);
            var events = new EventService(members, topicRows, new RealtimeHub(web.json));
            var state = new ConversationState(messageRows, session.getMapper(TopicReadStateMapper.class));
            var attachments = new AttachmentService(session.getMapper(AttachmentMapper.class),
                new LocalAttachmentStorage(root.toString(), 900), access, web.tokens, db.transactions(), 1024);
            var views = new MessageViews(users, agentRows, attachments, web.json);
            web.bean(TopicService.class, () -> new TopicService(topicRows, members, topicUsers, messageRows, state,
                session.getMapper(UserTopicPreferenceMapper.class), access, events, session.getMapper(TopicAgentMapper.class), agents));
            web.bean(MessageService.class, () -> new MessageService(messageRows, topicRows, directRows, users,
                web.get(TopicService.class), web.json, events,
                new NotificationService(session.getMapper(NotificationMapper.class), events), views, web::publishEvent));
            web.bean(DirectMessageService.class, () -> new DirectMessageService(directRows, topicRows, topicUsers, state,
                web.get(MessageService.class), access, members, projectRows, agents, agentRows, users));
            web.bean(TopicController.class, () -> new TopicController(web.get(TopicService.class)));
            web.bean(MessageController.class, () -> new MessageController(web.get(MessageService.class)));
            web.bean(DirectMessageController.class, () -> new DirectMessageController(web.get(DirectMessageService.class)));
            MockMvc mvc = web.start();
            String first = "Bearer " + web.tokens.access(1L), second = "Bearer " + web.tokens.access(2L);
            String base = "/api/v1/projects/1/";
            String direct = base + "direct-messages";
            assertThat(read(web, mvc, first, direct)).isEmpty();

            String dm = postData(web, mvc, first, direct, Map.of("peerType", "USER", "peerId", "2")).path("id").asText();
            String withAgent = postData(web, mvc, first, direct, Map.of("peerType", "AGENT", "peerId", "1")).path("id").asText();
            for (String id : List.of(dm, withAgent)) {
                var topic = topicRows.selectById(Long.valueOf(id));
                topic.setCreatedAt(LocalDateTime.of(2020, 1, id.equals(dm) ? 1 : 2, 0, 0));
                topicRows.updateById(topic);
            }
            JsonNode ordered = read(web, mvc, first, direct);
            assertThat(ordered).extracting(row -> row.path("id").asText()).containsExactly(withAgent, dm);
            assertThat(ordered.get(0).at("/peer/type").asText()).isEqualTo("AGENT");
            assertThat(ordered.get(0).at("/peer/displayName").asText()).isEqualTo("Review Agent");
            assertThat(ordered.get(1).at("/peer/displayName").asText()).isEqualTo("Bob");
            assertThat(ordered.get(1).at("/peer/avatarUrl").asText()).isEqualTo("https://assets.example/bob.png");
            assertThat(read(web, mvc, second, direct + "/" + dm).at("/peer/displayName").asText()).isEqualTo("Alice");
            assertSummary(web, mvc, first, direct, dm, "lastMessage", null, null, 0);

            String topics = base + "topics";
            String topic = postData(web, mvc, first, topics,
                Map.of("title", "Summary Topic", "userIds", List.of("2"), "agentIds", List.of())).path("id").asText();
            assertSummary(web, mvc, first, topics, topic, "latestMessage", null, null, 0);
            mvc.perform(put(topics + "/" + topic + "/pin").header("Authorization", first)
                    .contentType(MediaType.APPLICATION_JSON).content("{\"pinned\":true}"))
                .andExpect(status().isOk());

            for (String collection : List.of(direct, topics)) {
                String id = collection.equals(direct) ? dm : topic;
                String summaryField = collection.equals(direct) ? "lastMessage" : "latestMessage";
                String url = collection + "/" + id;
                send(web, mvc, first, url, "own message", List.of());
                assertSummary(web, mvc, first, collection, id, summaryField, "own message", "Alice", 0);
                assertSummary(web, mvc, second, collection, id, summaryField, "own message", "Alice", 1);
                var mentions = collection.equals(topics) ? List.of(Map.of("type", "USER", "id", "1")) : List.of();
                send(web, mvc, second, url, "reply", mentions);
                assertSummary(web, mvc, first, collection, id, summaryField, "reply", "Bob", 1);
                assertSummary(web, mvc, second, collection, id, summaryField, "reply", "Bob", 1);
                if (collection.equals(topics)) {
                    JsonNode detail = read(web, mvc, first, url);
                    assertThat(detail.path("memberCount").asLong()).isEqualTo(2);
                    assertThat(detail.path("pinned").asBoolean()).isTrue();
                    assertThat(detail.path("mentionedUnread").asLong()).isEqualTo(1);
                    assertThat(detail.path("defaultTopic").asBoolean()).isFalse();
                    assertThat(read(web, mvc, second, url).path("pinned").asBoolean()).isFalse();
                }
                for (int repeat = 0; repeat < 2; repeat++) {
                    JsonNode cursor = postData(web, mvc, first, url + "/read", Map.of());
                    assertThat(cursor.path("lastReadSequenceNo").asLong()).isEqualTo(2);
                    assertThat(cursor.path("unreadCount").asLong()).isZero();
                    assertSummary(web, mvc, first, collection, id, summaryField, "reply", "Bob", 0);
                }
                send(web, mvc, second, url, "after read", List.of());
                assertSummary(web, mvc, first, collection, id, summaryField, "after read", "Bob", 1);
                if (collection.equals(topics)) {
                    assertThat(read(web, mvc, first, url).path("mentionedUnread").asLong()).isZero();
                    assertThat(read(web, mvc, first, url).path("pinned").asBoolean()).isTrue();
                }
            }
            assertThat(read(web, mvc, first, direct)).extracting(row -> row.path("id").asText()).containsExactly(dm, withAgent);
            assertSummary(web, mvc, first, direct, withAgent, "lastMessage", null, null, 0);
        }
    }

    private static JsonNode read(HttpFlowFixture web, MockMvc mvc, String auth, String url) throws Exception {
        return web.json.readTree(mvc.perform(get(url).header("Authorization", auth)).andExpect(status().isOk())
            .andReturn().getResponse().getContentAsByteArray()).path("data");
    }

    private static JsonNode postData(HttpFlowFixture web, MockMvc mvc, String auth, String url, Object body) throws Exception {
        return web.json.readTree(mvc.perform(post(url).header("Authorization", auth).contentType(MediaType.APPLICATION_JSON)
                .content(web.json.writeValueAsBytes(body))).andExpect(status().isOk())
            .andReturn().getResponse().getContentAsByteArray()).path("data");
    }

    private static void send(HttpFlowFixture web, MockMvc mvc, String auth, String url, String text, Object mentions) throws Exception {
        mvc.perform(post(url + "/messages").header("Authorization", auth).contentType(MediaType.APPLICATION_JSON)
                .content(web.json.writeValueAsBytes(Map.of("type", "TEXT", "content", Map.of("text", text), "mentions", mentions))))
            .andExpect(status().isCreated());
    }

    private static void assertSummary(HttpFlowFixture web, MockMvc mvc, String auth, String collection, String id,
                                      String field, String text, String sender, long unread) throws Exception {
        JsonNode detail = read(web, mvc, auth, collection + "/" + id);
        JsonNode listed = java.util.stream.StreamSupport.stream(read(web, mvc, auth, collection).spliterator(), false)
            .filter(row -> row.path("id").asText().equals(id)).findFirst().orElseThrow();
        assertThat(listed).isEqualTo(detail);
        assertThat(detail.path("unreadCount").asLong()).isEqualTo(unread);
        if (text == null) {
            assertThat(detail.path(field).isNull()).isTrue();
            assertThat(detail.path("latestActivityAt")).isEqualTo(detail.path("createdAt"));
        } else {
            assertThat(detail.at("/" + field + "/text").asText()).isEqualTo(text);
            assertThat(detail.at("/" + field + "/senderName").asText()).isEqualTo(sender);
            assertThat(detail.at("/" + field + "/type").asText()).isEqualTo("TEXT");
            assertThat(detail.path("latestActivityAt")).isEqualTo(detail.path("lastMessageAt"));
        }
    }

    private static void seed(IsolatedMysql db) throws Exception {
        try (var connection = db.openConnection(); var statement = connection.createStatement()) {
            statement.execute("""
                INSERT INTO users(id,email,display_name,password_hash,avatar_url) VALUES
                  (1,'a@example.org','Alice','unused',NULL),(2,'b@example.org','Bob','unused','https://assets.example/bob.png');
                INSERT INTO projects(id,created_by,name) VALUES (1,1,'Project');
                INSERT INTO project_members(project_id,user_id,role) VALUES (1,1,'PROJECT_ADMIN'),(1,2,'PROJECT_MEMBER');
                INSERT INTO agents(id,project_id,name,status) VALUES (1,1,'Review Agent','ACTIVE');
                """);
        }
    }
}
