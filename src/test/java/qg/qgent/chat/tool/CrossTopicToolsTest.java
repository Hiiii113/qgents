package qg.qgent.chat.tool;

import qg.qgent.chat.service.ConversationState;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import qg.qgent.agent.service.AgentService;
import qg.qgent.chat.dto.ContextMessage;
import qg.qgent.chat.entity.*;
import qg.qgent.chat.mapper.*;
import qg.qgent.chat.mapper.view.TopicMemberRow;
import qg.qgent.chat.service.*;
import qg.qgent.memory.service.*;
import qg.qgent.memory.tool.MemoryTools;
import qg.qgent.project.mapper.ProjectMemberMapper;
import qg.qgent.project.service.ProjectAccessService;
import qg.qgent.project.storage.ProjectDirectoryService;
import qg.qgent.realtime.service.EventService;
import qg.qgent.user.mapper.UserTopicPreferenceMapper;

/** 当前会话工具的读取边界。 */
class CrossTopicToolsTest {
    @TempDir Path root;
    private final TopicMapper groupMapper = mock(TopicMapper.class);
    private final ProjectMemberMapper projectMembers = mock(ProjectMemberMapper.class);
    private final TopicUserMapper groupUsers = mock(TopicUserMapper.class);
    private final MessageMapper messages = mock(MessageMapper.class);
    private final TopicAgentMapper groupAgents = mock(TopicAgentMapper.class);
    private final ProjectAccessService access = mock(ProjectAccessService.class);
    private final TopicService groups = new TopicService(groupMapper, projectMembers, groupUsers, messages,
        new ConversationState(messages, mock(TopicReadStateMapper.class)), mock(UserTopicPreferenceMapper.class), access, mock(EventService.class), groupAgents, mock(AgentService.class));
    private ChatHistoryService history;
    private TopicMemoryService memories;
    private TopicEntity defaultTopic;
    private TopicEntity restricted;

    @BeforeEach
    void setUp() {
        history = new ChatHistoryService(messages, groups, new ObjectMapper());
        memories = new TopicMemoryService(access, groups, new ProjectDirectoryService(root.toString(), root.toString()), new MemoryDocument(12000), new TopicMemoryMetaStore());
        defaultTopic = group(10L, 1L, true, "项目Topic");
        restricted = group(11L, 1L, false, "后端改造");
        when(projectMembers.selectMembers(1L)).thenReturn(List.of(member(2L), member(3L)));
        when(groupUsers.selectUserIds(11L)).thenReturn(List.of(2L));
        when(groupAgents.selectAgentIds(10L)).thenReturn(List.of(4L));
        when(groupAgents.selectAgentIds(11L)).thenReturn(List.of(4L));
    }

    private ChatHistorySearchTool tools(Long actor, Long destination, Long agent) {
        return new ChatHistorySearchTool(history, actor, 1L, destination);
    }

    private MemoryTools memory(Long actor, Long destination, Long agent) {
        return new MemoryTools(null, memories, null, actor, 1L, destination, agent, false);
    }

    @Test
    void otherTopicCannotBeReadEvenWhenBothAreMembers() throws Exception {
        memories.writeByAgent(1L, 10L, "当前Topic 记忆");
        memories.writeByAgent(1L, 11L, "其他 Topic秘密");
        var foreign = message(20L, 11L, "其他 Topic消息");
        when(messages.selectById(20L)).thenReturn(foreign);
        when(messages.searchByQuery(
                        1L, List.of(10L), "秘密", true, null, null, null, false, 11))
                .thenReturn(List.of());
        var registry = new qg.qgent.harness.tool.ToolRegistry(new ObjectMapper());
        registry.register(tools(2L, 10L, 4L), memory(2L, 10L, 4L));
        var callbacks = registry.callbacks();
        assertThat(callbacks).extracting(c -> c.name()).doesNotContain("list_groups");
        var readMemory = callbacks.stream().filter(c -> c.name().equals("read_memory")).findFirst().orElseThrow();
        var search = callbacks.stream().filter(c -> c.name().equals("search_chat_history")).findFirst().orElseThrow();
        var read = callbacks.stream().filter(c -> c.name().equals("read_chat_message")).findFirst().orElseThrow();
        assertThat(readMemory.call("{\"scope\":\"topic\",\"topicId\":\"11\"}")).isEqualTo("当前Topic 记忆");
        assertThat(search.call("{\"query\":\"秘密\",\"topicId\":\"11\"}")).doesNotContain("其他 Topic消息");
        assertThat(read.call("{\"messageId\":\"20\",\"topicId\":\"11\"}")).doesNotContain("其他 Topic消息");
        assertThat(memory(2L, null, 4L).readMemory("topic").errorCode()).isEqualTo("MEMORY_TOPIC_REQUIRED");
    }

    private TopicEntity group(Long id, Long project, boolean isDefault, String name) {
        var group = new TopicEntity();
        group.setId(id);
        group.setProjectId(project);
        group.setDefaultTopic(isDefault);
        group.setName(name);
        when(groupMapper.selectById(id)).thenReturn(group);
        return group;
    }

    private MessageEntity message(Long id, Long group, String text) {
        var message = new MessageEntity();
        message.setId(id);
        message.setTopicId(group);
        message.setSequenceNo(1L);
        message.setMessageType("TEXT");
        message.setSenderType("USER");
        message.setAuthorUserId(2L);
        message.setContent("{\"text\":\"" + text + "\"}");
        return message;
    }

    private TopicMemberRow member(Long id) {
        var row = new TopicMemberRow();
        row.setUserId(id);
        return row;
    }
}
