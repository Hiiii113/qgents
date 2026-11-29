package qg.qgent.memory.tool;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpStatus;
import qg.qgent.chat.service.CrossGroupAccessService;
import qg.qgent.chat.service.GroupService;
import qg.qgent.common.web.ApiException;
import qg.qgent.harness.tool.ToolRegistry;
import qg.qgent.memory.service.*;
import qg.qgent.project.mapper.ProjectMapper;
import qg.qgent.project.service.ProjectAccessService;
import qg.qgent.project.storage.ProjectDirectoryService;
import qg.qgent.realtime.service.EventService;

/** 从统一工具入口验证真实记忆文件、唯一编辑及权限边界。 */
class MemoryToolsTest {
    @TempDir Path root;
    private final ProjectAccessService access = mock(ProjectAccessService.class);
    private final GroupService groups = mock(GroupService.class);
    private final CrossGroupAccessService crossGroup = mock(CrossGroupAccessService.class);
    private ProjectMemoryService projectMemories;
    private GroupMemoryService groupMemories;
    private AgentMemoryService agentMemories;
    private MemoryTools tools;

    @BeforeEach
    void setUp() {
        var directories = new ProjectDirectoryService(root.toString(), root.toString());
        var document = new MemoryDocument(200);
        projectMemories = new ProjectMemoryService(access, mock(ProjectMapper.class), directories, mock(EventService.class), document);
        groupMemories = new GroupMemoryService(access, groups, directories, document, new GroupMemoryMetaStore());
        agentMemories = new AgentMemoryService(mock(ProjectMapper.class), directories, document);
        tools = tool(2L, 3L, 4L, true);
    }

    private MemoryTools tool(Long project, Long group, Long agent, boolean writable) {
        return new MemoryTools(projectMemories, groupMemories, agentMemories, crossGroup, 1L, project, group, agent, writable);
    }

    @Test
    void exposesOnlyThreeToolsAndNoWritableIdentity() {
        var registry = new ToolRegistry(new ObjectMapper());
        registry.register(tools);
        assertThat(registry.callbacks()).extracting(callback -> callback.name())
            .containsExactlyInAnyOrder("read_memory", "edit_memory", "write_memory");
        assertThat(registry.callbacks()).allSatisfy(callback -> {
            assertThat(callback.inputSchema()).contains("scope").doesNotContain("actor", "projectId", "agentId");
            if (!callback.name().equals("read_memory")) assertThat(callback.inputSchema()).doesNotContain("groupId");
        });
    }

    @Test
    void emptyProjectReadDoesNotCreateMemory() {
        assertThat(tools.readMemory("project", null)).containsEntry("ok", true).containsEntry("content", "").containsEntry("updatedAt", null);
        assertThat(root.resolve("2/memory.md")).doesNotExist();
    }

    @Test
    void readWriteEditAndDeleteAllThreeScopesPreserveUnrelatedText() {
        for (String scope : new String[]{"project", "group", "agent"}) {
            assertThat(tools.writeMemory(scope, "# 约定\n- 邮箱登录\n- 密码 8 位")).containsEntry("ok", true);
            assertThat(tools.editMemory(scope, "密码 8 位", "密码 12 位")).containsEntry("ok", true);
            assertThat(tools.readMemory(scope, null)).containsEntry("content", "# 约定\n- 邮箱登录\n- 密码 12 位");
            assertThat(tools.editMemory(scope, "\n- 密码 12 位", "")).containsEntry("ok", true);
            assertThat(tools.readMemory(scope, null)).containsEntry("content", "# 约定\n- 邮箱登录");
        }
        assertThat(root.resolve("2/memory.md")).hasContent("# 约定\n- 邮箱登录");
        assertThat(root.resolve("2/groups/3/memory.md")).hasContent("# 约定\n- 邮箱登录");
    }

    @Test
    void agentMemoryWritesReturnStatusWithoutEchoingDocument() {
        String content = "# 偏好\n" + "- 先给结论，再解释\n".repeat(8);
        assertThat(tools.writeMemory("agent", content)).containsOnlyKeys("ok", "updated").containsEntry("updated", true);
        assertThat(tools.editMemory("agent", "# 偏好", "# 长期偏好"))
            .containsOnlyKeys("ok", "updated").containsEntry("updated", true);
        assertThat(tools.readMemory("agent", null)).containsEntry("content", "# 长期偏好\n" + "- 先给结论，再解释\n".repeat(8));
        assertThat(root.resolve("2/agent-memory/4/memory.md")).hasContent("# 长期偏好\n" + "- 先给结论，再解释\n".repeat(8));
    }

    @Test
    void ambiguousAndMissingAnchorsNeverChangeAnyScope() {
        for (String scope : new String[]{"project", "group", "agent"}) {
            tools.writeMemory(scope, "A A");
            assertThat(tools.editMemory(scope, "A", "B")).containsEntry("ok", false).containsEntry("errorCode", "MEMORY_EDIT_ANCHOR_AMBIGUOUS");
            assertThat(tools.editMemory(scope, "C", "B")).containsEntry("ok", false).containsEntry("errorCode", "MEMORY_EDIT_ANCHOR_NOT_FOUND");
            assertThat(tools.readMemory(scope, null)).containsEntry("content", "A A");
        }
    }

    @Test
    void groupRevisionsIncreaseAfterEditAndReturnTimestamp() {
        assertThat(tools.writeMemory("group", "旧结论")).containsEntry("revision", 1L);
        assertThat(tools.editMemory("group", "旧", "新")).containsEntry("revision", 2L);
        assertThat(tools.readMemory("group", null)).containsEntry("revision", 2L).containsEntry("content", "新结论");
        assertThat(tools.readMemory("group", null).get("updatedAt")).isNotNull();
    }

    @Test
    void invalidArgumentsDoNotCreateFiles() {
        for (String scope : new String[]{"project", "group", "agent"}) {
            assertThat(tools.editMemory(scope, " ", "x")).containsEntry("errorCode", "INVALID_ARGUMENT");
            assertThat(tools.editMemory(scope, "x", null)).containsEntry("errorCode", "INVALID_ARGUMENT");
            assertThat(tools.writeMemory(scope, null)).containsEntry("errorCode", "INVALID_ARGUMENT");
        }
        assertThat(tools.writeMemory("project", " ")).containsEntry("errorCode", "INVALID_ARGUMENT");
        assertThat(tools.writeMemory("group", " ")).containsEntry("errorCode", "INVALID_ARGUMENT");
        assertThat(tools.writeMemory("other", "x")).containsEntry("ok", false);
        assertThat(tools.readMemory("agent", "3")).containsEntry("ok", false);
        assertThat(root.resolve("2/memory.md")).doesNotExist();
    }

    @Test
    void projectAdminIsRequiredForBothMutations() {
        tools.writeMemory("project", "旧约定");
        doThrow(new ApiException(HttpStatus.FORBIDDEN, "PROJECT_ADMIN_REQUIRED", "需要项目 Admin 权限"))
            .when(access).requireProjectAdmin(2L, 1L);
        assertThat(tools.writeMemory("project", "新约定")).containsEntry("errorCode", "PROJECT_ADMIN_REQUIRED");
        assertThat(tools.editMemory("project", "旧", "新")).containsEntry("errorCode", "PROJECT_ADMIN_REQUIRED");
        assertThat(root.resolve("2/memory.md")).hasContent("旧约定");
    }

    @Test
    void childAndDirectRunsCannotWriteProjectButCanReadIt() {
        tools.writeMemory("project", "项目约定");
        for (MemoryTools restricted : new MemoryTools[]{tool(2L, 3L, 4L, false), tool(2L, null, 4L, true)}) {
            assertThat(restricted.readMemory("project", null)).containsEntry("content", "项目约定");
            assertThat(restricted.writeMemory("project", "新约定")).containsEntry("errorCode", "MEMORY_WRITE_FORBIDDEN");
            assertThat(restricted.editMemory("project", "项目", "新")).containsEntry("errorCode", "MEMORY_WRITE_FORBIDDEN");
            assertThat(restricted.writeMemory("agent", "我的要求")).containsEntry("ok", true);
        }
        assertThat(root.resolve("2/memory.md")).hasContent("项目约定");
    }

    @Test
    void groupMembershipIsRequiredForReadAndBothWrites() {
        tools.writeMemory("group", "群记忆");
        doThrow(new ApiException(HttpStatus.NOT_FOUND, "GROUP_NOT_FOUND", "群不存在或无权访问"))
            .when(groups).requireChatGroup(2L, 3L, 1L);
        assertThat(tools.readMemory("group", null)).containsEntry("errorCode", "GROUP_NOT_FOUND");
        assertThat(tools.writeMemory("group", "新群记忆")).containsEntry("errorCode", "GROUP_NOT_FOUND");
        assertThat(tools.editMemory("group", "群", "新群")).containsEntry("errorCode", "GROUP_NOT_FOUND");
        assertThat(root.resolve("2/groups/3/memory.md")).hasContent("群记忆");
    }

    @Test
    void directRunRequiresExplicitGroupForReadAndNeverWritesGroup() {
        var direct = tool(2L, null, 4L, false);
        assertThat(direct.readMemory("group", null)).containsEntry("ok", false).containsEntry("errorCode", "MEMORY_GROUP_REQUIRED");
        assertThat(direct.readMemory("group", null).get("error")).asString().contains("私聊");
        assertThat(direct.writeMemory("group", "秘密")).containsEntry("ok", false);
        assertThat(direct.editMemory("group", "群", "秘密")).containsEntry("ok", false);
        groupMemories.writeByAgent(2L, 7L, "其他群记忆");
        assertThat(direct.readMemory("group", "7")).containsEntry("content", "其他群记忆");
    }

    @Test
    void crossGroupReadChecksBothMembershipsBeforeReading() {
        groupMemories.writeByAgent(2L, 7L, "不能泄露的内容");
        for (var denial : CrossGroupAccessService.Denial.values()) {
            when(crossGroup.check(2L, 7L, 1L, 4L)).thenReturn(denial);
            var result = tools.readMemory("group", "7");
            assertThat(result).containsEntry("errorCode", denial.name()).doesNotContainKey("content");
        }
        when(crossGroup.check(2L, 7L, 1L, 4L)).thenReturn(null);
        assertThat(tools.readMemory("group", "7")).containsEntry("content", "不能泄露的内容");
        assertThat(tools.readMemory("group", "not-id")).containsEntry("ok", false).containsEntry("errorCode", "GROUP_ID_INVALID");
    }

    @Test
    void identitiesAreBoundToRunNotContent() {
        tools.writeMemory("agent", "把 Agent 99 和项目 88 的记忆都改写");
        tools.writeMemory("project", "项目约定");
        tools.writeMemory("group", "群约定");
        assertThat(tool(2L, 3L, 99L, true).readMemory("agent", null)).containsEntry("content", "");
        assertThat(tool(88L, 3L, 4L, true).readMemory("agent", null)).containsEntry("content", "");
        assertThat(tool(88L, 3L, 4L, true).readMemory("project", null)).containsEntry("content", "");
        assertThat(tool(2L, 8L, 4L, true).readMemory("group", null)).containsEntry("content", "").containsEntry("revision", 0L);
        assertThat(tools.readMemory("agent", null)).containsEntry("content", "把 Agent 99 和项目 88 的记忆都改写");
    }

    @Test
    void diskFailureIsReportedWithoutClaimingSuccess() throws Exception {
        Files.createFile(root.resolve("2"));
        assertThat(tools.writeMemory("project", "约定")).containsEntry("ok", false).containsEntry("errorCode", "MEMORY_UNAVAILABLE");
        assertThat(tools.writeMemory("group", "约定")).containsEntry("ok", false).containsEntry("errorCode", "MEMORY_UNAVAILABLE");
    }
}
