package qg.qgent.skill.service;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import qg.qgent.common.web.ApiException;
import qg.qgent.project.service.ProjectAccessService;
import qg.qgent.realtime.service.EventService;
import qg.qgent.skill.dto.SkillUpdateRequest;
import qg.qgent.skill.entity.SkillEntity;
import qg.qgent.skill.mapper.SkillMapper;
import qg.qgent.support.TestIds;
import qg.qgent.user.mapper.UserMapper;

/** Skill 的权限、可见性与不可编辑状态边界。 */
class SkillServiceTest {
    private final SkillMapper mapper = mock(SkillMapper.class);
    private final ProjectAccessService access = mock(ProjectAccessService.class);
    private final EventService events = mock(EventService.class);
    private final SkillService service =
            new SkillService(mapper, access, new SkillViews(mock(UserMapper.class)), events);
    private final Long projectId = TestIds.next(), owner = TestIds.next(), other = TestIds.next();

    @Test
    void ordinaryNonOwnerCannotEditOrArchive() {
        SkillEntity skill = skill("PUBLISHED", "PROJECT_SHARED");
        doThrow(
                        new ApiException(
                                org.springframework.http.HttpStatus.FORBIDDEN,
                                "PROJECT_ADMIN_REQUIRED",
                                "需要管理员"))
                .when(access)
                .requireProjectAdmin(projectId, other);
        assertThatThrownBy(() ->
                        service.update(other, projectId, skill.getId(), new SkillUpdateRequest(null, null)))
                .isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> service.archive(other, projectId, skill.getId()))
                .isInstanceOf(ApiException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"DRAFT", "PENDING_REVIEW", "REJECTED", "ARCHIVED"})
    void unpublishedSharedDetailsAreVisibleToOwnerAndAdminOnly(String status) {
        SkillEntity skill = skill(status, "PROJECT_SHARED");
        assertThat(service.get(owner, projectId, skill.getId()).status()).isEqualTo(status);
        assertThatThrownBy(() -> service.get(other, projectId, skill.getId()))
                .isInstanceOf(ApiException.class);
        when(access.isProjectAdmin(projectId, other)).thenReturn(true);
        assertThat(service.get(other, projectId, skill.getId()).status()).isEqualTo(status);
    }

    @Test
    void privateDetailsStayHiddenFromOtherUsersIncludingAdmins() {
        SkillEntity skill = skill("PUBLISHED", "PRIVATE");
        when(access.isProjectAdmin(projectId, other)).thenReturn(true);
        assertThatThrownBy(() -> service.get(other, projectId, skill.getId()))
                .isInstanceOf(ApiException.class);
    }

    @Test
    void absentCreatorAndReviewerReturnNullSummaries() {
        SkillEntity skill = skill("PUBLISHED", "PROJECT_SHARED");
        skill.setReviewerId(other);
        var response = service.get(owner, projectId, skill.getId());
        assertThat(response.creator()).isNull();
        assertThat(response.reviewer()).isNull();
    }

    @Test
    void archivedSkillAndBlankContentCannotBeEdited() {
        SkillEntity skill = skill("ARCHIVED", "PRIVATE");
        assertThatThrownBy(() ->
                        service.update(owner, projectId, skill.getId(), new SkillUpdateRequest(null, null)))
                .isInstanceOf(ApiException.class);
        skill.setStatus("PUBLISHED");
        SkillUpdateRequest request = new SkillUpdateRequest(" ", null);
        assertThatThrownBy(() -> service.update(owner, projectId, skill.getId(), request))
                .isInstanceOf(ApiException.class);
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
