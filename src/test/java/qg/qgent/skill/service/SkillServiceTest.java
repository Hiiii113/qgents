package qg.qgent.skill.service;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;
import qg.qgent.common.web.ApiException;
import qg.qgent.project.service.ProjectAccessService;
import qg.qgent.realtime.service.EventService;
import qg.qgent.skill.dto.SkillUpdateRequest;
import qg.qgent.skill.entity.SkillEntity;
import qg.qgent.skill.mapper.SkillMapper;
import qg.qgent.support.TestIds;
import qg.qgent.user.mapper.UserMapper;

class SkillServiceTest {
    private final SkillMapper mapper = mock(SkillMapper.class);
    private final ProjectAccessService access = mock(ProjectAccessService.class);
    private final EventService events = mock(EventService.class);
    private final SkillService service =
            new SkillService(mapper, access, new SkillViews(mock(UserMapper.class)), events);
    private final Long projectId = TestIds.next(), owner = TestIds.next(), other = TestIds.next();

    @Test
    void memberCannotEditOrChangeStatus() {
        SkillEntity skill = skill("ACTIVE");
        doThrow(
                        new ApiException(
                                HttpStatus.FORBIDDEN,
                                "PROJECT_ADMIN_REQUIRED",
                                "需要管理员"))
                .when(access)
                .requireProjectAdmin(projectId, other);
        assertThatThrownBy(() ->
                        service.update(other, projectId, skill.getId(), new SkillUpdateRequest(null)))
                .isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> service.disable(other, projectId, skill.getId()))
                .isInstanceOf(ApiException.class);
    }

    @Test
    void onlyAdminsCanReadDisabledSkills() {
        SkillEntity skill = skill("DISABLED");
        when(access.requireProjectMember(projectId, owner)).thenReturn("PROJECT_MEMBER");
        when(access.requireProjectMember(projectId, other)).thenReturn("PROJECT_ADMIN");
        assertSkillNotFound(() -> service.get(owner, projectId, skill.getId()));
        assertThat(service.get(other, projectId, skill.getId()).status()).isEqualTo("DISABLED");
    }

    @ParameterizedTest
    @ValueSource(strings = {"ACTIVE", "DISABLED"})
    void adminsCannotReadOrManageSkillsFromAnotherProject(String status) {
        SkillEntity skill = skill(status);
        Long otherProjectId = TestIds.next();
        when(access.requireProjectMember(otherProjectId, other)).thenReturn("PROJECT_ADMIN");
        assertSkillNotFound(() -> service.get(other, otherProjectId, skill.getId()));
        assertSkillNotFound(() ->
                service.update(other, otherProjectId, skill.getId(), new SkillUpdateRequest(null)));
        assertSkillNotFound(() -> service.disable(other, otherProjectId, skill.getId()));
        assertSkillNotFound(() -> service.enable(other, otherProjectId, skill.getId()));
    }

    @Test
    void absentCreatorReturnsNullSummary() {
        SkillEntity skill = skill("ACTIVE");
        assertThat(service.get(owner, projectId, skill.getId()).creator()).isNull();
    }

    @Test
    void blankContentCannotBeEdited() {
        SkillEntity skill = skill("ACTIVE");
        SkillUpdateRequest request = new SkillUpdateRequest(" ");
        assertThatThrownBy(() -> service.update(owner, projectId, skill.getId(), request))
                .isInstanceOf(ApiException.class);
    }

    private void assertSkillNotFound(ThrowingCallable call) {
        assertThatThrownBy(call).isInstanceOfSatisfying(ApiException.class, error ->
                assertThat(error.status()).isEqualTo(HttpStatus.NOT_FOUND));
    }

    private SkillEntity skill(String status) {
        SkillEntity skill = new SkillEntity();
        skill.setId(TestIds.next());
        skill.setProjectId(projectId);
        skill.setCreatedBy(owner);
        skill.setName("规范");
        skill.setContent("内容");
        skill.setStatus(status);
        when(mapper.selectById(skill.getId())).thenReturn(skill);
        return skill;
    }
}
