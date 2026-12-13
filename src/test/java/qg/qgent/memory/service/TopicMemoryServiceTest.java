package qg.qgent.memory.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpStatus;
import qg.qgent.chat.service.TopicService;
import qg.qgent.common.web.ApiException;
import qg.qgent.memory.dto.TopicMemoryResponse;
import qg.qgent.project.service.ProjectAccessService;
import qg.qgent.project.storage.ProjectDirectoryService;
import qg.qgent.support.TestIds;

/** Topic 记忆文件：按项目和群隔离、revision 乐观锁、读写入口的权限校验。 */
class TopicMemoryServiceTest {

    private static final int MAX_CHARS = 200;

    @TempDir Path root;

    private final ProjectAccessService access = mock(ProjectAccessService.class);
    private final TopicService groups = mock(TopicService.class);
    private TopicMemoryService service;

    @BeforeEach
    void setUp() {
        service =
                new TopicMemoryService(
                        access,
                        groups,
                        new ProjectDirectoryService(root.toString(), root.toString()),
                        new MemoryDocument(MAX_CHARS),
                        new TopicMemoryMetaStore());
    }

    @Test
    void groupsAndProjectsKeepSeparateMemoryFiles() throws Exception {
        Long projectId = TestIds.next();
        Long topicId = TestIds.next();
        Long otherTopic = TestIds.next();
        Long otherProject = TestIds.next();

        service.writeByAgent(projectId, topicId, "# 登录改造\n- 结论：先做邮箱登录");

        assertThat(service.read(projectId, topicId).getContent()).isEqualTo("# 登录改造\n- 结论：先做邮箱登录");
        assertThat(
                        Files.readString(
                                root.resolve(projectId.toString())
                                        .resolve("topics")
                                        .resolve(topicId.toString())
                                        .resolve("memory.md"),
                                StandardCharsets.UTF_8))
                .startsWith("# 登录改造");
        assertThat(service.read(projectId, otherTopic).getContent()).isEmpty();
        assertThat(service.read(otherProject, topicId).getContent()).isEmpty();
    }

    @Test
    void unrefinedTopicReadsEmptyMemoryWithoutCreatingFile() {
        Long projectId = TestIds.next();
        Long topicId = TestIds.next();

        TopicMemoryResponse memory = service.read(projectId, topicId);

        assertThat(memory.getContent()).isEmpty();
        assertThat(memory.getUpdatedAt()).isNull();
        assertThat(memory.getTopicId()).isEqualTo(topicId.toString());
        assertThat(
                        root.resolve(projectId.toString())
                                .resolve("topics")
                                .resolve(topicId.toString())
                                .resolve("memory.md"))
                .doesNotExist();
    }

    @Test
    void snapshotAndMetaStartEmptyAndMoveTogetherWithEachWrite() throws Exception {
        Long projectId = TestIds.next();
        Long topicId = TestIds.next();

        assertThat(service.meta(projectId, topicId)).isEqualTo(TopicMemoryMeta.initial());
        assertThat(service.readWithRevision(projectId, topicId).revision()).isZero();
        assertThat(metaFile(projectId, topicId)).doesNotExist();

        assertThat(service.writeByAgent(projectId, topicId, "# Topic 记忆")).isEqualTo(1);
        TopicMemorySnapshot first = service.readWithRevision(projectId, topicId);
        assertThat(first.content()).isEqualTo("# Topic 记忆");
        assertThat(first.revision()).isEqualTo(1);

        assertThat(service.writeByAgent(projectId, topicId, "# Topic 记忆\n- 补充")).isEqualTo(2);
        assertThat(service.readWithRevision(projectId, topicId).revision()).isEqualTo(2);
        assertThat(Files.readString(metaFile(projectId, topicId), StandardCharsets.UTF_8))
                .contains("\"revision\":2");
    }

    @Test
    void editReplacesUniqueAnchorAndBumpsRevision() {
        Long projectId = TestIds.next();
        Long topicId = TestIds.next();
        service.writeByAgent(projectId, topicId, "## Topic 内决策与规范\n- [2026-08-01] 先做邮箱登录");

        long revision =
                service.edit(projectId, topicId, "先做邮箱登录", "改用手机号登录");

        assertThat(revision).isEqualTo(2);
        assertThat(service.read(projectId, topicId).getContent())
                .isEqualTo("## Topic 内决策与规范\n- [2026-08-01] 改用手机号登录");
    }

    @Test
    void editRejectsMissingOrAmbiguousAnchorWithoutChangingRevision() {
        Long projectId = TestIds.next();
        Long topicId = TestIds.next();
        service.writeByAgent(projectId, topicId, "- 结论：A\n- 结论：A");

        assertThatThrownBy(() -> service.edit(projectId, topicId, "结论：A", "结论：B"))
                .isInstanceOf(ApiException.class)
                .extracting(error -> ((ApiException) error).code())
                .isEqualTo("MEMORY_EDIT_ANCHOR_AMBIGUOUS");
        assertThatThrownBy(() -> service.edit(projectId, topicId, "结论：C", "结论：B"))
                .isInstanceOf(ApiException.class)
                .extracting(error -> ((ApiException) error).code())
                .isEqualTo("MEMORY_EDIT_ANCHOR_NOT_FOUND");
        assertThat(service.readWithRevision(projectId, topicId).revision()).isEqualTo(1);
    }

    @Test
    void writeByAgentRejectsContentBeyondBudgetWithoutChangingRevision() {
        Long projectId = TestIds.next();
        Long topicId = TestIds.next();

        assertThatThrownBy(() -> service.writeByAgent(projectId, topicId, "x".repeat(MAX_CHARS + 1)))
                .isInstanceOf(ApiException.class)
                .extracting(error -> ((ApiException) error).code())
                .isEqualTo("MEMORY_CONTEXT_LIMIT_EXCEEDED");
        assertThat(service.readWithRevision(projectId, topicId).revision()).isZero();
    }

    @Test
    void extractionWritesOnlyWhenTheRevisionItReadIsStillCurrent() {
        Long projectId = TestIds.next();
        Long topicId = TestIds.next();
        service.writeByAgent(projectId, topicId, "# 旧Topic 记忆");
        long revision = service.readWithRevision(projectId, topicId).revision();

        assertThat(
                        service.writeIfRevisionMatches(
                                projectId, topicId, revision, "# 提炼结果", 7))
                .isTrue();
        assertThat(service.read(projectId, topicId).getContent()).isEqualTo("# 提炼结果");
        TopicMemoryMeta meta = service.meta(projectId, topicId);
        assertThat(meta.revision()).isEqualTo(revision + 1);
        assertThat(meta.lastProcessedSequence()).isEqualTo(7);
    }

    @Test
    void extractionDiscardsItsResultWhenAgentWroteDuringExtraction() {
        Long projectId = TestIds.next();
        Long topicId = TestIds.next();
        service.writeByAgent(projectId, topicId, "# 旧Topic 记忆");
        TopicMemorySnapshot read = service.readWithRevision(projectId, topicId);

        // 提炼调用模型期间，Agent 直接修正了Topic 记忆
        service.edit(projectId, topicId, "旧Topic 记忆", "Agent 修正后的Topic 记忆");

        assertThat(
                        service.writeIfRevisionMatches(
                                projectId, topicId, read.revision(), "# 提炼结果", 9))
                .isFalse();
        assertThat(service.read(projectId, topicId).getContent()).isEqualTo("# Agent 修正后的Topic 记忆");
        assertThat(service.meta(projectId, topicId).lastProcessedSequence()).isZero();
    }

    @Test
    void discoveryBookkeepingKeepsRevisionAndWatermark() throws Exception {
        Long projectId = TestIds.next();
        Long topicId = TestIds.next();
        service.writeByAgent(projectId, topicId, "# Topic 记忆");
        long revision = service.readWithRevision(projectId, topicId).revision();
        Instant at = Instant.parse("2026-08-18T10:00:00Z");

        service.markDiscovered(projectId, topicId, "v1", at);

        TopicMemoryMeta meta = service.meta(projectId, topicId);
        assertThat(meta.revision()).isEqualTo(revision);
        assertThat(meta.discoveredVersion()).isEqualTo("v1");
        assertThat(meta.lastDiscoveredAt()).isEqualTo(at);
        assertThat(Files.readString(metaFile(projectId, topicId), StandardCharsets.UTF_8))
                .contains("2026-08-18T10:00:00Z");
    }

    @Test
    void adminReadRequiresProjectAdminThenTopicMembership() {
        Long projectId = TestIds.next();
        Long topicId = TestIds.next();
        Long actor = TestIds.next();
        doThrow(new ApiException(HttpStatus.FORBIDDEN, "PROJECT_ADMIN_REQUIRED", "需要项目 Admin 权限"))
                .when(access)
                .requireProjectAdmin(projectId, actor);

        assertThatThrownBy(() -> service.get(actor, projectId, topicId))
                .isInstanceOf(ApiException.class)
                .extracting(error -> ((ApiException) error).code())
                .isEqualTo("PROJECT_ADMIN_REQUIRED");
        verify(groups, never()).requireTopic(projectId, topicId, actor);
    }

    @Test
    void adminOutsideSourceTopicCannotReadTopicMemory() {
        Long projectId = TestIds.next();
        Long topicId = TestIds.next();
        Long actor = TestIds.next();
        doThrow(new ApiException(HttpStatus.NOT_FOUND, "TOPIC_NOT_FOUND", "Topic 不存在或无权访问"))
                .when(groups)
                .requireTopic(projectId, topicId, actor);

        assertThatThrownBy(() -> service.get(actor, projectId, topicId))
                .isInstanceOf(ApiException.class)
                .extracting(error -> ((ApiException) error).code())
                .isEqualTo("TOPIC_NOT_FOUND");
    }

    @Test
    void adminTopicMemberReadsCurrentContent() {
        Long projectId = TestIds.next();
        Long topicId = TestIds.next();
        Long actor = TestIds.next();
        service.writeByAgent(projectId, topicId, "# Topic 记忆");

        TopicMemoryResponse memory = service.get(actor, projectId, topicId);

        assertThat(memory.getContent()).isEqualTo("# Topic 记忆");
        assertThat(memory.getProjectId()).isEqualTo(projectId.toString());
        verify(access).requireProjectAdmin(projectId, actor);
        verify(groups).requireTopic(projectId, topicId, actor);
    }

    private Path metaFile(Long projectId, Long topicId) {
        return root.resolve(projectId.toString())
                .resolve("topics")
                .resolve(topicId.toString())
                .resolve("memory-meta.json");
    }
}
