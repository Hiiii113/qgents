package qg.qgent.github.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.method.annotation.AuthenticationPrincipalArgumentResolver;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.util.UriComponentsBuilder;
import qg.qgent.auth.service.TokenService;
import qg.qgent.common.web.GlobalExceptionHandler;
import qg.qgent.common.web.RequestIdFilter;
import qg.qgent.github.client.GitHubAppClient;
import qg.qgent.github.config.GitHubAppProperties;
import qg.qgent.github.mapper.GitHubInstallationMapper;
import qg.qgent.github.mapper.GitHubInstallationStateMapper;
import qg.qgent.github.mapper.ProjectRepositoryMapper;
import qg.qgent.github.service.GitHubItemService;
import qg.qgent.github.service.GitHubRepositoryService;
import qg.qgent.project.entity.ProjectEntity;
import qg.qgent.project.entity.ProjectMemberEntity;
import qg.qgent.project.mapper.ProjectMapper;
import qg.qgent.project.mapper.ProjectMemberMapper;
import qg.qgent.project.service.ProjectAccessService;
import qg.qgent.project.storage.ProjectDirectoryService;
import qg.qgent.sandbox.config.SandboxProperties;
import qg.qgent.support.IsolatedMysql;
import qg.qgent.user.entity.UserEntity;
import qg.qgent.user.mapper.UserMapper;
import qg.qgent.workspace.service.WorkspaceOperationLock;

import java.nio.file.Path;
import java.util.List;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class GitHubInstallationMysqlIntegrationTest {
    @TempDir Path root;

    @Test
    void installsImportsAndSyncsRepositoriesWithinTheAuthorizedProject() throws Exception {
        try (var db = new IsolatedMysql(UserMapper.class, ProjectMapper.class, ProjectMemberMapper.class,
            GitHubInstallationMapper.class, GitHubInstallationStateMapper.class, ProjectRepositoryMapper.class)) {
            var projects = db.mapper(ProjectMapper.class);
            var members = db.mapper(ProjectMemberMapper.class);
            Long admin = createUser(db.mapper(UserMapper.class), "admin");
            Long member = createUser(db.mapper(UserMapper.class), "member");
            Long firstProject = createProject(projects, admin, "Compiler");
            Long secondProject = createProject(projects, admin, "Editor");
            addMember(members, firstProject, admin, "PROJECT_ADMIN");
            addMember(members, firstProject, member, "PROJECT_MEMBER");
            addMember(members, secondProject, admin, "PROJECT_ADMIN");

            var app = mock(GitHubAppClient.class);
            when(app.installation(12L)).thenReturn(new GitHubAppClient.Installation(12L, "owner", "Organization", false));
            when(app.repositories(12L)).thenReturn(List.of(new GitHubAppClient.Repository(
                34L, "owner/compiler", "main", "https://github.com/owner/compiler", true)));
            var properties = new GitHubAppProperties();
            properties.setSlug("qgents");
            var sandbox = new SandboxProperties();
            sandbox.setWorkspaceMetadataRoot(root.resolve("metadata").toString());
            var service = new GitHubRepositoryService(db.mapper(GitHubInstallationMapper.class),
                db.mapper(GitHubInstallationStateMapper.class), db.mapper(ProjectRepositoryMapper.class),
                new ProjectAccessService(projects, members), app, properties,
                new TokenService("01234567890123456789012345678901", 15, 30, 30),
                new ProjectDirectoryService(root.toString(), root.toString()), new WorkspaceOperationLock(sandbox), mock(qg.qgent.sandbox.service.SandboxSessionManager.class));
            var mvc = MockMvcBuilders.standaloneSetup(
                    new GitHubRepositoryController(service, new GitHubItemService(service), "https://web.example.test"))
                .setControllerAdvice(new GlobalExceptionHandler())
                .setCustomArgumentResolvers(new AuthenticationPrincipalArgumentResolver())
                .addFilters(new RequestIdFilter())
                .build();
            var json = new ObjectMapper();
            String integrations = "/api/v1/projects/{projectId}/integrations/github";
            String installations = integrations + "/installations";

            authenticate(admin);
            var started = mvc.perform(post(installations, firstProject))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.expiresAt").doesNotHaveJsonPath())
                .andReturn();
            String installationUrl = json.readTree(started.getResponse().getContentAsString())
                .at("/data/installationUrl").asText();
            String state = UriComponentsBuilder.fromUriString(installationUrl).build()
                .getQueryParams().getFirst("state");
            SecurityContextHolder.clearContext();
            mvc.perform(get("/api/v1/integrations/github/callback").param("installation_id", "12").param("state", state))
                .andExpect(status().isFound())
                .andExpect(header().string("Location",
                    "https://web.example.test/projects/" + firstProject + "/code?installed=1"));

            authenticate(member);
            var connected = mvc.perform(get(installations, firstProject))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].accountLogin").value("owner"))
                .andReturn();
            String localId = json.readTree(connected.getResponse().getContentAsString()).at("/data/0/id").asText();
            mvc.perform(get(integrations + "/repositories", firstProject))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].fullName").value("owner/compiler"));
            mvc.perform(post(installations, firstProject)).andExpect(status().isForbidden());
            mvc.perform(post(installations + "/{id}/sync", firstProject, localId)).andExpect(status().isForbidden());
            mvc.perform(get(installations, secondProject)).andExpect(status().isNotFound());

            authenticate(admin);
            mvc.perform(get(installations, secondProject))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data").isEmpty());
            mvc.perform(post(installations + "/{id}/sync", secondProject, localId)).andExpect(status().isNotFound());
            mvc.perform(post(installations + "/{id}/sync", firstProject, localId)).andExpect(status().isOk());

            long installationId = Long.parseLong(localId);
            var compiler = new GitHubAppClient.Repository(
                34L, "owner/compiler", "main", "https://github.com/owner/compiler", true);
            var editor = new GitHubAppClient.Repository(
                35L, "owner/editor", "develop", "https://github.com/owner/editor", false);
            when(app.repositories(12L)).thenReturn(List.of(editor, compiler));
            var imported = service.importRepository(admin, firstProject, installationId, 34L);
            var other = service.importRepository(admin, firstProject, installationId, 35L);
            assertThat(imported.getFullName()).isEqualTo("owner/compiler");
            assertThat(imported.getDefaultBranch()).isEqualTo("main");
            assertThat(imported.getProjectId()).isEqualTo(firstProject);
            assertThat(service.importRepository(admin, firstProject, installationId, 34L).getId())
                .isEqualTo(imported.getId());
            assertThat(service.listProjectRepositories(member, firstProject))
                .extracting("id").containsExactlyInAnyOrder(imported.getId(), other.getId());
            assertThat(service.catalog(member, firstProject).items())
                .extracting(GitHubRepositoryService.CatalogRepository::providerRepositoryId)
                .containsExactly(34L, 35L);

            when(app.installationToken(12L, 34L)).thenReturn("compiler-1", "compiler-2", "compiler-3", "compiler-4");
            when(app.installationToken(12L, 35L)).thenReturn("editor-1", "editor-2", "editor-3");
            assertThat(service.repositoryTokenByProviderId(member, firstProject, 34L)).isEqualTo("compiler-1");
            assertThat(service.repositoryToken(member, firstProject, "owner/compiler"))
                .isEqualTo(new GitHubRepositoryService.RepositoryToken("compiler-2", 34L));
            assertThat(service.repositoryToken(member, firstProject, "owner/editor"))
                .isEqualTo(new GitHubRepositoryService.RepositoryToken("editor-1", 35L));
            assertThat(service.repositoryTokenByProviderId(member, firstProject, 35L)).isEqualTo("editor-2");
            notImported(() -> service.repositoryToken(admin, secondProject, "owner/compiler"));
            notImported(() -> service.repositoryTokenByProviderId(admin, secondProject, 34L));

            when(app.repositories(12L)).thenReturn(List.of(editor, new GitHubAppClient.Repository(
                34L, "owner/renamed", "release", "https://github.com/owner/renamed", true)));
            service.sync(admin, firstProject, installationId);
            assertThat(service.repositoryToken(member, firstProject, "owner/renamed"))
                .isEqualTo(new GitHubRepositoryService.RepositoryToken("compiler-3", 34L));
            notImported(() -> service.repositoryToken(member, firstProject, "owner/compiler"));
            assertThat(service.repositoryTokenByProviderId(member, firstProject, 34L)).isEqualTo("compiler-4");
            assertThat(service.listProjectRepositories(member, firstProject))
                .filteredOn(r -> r.getProviderRepositoryId() == 34L).singleElement().satisfies(r -> {
                    assertThat(r.getId()).isEqualTo(imported.getId());
                    assertThat(r.getFullName()).isEqualTo("owner/renamed");
                    assertThat(r.getDefaultBranch()).isEqualTo("release");
                    assertThat(r.getHtmlUrl()).isEqualTo("https://github.com/owner/renamed");
                });

            when(app.repositories(12L)).thenReturn(List.of(editor));
            service.sync(admin, firstProject, installationId);
            assertThat(service.catalog(member, firstProject).items())
                .extracting(GitHubRepositoryService.CatalogRepository::fullName).containsExactly("owner/editor");
            assertThat(service.listProjectRepositories(member, firstProject))
                .extracting("id").containsExactly(other.getId());
            notImported(() -> service.repositoryToken(member, firstProject, "owner/renamed"));
            notImported(() -> service.repositoryTokenByProviderId(member, firstProject, 34L));
            assertThat(service.repositoryTokenByProviderId(member, firstProject, 35L)).isEqualTo("editor-3");

            when(app.installation(12L)).thenReturn(new GitHubAppClient.Installation(12L, "owner", "Organization", true));
            service.sync(admin, firstProject, installationId);
            assertThatThrownBy(() -> service.repositoryToken(member, firstProject, "owner/editor"))
                .isInstanceOfSatisfying(qg.qgent.common.web.ApiException.class,
                    error -> assertThat(error.code()).isEqualTo("INSTALLATION_SUSPENDED"));
            assertThatThrownBy(() -> service.repositoryTokenByProviderId(member, firstProject, 35L))
                .isInstanceOfSatisfying(qg.qgent.common.web.ApiException.class,
                    error -> assertThat(error.code()).isEqualTo("INSTALLATION_SUSPENDED"));
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    private void notImported(org.assertj.core.api.ThrowableAssert.ThrowingCallable lookup) {
        assertThatThrownBy(lookup).isInstanceOfSatisfying(qg.qgent.common.web.ApiException.class,
            error -> assertThat(error.code()).isEqualTo("REPOSITORY_NOT_IMPORTED"));
    }

    private Long createUser(UserMapper users, String name) {
        var user = new UserEntity();
        user.setEmail(name + "@example.test");
        user.setDisplayName(name);
        user.setPasswordHash("unused");
        users.insert(user);
        return user.getId();
    }

    private Long createProject(ProjectMapper projects, Long admin, String name) {
        var project = new ProjectEntity();
        project.setCreatedBy(admin);
        project.setName(name);
        projects.insert(project);
        return project.getId();
    }

    private void addMember(ProjectMemberMapper members, Long projectId, Long userId, String role) {
        var member = new ProjectMemberEntity();
        member.setProjectId(projectId);
        member.setUserId(userId);
        member.setRole(role);
        members.insert(member);
    }

    private void authenticate(Long userId) {
        SecurityContextHolder.getContext().setAuthentication(
            UsernamePasswordAuthenticationToken.authenticated(userId, null, List.of()));
    }
}
