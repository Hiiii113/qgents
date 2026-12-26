package qg.qgent.project.service;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.context.ApplicationEventPublisher;
import qg.qgent.agent.service.AgentService;
import qg.qgent.attachment.storage.AvatarStorageService;
import qg.qgent.notification.service.NotificationService;
import qg.qgent.project.dto.ProjectUpdateRequest;
import qg.qgent.project.entity.ProjectEntity;
import qg.qgent.project.mapper.ProjectMapper;
import qg.qgent.project.mapper.ProjectMemberMapper;
import qg.qgent.project.mapper.view.ProjectMembershipView;
import qg.qgent.project.mapper.view.ProjectMemberView;
import qg.qgent.realtime.service.EventService;
import qg.qgent.support.TestIds;
import qg.qgent.user.mapper.UserMapper;

class ProjectServiceTest {
    private final ProjectMapper projects = mock(ProjectMapper.class);
    private final ProjectMemberMapper projectMembers = mock(ProjectMemberMapper.class);
    private final ProjectAccessService access = mock(ProjectAccessService.class);
    private final AvatarStorageService avatarStorage = mock(AvatarStorageService.class);
    private final AgentService agents = mock(AgentService.class);
    private final ProjectService service =
            new ProjectService(
                    projects,
                    projectMembers,
                    mock(UserMapper.class),
                    access,
                    mock(ApplicationEventPublisher.class),
                    mock(NotificationService.class),
                    mock(EventService.class),
                    avatarStorage,
                    agents);

    @Test
    void projectListReturnsAvatarAndMemberCountWithoutExtraQueries() {
        Long actor = TestIds.next();
        ProjectMembershipView row = new ProjectMembershipView();
        row.setId(TestIds.next());
        row.setAvatarUrl("https://assets.example/avatar.png");
        row.setMemberCount(3L);
        when(projects.selectAccessiblePage(actor, null, 21))
                .thenReturn(List.of(row));

        var response = service.list(actor, null, 20).data().getFirst();

        assertThat(response.avatarUrl()).isEqualTo(row.getAvatarUrl());
        assertThat(response.memberCount()).isEqualTo(3L);
        verifyNoInteractions(projectMembers);
    }

    @ParameterizedTest
    @ValueSource(strings = {"unchanged", "clear", "archive", "restore"})
    void projectChangesPreserveReplaceOrClearAvatar(String operation) {
        Long actor = TestIds.next();
        ProjectEntity project = new ProjectEntity();
        project.setId(TestIds.next());
        project.setName("项目");
        project.setStatus("restore".equals(operation) ? "ARCHIVED" : "ACTIVE");
        project.setAvatarUrl("https://assets.example/original.png");
        when(projects.selectByIdForUpdate(project.getId())).thenReturn(project);
        String expectedAvatar = project.getAvatarUrl();
        qg.qgent.project.dto.ProjectResponse result;
        if ("archive".equals(operation)) {
            result = service.archive(actor, project.getId());
        } else if ("restore".equals(operation)) {
            result = service.restore(actor, project.getId());
        } else {
            ProjectUpdateRequest request =
                    new ProjectUpdateRequest("更新名称", null, "clear".equals(operation) ? " " : null);
            if ("clear".equals(operation)) {
                expectedAvatar = null;
            }
            result = service.update(actor, project.getId(), request);
        }

        assertThat(result.avatarUrl()).isEqualTo(expectedAvatar);
        assertThat(project.getAvatarUrl()).isEqualTo(expectedAvatar);
        verify(projects).updateById(project);
    }

    @Test
    void avatarConfirmWritesUrlAndDeletesReplacedObject() {
        Long actor = TestIds.next();
        ProjectEntity project = new ProjectEntity();
        project.setId(TestIds.next());
        project.setStatus("ACTIVE");
        project.setAvatarUrl("https://assets.example/original.png");
        when(projects.selectByIdForUpdate(project.getId())).thenReturn(project);
        String newKey = "projects/" + project.getId() + "/new.png";
        when(avatarStorage.confirm("projects", project.getId(), newKey))
                .thenReturn("https://assets.example/new.png");

        var result = service.updateAvatar(actor, project.getId(), newKey);

        assertThat(result.avatarUrl()).isEqualTo("https://assets.example/new.png");
        verify(projects).updateById(project);
        verify(avatarStorage)
                .deleteReplacedAfterCommit(
                        "projects", project.getId(), "https://assets.example/original.png", newKey);
    }

    @Test
    void projectAdminCanDemoteAndRemoveAnotherAdmin() {
        Long actor = TestIds.next(), projectId = TestIds.next();
        Long target = TestIds.next();
        lockProject(projectId);
        var admin = new ProjectMemberView();
        admin.setUserId(target);
        admin.setRole("PROJECT_ADMIN");
        when(projectMembers.selectMemberView(projectId, target)).thenReturn(admin);

        when(projectMembers.countAdmins(projectId)).thenReturn(2L);

        var demoted = service.updateMember(actor, projectId, target, updateRole("PROJECT_MEMBER"));
        var removed = service.removeMember(actor, projectId, target);

        assertThat(demoted.role()).isEqualTo("PROJECT_MEMBER");
        assertThat(removed.role()).isEqualTo("PROJECT_MEMBER");
        verify(projectMembers).updateRole(projectId, target, "PROJECT_MEMBER");
        verify(projectMembers).deleteByProjectAndUser(projectId, target);
    }

    @Test
    void projectAdminCanDemoteOwnRoleWhenAnotherAdminRemains() {
        Long actor = TestIds.next(), projectId = TestIds.next();
        lockProject(projectId);
        var admin = new ProjectMemberView();
        admin.setUserId(actor);
        admin.setRole("PROJECT_ADMIN");
        when(projectMembers.selectMemberView(projectId, actor)).thenReturn(admin);

        when(projectMembers.countAdmins(projectId)).thenReturn(2L);

        var demoted = service.updateMember(actor, projectId, actor, updateRole("PROJECT_MEMBER"));

        assertThat(demoted.role()).isEqualTo("PROJECT_MEMBER");
        verify(projectMembers).updateRole(projectId, actor, "PROJECT_MEMBER");
    }

    private void lockProject(Long projectId) {
        ProjectEntity project = new ProjectEntity();
        project.setId(projectId);
        project.setStatus("ACTIVE");
        when(projects.selectByIdForUpdate(projectId)).thenReturn(project);
    }

    private qg.qgent.project.dto.ProjectMemberUpdateRequest updateRole(String role) {
        return new qg.qgent.project.dto.ProjectMemberUpdateRequest(role);
    }

    @Test
    void emptyPatchIsRejected() {
        Long actor = TestIds.next();
        ProjectEntity project = new ProjectEntity();
        project.setId(TestIds.next());
        project.setName("项目");
        project.setStatus("ACTIVE");
        when(projects.selectByIdForUpdate(project.getId())).thenReturn(project);

        assertThatThrownBy(() -> service.update(actor, project.getId(), new ProjectUpdateRequest(null, null, null)))
                .hasMessageContaining("至少需要提供");
    }
}
