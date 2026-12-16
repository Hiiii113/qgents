package qg.qgent.github.service;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import qg.qgent.common.web.ApiException;
import qg.qgent.project.storage.ProjectDirectoryService;
import qg.qgent.workspace.service.WorkspaceOperationLock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import qg.qgent.auth.service.TokenService;
import qg.qgent.github.client.GitHubAppClient;
import qg.qgent.github.config.GitHubAppProperties;
import qg.qgent.github.entity.*;
import qg.qgent.github.mapper.*;
import qg.qgent.project.entity.ProjectEntity;
import qg.qgent.project.mapper.ProjectMapper;
import qg.qgent.project.service.ProjectAccessService;
import qg.qgent.support.TestIds;

class GitHubRepositoryServiceTest {
    private final Long actor = TestIds.next();
    private final Long team = TestIds.next();
    private final Long project = TestIds.next();
    private final GitHubInstallationMapper installations = mock(GitHubInstallationMapper.class);
    private final GitHubInstallationStateMapper states = mock(GitHubInstallationStateMapper.class);
    private final ProjectRepositoryMapper repositories = mock(ProjectRepositoryMapper.class);
    private final ProjectMapper projects = mock(ProjectMapper.class);
    private final ProjectAccessService access = mock(ProjectAccessService.class);
    private final GitHubAppClient app = mock(GitHubAppClient.class);
    private final GitHubAppProperties properties = new GitHubAppProperties();
    private final TokenService tokens =
            new TokenService("01234567890123456789012345678901", 15, 30, 30);
    private final BareRepositoryPreparer bareRepositories = mock(BareRepositoryPreparer.class);
    @TempDir Path root;
    private ProjectDirectoryService directories;
    private GitHubRepositoryService service;

    @BeforeEach
    void setup() {
        directories = new ProjectDirectoryService(root.toString(), root.toString());
        var sandboxProperties = new qg.qgent.sandbox.config.SandboxProperties();
        sandboxProperties.setWorkspaceMetadataRoot(root.resolve("metadata").toString());
        service = new GitHubRepositoryService(installations, states, repositories, projects, access, app,
            properties, tokens, directories, new WorkspaceOperationLock(sandboxProperties),
            bareRepositories);
        when(access.isCanonicalTeamOwner(team, actor)).thenReturn(true);
        var entity = new ProjectEntity();
        entity.setId(project);
        entity.setTeamId(team);
        when(projects.selectById(project)).thenReturn(entity);
        properties.setSlug("qgents");
    }

    @Test
    void installationStartsWithExpiringOpaqueStateAndRequiresOwner() {
        var result = service.createInstallationUrl(actor, team, "MOBILE");
        assertThat(result.installationUrl())
                .startsWith("https://github.com/apps/qgents/installations/new?")
                .contains("state=")
                .doesNotContain("redirect_uri");
        var state = org.mockito.ArgumentCaptor.forClass(GitHubInstallationStateEntity.class);
        verify(states).insert(state.capture());
        assertThat(state.getValue().getStateHash()).hasSize(32);
        assertThat(state.getValue().getActorId()).isEqualTo(actor);
        assertThat(state.getValue().getClient()).isEqualTo("MOBILE");
        assertThat(result.expiresAt()).isAfter(LocalDateTime.now(ZoneOffset.UTC));
        when(access.isCanonicalTeamOwner(team, actor)).thenReturn(false);
        assertThatThrownBy(() -> service.createInstallationUrl(actor, team, "WEB"))
                .hasMessage("需要团队所有者权限");
    }

    @Test
    void callbackConsumesStateAndRepeatedCallbackDoesNotRelink() {
        var state = state();
        when(states.selectOne(any())).thenReturn(state);
        when(app.installation(12L))
                .thenReturn(new GitHubAppClient.Installation(12L, "owner", "Organization", false));
        var result = service.callback(12L, "state", null);
        assertThat(result.teamId()).isEqualTo(team);
        assertThat(result.client()).isEqualTo("MOBILE");
        assertThat(state.getUsedAt()).isNotNull();
        verify(installations).insert(any(GitHubInstallationEntity.class));
        assertThatThrownBy(() -> service.callback(12L, "state", null))
                .hasMessageContaining("已使用或过期");
        verify(app).installation(12L);
    }

    @Test
    void expiredStateAndCrossTeamInstallationAreRejected() {
        var state = state();
        state.setExpiresAt(LocalDateTime.now(ZoneOffset.UTC).minusMinutes(1));
        when(states.selectOne(any())).thenReturn(state);
        assertThatThrownBy(() -> service.callback(12L, "state", null)).hasMessageContaining("过期");
        verifyNoInteractions(app);
        state.setExpiresAt(LocalDateTime.now(ZoneOffset.UTC).plusMinutes(10));
        var connected = installation();
        connected.setTeamId(TestIds.next());
        when(installations.selectOne(any())).thenReturn(connected);
        assertThatThrownBy(() -> service.callback(12L, "state", null)).hasMessage("此安装已连接其他团队");
        verifyNoInteractions(app);
    }

    @Test
    void importingRepositoryStoresMetadataAndRepeatedImportReturnsSameRecord() {
        var installation = installation();
        when(installations.selectById(installation.getId())).thenReturn(installation);
        when(app.repositories(12L)).thenReturn(List.of(remote()));
        when(app.installationToken(12L, 34L)).thenReturn("token");
        var imported = service.importRepository(actor, project, installation.getId(), 34L);
        assertThat(imported.getFullName()).isEqualTo("owner/repo");
        assertThat(imported.getDefaultBranch()).isEqualTo("main");
        assertThat(imported.getProjectId()).isEqualTo(project);
        when(repositories.selectOne(any())).thenReturn(imported);
        assertThat(service.importRepository(actor, project, installation.getId(), 34L))
                .isSameAs(imported);
        verify(repositories).insert(any(ProjectRepositoryEntity.class));
        verify(access, times(2)).requireProjectAdmin(project, actor);
    }

    @Test
    void importingRepositoryCleansStaleDataAndDoesNotRecordWhenBareFetchFails() throws Exception {
        var installation = installation();
        when(installations.selectById(installation.getId())).thenReturn(installation);
        when(app.repositories(12L)).thenReturn(List.of(remote()));
        when(app.installationToken(12L, 34L)).thenReturn("token");
        Path staleBare = directories.repositoryGit(project, 34L);
        Files.createDirectories(staleBare);
        Files.writeString(staleBare.resolve("stale"), "old");
        doThrow(new ApiException(
                HttpStatus.GATEWAY_TIMEOUT,
                "REPOSITORY_IMPORT_TIMED_OUT", "仓库代码拉取超时，请稍后重试"))
            .when(bareRepositories)
            .prepare(eq(project), eq(34L), any(), any(), any());
        assertThatThrownBy(
                () -> service.importRepository(actor, project, installation.getId(), 34L))
            .isInstanceOfSatisfying(
                ApiException.class,
                error -> assertThat(error.code()).isEqualTo("REPOSITORY_IMPORT_TIMED_OUT"));
        assertThat(staleBare).doesNotExist();
        verify(repositories, never()).insert(any(ProjectRepositoryEntity.class));
    }

    @Test
    void importingRepositoryCleansPreparedBareWhenRecordInsertFails() throws Exception {
        var installation = installation();
        when(installations.selectById(installation.getId())).thenReturn(installation);
        when(app.repositories(12L)).thenReturn(List.of(remote()));
        when(app.installationToken(12L, 34L)).thenReturn("token");
        doAnswer(invocation -> {
                Files.createDirectories(directories.repositoryGit(project, 34L));
                return null;
            })
            .when(bareRepositories)
            .prepare(eq(project), eq(34L), any(), any(), any());
        when(repositories.insert(any(ProjectRepositoryEntity.class)))
            .thenThrow(new DataIntegrityViolationException("insert failed"));
        assertThatThrownBy(
                () -> service.importRepository(actor, project, installation.getId(), 34L))
            .isInstanceOf(DataIntegrityViolationException.class);
        assertThat(directories.repositoryGit(project, 34L)).doesNotExist();
    }

    @Test
    void importingRejectsCrossTeamAndUnauthorisedRepositories() {
        var installation = installation();
        installation.setTeamId(TestIds.next());
        when(installations.selectById(installation.getId())).thenReturn(installation);
        assertThatThrownBy(
                        () -> service.importRepository(actor, project, installation.getId(), 34L))
                .hasMessageContaining("不属于团队");
        verifyNoInteractions(app);
        installation.setTeamId(team);
        when(app.repositories(12L)).thenReturn(List.of());
        assertThatThrownBy(
                        () -> service.importRepository(actor, project, installation.getId(), 34L))
                .hasMessageContaining("授权范围");
        verify(repositories, never()).insert(any(ProjectRepositoryEntity.class));
    }

    @Test
    void agentGetsFreshRepositoryScopedTokensAndCannotUseUnimportedRepository() {
        var installation = installation();
        var imported = new ProjectRepositoryEntity();
        imported.setInstallationId(installation.getId());
        imported.setProviderRepositoryId(34L);
        when(repositories.selectOne(any())).thenReturn(imported);
        when(installations.selectById(installation.getId())).thenReturn(installation);
        when(app.installationToken(12L, 34L)).thenReturn("first", "renewed");
        var first = service.repositoryToken(actor, project, "owner/repo");
        assertThat(first.token()).isEqualTo("first");
        assertThat(first.providerRepositoryId()).isEqualTo(34L);
        assertThat(service.repositoryToken(actor, project, "owner/repo").token())
                .isEqualTo("renewed");
        when(repositories.selectOne(any())).thenReturn(null);
        assertThatThrownBy(() -> service.repositoryToken(actor, project, "owner/other"))
                .hasMessageContaining("先将目标仓库导入");
        verify(app, times(2)).installationToken(12L, 34L);
    }

    @Test
    void syncingUpdatesRenamedRepositoryAndRemovesRevokedImport() {
        var installation = installation();
        when(installations.selectById(installation.getId())).thenReturn(installation);
        when(app.installation(12L))
                .thenReturn(new GitHubAppClient.Installation(12L, "owner", "Organization", false));
        when(app.repositories(12L)).thenReturn(List.of(remote()));
        var keep = new ProjectRepositoryEntity();
        keep.setId(TestIds.next());
        keep.setProviderRepositoryId(34L);
        keep.setFullName("owner/old-name");
        var revoked = new ProjectRepositoryEntity();
        revoked.setId(TestIds.next());
        revoked.setProviderRepositoryId(35L);
        when(repositories.selectList(any())).thenReturn(List.of(keep, revoked));
        service.sync(actor, team, installation.getId());
        assertThat(keep.getFullName()).isEqualTo("owner/repo");
        verify(repositories).updateById(keep);
        verify(repositories).deleteById(revoked.getId());
    }

    @Test
    void projectRepositoryListRequiresMembership() {
        when(repositories.selectList(any())).thenReturn(List.of());

        service.listProjectRepositories(actor, project);

        verify(access).requireProjectMember(project, actor);
    }

    @Test
    void projectCatalogListsImportsByProviderIdAndKeepsConnectionStatus() {
        var installation = installation();
        when(installations.selectList(any())).thenReturn(List.of(installation));
        var second = new ProjectRepositoryEntity();
        second.setProviderRepositoryId(35L);
        second.setFullName("owner/second");
        var first = new ProjectRepositoryEntity();
        first.setProviderRepositoryId(34L);
        first.setFullName("owner/first");
        first.setDefaultBranch("main");
        first.setPrivateRepository(true);
        when(repositories.selectList(any())).thenReturn(List.of(second, first));

        var catalog = service.catalog(actor, project);

        assertThat(catalog.connectionStatus()).isEqualTo("ACTIVE");
        assertThat(catalog.items())
                .extracting(GitHubRepositoryService.CatalogRepository::providerRepositoryId)
                .containsExactly(34L, 35L);
        assertThat(catalog.items()).allMatch(GitHubRepositoryService.CatalogRepository::imported);
        verify(access).requireProjectMember(project, actor);
        verify(access, never()).requireTeamMember(any(), any());
        verifyNoInteractions(app);
    }

    @Test
    void catalogNeverExposesUnimportedTeamRepositoriesEvenWhenAppHasAccess() {
        when(installations.selectList(any())).thenReturn(List.of(installation()));
        when(repositories.selectList(any())).thenReturn(List.of());
        when(app.repositories(12L)).thenReturn(List.of(remote()));
        assertThat(service.catalog(actor, project).items()).isEmpty();
        verify(app, never()).repositories(anyLong());
    }

    @Test
    void catalogRetainsSuspensionAndConnectionStatusWithoutRemoteReads() {
        var suspended = installation();
        suspended.setSuspended(true);
        when(installations.selectList(any())).thenReturn(List.of(suspended));
        assertThat(service.catalog(actor, project).connectionStatus()).isEqualTo("ALL_SUSPENDED");
        when(installations.selectList(any())).thenReturn(List.of(suspended, installation()));
        assertThat(service.catalog(actor, project).connectionStatus()).isEqualTo("PARTIALLY_SUSPENDED");
        when(installations.selectList(any())).thenReturn(List.of());
        assertThat(service.catalog(actor, project).connectionStatus()).isEqualTo("NOT_CONNECTED");
        verifyNoInteractions(app);
    }

    @Test
    void removingImportDeletesAllWorktreesPreparationRecordsAndSharedHistory() throws Exception {
        var repository = new ProjectRepositoryEntity();
        repository.setProviderRepositoryId(34L);
        when(repositories.selectOne(any())).thenReturn(repository);
        for (String workspace : List.of("default", "71")) {
            Path worktree = directories.worktree(project, workspace, 34L);
            Files.createDirectories(worktree.resolve("src"));
            Files.writeString(worktree.resolve("src/secret.java"), "old code");
            Path state = directories.repositoryState(project, workspace, 34L);
            Files.createDirectories(state.getParent());
            Files.writeString(state, "prepared");
        }
        Path bare = directories.repositoryGit(project, 34L);
        Files.createDirectories(bare.resolve("objects"));
        Files.writeString(bare.resolve("objects/history"), "history");
        Path unrelated = directories.worktree(project, "default", 35L);
        Files.createDirectories(unrelated);
        Files.writeString(unrelated.resolve("keep"), "keep");
        Path otherProject = directories.worktree(999L, "default", 34L);
        Files.createDirectories(otherProject);
        Files.writeString(otherProject.resolve("keep"), "keep");

        service.removeRepository(actor, project, 5L);

        for (String workspace : List.of("default", "71")) {
            assertThat(directories.worktree(project, workspace, 34L)).doesNotExist();
            assertThat(directories.repositoryState(project, workspace, 34L)).doesNotExist();
        }
        assertThat(bare).doesNotExist();
        assertThat(unrelated.resolve("keep")).hasContent("keep");
        assertThat(otherProject.resolve("keep")).hasContent("keep");
        verify(repositories).delete(any());
    }

    @Test
    void removingImportToleratesMissingLocalFilesAndRequiresAdmin() {
        var repository = new ProjectRepositoryEntity();
        repository.setProviderRepositoryId(34L);
        when(repositories.selectOne(any())).thenReturn(repository);
        service.removeRepository(actor, project, 5L);
        service.removeRepository(actor, project, 5L);
        verify(repositories, times(2)).delete(any());
        doThrow(new IllegalArgumentException("需要管理员")).when(access).requireProjectAdmin(project, actor);
        assertThatThrownBy(() -> service.removeRepository(actor, project, 5L)).hasMessageContaining("管理员");
    }

    @Test
    void missingImportDoesNotDeleteOtherRepositoriesOrCreateProjectFiles() {
        service.removeRepository(actor, project, 5L);
        verify(repositories, never()).delete(any());
        assertThat(root.resolve(project.toString())).doesNotExist();
    }

    @Test
    void failedLocalCleanupDoesNotReportUnboundRepository() throws Exception {
        var repository = new ProjectRepositoryEntity();
        repository.setProviderRepositoryId(34L);
        when(repositories.selectOne(any())).thenReturn(repository);
        Path projectRoot = directories.projectRoot(project);
        Files.writeString(projectRoot.resolve("workspaces"), "not a directory");
        assertThatThrownBy(() -> service.removeRepository(actor, project, 5L))
            .isInstanceOf(java.io.UncheckedIOException.class);
        verify(repositories, never()).delete(any());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {
        ".", "workspaces", "workspaces/default", "workspaces/default/34", ".git", ".git/qgents", ".git/qgents/workspaces",
        ".git/qgents/workspaces/default", ".git/34.git"
    })
    void linkedCleanupDirectoriesFailWithoutDeletingOtherProjectFiles(String relative) throws Exception {
        var repository = new ProjectRepositoryEntity();
        repository.setProviderRepositoryId(34L);
        when(repositories.selectOne(any())).thenReturn(repository);
        Path projectRoot = directories.projectRoot(project);
        Path outside = directories.projectRoot(999L);
        for (String sentinel : List.of("34.json", "34.git/HEAD", "default/34.json", "default/34/secret", "keep")) {
            Path path = outside.resolve(sentinel);
            Files.createDirectories(path.getParent());
            Files.writeString(path, "other project");
        }
        Path link = relative.equals(".") ? projectRoot : projectRoot.resolve(relative);
        if (relative.equals(".")) Files.delete(projectRoot);
        Files.createDirectories(link.getParent());
        createDirectoryLink(link, outside);
        try {
            assertThatThrownBy(() -> service.removeRepository(actor, project, 5L))
                .isInstanceOf(java.io.UncheckedIOException.class);
            for (String sentinel : List.of("34.json", "34.git/HEAD", "default/34.json", "default/34/secret", "keep")) {
                assertThat(outside.resolve(sentinel)).hasContent("other project");
            }
            verify(repositories, never()).delete(any());
        } finally {
            Files.delete(link);
        }
    }

    private void createDirectoryLink(Path link, Path target) throws Exception {
        if (System.getProperty("os.name").startsWith("Windows")) {
            // NTFS junction 与符号链接有相同的目录重定向风险，不需要提升权限。
            Process process = new ProcessBuilder("cmd", "/c", "mklink", "/J", link.toString(), target.toString())
                .redirectErrorStream(true).start();
            String output;
            try (var input = process.getInputStream()) {
                output = new String(input.readAllBytes());
            }
            assertThat(process.waitFor()).as(output).isZero();
        } else {
            Files.createSymbolicLink(link, target);
        }
    }

    @Test
    void cleanupToleratesStorageRootThatHasNeverBeenCreated() {
        var unused = root.resolve("not-created");
        var empty = new ProjectDirectoryService(unused.toString(), unused.toString());
        empty.deleteRepository(project, 34L);
        assertThat(unused).doesNotExist();
    }

    @Test
    void delayedUnbindCannotDeleteReimportedRepositoryData() throws Exception {
        var original = new ProjectRepositoryEntity();
        original.setId(5L);
        original.setProviderRepositoryId(34L);
        var present = new java.util.concurrent.atomic.AtomicBoolean(true);
        var staleRead = new java.util.concurrent.CountDownLatch(1);
        var resume = new java.util.concurrent.CountDownLatch(1);
        var first = new java.util.concurrent.atomic.AtomicBoolean(true);
        when(repositories.selectOne(any())).thenAnswer(invocation -> {
            if (first.compareAndSet(true, false)) {
                staleRead.countDown();
                assertThat(resume.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
                return original;
            }
            return present.get() ? original : null;
        });
        when(repositories.delete(any())).thenAnswer(invocation -> {
            present.set(false);
            return 1;
        });
        try (var threads = java.util.concurrent.Executors.newSingleThreadExecutor()) {
            var delayed = threads.submit(() -> service.removeRepository(actor, project, 5L));
            try {
                assertThat(staleRead.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
                service.removeRepository(actor, project, 5L);
                var installation = installation();
                when(installations.selectById(installation.getId())).thenReturn(installation);
                when(app.repositories(12L)).thenReturn(List.of(remote()));
                var imported = service.importRepository(actor, project, installation.getId(), 34L);
                assertThat(imported).isNotSameAs(original);
                assertThat(imported.getProviderRepositoryId()).isEqualTo(34L);
                Path worktree = directories.worktree(project, "default", 34L);
                Files.createDirectories(worktree);
                Files.writeString(worktree.resolve("uncommitted"), "new import edits");
                Path state = directories.repositoryState(project, "default", 34L);
                Files.createDirectories(state.getParent());
                Files.writeString(state, "new binding");
                Path bare = directories.repositoryGit(project, 34L);
                Files.createDirectories(bare);
                Files.writeString(bare.resolve("HEAD"), "new history");
                resume.countDown();
                delayed.get(5, java.util.concurrent.TimeUnit.SECONDS);
                assertThat(worktree.resolve("uncommitted")).hasContent("new import edits");
                assertThat(state).hasContent("new binding");
                assertThat(bare.resolve("HEAD")).hasContent("new history");
                verify(repositories, times(1)).delete(any());
            } finally {
                resume.countDown();
            }
        }
    }

    @Test
    void tokenErrorsUseStableCodes() {
        when(repositories.selectOne(any())).thenReturn(null);
        assertThatThrownBy(() -> service.repositoryToken(actor, project, "owner/repo"))
                .isInstanceOfSatisfying(
                        qg.qgent.common.web.ApiException.class,
                        error -> assertThat(error.code()).isEqualTo("REPOSITORY_NOT_IMPORTED"));
        var installation = installation();
        installation.setSuspended(true);
        var imported = new ProjectRepositoryEntity();
        imported.setInstallationId(installation.getId());
        when(repositories.selectOne(any())).thenReturn(imported);
        when(installations.selectById(installation.getId())).thenReturn(installation);
        assertThatThrownBy(() -> service.repositoryToken(actor, project, "owner/repo"))
                .isInstanceOfSatisfying(
                        qg.qgent.common.web.ApiException.class,
                        error -> assertThat(error.code()).isEqualTo("INSTALLATION_SUSPENDED"));
        verify(app, never()).installationToken(any(Long.class), any());
    }

    private GitHubInstallationEntity installation() {
        var result = new GitHubInstallationEntity();
        result.setId(TestIds.next());
        result.setTeamId(team);
        result.setProviderInstallationId(12L);
        result.setSuspended(false);
        return result;
    }

    private GitHubInstallationStateEntity state() {
        var state = new GitHubInstallationStateEntity();
        state.setId(TestIds.next());
        state.setActorId(actor);
        state.setTeamId(team);
        state.setClient("MOBILE");
        state.setExpiresAt(LocalDateTime.now(ZoneOffset.UTC).plusMinutes(10));
        return state;
    }

    private GitHubAppClient.Repository remote() {
        return new GitHubAppClient.Repository(
                34L, "owner/repo", "main", "https://github.com/owner/repo", true);
    }
}
