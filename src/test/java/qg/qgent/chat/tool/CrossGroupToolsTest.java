package qg.qgent.chat.tool;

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
import qg.qgent.chat.mapper.view.GroupMemberRow;
import qg.qgent.chat.service.*;
import qg.qgent.memory.service.*;
import qg.qgent.memory.tool.MemoryTools;
import qg.qgent.project.mapper.ProjectMemberMapper;
import qg.qgent.project.service.ProjectAccessService;
import qg.qgent.project.storage.ProjectDirectoryService;
import qg.qgent.realtime.service.EventService;
import qg.qgent.user.mapper.UserGroupPreferenceMapper;

/** 当前会话工具的读取边界。 */
class CrossGroupToolsTest {
    @TempDir Path root;
    private final ChatGroupMapper groupMapper = mock(ChatGroupMapper.class);
    private final ProjectMemberMapper projectMembers = mock(ProjectMemberMapper.class);
    private final GroupUserMapper groupUsers = mock(GroupUserMapper.class);
    private final MessageMapper messages = mock(MessageMapper.class);
    private final GroupAgentMapper groupAgents = mock(GroupAgentMapper.class);
    private final ProjectAccessService access = mock(ProjectAccessService.class);
    private final GroupService groups = new GroupService(groupMapper, projectMembers, groupUsers, messages,
        mock(GroupReadStateMapper.class), mock(UserGroupPreferenceMapper.class), access, mock(EventService.class), groupAgents, mock(AgentService.class));
    private ChatHistoryService history;
    private GroupMemoryService memories;
    private ChatGroupEntity defaultGroup;
    private ChatGroupEntity restricted;

    @BeforeEach
    void setUp() {
        history = new ChatHistoryService(messages, groups, new ObjectMapper());
        memories = new GroupMemoryService(access, groups, new ProjectDirectoryService(root.toString(), root.toString()), new MemoryDocument(12000), new GroupMemoryMetaStore());
        defaultGroup = group(10L, 1L, true, "项目群聊");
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
    void otherGroupCannotBeReadEvenWhenBothAreMembers() throws Exception {
        memories.writeByAgent(1L, 10L, "当前群记忆");
        memories.writeByAgent(1L, 11L, "其他群秘密");
        var foreign = message(20L, 11L, "其他群消息");
        when(messages.selectById(20L)).thenReturn(foreign);
        when(messages.searchByQuery(1L, List.of(10L), "秘密", 11)).thenReturn(List.of());
        var registry = new qg.qgent.harness.tool.ToolRegistry(new ObjectMapper());
        registry.register(tools(2L, 10L, 4L), memory(2L, 10L, 4L));
        var callbacks = registry.callbacks();
        assertThat(callbacks).extracting(c -> c.name()).doesNotContain("list_groups");
        var readMemory = callbacks.stream().filter(c -> c.name().equals("read_memory")).findFirst().orElseThrow();
        var search = callbacks.stream().filter(c -> c.name().equals("search_chat_history")).findFirst().orElseThrow();
        var read = callbacks.stream().filter(c -> c.name().equals("read_chat_message")).findFirst().orElseThrow();
        assertThat(readMemory.call("{\"scope\":\"group\",\"groupId\":\"11\"}")).contains("当前群记忆").doesNotContain("其他群秘密");
        assertThat(search.call("{\"query\":\"秘密\",\"groupId\":\"11\"}")).doesNotContain("其他群消息");
        assertThat(read.call("{\"messageId\":\"20\",\"groupId\":\"11\"}")).doesNotContain("其他群消息");
        assertThat(memory(2L, null, 4L).readMemory("group")).containsEntry("errorCode", "MEMORY_GROUP_REQUIRED");
    }

    private ChatGroupEntity group(Long id, Long project, boolean isDefault, String name) {
        var group = new ChatGroupEntity();
        group.setId(id);
        group.setProjectId(project);
        group.setDefaultGroup(isDefault);
        group.setName(name);
        when(groupMapper.selectById(id)).thenReturn(group);
        return group;
    }

    private MessageEntity message(Long id, Long group, String text) {
        var message = new MessageEntity();
        message.setId(id);
        message.setGroupId(group);
        message.setSequenceNo(1L);
        message.setMessageType("TEXT");
        message.setSenderType("USER");
        message.setAuthorUserId(2L);
        message.setContent("{\"text\":\"" + text + "\"}");
        return message;
    }

    private GroupMemberRow member(Long id) {
        var row = new GroupMemberRow();
        row.setUserId(id);
        return row;
    }
}
