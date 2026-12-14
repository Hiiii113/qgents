package qg.qgent.skill.tool;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;
import qg.qgent.common.web.ApiException;
import qg.qgent.harness.tool.ToolCallback;
import qg.qgent.harness.tool.ToolOutput;
import qg.qgent.harness.tool.ToolRegistry;
import qg.qgent.project.service.ProjectAccessService;
import qg.qgent.realtime.service.EventService;
import qg.qgent.skill.entity.SkillEntity;
import qg.qgent.skill.mapper.SkillMapper;
import qg.qgent.skill.service.SkillService;
import qg.qgent.support.TestIds;
import qg.qgent.user.mapper.UserMapper;

class ActivateSkillToolTest {

    private final SkillMapper mapper = mock(SkillMapper.class);
    private final ProjectAccessService access = mock(ProjectAccessService.class);
    private final SkillService skills =
            new SkillService(mapper, access, mock(UserMapper.class), mock(EventService.class));
    private final Long actor = TestIds.next();
    private final Long projectId = TestIds.next();
    private final ActivateSkillTool tool = new ActivateSkillTool(skills, actor, projectId);

    @Test
    void exposesEnglishToolWithoutLimitAndReturnsRawFullContent() {
        Long skillId = TestIds.next();
        String rawBody = "---\nname: database-migration\ndescription: 迁移规范\n---\n完整迁移规范";
        when(mapper.findVisiblePublishedById(projectId, actor, skillId))
                .thenReturn(skill(skillId, "database-migration", rawBody));

        ToolCallback callback = activateSkillCallback();
        assertThat(callback.structured()).isTrue();
        assertThat(callback.description())
                .doesNotContain("5", "预算", "激活", "Skill 目录")
                .containsIgnoringCase("skill");
        assertThat(callback.inputSchema())
                .contains("skillId")
                .doesNotContain("默认上下文");

        ToolOutput output = callback.execute("{\"skillId\":\"" + skillId + "\"}");
        assertThat(output.isOk()).isTrue();
        assertThat(output.errorCode()).isNull();
        assertThat(output.text()).isEqualTo(rawBody);
    }

    @Test
    void activatesSixOrMoreDistinctSkillsWithoutLimit() {
        ToolCallback callback = activateSkillCallback();
        for (int index = 1; index <= 7; index++) {
            Long skillId = TestIds.next();
            String body = "Skill body #" + index + " — 原文内容";
            when(mapper.findVisiblePublishedById(projectId, actor, skillId))
                    .thenReturn(skill(skillId, "skill-" + index, body));

            ToolOutput output = callback.execute("{\"skillId\":\"" + skillId + "\"}");
            assertThat(output.isOk()).isTrue();
            assertThat(output.text()).isEqualTo(body);
        }
    }

    @Test
    void rereadingSameSkillReturnsUpdatedLatestContent() {
        Long skillId = TestIds.next();
        when(mapper.findVisiblePublishedById(projectId, actor, skillId))
                .thenReturn(skill(skillId, "migration", "v1 原始规范"))
                .thenReturn(skill(skillId, "migration", "v2 更新后的完整规范"));

        ToolCallback callback = activateSkillCallback();
        ToolOutput first = callback.execute("{\"skillId\":\"" + skillId + "\"}");
        ToolOutput second = callback.execute("{\"skillId\":\"" + skillId + "\"}");

        assertThat(first.isOk()).isTrue();
        assertThat(first.text()).isEqualTo("v1 原始规范");
        assertThat(second.isOk()).isTrue();
        assertThat(second.text())
                .isEqualTo("v2 更新后的完整规范")
                .doesNotContain("alreadyActivated", "budget", "\"ok\"");
    }

    @Test
    void rereadingSameSkillAfterUnpublishFailsWithoutReturningStaleContent() {
        Long skillId = TestIds.next();
        when(mapper.findVisiblePublishedById(projectId, actor, skillId))
                .thenReturn(skill(skillId, "release-check", "旧版发布内容"))
                .thenReturn(null);

        ToolCallback callback = activateSkillCallback();
        ToolOutput first = callback.execute("{\"skillId\":\"" + skillId + "\"}");
        assertThat(first.isOk()).isTrue();
        assertThat(first.text()).isEqualTo("旧版发布内容");

        ToolOutput afterUnpublish = callback.execute("{\"skillId\":\"" + skillId + "\"}");
        assertThat(afterUnpublish.isFailed()).isTrue();
        assertThat(afterUnpublish.errorCode()).isEqualTo("SKILL_NOT_AVAILABLE");
        assertThat(afterUnpublish.text())
                .contains("SKILL_NOT_AVAILABLE")
                .doesNotContain("旧版发布内容", "\"ok\"", "不存在", "未发布");
    }

    @Test
    void unauthorizedProjectAccessFailsInitiallyAndAfterPermissionRevocation() {
        Long skillId = TestIds.next();
        Long outsider = TestIds.next();
        when(mapper.findVisiblePublishedById(projectId, actor, skillId))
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
        assertThat(allowed.text()).isEqualTo("受限项目规范");

        ToolOutput revoked = callback.execute("{\"skillId\":\"" + skillId + "\"}");
        assertThat(revoked.isFailed()).isTrue();
        assertThat(revoked.errorCode()).isEqualTo("PROJECT_NOT_FOUND");
        assertThat(revoked.text())
                .contains("PROJECT_NOT_FOUND")
                .doesNotContain("受限项目规范", "\"ok\"", "项目不存在");
    }

    @Test
    void invisibleOrUnpublishedSkillFailsWithEnglishError() {
        Long skillId = TestIds.next();
        when(mapper.findVisiblePublishedById(projectId, actor, skillId)).thenReturn(null);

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
        when(mapper.findVisiblePublishedById(projectId, actor, skillId))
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
        skill.setContent(content);
        skill.setStatus("PUBLISHED");
        skill.setVisibility("PROJECT_SHARED");
        return skill;
    }
}
