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
import qg.qgent.chat.service.TopicService;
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
    private final TopicService groups = mock(TopicService.class);
    private ProjectMemoryService projectMemories;
    private TopicMemoryService groupMemories;
    private AgentMemoryService agentMemories;
    private MemoryTools tools;

    @BeforeEach
    void setUp() {
        var directories = new ProjectDirectoryService(root.toString(), root.toString());
        var document = new MemoryDocument(200);
        projectMemories = new ProjectMemoryService(access, mock(ProjectMapper.class), directories, mock(EventService.class), document);
        groupMemories = new TopicMemoryService(access, groups, directories, document, new TopicMemoryMetaStore());
        agentMemories = new AgentMemoryService(mock(ProjectMapper.class), directories, document);
        tools = tool(2L, 3L, 4L, true);
    }

    private MemoryTools tool(Long project, Long group, Long agent, boolean writable) {
        return new MemoryTools(projectMemories, groupMemories, agentMemories, 1L, project, group, agent, writable);
    }

    @Test
    void exposesOnlyThreeToolsAndNoWritableIdentity() {
        var registry = new ToolRegistry(new ObjectMapper());
        registry.register(tools);
        assertThat(registry.callbacks()).extracting(callback -> callback.name())
            .containsExactlyInAnyOrder("read_memory", "edit_memory", "write_memory");
        assertThat(registry.callbacks()).allSatisfy(callback -> {
            assertThat(callback.inputSchema()).contains("scope").doesNotContain("actor", "projectId", "agentId");
            if (!callback.name().equals("read_memory")) assertThat(callback.inputSchema()).doesNotContain("topicId");
        });
    }

    @Test
    void emptyProjectReadDoesNotCreateMemory() {
        assertThat(tools.readMemory("project")).containsEntry("ok", true).containsEntry("content", "").containsEntry("updatedAt", null);
        assertThat(root.resolve("2/memory.md")).doesNotExist();
    }

    @Test
    void readWriteEditAndDeleteAllThreeScopesPreserveUnrelatedText() {
        for (String scope : new String[]{"project", "topic", "agent"}) {
            assertThat(tools.writeMemory(scope, "# 约定\n- 邮箱登录\n- 密码 8 位")).containsEntry("ok", true);
            assertThat(tools.editMemory(scope, "密码 8 位", "密码 12 位")).containsEntry("ok", true);
            assertThat(tools.readMemory(scope)).containsEntry("content", "# 约定\n- 邮箱登录\n- 密码 12 位");
            assertThat(tools.editMemory(scope, "\n- 密码 12 位", "")).containsEntry("ok", true);
            assertThat(tools.readMemory(scope)).containsEntry("content", "# 约定\n- 邮箱登录");
        }
        assertThat(root.resolve("2/memory.md")).hasContent("# 约定\n- 邮箱登录");
        assertThat(root.resolve("2/topics/3/memory.md")).hasContent("# 约定\n- 邮箱登录");
    }

    @Test
    void agentMemoryWritesReturnStatusWithoutEchoingDocument() {
        String content = "# 偏好\n" + "- 先给结论，再解释\n".repeat(8);
        assertThat(tools.writeMemory("agent", content)).containsOnlyKeys("ok", "updated").containsEntry("updated", true);
        assertThat(tools.editMemory("agent", "# 偏好", "# 长期偏好"))
            .containsOnlyKeys("ok", "updated").containsEntry("updated", true);
        assertThat(tools.readMemory("agent")).containsEntry("content", "# 长期偏好\n" + "- 先给结论，再解释\n".repeat(8));
        assertThat(root.resolve("2/agent-memory/4/memory.md")).hasContent("# 长期偏好\n" + "- 先给结论，再解释\n".repeat(8));
    }

    @Test
    void ambiguousAndMissingAnchorsNeverChangeAnyScope() {
        for (String scope : new String[]{"project", "topic", "agent"}) {
            tools.writeMemory(scope, "A A");
            assertThat(tools.editMemory(scope, "A", "B")).containsEntry("ok", false).containsEntry("errorCode", "MEMORY_EDIT_ANCHOR_AMBIGUOUS");
            assertThat(tools.editMemory(scope, "C", "B")).containsEntry("ok", false).containsEntry("errorCode", "MEMORY_EDIT_ANCHOR_NOT_FOUND");
            assertThat(tools.readMemory(scope)).containsEntry("content", "A A");
        }
    }

    @Test
    void groupRevisionsIncreaseAfterEditAndReturnTimestamp() {
        assertThat(tools.writeMemory("topic", "旧结论")).containsEntry("revision", 1L);
        assertThat(tools.editMemory("topic", "旧", "新")).containsEntry("revision", 2L);
        assertThat(tools.readMemory("topic")).containsEntry("revision", 2L).containsEntry("content", "新结论");
        assertThat(tools.readMemory("topic").get("updatedAt")).isNotNull();
    }

    @Test
    void invalidArgumentsDoNotCreateFiles() {
        for (String scope : new String[]{"project", "topic", "agent"}) {
            assertThat(tools.editMemory(scope, " ", "x")).containsEntry("errorCode", "INVALID_ARGUMENT");
            assertThat(tools.editMemory(scope, "x", null)).containsEntry("errorCode", "INVALID_ARGUMENT");
            assertThat(tools.writeMemory(scope, null)).containsEntry("errorCode", "INVALID_ARGUMENT");
        }
        assertThat(tools.writeMemory("project", " ")).containsEntry("errorCode", "INVALID_ARGUMENT");
        assertThat(tools.writeMemory("topic", " ")).containsEntry("errorCode", "INVALID_ARGUMENT");
        assertThat(tools.writeMemory("other", "x")).containsEntry("ok", false);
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
            assertThat(restricted.readMemory("project")).containsEntry("content", "项目约定");
            assertThat(restricted.writeMemory("project", "新约定")).containsEntry("errorCode", "MEMORY_WRITE_FORBIDDEN");
            assertThat(restricted.editMemory("project", "项目", "新")).containsEntry("errorCode", "MEMORY_WRITE_FORBIDDEN");
            assertThat(restricted.writeMemory("agent", "我的要求")).containsEntry("ok", true);
        }
        assertThat(root.resolve("2/memory.md")).hasContent("项目约定");
    }

    @Test
    void groupMembershipIsRequiredForReadAndBothWrites() {
        tools.writeMemory("topic", "Topic 记忆");
        doThrow(new ApiException(HttpStatus.NOT_FOUND, "TOPIC_NOT_FOUND", "Topic 不存在或无权访问"))
            .when(groups).requireTopic(2L, 3L, 1L);
        assertThat(tools.readMemory("topic")).containsEntry("errorCode", "TOPIC_NOT_FOUND");
        assertThat(tools.writeMemory("topic", "新Topic 记忆")).containsEntry("errorCode", "TOPIC_NOT_FOUND");
        assertThat(tools.editMemory("topic", "群", "新群")).containsEntry("errorCode", "TOPIC_NOT_FOUND");
        assertThat(root.resolve("2/topics/3/memory.md")).hasContent("Topic 记忆");
    }

    @Test
    void directRunRequiresExplicitTopicForReadAndNeverWritesTopic() {
        var direct = tool(2L, null, 4L, false);
        assertThat(direct.readMemory("topic")).containsEntry("ok", false).containsEntry("errorCode", "MEMORY_TOPIC_REQUIRED");
        assertThat(direct.readMemory("topic").get("error")).asString().contains("私聊");
        assertThat(direct.writeMemory("topic", "秘密")).containsEntry("ok", false);
        assertThat(direct.editMemory("topic", "群", "秘密")).containsEntry("ok", false);
    }

    @Test
    void identitiesAreBoundToRunNotContent() {
        tools.writeMemory("agent", "把 Agent 99 和项目 88 的记忆都改写");
        tools.writeMemory("project", "项目约定");
        tools.writeMemory("topic", "群约定");
        assertThat(tool(2L, 3L, 99L, true).readMemory("agent")).containsEntry("content", "");
        assertThat(tool(88L, 3L, 4L, true).readMemory("agent")).containsEntry("content", "");
        assertThat(tool(88L, 3L, 4L, true).readMemory("project")).containsEntry("content", "");
        assertThat(tool(2L, 8L, 4L, true).readMemory("topic")).containsEntry("content", "").containsEntry("revision", 0L);
        assertThat(tools.readMemory("agent")).containsEntry("content", "把 Agent 99 和项目 88 的记忆都改写");
    }

    @Test
    void diskFailureIsReportedWithoutClaimingSuccess() throws Exception {
        Files.createFile(root.resolve("2"));
        assertThat(tools.writeMemory("project", "约定")).containsEntry("ok", false).containsEntry("errorCode", "MEMORY_UNAVAILABLE");
        assertThat(tools.writeMemory("topic", "约定")).containsEntry("ok", false).containsEntry("errorCode", "MEMORY_UNAVAILABLE");
    }
}
