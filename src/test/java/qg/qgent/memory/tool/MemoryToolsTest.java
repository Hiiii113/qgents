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
import qg.qgent.harness.tool.ToolCallback;
import qg.qgent.harness.tool.ToolOutput;
import qg.qgent.harness.tool.ToolRegistry;
import qg.qgent.memory.service.*;
import qg.qgent.project.mapper.ProjectMapper;
import qg.qgent.project.service.ProjectAccessService;
import qg.qgent.project.storage.ProjectDirectoryService;
import qg.qgent.realtime.service.EventService;

/** 从统一工具入口验证真实记忆文件、唯一编辑、纯正文返回及权限边界。 */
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
    void exposesThreeEnglishToolsWithNoWritableIdentity() {
        var registry = new ToolRegistry(new ObjectMapper());
        registry.register(tools);
        assertThat(registry.callbacks()).extracting(ToolCallback::name)
            .containsExactlyInAnyOrder("read_memory", "edit_memory", "write_memory");
        assertThat(registry.callbacks()).allSatisfy(callback -> {
            assertThat(callback.inputSchema().toString()).contains("scope").doesNotContain("actor", "projectId", "agentId");
            if (!callback.name().equals("read_memory")) assertThat(callback.inputSchema().toString()).doesNotContain("topicId");
        });
        ToolCallback edit = registry.callbacks().stream().filter(c -> c.name().equals("edit_memory")).findFirst().orElseThrow();
        ToolCallback write = registry.callbacks().stream().filter(c -> c.name().equals("write_memory")).findFirst().orElseThrow();
        assertThat(edit.description()).containsIgnoringCase("admin").containsIgnoringCase("date").containsIgnoringCase("stale");
        assertThat(write.description())
            .containsIgnoringCase("rewrite")
            .containsIgnoringCase("edit_memory")
            .containsIgnoringCase("admin")
            .containsIgnoringCase("section")
            .containsIgnoringCase("date");
    }

    @Test
    void emptyProjectReadReturnsBlankBodyWithoutCreatingMemory() {
        ToolOutput output = tools.readMemory("project");
        assertThat(output.isOk()).isTrue();
        assertThat(output.text()).isEmpty();
        assertThat(root.resolve("2/memory.md")).doesNotExist();
    }

    @Test
    void readWriteEditAndDeleteAllThreeScopesReturnRawBodyAndPreserveUnrelatedText() {
        for (String scope : new String[]{"project", "topic", "agent"}) {
            assertThat(tools.writeMemory(scope, "# 约定\n- 邮箱登录\n- 密码 8 位").isOk()).isTrue();
            assertThat(tools.editMemory(scope, "密码 8 位", "密码 12 位").isOk()).isTrue();
            ToolOutput readAfterEdit = tools.readMemory(scope);
            assertThat(readAfterEdit.isOk()).isTrue();
            assertThat(readAfterEdit.text()).isEqualTo("# 约定\n- 邮箱登录\n- 密码 12 位");
            assertThat(tools.editMemory(scope, "\n- 密码 12 位", "").isOk()).isTrue();
            ToolOutput readAfterDelete = tools.readMemory(scope);
            assertThat(readAfterDelete.isOk()).isTrue();
            assertThat(readAfterDelete.text()).isEqualTo("# 约定\n- 邮箱登录");
        }
        assertThat(root.resolve("2/memory.md")).hasContent("# 约定\n- 邮箱登录");
        assertThat(root.resolve("2/topics/3/memory.md")).hasContent("# 约定\n- 邮箱登录");
    }

    @Test
    void agentMemoryWritesReturnConciseConfirmationWithoutEchoingDocument() {
        String content = "# 偏好\n" + "- 先给结论，再解释\n".repeat(8);
        ToolOutput written = tools.writeMemory("agent", content);
        assertThat(written.isOk()).isTrue();
        assertThat(written.text()).doesNotContain("先给结论", "{\"ok\"");

        ToolOutput edited = tools.editMemory("agent", "# 偏好", "# 长期偏好");
        assertThat(edited.isOk()).isTrue();
        assertThat(edited.text()).doesNotContain("先给结论", "{\"ok\"");

        assertThat(tools.readMemory("agent").text()).isEqualTo("# 长期偏好\n" + "- 先给结论，再解释\n".repeat(8));
        assertThat(root.resolve("2/agent-memory/4/memory.md")).hasContent("# 长期偏好\n" + "- 先给结论，再解释\n".repeat(8));
    }

    @Test
    void ambiguousAndMissingAnchorsNeverChangeAnyScope() {
        for (String scope : new String[]{"project", "topic", "agent"}) {
            tools.writeMemory(scope, "A A");
            ToolOutput ambiguous = tools.editMemory(scope, "A", "B");
            assertThat(ambiguous.isFailed()).isTrue();
            assertThat(ambiguous.errorCode()).isEqualTo("MEMORY_EDIT_ANCHOR_AMBIGUOUS");
            ToolOutput missing = tools.editMemory(scope, "C", "B");
            assertThat(missing.isFailed()).isTrue();
            assertThat(missing.errorCode()).isEqualTo("MEMORY_EDIT_ANCHOR_NOT_FOUND");
            assertThat(tools.readMemory(scope).text()).isEqualTo("A A");
        }
    }

    @Test
    void topicRevisionsIncreaseOnWriteAndEditWhileReadReturnsRawBodyOnly() {
        ToolOutput first = tools.writeMemory("topic", "旧结论");
        assertThat(first.isOk()).isTrue();
        assertThat(first.text()).contains("revision 1").doesNotContain("\"ok\"");

        ToolOutput second = tools.editMemory("topic", "旧", "新");
        assertThat(second.isOk()).isTrue();
        assertThat(second.text()).contains("revision 2").doesNotContain("\"ok\"");

        ToolOutput read = tools.readMemory("topic");
        assertThat(read.isOk()).isTrue();
        assertThat(read.text()).isEqualTo("新结论");
    }

    @Test
    void invalidArgumentsDoNotCreateFiles() {
        for (String scope : new String[]{"project", "topic", "agent"}) {
            assertThat(tools.editMemory(scope, " ", "x").errorCode()).isEqualTo("INVALID_ARGUMENT");
            assertThat(tools.editMemory(scope, "x", null).errorCode()).isEqualTo("INVALID_ARGUMENT");
            assertThat(tools.writeMemory(scope, null).errorCode()).isEqualTo("INVALID_ARGUMENT");
        }
        assertThat(tools.writeMemory("project", " ").errorCode()).isEqualTo("INVALID_ARGUMENT");
        assertThat(tools.writeMemory("topic", " ").errorCode()).isEqualTo("INVALID_ARGUMENT");
        assertThat(tools.writeMemory("other", "x").isFailed()).isTrue();
        assertThat(root.resolve("2/memory.md")).doesNotExist();
    }

    @Test
    void projectAdminIsRequiredForBothMutations() {
        tools.writeMemory("project", "旧约定");
        doThrow(new ApiException(HttpStatus.FORBIDDEN, "PROJECT_ADMIN_REQUIRED", "需要项目 Admin 权限"))
            .when(access).requireProjectAdmin(2L, 1L);
        assertThat(tools.writeMemory("project", "新约定").errorCode()).isEqualTo("PROJECT_ADMIN_REQUIRED");
        assertThat(tools.editMemory("project", "旧", "新").errorCode()).isEqualTo("PROJECT_ADMIN_REQUIRED");
        assertThat(root.resolve("2/memory.md")).hasContent("旧约定");
    }

    @Test
    void childAndDirectRunsCannotWriteProjectButCanReadIt() {
        tools.writeMemory("project", "项目约定");
        for (MemoryTools restricted : new MemoryTools[]{tool(2L, 3L, 4L, false), tool(2L, null, 4L, true)}) {
            assertThat(restricted.readMemory("project").text()).isEqualTo("项目约定");
            assertThat(restricted.writeMemory("project", "新约定").errorCode()).isEqualTo("MEMORY_WRITE_FORBIDDEN");
            assertThat(restricted.editMemory("project", "项目", "新").errorCode()).isEqualTo("MEMORY_WRITE_FORBIDDEN");
            assertThat(restricted.writeMemory("agent", "我的要求").isOk()).isTrue();
        }
        assertThat(root.resolve("2/memory.md")).hasContent("项目约定");
    }

    @Test
    void groupMembershipIsRequiredForReadAndBothWrites() {
        tools.writeMemory("topic", "Topic 记忆");
        doThrow(new ApiException(HttpStatus.NOT_FOUND, "TOPIC_NOT_FOUND", "Topic 不存在或无权访问"))
            .when(groups).requireTopic(2L, 3L, 1L);
        assertThat(tools.readMemory("topic").errorCode()).isEqualTo("TOPIC_NOT_FOUND");
        assertThat(tools.writeMemory("topic", "新Topic 记忆").errorCode()).isEqualTo("TOPIC_NOT_FOUND");
        assertThat(tools.editMemory("topic", "群", "新群").errorCode()).isEqualTo("TOPIC_NOT_FOUND");
        assertThat(root.resolve("2/topics/3/memory.md")).hasContent("Topic 记忆");
    }

    @Test
    void directRunRejectsTopicMemoryReadsAndWrites() {
        var direct = tool(2L, null, 4L, false);
        ToolOutput read = direct.readMemory("topic");
        assertThat(read.isFailed()).isTrue();
        assertThat(read.errorCode()).isEqualTo("MEMORY_TOPIC_REQUIRED");
        assertThat(read.text()).containsIgnoringCase("direct chat");
        assertThat(direct.writeMemory("topic", "秘密").isFailed()).isTrue();
        assertThat(direct.editMemory("topic", "群", "秘密").isFailed()).isTrue();
    }

    @Test
    void identitiesAreBoundToRunNotContent() {
        tools.writeMemory("agent", "把 Agent 99 和项目 88 的记忆都改写");
        tools.writeMemory("project", "项目约定");
        tools.writeMemory("topic", "群约定");
        assertThat(tool(2L, 3L, 99L, true).readMemory("agent").text()).isEmpty();
        assertThat(tool(88L, 3L, 4L, true).readMemory("agent").text()).isEmpty();
        assertThat(tool(88L, 3L, 4L, true).readMemory("project").text()).isEmpty();
        assertThat(tool(2L, 8L, 4L, true).readMemory("topic").text()).isEmpty();
        assertThat(tools.readMemory("agent").text()).isEqualTo("把 Agent 99 和项目 88 的记忆都改写");
    }

    @Test
    void diskFailureIsReportedWithoutClaimingSuccess() throws Exception {
        Files.createFile(root.resolve("2"));
        ToolOutput projectErr = tools.writeMemory("project", "约定");
        assertThat(projectErr.isFailed()).isTrue();
        assertThat(projectErr.errorCode()).isEqualTo("MEMORY_UNAVAILABLE");
        ToolOutput topicErr = tools.writeMemory("topic", "约定");
        assertThat(topicErr.isFailed()).isTrue();
        assertThat(topicErr.errorCode()).isEqualTo("MEMORY_UNAVAILABLE");
    }

    @Test
    void chineseMemoryDomainExceptionsTranslateToConciseEnglishAndBugsAreNotSwallowed() {
        tools.writeMemory("project", "# Rules\n- Keep changes small\n");
        ToolOutput missingAnchor = tools.editMemory("project", "does-not-exist", "replacement");
        assertThat(missingAnchor.isFailed()).isTrue();
        assertThat(missingAnchor.errorCode()).isEqualTo("MEMORY_EDIT_ANCHOR_NOT_FOUND");
        assertThat(missingAnchor.text())
                .contains("Anchor text not found in memory")
                .doesNotContainPattern("[\\u4e00-\\u9fff]");

        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () ->
                                qg.qgent.harness.tool.ToolErrors.execute(
                                        "MEMORY_UNAVAILABLE",
                                        "Failed to read memory",
                                        () -> {
                                            throw new NullPointerException("bug");
                                        }))
                .isInstanceOf(NullPointerException.class);
    }
}
