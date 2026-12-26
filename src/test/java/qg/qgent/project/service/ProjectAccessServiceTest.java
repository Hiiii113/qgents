package qg.qgent.project.service;

import org.junit.jupiter.api.Test;
import qg.qgent.common.web.ApiException;
import qg.qgent.project.entity.ProjectEntity;
import qg.qgent.project.entity.ProjectMemberEntity;
import qg.qgent.project.mapper.ProjectMapper;
import qg.qgent.project.mapper.ProjectMemberMapper;
import qg.qgent.support.TestIds;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ProjectAccessServiceTest {
    private final Long projectId = TestIds.next();
    private final Long actor = TestIds.next();
    private final ProjectMapper projects = mock(ProjectMapper.class);
    private final ProjectMemberMapper projectMembers = mock(ProjectMemberMapper.class);
    private final ProjectAccessService access = new ProjectAccessService(projects, projectMembers);

    @Test
    void usesTheStoredProjectRole() {
        ProjectEntity project = activeProject();
        var member = new ProjectMemberEntity();
        when(projectMembers.selectByProjectAndUser(project.getId(), actor)).thenReturn(member);

        member.setRole("PROJECT_MEMBER");
        assertThat(access.requireProjectMember(projectId, actor)).isEqualTo("PROJECT_MEMBER");
        assertThatThrownBy(() -> access.requireProjectAdmin(projectId, actor))
            .isInstanceOfSatisfying(ApiException.class,
                error -> assertThat(error.code()).isEqualTo("PROJECT_ADMIN_REQUIRED"));

        member.setRole("PROJECT_ADMIN");
        access.requireProjectAdmin(projectId, actor);
        assertThat(access.requireProjectMember(projectId, actor)).isEqualTo("PROJECT_ADMIN");
    }

    @Test
    void projectCreatorWithoutMembershipHasNoAccess() {
        ProjectEntity project = activeProject();
        project.setCreatedBy(actor);

        assertThatThrownBy(() -> access.requireProjectMember(projectId, actor))
            .isInstanceOfSatisfying(ApiException.class,
                error -> assertThat(error.code()).isEqualTo("PROJECT_NOT_FOUND"));
    }

    private ProjectEntity activeProject() {
        var project = new ProjectEntity();
        project.setId(projectId);
        project.setStatus("ACTIVE");
        when(projects.selectById(projectId)).thenReturn(project);
        return project;
    }
}
