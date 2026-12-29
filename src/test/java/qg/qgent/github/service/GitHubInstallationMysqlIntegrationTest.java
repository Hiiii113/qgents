package qg.qgent.github.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.method.annotation.AuthenticationPrincipalArgumentResolver;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.web.client.RestClient;
import org.springframework.web.util.UriComponentsBuilder;
import qg.qgent.auth.service.TokenService;
import qg.qgent.common.web.ApiException;
import qg.qgent.common.web.GlobalExceptionHandler;
import qg.qgent.common.web.RequestIdFilter;
import qg.qgent.github.client.GitHubAppClient;
import qg.qgent.github.config.GitHubAppProperties;
import qg.qgent.github.controller.GitHubRepositoryController;
import qg.qgent.github.mapper.GitHubInstallationMapper;
import qg.qgent.github.mapper.GitHubInstallationStateMapper;
import qg.qgent.github.mapper.ProjectRepositoryMapper;
import qg.qgent.project.entity.ProjectEntity;
import qg.qgent.project.entity.ProjectMemberEntity;
import qg.qgent.project.mapper.ProjectMapper;
import qg.qgent.project.mapper.ProjectMemberMapper;
import qg.qgent.project.service.ProjectAccessService;
import qg.qgent.project.storage.ProjectDirectoryService;
import qg.qgent.sandbox.config.SandboxProperties;
import qg.qgent.sandbox.execution.service.CommandExecutionService;
import qg.qgent.sandbox.service.SandboxService;
import qg.qgent.sandbox.service.SandboxSessionManager;
import qg.qgent.support.IsolatedMysql;
import qg.qgent.user.entity.UserEntity;
import qg.qgent.user.mapper.UserMapper;
import qg.qgent.workspace.mapper.WorkspaceMapper;
import qg.qgent.workspace.service.WorkspaceOperationLock;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class GitHubInstallationMysqlIntegrationTest {
    private static final String API = "https://api.github.com";
    private static final String INTEGRATIONS = "/api/v1/integrations/github";
    private static final String INSTALLATIONS = INTEGRATIONS + "/installations";
    private static final String REPOSITORIES = "/api/v1/projects/{projectId}/repositories";
    private static final String ITEMS = "/api/v1/projects/{projectId}/github/{kind}";
    private static final String SETTINGS = "https://web.example.test/settings?githubInstalled=1";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final GitHubAppClient.Repository COMPILER = new GitHubAppClient.Repository(
        34L, "owner/compiler", "main", "https://github.com/owner/compiler", true);
    @TempDir Path root;

    @Test
    void bindsInstallationsToUsersAndLetsAdminsShareTheirRepositoriesAcrossProjects() throws Exception {
        try (var db = mysql()) {
            var projects = db.mapper(ProjectMapper.class);
            var members = db.mapper(ProjectMemberMapper.class);
            Long admin = createUser(db.mapper(UserMapper.class), "admin");
            Long member = createUser(db.mapper(UserMapper.class), "member");
            Long firstProject = createProject(projects, admin, "Compiler");
            Long secondProject = createProject(projects, admin, "Editor");
            addMember(members, firstProject, admin, "PROJECT_ADMIN");
            addMember(members, firstProject, member, "PROJECT_MEMBER");
            addMember(members, secondProject, admin, "PROJECT_ADMIN");
            addMember(members, secondProject, member, "PROJECT_ADMIN");

            var fixture = fixture(db);
            var app = fixture.app();
            var service = fixture.service();
            var mvc = fixture.mvc();
            String adminState = startInstallation(mvc, admin);
            callback(mvc, 12, adminState).andExpect(status().isFound()).andExpect(header().string("Location", SETTINGS));
            callback(mvc, 12, adminState).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("INVALID_GITHUB_ARGUMENT"));
            callback(mvc, 12, startInstallation(mvc, admin)).andExpect(status().isFound());
            mvc.perform(get(INTEGRATIONS + "/callback").param("installation_id", "12").param("setup_action", "update"))
                .andExpect(status().isFound()).andExpect(header().string("Location", SETTINGS));
            mvc.perform(get(INTEGRATIONS + "/callback").param("installation_id", "99").param("setup_action", "update"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.error.code").value("INVALID_GITHUB_ARGUMENT"));

            authenticate(admin);
            var connected = mvc.perform(get(INSTALLATIONS))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].userId").value(admin.intValue()))
                .andExpect(jsonPath("$.data[0].projectId").doesNotHaveJsonPath())
                .andExpect(jsonPath("$.data[0].accountLogin").value("owner"))
                .andReturn();
            long installationId = JSON.readTree(connected.getResponse().getContentAsString()).at("/data/0/id").asLong();
            mvc.perform(get(INTEGRATIONS + "/repositories"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].fullName").value("owner/compiler"));
            mvc.perform(post(INSTALLATIONS + "/{id}/sync", installationId)).andExpect(status().isOk());
            assertThat(service.catalog(admin, firstProject).connectionStatus()).isEqualTo("NOT_CONNECTED");

            authenticate(member);
            mvc.perform(get(INSTALLATIONS)).andExpect(status().isOk()).andExpect(jsonPath("$.data").isEmpty());
            mvc.perform(get(INTEGRATIONS + "/repositories"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data").isEmpty());
            mvc.perform(post(INSTALLATIONS + "/{id}/sync", installationId)).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("GITHUB_INSTALLATION_NOT_FOUND"));
            String memberState = startInstallation(mvc, member);
            callback(mvc, 12, memberState).andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("GITHUB_INSTALLATION_USER_CONFLICT"));
            when(app.installation(13L)).thenReturn(new GitHubAppClient.Installation(13L, "member", "User", false));
            when(app.repositories(13L)).thenReturn(List.of(COMPILER));
            callback(mvc, 13, memberState).andExpect(status().isFound());
            authenticate(member);
            mvc.perform(get(INSTALLATIONS)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].accountLogin").value("member"));
            var ownInstallation = service.listInstallations(member).getFirst().getId();
            importRequest(mvc, firstProject, ownInstallation).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value("PROJECT_ADMIN_REQUIRED"));
            importRequest(mvc, secondProject, installationId).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("GITHUB_INSTALLATION_NOT_FOUND"));
            assertThat(service.listProjectRepositories(admin, secondProject)).isEmpty();

            var editor = new GitHubAppClient.Repository(
                35L, "owner/editor", "develop", "https://github.com/owner/editor", false);
            when(app.repositories(12L)).thenReturn(List.of(editor, COMPILER));
            authenticate(admin);
            importRequest(mvc, firstProject, installationId).andExpect(status().isCreated());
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

            when(app.installationToken(12L, 34L))
                .thenReturn("compiler-1", "compiler-2", "compiler-shared", "compiler-3", "compiler-4");
            when(app.installationToken(12L, 35L)).thenReturn("editor-1", "editor-2", "editor-3");
            assertThat(service.repositoryTokenByProviderId(member, firstProject, 34L)).isEqualTo("compiler-1");
            assertThat(service.repositoryToken(member, firstProject, "owner/compiler"))
                .isEqualTo(new GitHubRepositoryService.RepositoryToken("compiler-2", 34L));
            assertThat(service.repositoryToken(member, firstProject, "owner/editor"))
                .isEqualTo(new GitHubRepositoryService.RepositoryToken("editor-1", 35L));
            assertThat(service.repositoryTokenByProviderId(member, firstProject, 35L)).isEqualTo("editor-2");
            notImported(() -> service.repositoryToken(admin, secondProject, "owner/compiler"));
            notImported(() -> service.repositoryTokenByProviderId(admin, secondProject, 34L));
            importRequest(mvc, secondProject, installationId).andExpect(status().isCreated());
            assertThat(service.repositoryTokenByProviderId(member, secondProject, 34L)).isEqualTo("compiler-shared");

            when(app.repositories(12L)).thenReturn(List.of(editor, new GitHubAppClient.Repository(
                34L, "owner/renamed", "release", "https://github.com/owner/renamed", true)));
            service.sync(admin, installationId);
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
            assertThat(service.listProjectRepositories(admin, secondProject)).singleElement()
                .extracting(r -> r.getFullName()).isEqualTo("owner/renamed");

            when(app.repositories(12L)).thenReturn(List.of(editor));
            service.sync(admin, installationId);
            assertThat(service.catalog(member, firstProject).items())
                .extracting(GitHubRepositoryService.CatalogRepository::fullName).containsExactly("owner/editor");
            assertThat(service.listProjectRepositories(member, firstProject))
                .extracting("id").containsExactly(other.getId());
            notImported(() -> service.repositoryToken(member, firstProject, "owner/renamed"));
            notImported(() -> service.repositoryTokenByProviderId(member, firstProject, 34L));
            assertThat(service.repositoryTokenByProviderId(member, firstProject, 35L)).isEqualTo("editor-3");
            assertThat(service.catalog(admin, secondProject).connectionStatus()).isEqualTo("NOT_CONNECTED");

            when(app.installation(12L)).thenReturn(new GitHubAppClient.Installation(12L, "owner", "Organization", true));
            service.sync(admin, installationId);
            mvc.perform(get(INTEGRATIONS + "/repositories"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data").isEmpty());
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

    @Test
    void concurrentCallbacksCannotBindOneInstallationToTwoUsers() throws Exception {
        try (var db = mysql(); var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = createUser(db.mapper(UserMapper.class), "first");
            var second = createUser(db.mapper(UserMapper.class), "second");
            var fixture = fixture(db);
            String firstState = startInstallation(fixture.mvc(), first);
            String secondState = startInstallation(fixture.mvc(), second);
            var binding = new CountDownLatch(2);
            when(fixture.app().installation(12L)).thenAnswer(ignored -> {
                binding.countDown();
                assertThat(binding.await(5, TimeUnit.SECONDS)).isTrue();
                return new GitHubAppClient.Installation(12L, "owner", "Organization", false);
            });

            var firstCallback = threads.submit(() -> callback(fixture.mvc(), 12, firstState).andReturn().getResponse());
            var secondCallback = threads.submit(() -> callback(fixture.mvc(), 12, secondState).andReturn().getResponse());
            var firstResponse = firstCallback.get(10, TimeUnit.SECONDS);
            var secondResponse = secondCallback.get(10, TimeUnit.SECONDS);
            assertThat(List.of(firstResponse.getStatus(), secondResponse.getStatus())).containsExactlyInAnyOrder(302, 409);
            var rejected = firstResponse.getStatus() == 409 ? firstResponse : secondResponse;
            assertThat(JSON.readTree(rejected.getContentAsString()).at("/error/code").asText())
                .isEqualTo("GITHUB_INSTALLATION_USER_CONFLICT");
            Long owner = firstResponse.getStatus() == 302 ? first : second;
            assertThat(db.mapper(GitHubInstallationMapper.class).selectList(null)).singleElement()
                .extracting(installation -> installation.getUserId()).isEqualTo(owner);
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    @Test
    void itemListsHonorRefreshMembershipAndRepositoryChangesAcrossProjects() throws Exception {
        try (var db = mysql()) {
            var projects = db.mapper(ProjectMapper.class);
            var members = db.mapper(ProjectMemberMapper.class);
            Long admin = createUser(db.mapper(UserMapper.class), "admin");
            Long member = createUser(db.mapper(UserMapper.class), "member");
            Long firstProject = createProject(projects, admin, "Compiler");
            Long secondProject = createProject(projects, admin, "Editor");
            addMember(members, firstProject, admin, "PROJECT_ADMIN");
            addMember(members, firstProject, member, "PROJECT_MEMBER");
            addMember(members, secondProject, admin, "PROJECT_ADMIN");

            var fixture = fixture(db);
            var mvc = fixture.mvc();
            var service = fixture.service();
            var server = fixture.server();
            when(fixture.app().installationToken(12L, 34L)).thenReturn("token");
            callback(mvc, 12, startInstallation(mvc, admin)).andExpect(status().isFound());
            long installationId = service.listInstallations(admin).getFirst().getId();

            expectItems(server, "issues", 1);
            expectItems(server, "pulls", 2);
            expectItems(server, "issues", 3);
            expectItems(server, "issues", 4);
            expectItems(server, "issues", 5);
            expectItems(server, "pulls", 6);
            expectItems(server, "issues", 7);
            expectItems(server, "issues", 8);
            expectItems(server, "issues", 9);
            expectItems(server, "issues", 10);
            expectItems(server, "issues", 11);

            authenticate(admin);
            assertNoItems(mvc, firstProject, "issues");
            assertNoItems(mvc, secondProject, "issues");
            importRequest(mvc, firstProject, installationId).andExpect(status().isCreated());
            importRequest(mvc, secondProject, installationId).andExpect(status().isCreated());
            assertItems(mvc, firstProject, "issues", 1);
            assertItems(mvc, firstProject, "pull-requests", 2);
            assertItems(mvc, secondProject, "issues", 3);

            authenticate(member);
            assertItems(mvc, firstProject, "issues", 1);
            members.deleteByProjectAndUser(firstProject, member);
            mvc.perform(get(ITEMS, firstProject, "issues")).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("PROJECT_NOT_FOUND"));

            authenticate(admin);
            mvc.perform(get(ITEMS, firstProject, "issues").param("refresh", "true"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data[0].number").value(4));
            mvc.perform(get(ITEMS, firstProject, "issues").param("repositoryId", "34"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data[0].number").value(5));
            assertItems(mvc, firstProject, "issues", 4);
            mvc.perform(get(ITEMS, firstProject, "pull-requests").param("refresh", "true"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data[0].number").value(6));
            assertItems(mvc, firstProject, "pull-requests", 6);
            long repositoryId = service.listProjectRepositories(admin, firstProject).getFirst().getId();
            mvc.perform(delete(REPOSITORIES + "/{id}", firstProject, repositoryId)).andExpect(status().isNoContent());
            assertNoItems(mvc, firstProject, "issues");
            assertNoItems(mvc, firstProject, "pull-requests");
            mvc.perform(get(ITEMS, firstProject, "issues").param("repositoryId", "34"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data").isEmpty());
            assertItems(mvc, secondProject, "issues", 3);

            importRequest(mvc, firstProject, installationId).andExpect(status().isCreated());
            assertItems(mvc, firstProject, "issues", 7);
            mvc.perform(post(INSTALLATIONS + "/{id}/sync", installationId)).andExpect(status().isOk());
            assertItems(mvc, firstProject, "issues", 8);
            assertItems(mvc, secondProject, "issues", 9);

            service.installationChanged(12L, false);
            assertItems(mvc, firstProject, "issues", 10);
            assertItems(mvc, secondProject, "issues", 11);
            service.installationChanged(12L, true);
            assertNoItems(mvc, firstProject, "issues");
            assertNoItems(mvc, secondProject, "issues");
            assertThat(service.listProjectRepositories(admin, firstProject)).isEmpty();
            assertThat(service.listProjectRepositories(admin, secondProject)).isEmpty();
            server.verify();
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    private IsolatedMysql mysql() throws Exception {
        return new IsolatedMysql(UserMapper.class, ProjectMapper.class, ProjectMemberMapper.class,
            GitHubInstallationMapper.class, GitHubInstallationStateMapper.class, ProjectRepositoryMapper.class);
    }

    private Fixture fixture(IsolatedMysql db) {
        var session = db.transactionalSession(ProjectMapper.class, ProjectMemberMapper.class,
            GitHubInstallationMapper.class, GitHubInstallationStateMapper.class, ProjectRepositoryMapper.class);
        var access = new ProjectAccessService(session.getMapper(ProjectMapper.class), session.getMapper(ProjectMemberMapper.class));
        var app = mock(GitHubAppClient.class);
        when(app.installation(12L)).thenReturn(new GitHubAppClient.Installation(12L, "owner", "Organization", false));
        when(app.repositories(12L)).thenReturn(List.of(COMPILER));
        var properties = new GitHubAppProperties();
        properties.setSlug("qgents");
        var sandbox = new SandboxProperties();
        sandbox.setWorkspaceMetadataRoot(root.resolve("metadata").toString());
        var directories = new ProjectDirectoryService(root.toString(), root.toString());
        var sessions = new SandboxSessionManager(mock(SandboxService.class), directories,
            mock(CommandExecutionService.class), sandbox, mock(WorkspaceMapper.class));
        var cache = new GitHubItemCache();
        var target = new GitHubRepositoryService(session.getMapper(GitHubInstallationMapper.class),
            session.getMapper(GitHubInstallationStateMapper.class), session.getMapper(ProjectRepositoryMapper.class),
            access, app, properties, new TokenService("01234567890123456789012345678901", 15, 30, 30),
            directories, new WorkspaceOperationLock(sandbox), sessions, cache);
        var transactions = new TransactionInterceptor();
        transactions.setTransactionManager(db.transactions().getTransactionManager());
        transactions.setTransactionAttributeSource(new AnnotationTransactionAttributeSource());
        var proxy = new ProxyFactory(target);
        proxy.addAdvice(transactions);
        var service = (GitHubRepositoryService) proxy.getProxy();

        var builder = RestClient.builder().baseUrl(API);
        var server = MockRestServiceServer.bindTo(builder).build();
        var items = new GitHubItemService(service, access, cache, builder.build());
        var mvc = MockMvcBuilders.standaloneSetup(new GitHubRepositoryController(service, items, "https://web.example.test"))
            .setControllerAdvice(new GlobalExceptionHandler())
            .setCustomArgumentResolvers(new AuthenticationPrincipalArgumentResolver())
            .addFilters(new RequestIdFilter())
            .build();
        return new Fixture(app, service, mvc, server);
    }

    private String startInstallation(MockMvc mvc, Long actor) throws Exception {
        authenticate(actor);
        var started = mvc.perform(post(INSTALLATIONS)).andExpect(status().isOk())
            .andExpect(jsonPath("$.data.expiresAt").doesNotHaveJsonPath()).andReturn();
        String url = JSON.readTree(started.getResponse().getContentAsString()).at("/data/installationUrl").asText();
        SecurityContextHolder.clearContext();
        return UriComponentsBuilder.fromUriString(url).build().getQueryParams().getFirst("state");
    }

    private ResultActions callback(MockMvc mvc, long providerId, String state) throws Exception {
        return mvc.perform(get(INTEGRATIONS + "/callback").param("installation_id", Long.toString(providerId))
            .param("state", state));
    }

    private ResultActions importRequest(MockMvc mvc, Long projectId, Long installationId) throws Exception {
        return mvc.perform(post(REPOSITORIES, projectId).contentType(MediaType.APPLICATION_JSON)
            .content("""
                {"installationId":"%d","repositoryId":34}
                """.formatted(installationId)));
    }

    private void expectItems(MockRestServiceServer server, String kind, int number) {
        server.expect(requestTo(API + "/repos/owner/compiler/" + kind + "?state=open&per_page=100&page=1"))
            .andRespond(withSuccess("""
                [{"number":%d,"state":"open","title":"Test item"}]
                """.formatted(number), MediaType.APPLICATION_JSON));
    }

    private void assertItems(MockMvc mvc, Long projectId, String kind, int number) throws Exception {
        mvc.perform(get(ITEMS, projectId, kind)).andExpect(status().isOk())
            .andExpect(jsonPath("$.data[0].number").value(number));
    }

    private void assertNoItems(MockMvc mvc, Long projectId, String kind) throws Exception {
        mvc.perform(get(ITEMS, projectId, kind)).andExpect(status().isOk()).andExpect(jsonPath("$.data").isEmpty());
    }

    private void notImported(org.assertj.core.api.ThrowableAssert.ThrowingCallable lookup) {
        assertThatThrownBy(lookup).isInstanceOfSatisfying(ApiException.class,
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

    private record Fixture(GitHubAppClient app, GitHubRepositoryService service, MockMvc mvc,
                           MockRestServiceServer server) {}
}
