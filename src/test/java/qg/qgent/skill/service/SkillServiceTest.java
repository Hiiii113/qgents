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

/** Skill 的权限与可见性边界。 */
class SkillServiceTest {
    private final SkillMapper mapper = mock(SkillMapper.class);
    private final ProjectAccessService access = mock(ProjectAccessService.class);
    private final EventService events = mock(EventService.class);
    private final SkillService service =
            new SkillService(mapper, access, new SkillViews(mock(UserMapper.class)), events);
    private final Long projectId = TestIds.next(), owner = TestIds.next(), other = TestIds.next();

    @Test
    void ordinaryNonOwnerCannotEditOrChangeStatus() {
        SkillEntity skill = skill("ACTIVE", "PROJECT_SHARED");
        doThrow(
                        new ApiException(
                                HttpStatus.FORBIDDEN,
                                "PROJECT_ADMIN_REQUIRED",
                                "需要管理员"))
                .when(access)
                .requireProjectAdmin(projectId, other);
        assertThatThrownBy(() ->
                        service.update(other, projectId, skill.getId(), new SkillUpdateRequest(null, null)))
                .isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> service.disable(other, projectId, skill.getId()))
                .isInstanceOf(ApiException.class);
    }

    @Test
    void disabledSharedDetailsAreVisibleToOwnerAndAdminOnly() {
        SkillEntity skill = skill("DISABLED", "PROJECT_SHARED");
        assertThat(service.get(owner, projectId, skill.getId()).status()).isEqualTo("DISABLED");
        assertThatThrownBy(() -> service.get(other, projectId, skill.getId()))
                .isInstanceOfSatisfying(ApiException.class, error ->
                        assertThat(error.status()).isEqualTo(HttpStatus.NOT_FOUND));
        when(access.isProjectAdmin(projectId, other)).thenReturn(true);
        assertThat(service.get(other, projectId, skill.getId()).status()).isEqualTo("DISABLED");
    }

    @ParameterizedTest
    @ValueSource(strings = {"ACTIVE", "DISABLED"})
    void privateSkillsStayHiddenFromOtherUsersIncludingAdmins(String status) {
        SkillEntity skill = skill(status, "PRIVATE");
        when(access.isProjectAdmin(projectId, other)).thenReturn(true);
        assertThat(service.get(owner, projectId, skill.getId()).status()).isEqualTo(status);
        assertSkillNotFound(() -> service.get(other, projectId, skill.getId()));
        assertSkillNotFound(() ->
                service.update(other, projectId, skill.getId(), new SkillUpdateRequest(null, null)));
        assertSkillNotFound(() -> service.disable(other, projectId, skill.getId()));
        assertSkillNotFound(() -> service.enable(other, projectId, skill.getId()));
    }

    @Test
    void absentCreatorReturnsNullSummary() {
        SkillEntity skill = skill("ACTIVE", "PROJECT_SHARED");
        assertThat(service.get(owner, projectId, skill.getId()).creator()).isNull();
    }

    @Test
    void blankContentCannotBeEdited() {
        SkillEntity skill = skill("ACTIVE", "PRIVATE");
        SkillUpdateRequest request = new SkillUpdateRequest(" ", null);
        assertThatThrownBy(() -> service.update(owner, projectId, skill.getId(), request))
                .isInstanceOf(ApiException.class);
    }

    private void assertSkillNotFound(ThrowingCallable call) {
        assertThatThrownBy(call).isInstanceOfSatisfying(ApiException.class, error ->
                assertThat(error.status()).isEqualTo(HttpStatus.NOT_FOUND));
    }

    private SkillEntity skill(String status, String visibility) {
        SkillEntity skill = new SkillEntity();
        skill.setId(TestIds.next());
        skill.setProjectId(projectId);
        skill.setCreatedBy(owner);
        skill.setName("规范");
        skill.setContent("内容");
        skill.setStatus(status);
        skill.setVisibility(visibility);
        when(mapper.selectById(skill.getId())).thenReturn(skill);
        return skill;
    }
}
