package qg.qgent.sandbox.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.ApplicationEventPublisher;
import qg.qgent.agent.service.AgentService;
import qg.qgent.attachment.storage.AvatarStorageService;
import qg.qgent.auth.service.TokenService;
import qg.qgent.common.web.ApiException;
import qg.qgent.github.client.GitHubAppClient;
import qg.qgent.github.config.GitHubAppProperties;
import qg.qgent.github.entity.ProjectRepositoryEntity;
import qg.qgent.github.mapper.GitHubInstallationMapper;
import qg.qgent.github.mapper.GitHubInstallationStateMapper;
import qg.qgent.github.mapper.ProjectRepositoryMapper;
import qg.qgent.github.service.GitHubItemCache;
import qg.qgent.github.service.GitHubRepositoryService;
import qg.qgent.notification.service.NotificationService;
import qg.qgent.project.entity.ProjectEntity;
import qg.qgent.project.mapper.ProjectMapper;
import qg.qgent.project.mapper.ProjectMemberMapper;
import qg.qgent.project.service.ProjectAccessService;
import qg.qgent.project.service.ProjectService;
import qg.qgent.project.service.ProjectDeletionService;
import qg.qgent.project.storage.ProjectDirectoryService;
import qg.qgent.realtime.service.EventService;
import qg.qgent.sandbox.config.SandboxProperties;
import qg.qgent.sandbox.dto.SandboxExecutionContext;
import qg.qgent.sandbox.execution.handler.CommandRunTool;
import qg.qgent.sandbox.execution.service.CommandExecutionService;
import qg.qgent.sandbox.filesystem.service.WorkspacePathResolver;
import qg.qgent.sandbox.metrics.SandboxMetrics;
import qg.qgent.sandbox.runtime.CommandExecutor;
import qg.qgent.sandbox.runtime.FakeContainerRuntime;
import qg.qgent.user.mapper.UserMapper;
import qg.qgent.workspace.entity.WorkspaceEntity;
import qg.qgent.workspace.mapper.WorkspaceMapper;
import qg.qgent.workspace.service.WorkspaceOperationLock;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class WarmSandboxFlowTest {
    @TempDir Path root;

    @Test
    void releaseStartsIdlePeriodAndNextRunReusesSandboxUntilItExpires() {
        var fixture = new Fixture(root);
        var first = fixture.sessions.acquire(1L, 10L, 11L);
        fixture.clock.advance(Duration.ofMinutes(45));
        fixture.sessions.release(11L, 1L);
        var allocation = fixture.sandboxes.findAllocation(first.sandboxId());
        assertThat(allocation.getExpiresAt()).isEqualTo(fixture.clock.instant().plus(Duration.ofMinutes(30)));

        fixture.clock.advance(Duration.ofMinutes(29));
        assertThat(fixture.sessions.acquire(2L, 10L, 11L).sandboxId()).isEqualTo(first.sandboxId());
        fixture.sessions.release(11L, 2L);
        fixture.clock.advance(Duration.ofMinutes(30));
        fixture.cleanup.cleanupExpiredSandboxes();
        assertThat(fixture.sandboxes.find(first.sandboxId())).isEmpty();
        assertThat(fixture.sessions.acquire(3L, 10L, 11L).sandboxId()).isNotEqualTo(first.sandboxId());
    }

    @Test
    void activeSandboxIgnoresIdleDeadlineAndMaximumLifetimeKeepsWorkspaceLease() {
        var fixture = new Fixture(root);
        var first = fixture.sessions.acquire(1L, 10L, 11L);
        fixture.clock.advance(Duration.ofMinutes(31));
        fixture.cleanup.cleanupExpiredSandboxes();
        assertThat(fixture.sandboxes.find(first.sandboxId())).isPresent();

        fixture.clock.advance(Duration.ofMinutes(209));
        fixture.cleanup.cleanupExpiredSandboxes();
        assertThat(fixture.sandboxes.find(first.sandboxId())).isEmpty();
        assertThat(fixture.sessions.holdsWriteLease(11L, 1L)).isTrue();
        assertThatThrownBy(() -> fixture.sessions.acquire(2L, 10L, 11L)).isInstanceOf(ApiException.class);
        assertThat(fixture.sessions.acquire(1L, 10L, 11L).sandboxId()).isNotEqualTo(first.sandboxId());
    }

    @Test
    void writeOnlyLeaseProtectsWarmSandboxAndRestartsIdleTimerAtRelease() {
        var fixture = new Fixture(root);
        var first = fixture.sessions.acquire(1L, 10L, 11L);
        fixture.sessions.release(11L, 1L);
        fixture.clock.advance(Duration.ofMinutes(29));
        fixture.sessions.acquireLease(2L, 10L, 11L);
        fixture.clock.advance(Duration.ofMinutes(31));
        fixture.cleanup.cleanupExpiredSandboxes();

        assertThat(fixture.sessions.acquire(2L, 10L, 11L).sandboxId()).isEqualTo(first.sandboxId());
        fixture.sessions.release(11L, 2L);
        assertThat(fixture.sandboxes.findAllocation(first.sandboxId()).getExpiresAt())
            .isEqualTo(fixture.clock.instant().plus(Duration.ofMinutes(30)));
    }

    @Test
    void aLateChildCannotSubmitACommandAfterTheSandboxIsHandedOff() {
        var fixture = new Fixture(root);
        fixture.sessions.acquire(1L, 10L, 11L);
        fixture.sessions.release(11L, 1L);
        var next = fixture.sessions.acquire(2L, 10L, 11L);

        SandboxExecutionContext.within(4L, () -> {
            SandboxExecutionContext.bindRootRun(1L);
            assertThatThrownBy(() -> fixture.sessions.withSession(11L, session -> session))
                .isInstanceOf(ApiException.class);
            return null;
        });
        assertThat(fixture.sessions.require(11L)).isEqualTo(next);
    }

    @Test
    void staleCleanupCandidateCannotDestroySandboxAcquiredByAnotherRun() throws Exception {
        var fixture = new Fixture(root);
        var first = fixture.sessions.acquire(1L, 10L, 11L);
        fixture.clock.advance(Duration.ofMinutes(31));
        var candidates = fixture.sandboxes.expiredSandboxIds();
        assertThat(candidates).containsExactly(first.sandboxId());
        fixture.sessions.release(11L, 1L);
        var acquiring = new CountDownLatch(1);
        var allowAcquire = new CountDownLatch(1);
        when(fixture.mapper.selectActiveById(11L)).thenAnswer(call -> {
            acquiring.countDown();
            assertThat(allowAcquire.await(5, TimeUnit.SECONDS)).isTrue();
            return fixture.workspace;
        });
        try (var executor = Executors.newFixedThreadPool(2)) {
            var newSession = executor.submit(() -> fixture.sessions.acquire(2L, 10L, 11L));
            try {
                assertThat(acquiring.await(5, TimeUnit.SECONDS)).isTrue();
                var reclaim = executor.submit(() -> fixture.sessions.reclaimExpired(candidates.getFirst()));
                assertThatThrownBy(() -> reclaim.get(100, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
                allowAcquire.countDown();
                assertThat(newSession.get(5, TimeUnit.SECONDS).sandboxId()).isEqualTo(first.sandboxId());
                assertThat(reclaim.get(5, TimeUnit.SECONDS)).isFalse();
            } finally {
                allowAcquire.countDown();
            }
        }
        assertThat(fixture.sessions.holdsSandbox(11L, 2L)).isTrue();
        assertThat(fixture.sandboxes.find(first.sandboxId())).isPresent();
    }

    @Test
    void archiveRejectsWriteLeaseAndEvictsWarmSandboxBeforeUpdatingProject() {
        var fixture = new Fixture(root);
        var session = fixture.sessions.acquire(1L, 10L, 11L);
        var projects = mock(ProjectMapper.class);
        var project = new ProjectEntity();
        project.setId(10L);
        project.setStatus("ACTIVE");
        when(projects.selectByIdForUpdate(10L)).thenReturn(project);
        when(projects.updateById(project)).thenAnswer(call -> {
            assertThat(fixture.sandboxes.find(session.sandboxId())).isEmpty();
            return 1;
        });
        var service = new ProjectService(projects, mock(ProjectMemberMapper.class), mock(UserMapper.class),
            mock(ProjectAccessService.class), mock(ApplicationEventPublisher.class), mock(NotificationService.class),
            mock(EventService.class), mock(AvatarStorageService.class), mock(AgentService.class),
            fixture.sessions, mock(ProjectDeletionService.class));

        assertThatThrownBy(() -> service.archive(4L, 10L)).isInstanceOfSatisfying(ApiException.class,
            failure -> assertThat(failure.status().value()).isEqualTo(409));
        assertThat(project.getStatus()).isEqualTo("ACTIVE");
        assertThat(fixture.sandboxes.find(session.sandboxId())).isPresent();

        fixture.sessions.release(11L, 1L);
        assertThat(service.archive(4L, 10L).status()).isEqualTo("ARCHIVED");
        assertThat(fixture.sandboxes.find(session.sandboxId())).isEmpty();
    }

    @Test
    void repositoryRemovalRejectsWriteLeaseThenEvictsWarmSandboxAndRemovesWorktree() throws Exception {
        var fixture = new Fixture(root);
        var session = fixture.sessions.acquire(1L, 10L, 11L);
        var repositories = mock(ProjectRepositoryMapper.class);
        var repository = new ProjectRepositoryEntity();
        repository.setId(5L);
        repository.setProjectId(10L);
        repository.setProviderRepositoryId(42L);
        when(repositories.selectOne(any())).thenReturn(repository);
        Path worktree = Files.createDirectories(root.resolve("10/workspaces/11/42"));
        Files.writeString(worktree.resolve("file.txt"), "workspace file");
        when(repositories.delete(any())).thenAnswer(call -> {
            assertThat(fixture.sandboxes.find(session.sandboxId())).isEmpty();
            assertThat(worktree).doesNotExist();
            return 1;
        });
        var service = new GitHubRepositoryService(mock(GitHubInstallationMapper.class),
            mock(GitHubInstallationStateMapper.class), repositories, mock(ProjectAccessService.class),
            mock(GitHubAppClient.class), new GitHubAppProperties(),
            new TokenService("01234567890123456789012345678901", 15, 30, 30),
            fixture.directories, fixture.locks, fixture.sessions, new GitHubItemCache());

        assertThatThrownBy(() -> service.removeRepository(4L, 10L, 5L)).isInstanceOfSatisfying(ApiException.class,
            failure -> assertThat(failure.status().value()).isEqualTo(409));
        assertThat(worktree).isDirectory();
        assertThat(fixture.sandboxes.find(session.sandboxId())).isPresent();

        fixture.sessions.release(11L, 1L);
        service.removeRepository(4L, 10L, 5L);
        assertThat(worktree).doesNotExist();
        assertThat(fixture.sandboxes.find(session.sandboxId())).isEmpty();
    }

    private static final class Fixture {
        private final MutableClock clock = new MutableClock();
        private final SandboxService sandboxes;
        private final SandboxSessionManager sessions;
        private final SandboxCleanupService cleanup;
        private final ProjectDirectoryService directories;
        private final WorkspaceOperationLock locks;
        private final WorkspaceMapper mapper = mock(WorkspaceMapper.class);
        private final WorkspaceEntity workspace = new WorkspaceEntity();

        private Fixture(Path root) {
            var properties = new SandboxProperties();
            properties.setWorkspaceMetadataRoot(root.resolve("metadata").toString());
            directories = new ProjectDirectoryService(root.toString(), root.toString());
            locks = new WorkspaceOperationLock(properties);
            workspace.setId(11L);
            workspace.setProjectId(10L);
            when(mapper.selectActiveById(11L)).thenReturn(workspace);
            when(mapper.selectList(any())).thenReturn(List.of(workspace));
            sandboxes = new SandboxService(
                new FakeContainerRuntime(), properties, clock, locks);
            var commands = new CommandExecutionService(sandboxes, new WorkspacePathResolver(directories),
                new CommandRunTool(mock(CommandExecutor.class)), properties, mock(ExecutorService.class),
                SandboxMetrics.noop());
            sessions = new SandboxSessionManager(sandboxes, directories, commands, properties, mapper);
            cleanup = new SandboxCleanupService(sandboxes, sessions, Runnable::run);
        }
    }

    private static final class MutableClock extends Clock {
        private volatile Instant now = Instant.parse("2026-08-12T00:00:00Z");

        private void advance(Duration duration) {
            now = now.plus(duration);
        }

        @Override public Instant instant() { return now; }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(now, zone); }
    }
}
