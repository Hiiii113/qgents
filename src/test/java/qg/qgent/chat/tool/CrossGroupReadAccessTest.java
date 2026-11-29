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

/** 跨群读取权限与聊天服务：成员变更、项目边界及消息归属（经由 {@link ChatHistorySearchTool} 与 {@link MemoryTools}）。 */
class CrossGroupReadAccessTest {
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
    private CrossGroupAccessService crossGroup;
    private ChatGroupEntity defaultGroup;
    private ChatGroupEntity restricted;

    @BeforeEach
    void setUp() {
        history = new ChatHistoryService(messages, groups, new ObjectMapper());
        memories = new GroupMemoryService(access, groups, new ProjectDirectoryService(root.toString(), root.toString()), new MemoryDocument(12000), new GroupMemoryMetaStore());
        crossGroup = new CrossGroupAccessService(groups);
        defaultGroup = group(10L, 1L, true, "项目群聊");
        restricted = group(11L, 1L, false, "后端改造");
        when(projectMembers.selectMembers(1L)).thenReturn(List.of(member(2L), member(3L)));
        when(groupUsers.selectUserIds(11L)).thenReturn(List.of(2L));
        when(groupAgents.selectAgentIds(10L)).thenReturn(List.of(4L));
        when(groupAgents.selectAgentIds(11L)).thenReturn(List.of(4L));
    }

    private ChatHistorySearchTool tools(Long actor, Long destination, Long agent) {
        return new ChatHistorySearchTool(history, crossGroup, actor, 1L, destination, agent);
    }

    private MemoryTools memory(Long actor, Long destination, Long agent) {
        return new MemoryTools(null, memories, null, crossGroup, actor, 1L, destination, agent, false);
    }

    @Test
    void readsMemorySearchResultsAndFullMessagesWithReplyRelationship() {
        memories.writeByAgent(1L, 10L, "# 后端群结论：先做邮箱登录");
        var stored = message(20L, 10L, "昨天完成登录联调");
        stored.setReplyToMessageId(21L);
        when(messages.searchByQuery(1L, List.of(10L), "登录", 10)).thenReturn(List.of(stored));
        when(messages.selectById(20L)).thenReturn(stored);
        assertThat(memory(2L, 11L, 4L).readMemory("group", "10")).containsEntry("content", "# 后端群结论：先做邮箱登录");
        var found = tools(2L, 11L, 4L).searchChatHistory("登录", "10", null);
        assertThat(found).containsEntry("ok", true).containsEntry("group", "10");
        assertThat((List<Map<String, Object>>) found.get("messages")).singleElement().satisfies(item -> assertThat(item).containsEntry("text", "昨天完成登录联调"));
        var read = (ContextMessage) tools(2L, 11L, 4L).readChatMessage("20", "10").get("message");
        assertThat(read.getText()).isEqualTo("昨天完成登录联调");
        assertThat(read.getReplyToId()).isEqualTo("21");
    }

    @Test
    void defaultDestinationMayReadRestrictedSourceWhenRequesterAndAgentAreMembers() {
        memories.writeByAgent(1L, 11L, "内部计划");
        assertThat(memory(2L, 10L, 4L).readMemory("group", "11")).containsEntry("content", "内部计划");
    }

    @Test
    void deniedMemorySearchAndMessageReadsNeverLeakContent() {
        memories.writeByAgent(1L, 11L, "内部计划");
        for (Long actor : List.of(2L, 3L)) {
            Long agent = actor.equals(2L) ? 5L : 4L;
            String code = actor.equals(2L) ? "AGENT_NOT_IN_GROUP" : "REQUESTER_NOT_IN_GROUP";
            assertThat(memory(actor, 10L, agent).readMemory("group", "11")).containsEntry("errorCode", code).doesNotContainKey("content");
            assertThat(tools(actor, 10L, agent).searchChatHistory("计划", "11", null)).containsEntry("errorCode", code).doesNotContainKey("messages");
            assertThat(tools(actor, 10L, agent).readChatMessage("20", "11")).containsEntry("errorCode", code).doesNotContainKey("message");
        }
        verifyNoInteractions(messages);
    }

    @Test
    void foreignProjectGroupCannotBeRead() {
        group(12L, 99L, false, "其他项目");
        assertThat(memory(2L, 10L, 4L).readMemory("group", "12")).containsEntry("errorCode", "REQUESTER_NOT_IN_GROUP");
        assertThat(tools(2L, 10L, 4L).searchChatHistory("key", "12", null)).containsEntry("errorCode", "REQUESTER_NOT_IN_GROUP");
    }

    @Test
    void membershipChangeAppliesToNextRead() {
        memories.writeByAgent(1L, 11L, "内部计划");
        var memory = memory(2L, 10L, 4L);
        assertThat(memory.readMemory("group", "11")).containsEntry("ok", true);
        when(groupUsers.selectUserIds(11L)).thenReturn(List.of());
        assertThat(memory.readMemory("group", "11")).containsEntry("errorCode", "REQUESTER_NOT_IN_GROUP");
        assertThat(tools(2L, 10L, 4L).readChatMessage("20", "11")).containsEntry("errorCode", "REQUESTER_NOT_IN_GROUP");
    }

    @Test
    void messageMustBelongToRequestedGroup() {
        when(messages.selectById(20L)).thenReturn(message(20L, 10L, "不能泄露"));
        var result = tools(2L, 10L, 4L).readChatMessage("20", "11");
        assertThat(result).containsEntry("errorCode", "MESSAGE_NOT_FOUND").doesNotContainKey("message");
        assertThat(result.toString()).doesNotContain("不能泄露");
    }

    @Test
    void listsReadableAndDeniedGroupsWithReasonsIncludingAgentOnlyGroups() {
        var agentOnly = group(12L, 1L, false, "仅 Agent 群");
        when(groupAgents.selectGroupIds(4L)).thenReturn(List.of(10L, 11L, 12L));
        when(groupMapper.listByProject(1L)).thenReturn(List.of(defaultGroup, restricted));
        var result = tools(3L, 10L, 4L).listGroups();
        assertThat((List<Map<String, Object>>) result.get("groups")).hasSize(2).allSatisfy(item -> assertThat(item).containsEntry("readable", false).containsEntry("reason", "REQUESTER_NOT_IN_GROUP"));
        assertThat(((List<Map<String, Object>>) result.get("groups")).get(1)).containsEntry("title", agentOnly.getName());
        var readable = tools(2L, 11L, 4L).listGroups();
        assertThat((List<Map<String, Object>>) readable.get("groups")).anySatisfy(item -> assertThat(item).containsEntry("id", "10").containsEntry("readable", true).doesNotContainKey("reason"));
    }

    @Test
    void malformedArgumentsDoNotReadHistory() {
        assertThat(tools(2L, 11L, 4L).searchChatHistory(" ", "10", null)).containsEntry("errorCode", "CHAT_HISTORY_QUERY_REQUIRED");
        assertThat(tools(2L, 11L, 4L).searchChatHistory("key", "群", null)).containsEntry("ok", false);
        assertThat(tools(2L, null, 4L).readChatMessage("20", null)).containsEntry("ok", false);
        verifyNoInteractions(messages);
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
