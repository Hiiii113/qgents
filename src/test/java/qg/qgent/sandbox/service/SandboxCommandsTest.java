package qg.qgent.sandbox.service;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import qg.qgent.project.storage.ProjectDirectoryService;
import qg.qgent.sandbox.config.SandboxProperties;
import qg.qgent.sandbox.dto.SandboxExecutionContext;
import qg.qgent.sandbox.execution.entity.ExecutionStatus;
import qg.qgent.sandbox.execution.entity.ToolExecutionEntity;
import qg.qgent.sandbox.execution.handler.CommandRunTool;
import qg.qgent.sandbox.execution.mapper.ToolExecutionLogMapper;
import qg.qgent.sandbox.execution.mapper.ToolExecutionMapper;
import qg.qgent.sandbox.execution.output.CommandOutput;
import qg.qgent.sandbox.execution.service.CommandExecutionService;
import qg.qgent.sandbox.filesystem.service.WorkspacePathResolver;
import qg.qgent.sandbox.runtime.CommandExecutionResult;
import qg.qgent.sandbox.runtime.CommandExecutor;
import qg.qgent.sandbox.runtime.SandboxAllocation;
import qg.qgent.support.TestIds;
import qg.qgent.workspace.entity.WorkspaceEntity;
import qg.qgent.workspace.mapper.WorkspaceMapper;
import qg.qgent.workspace.service.WorkSession;
import qg.qgent.workspace.tool.WorkspaceTools;

class SandboxCommandsTest {
    @TempDir Path root;
    private final ExecutorService workers = Executors.newSingleThreadExecutor();
    private final ExecutorService callers = Executors.newSingleThreadExecutor();
    private final CommandExecutor container = mock(CommandExecutor.class);
    private final Map<Long, ToolExecutionEntity> rows = new ConcurrentHashMap<>();
    private SandboxCommands commands;
    private CommandExecutionService executions;
    private WorkspaceTools tools;
    private Path workspace;

    @BeforeEach
    void setup() {
        var directories = new ProjectDirectoryService(root.toString(), root.toString());
        var paths = new WorkspacePathResolver(directories);
        workspace = paths.resolveLocal("2/workspaces/default");
        var properties = new SandboxProperties();
        Instant now = Instant.now();
        var allocation = new SandboxAllocation(UUID.randomUUID(), 1L, "2/workspaces/default", "test", "READY",
            "TEST", now, now, now.plusSeconds(600), now.plusSeconds(3600), Duration.ofSeconds(600), null);
        // 持久化与容器是外部边界；执行管理、会话、路径、文件输出与 Tool 均用真实实现。
        var sandboxes = mock(SandboxService.class);
        when(sandboxes.findAllocation(allocation.getId())).thenReturn(allocation);
        when(sandboxes.create(any(), eq(1L), eq("2/workspaces/default"), any())).thenReturn(allocation);
        executions = new CommandExecutionService(sandboxes, paths, new CommandRunTool(container),
            persistence(), mock(ToolExecutionLogMapper.class), new ObjectMapper().findAndRegisterModules(),
            properties, workers, Clock.systemUTC());
        var workspaceMapper = mock(WorkspaceMapper.class);
        var entity = new WorkspaceEntity();
        entity.setId(11L);
        entity.setProjectId(2L);
        entity.setIsDefault(true);
        when(workspaceMapper.selectById(11L)).thenReturn(entity);
        var sessions = new SandboxSessionManager(sandboxes, directories, executions, properties, workspaceMapper);
        commands = new SandboxCommands(sessions, executions);
        WorkSession context = new WorkSession() {
            public Long workspaceId() { return 11L; }
            public String directory() { return "."; }
            public Long ensure() { return ensure(11L); }
            public Long ensure(Long id) { return sessions.acquire(1L, 2L, id).workspaceId(); }
            public void select(Long id) { throw new UnsupportedOperationException(); }
        };
        context.ensure();
        tools = new WorkspaceTools(1L, 2L, null, null, commands, context);
    }

    @AfterEach
    void closeWorkersBeforeTempDirectoryCleanup() throws Exception {
        callers.shutdownNow();
        workers.shutdownNow();
        assertThat(callers.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        assertThat(workers.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
    }

    @Test
    void toolWaitsForRealWorkerCompletionAndReturnsActualStreams() throws Exception {
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(container.execute(any(), anyString(), anyList(), any(), anyMap(), any())).thenAnswer(call -> {
            started.countDown();
            release.await();
            return output(call.getArgument(5), "done", "warning", 0);
        });
        var result = callers.submit(() -> tools.runCommand(List.of("test"), null, null));
        try {
            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(result.isDone()).isFalse();
            release.countDown();
            assertThat(result.get(5, TimeUnit.SECONDS)).containsEntry("exitCode", 0)
                .containsEntry("running", false).containsEntry("status", "SUCCEEDED")
                .containsEntry("stdout", Map.of("text", "done", "truncated", false))
                .containsEntry("stderr", Map.of("text", "warning", "truncated", false));
        } finally { release.countDown(); }
    }

    @Test
    void nonzeroProcessExitIsNotInfrastructureFailure() throws Exception {
        when(container.execute(any(), anyString(), anyList(), any(), anyMap(), any()))
            .thenAnswer(call -> output(call.getArgument(5), "", "test failed", 5));
        var result = SandboxExecutionContext.within(99L, "call-nonzero",
            () -> tools.runCommand(List.of("test"), null, null));
        assertThat(result).containsEntry("ok", true)
            .containsEntry("exitCode", 5).containsEntry("status", "SUCCEEDED").containsEntry("running", false);
        assertThat(rows.values()).singleElement().satisfies(row -> {
            assertThat(row.getAgentRunId()).isEqualTo(99L);
            assertThat(row.getToolCallId()).isEqualTo("call-nonzero");
            assertThat(row.getExitCode()).isEqualTo(5);
        });
    }

    @Test
    void timeoutKeepsRealPartialOutputAndReturnsTerminalFailure() throws Exception {
        when(container.execute(any(), anyString(), anyList(), any(), anyMap(), any())).thenAnswer(call -> {
            output(call.getArgument(5), "partial stdout", "partial stderr", 0);
            Duration timeout = call.getArgument(3);
            new CountDownLatch(1).await(timeout.toMillis(), TimeUnit.MILLISECONDS);
            throw new InterruptedException("container timeout");
        });
        assertThat(tools.runCommand(List.of("slow"), null, 1)).containsEntry("ok", false)
            .containsEntry("status", "TIMED_OUT").containsEntry("exitCode", -1).containsEntry("running", false)
            .containsEntry("stdout", Map.of("text", "partial stdout", "truncated", false))
            .containsEntry("stderr", Map.of("text", "partial stderr", "truncated", false));
    }

    @Test
    void realLongOutputIsTruncatedToBoundedTailForBothStreams() throws Exception {
        String stdout = "begin" + "x".repeat(40000) + "END";
        String stderr = "begin" + "e".repeat(30000) + "ERR";
        when(container.execute(any(), anyString(), anyList(), any(), anyMap(), any()))
            .thenAnswer(call -> output(call.getArgument(5), stdout, stderr, 0));
        var result = tools.runCommand(List.of("verbose"), null, null);
        assertThat(result).containsEntry("stdout", Map.of("text", stdout.substring(stdout.length() - 16000), "truncated", true))
            .containsEntry("stderr", Map.of("text", stderr.substring(stderr.length() - 16000), "truncated", true));
    }

    @Test
    void agentCancellationStopsRealWorkerAndWakesSynchronousToolWithPartialOutput() throws Exception {
        var started = new CountDownLatch(1);
        var stopped = new CountDownLatch(1);
        when(container.execute(any(), anyString(), anyList(), any(), anyMap(), any())).thenAnswer(call -> {
            output(call.getArgument(5), "before cancellation", "", 0);
            started.countDown();
            try { new CountDownLatch(1).await(); }
            finally { stopped.countDown(); }
            throw new AssertionError("cancelled process resumed");
        });
        var result = callers.submit(() -> SandboxExecutionContext.within(1L,
            () -> tools.runCommand(List.of("slow"), null, null)));
        assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
        executions.stopAndAwaitByAgentRun(1L);
        assertThat(stopped.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(result.get(5, TimeUnit.SECONDS)).containsEntry("status", "CANCELLED")
            .containsEntry("running", false).containsEntry("exitCode", -1)
            .containsEntry("stdout", Map.of("text", "before cancellation", "truncated", false));
    }

    @Test
    void waitOverrunReallyCancelsProcessInsteadOfReturningBackgroundHandle() throws Exception {
        var stopped = new CountDownLatch(1);
        when(container.execute(any(), anyString(), anyList(), any(), anyMap(), any())).thenAnswer(call -> {
            output(call.getArgument(5), "before overrun", "", 0);
            try { new CountDownLatch(1).await(); }
            finally { stopped.countDown(); }
            throw new AssertionError("cancelled process resumed");
        });
        var result = callers.submit(() -> tools.runCommand(List.of("ignores-container-timeout"), null, 1));
        assertThat(result.get(9, TimeUnit.SECONDS)).containsEntry("status", "CANCELLED")
            .containsEntry("exitCode", -1).containsEntry("running", false);
        assertThat(stopped.await(5, TimeUnit.SECONDS)).isTrue();
    }

    @Test
    void interruptedCallerCancelsRealProcessBeforePropagatingFailure() throws Exception {
        var started = new CountDownLatch(1);
        var stopped = new CountDownLatch(1);
        var failure = new AtomicReference<Throwable>();
        when(container.execute(any(), anyString(), anyList(), any(), anyMap(), any())).thenAnswer(call -> {
            started.countDown();
            try { new CountDownLatch(1).await(); }
            finally { stopped.countDown(); }
            throw new AssertionError("cancelled process resumed");
        });
        Thread caller = Thread.ofPlatform().start(() -> {
            try { tools.runCommand(List.of("slow"), null, null); }
            catch (Throwable exception) { failure.set(exception); }
        });
        try {
            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
            caller.interrupt();
            assertThat(caller.join(Duration.ofSeconds(5))).isTrue();
            assertThat(failure.get()).isInstanceOf(IllegalStateException.class).hasMessageContaining("中断");
            assertThat(stopped.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(rows.values()).allSatisfy(row -> assertThat(row.getStatus()).isEqualTo(ExecutionStatus.CANCELLED));
        } finally { caller.interrupt(); caller.join(); }
    }

    @Test
    void toolNormalizesRootRelativeDirectoryAndEnforcesTimeoutAtContainerBoundary() throws Exception {
        Files.createDirectories(workspace.resolve("repo"));
        when(container.execute(any(), anyString(), anyList(), any(), anyMap(), any()))
            .thenAnswer(call -> output(call.getArgument(5), call.getArgument(1) + ":" + call.<Duration>getArgument(3).toSeconds(), "", 0));
        assertThat(tools.runCommand(List.of("pwd"), "src/../repo", null))
            .containsEntry("stdout", Map.of("text", "/workspace/repo:120", "truncated", false));
        assertThat(tools.runCommand(List.of("pwd"), null, 600))
            .containsEntry("stdout", Map.of("text", "/workspace:600", "truncated", false));
        int count = rows.size();
        for (int timeout : new int[]{0, 601})
            assertThatThrownBy(() -> tools.runCommand(List.of("pwd"), null, timeout)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> tools.runCommand(List.of("pwd"), "../outside", null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> tools.runCommand(List.of(), null, null)).isInstanceOf(IllegalArgumentException.class);
        assertThat(rows).hasSize(count);
    }

    @Test
    void authenticatedRunPreservesDirectoryAndEnvironmentAndGitUsesRoot() throws Exception {
        Files.createDirectories(workspace.resolve("backend"));
        when(container.execute(any(), anyString(), anyList(), any(), anyMap())).thenAnswer(call -> {
            assertThat(call.getArgument(3, Duration.class)).isEqualTo(Duration.ofSeconds(600));
            assertThat(call.getArgument(4, Map.class)).containsEntry("AUTH", "credential-value");
            return new CommandExecutionResult(0, List.of(call.getArgument(1, String.class)), List.of());
        });
        assertThat(commands.run(11L, "backend", List.of("git", "push"), Map.of("AUTH", "credential-value")))
            .containsEntry("stdout", Map.of("text", "/workspace/backend", "truncated", false));
        assertThat(commands.git(11L, List.of("git", "fetch"), Map.of("AUTH", "credential-value")).stdout()).isEqualTo("/workspace");
    }

    @Test
    void emptyServiceCommandDoesNotReachContainerOrPersistence() {
        assertThatThrownBy(() -> commands.run(11L, ".", List.of(), 120)).isInstanceOf(IllegalArgumentException.class);
        assertThat(rows).isEmpty();
        verifyNoInteractions(container);
    }

    private CommandExecutionResult output(Path directory, String stdout, String stderr, int code) throws Exception {
        try (var out = new CommandOutput.LimitedOutputStream(16000, directory.resolve("stdout"));
             var err = new CommandOutput.LimitedOutputStream(16000, directory.resolve("stderr"))) {
            out.write(stdout.getBytes(StandardCharsets.UTF_8));
            err.write(stderr.getBytes(StandardCharsets.UTF_8));
            return new CommandExecutionResult(code, out.lines(), err.lines());
        }
    }

    private ToolExecutionMapper persistence() {
        var mapper = mock(ToolExecutionMapper.class);
        when(mapper.insert(any(ToolExecutionEntity.class))).thenAnswer(call -> {
            ToolExecutionEntity row = call.getArgument(0);
            row.setId(TestIds.next());
            rows.put(row.getId(), row);
            return 1;
        });
        when(mapper.selectById(any())).thenAnswer(call -> rows.get(call.getArgument(0)));
        when(mapper.markRunning(any(), anyString(), any())).thenAnswer(call -> {
            ToolExecutionEntity row = rows.get(call.getArgument(0));
            synchronized (row) {
                if (row.getStatus() != ExecutionStatus.QUEUED) return 0;
                row.setStatus(ExecutionStatus.RUNNING);
                return 1;
            }
        });
        when(mapper.markCancelled(any(), anyString(), any())).thenAnswer(call -> {
            ToolExecutionEntity row = rows.get(call.getArgument(0));
            synchronized (row) {
                if (row.getStatus().terminal()) return 0;
                row.setStatus(ExecutionStatus.CANCELLED);
                return 1;
            }
        });
        when(mapper.finishIfRunning(any(), anyString(), any(), any(), any(), any(), any(), any())).thenAnswer(call -> {
            ToolExecutionEntity row = rows.get(call.getArgument(0));
            synchronized (row) {
                if (row.getStatus() != ExecutionStatus.RUNNING) return 0;
                row.setStatus(call.getArgument(2));
                row.setExitCode(call.getArgument(3));
                row.setResultJson(call.getArgument(4));
                row.setFailureCode(call.getArgument(5));
                row.setFailureReason(call.getArgument(6));
                return 1;
            }
        });
        return mapper;
    }
}
