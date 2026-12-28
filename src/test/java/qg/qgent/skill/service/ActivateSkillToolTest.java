package qg.qgent.skill.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.PlatformTransactionManager;
import qg.qgent.common.web.ApiException;
import qg.qgent.harness.tool.ToolCallback;
import qg.qgent.harness.tool.ToolOutput;
import qg.qgent.harness.tool.ToolRegistry;
import qg.qgent.project.service.ProjectAccessService;
import qg.qgent.project.storage.ProjectDirectoryService;
import qg.qgent.realtime.service.EventService;
import qg.qgent.skill.entity.SkillEntity;
import qg.qgent.skill.mapper.SkillMapper;
import qg.qgent.skill.tool.ActivateSkillTool;
import qg.qgent.support.TestIds;
import qg.qgent.user.mapper.UserMapper;

class ActivateSkillToolTest {

    private final SkillMapper mapper = mock(SkillMapper.class);
    private final ProjectAccessService access = mock(ProjectAccessService.class);
    @TempDir Path projectData;
    private ProjectDirectoryService directories;
    private SkillService skills;
    private final Long actor = TestIds.next();
    private final Long projectId = TestIds.next();
    private ActivateSkillTool tool;

    @BeforeEach
    void setUp() {
        directories = new ProjectDirectoryService(projectData.toString(), projectData.toString());
        var storage = new SkillStorage(directories);
        skills = new SkillService(mapper, access, new SkillViews(mock(UserMapper.class), storage),
            mock(EventService.class), storage, new ProjectSkillLock(), mock(PlatformTransactionManager.class),
            new SkillImportProperties());
        tool = new ActivateSkillTool(skills, actor, projectId);
    }

    @Test
    void exposesEnglishToolWithoutLimitAndReturnsRawFullContent() {
        Long skillId = TestIds.next();
        String rawBody = "---\nname: database-migration\ndescription: 迁移规范\n---\n完整迁移规范";
        when(mapper.findActiveById(projectId, skillId))
                .thenReturn(skill(skillId, "database-migration", rawBody));

        ToolCallback callback = activateSkillCallback();
        assertThat(callback.description())
                .doesNotContain("5", "预算", "激活", "Skill 目录")
                .containsIgnoringCase("skill");
        assertThat(callback.inputSchema().toString())
                .contains("skillId")
                .doesNotContain("默认上下文");

        ToolOutput output = callback.execute("{\"skillId\":\"" + skillId + "\"}");
        assertThat(output.isOk()).isTrue();
        assertThat(output.errorCode()).isNull();
        assertThat(output.text()).endsWith("\nSKILL.md:\n" + rawBody);
    }

    @Test
    void returnsCanonicalDirectoryAndSortedSupplementaryPaths() throws IOException {
        Long skillId = TestIds.next();
        SkillEntity skill = skill(skillId, "review-2", "Review the patch.");
        skill.setName("Project Review");
        when(mapper.findActiveById(projectId, skillId)).thenReturn(skill);
        Path directory = directories.skillDirectory(projectId, "review-2");
        Files.writeString(Files.createDirectories(directory.resolve("scripts")).resolve("check.sh"), "echo done");
        Files.writeString(Files.createDirectories(directory.resolve("references")).resolve("review.md"), "Checklist");

        ToolOutput output = activateSkillCallback().execute("{\"skillId\":\"" + skillId + "\"}");
        assertThat(output.isOk()).isTrue();
        assertThat(output.text()).isEqualTo("Skill directory: /qgents/skills/review-2\n"
            + "Supplementary files:\n- references/review.md\n- scripts/check.sh\n\nSKILL.md:\nReview the patch.");
    }

    @Test
    void activatesSixOrMoreDistinctSkillsWithoutLimit() {
        ToolCallback callback = activateSkillCallback();
        for (int index = 1; index <= 7; index++) {
            Long skillId = TestIds.next();
            String body = "Skill body #" + index + " — 原文内容";
            when(mapper.findActiveById(projectId, skillId))
                    .thenReturn(skill(skillId, "skill-" + index, body));

            ToolOutput output = callback.execute("{\"skillId\":\"" + skillId + "\"}");
            assertThat(output.isOk()).isTrue();
            assertThat(output.text()).endsWith("\nSKILL.md:\n" + body);
        }
    }

    @Test
    void rereadingSameSkillReturnsUpdatedLatestContent() throws IOException {
        Long skillId = TestIds.next();
        when(mapper.findActiveById(projectId, skillId))
                .thenReturn(skill(skillId, "migration", "v1 原始规范"));

        ToolCallback callback = activateSkillCallback();
        ToolOutput first = callback.execute("{\"skillId\":\"" + skillId + "\"}");
        Files.writeString(directories.skillDirectory(projectId, "migration").resolve("SKILL.md"),
            "v2 更新后的完整规范");
        ToolOutput second = callback.execute("{\"skillId\":\"" + skillId + "\"}");

        assertThat(first.isOk()).isTrue();
        assertThat(first.text()).endsWith("\nSKILL.md:\n" + "v1 原始规范");
        assertThat(second.isOk()).isTrue();
        assertThat(second.text())
                .endsWith("\nSKILL.md:\n" + "v2 更新后的完整规范")
                .doesNotContain("alreadyActivated", "budget", "\"ok\"");
    }

    @Test
    void rereadingSameSkillAfterDisableFailsWithoutReturningStaleContent() {
        Long skillId = TestIds.next();
        when(mapper.findActiveById(projectId, skillId))
                .thenReturn(skill(skillId, "release-check", "旧版发布内容"))
                .thenReturn(null);

        ToolCallback callback = activateSkillCallback();
        ToolOutput first = callback.execute("{\"skillId\":\"" + skillId + "\"}");
        assertThat(first.isOk()).isTrue();
        assertThat(first.text()).endsWith("\nSKILL.md:\n" + "旧版发布内容");

        ToolOutput afterDisable = callback.execute("{\"skillId\":\"" + skillId + "\"}");
        assertThat(afterDisable.isFailed()).isTrue();
        assertThat(afterDisable.errorCode()).isEqualTo("SKILL_NOT_AVAILABLE");
        assertThat(afterDisable.text())
                .contains("SKILL_NOT_AVAILABLE")
                .doesNotContain("旧版发布内容", "\"ok\"", "不存在", "未发布");
    }

    @Test
    void unauthorizedProjectAccessFailsInitiallyAndAfterPermissionRevocation() {
        Long skillId = TestIds.next();
        Long outsider = TestIds.next();
        when(mapper.findActiveById(projectId, skillId))
                .thenReturn(skill(skillId, "secret-guide", "受限项目规范"));
        when(access.requireProjectMember(projectId, outsider))
                .thenThrow(
                        new ApiException(
                                HttpStatus.NOT_FOUND, "PROJECT_NOT_FOUND", "项目不存在或无权访问"));
        when(access.requireProjectMember(projectId, actor))
                .thenReturn("PROJECT_MEMBER")
                .thenThrow(
                        new ApiException(
                                HttpStatus.NOT_FOUND, "PROJECT_NOT_FOUND", "项目不存在或无权访问"));

        ToolOutput outsiderResult =
                new ActivateSkillTool(skills, outsider, projectId)
                        .activateSkill(skillId.toString());
        assertThat(outsiderResult.isFailed()).isTrue();
        assertThat(outsiderResult.errorCode()).isEqualTo("PROJECT_NOT_FOUND");
        assertThat(outsiderResult.text())
                .contains("PROJECT_NOT_FOUND")
                .doesNotContain("受限项目规范", "\"ok\"", "项目不存在");

        ToolCallback callback = activateSkillCallback();
        ToolOutput allowed = callback.execute("{\"skillId\":\"" + skillId + "\"}");
        assertThat(allowed.isOk()).isTrue();
        assertThat(allowed.text()).endsWith("\nSKILL.md:\n" + "受限项目规范");

        ToolOutput revoked = callback.execute("{\"skillId\":\"" + skillId + "\"}");
        assertThat(revoked.isFailed()).isTrue();
        assertThat(revoked.errorCode()).isEqualTo("PROJECT_NOT_FOUND");
        assertThat(revoked.text())
                .contains("PROJECT_NOT_FOUND")
                .doesNotContain("受限项目规范", "\"ok\"", "项目不存在");
    }

    @Test
    void unavailableSkillFailsWithEnglishError() {
        Long skillId = TestIds.next();
        when(mapper.findActiveById(projectId, skillId)).thenReturn(null);

        ToolOutput output = activateSkillCallback().execute("{\"skillId\":\"" + skillId + "\"}");
        assertThat(output.isFailed()).isTrue();
        assertThat(output.errorCode()).isEqualTo("SKILL_NOT_AVAILABLE");
        assertThat(output.text())
                .contains("SKILL_NOT_AVAILABLE")
                .doesNotContain("\"ok\"", "不存在", "无权访问");
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"   ", "not-a-number", "12.5"})
    void invalidSkillIdFailsWithoutCallingService(String rawId) {
        ToolOutput output = tool.activateSkill(rawId);

        assertThat(output.isFailed()).isTrue();
        assertThat(output.errorCode()).isEqualTo("INVALID_ARGUMENT");
        assertThat(output.text())
                .contains("INVALID_ARGUMENT")
                .doesNotContain("\"ok\"", "必须", "目录");
        verifyNoInteractions(access, mapper);
    }

    @Test
    void unexpectedServiceFailureMapsToSkillUnavailable() {
        Long skillId = TestIds.next();
        when(mapper.findActiveById(projectId, skillId))
                .thenThrow(new IllegalStateException("storage offline"));

        ToolOutput output = activateSkillCallback().execute("{\"skillId\":\"" + skillId + "\"}");
        assertThat(output.isFailed()).isTrue();
        assertThat(output.errorCode()).isEqualTo("SKILL_UNAVAILABLE");
        assertThat(output.text())
                .contains("SKILL_UNAVAILABLE", "IllegalStateException")
                .doesNotContain("\"ok\"", "失败:");
    }

    private ToolCallback activateSkillCallback() {
        ToolRegistry registry = new ToolRegistry(new ObjectMapper());
        registry.register(tool);
        return registry.callbacks().stream()
                .filter(callback -> callback.name().equals("activate_skill"))
                .findFirst()
                .orElseThrow();
    }

    private SkillEntity skill(Long id, String name, String content) {
        SkillEntity skill = new SkillEntity();
        skill.setId(id);
        skill.setProjectId(projectId);
        skill.setCreatedBy(actor);
        skill.setName(name);
        skill.setDirectoryName(name);
        skill.setStatus("ACTIVE");
        try {
            Path directory = Files.createDirectory(directories.skillsRoot(projectId).resolve(name));
            Files.writeString(directory.resolve("SKILL.md"), content);
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
        return skill;
    }
}
