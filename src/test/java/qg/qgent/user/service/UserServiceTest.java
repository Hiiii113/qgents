package qg.qgent.user.service;

import org.junit.jupiter.api.Test;
import qg.qgent.attachment.storage.AvatarStorageService;
import qg.qgent.project.mapper.ProjectMapper;
import qg.qgent.project.mapper.view.ProjectMembershipView;
import qg.qgent.support.TestIds;
import qg.qgent.user.entity.UserEntity;
import qg.qgent.user.mapper.UserMapper;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class UserServiceTest {
    private final UserMapper users = mock(UserMapper.class);
    private final ProjectMapper projects = mock(ProjectMapper.class);
    private final UserService service = new UserService(users, projects, mock(AvatarStorageService.class));

    @Test
    void meReturnsProfileAndProjectMemberships() {
        Long userId = TestIds.next();
        var user = new UserEntity();
        user.setId(userId);
        user.setEmail("alice@example.test");
        var project = new ProjectMembershipView();
        project.setId(TestIds.next());
        project.setRole("PROJECT_MEMBER");
        project.setMemberCount(3L);
        when(users.selectById(userId)).thenReturn(user);
        when(projects.selectAccessibleByUser(userId)).thenReturn(List.of(project));

        var response = service.me(userId);

        assertThat(response.getUser().getEmail()).isEqualTo("alice@example.test");
        assertThat(response.getProjects()).singleElement().satisfies(membership -> {
            assertThat(membership.getId()).isEqualTo(project.getId().toString());
            assertThat(membership.getRole()).isEqualTo("PROJECT_MEMBER");
            assertThat(membership.getMemberCount()).isEqualTo(3L);
        });
    }
}
