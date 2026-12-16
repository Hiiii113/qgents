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
import qg.qgent.harness.tool.ToolOutput;
import qg.qgent.harness.tool.ToolRegistry;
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
        String script = "printf '%s\\n' \"quoted value\" 'single quoted' | cat";
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(container.execute(any(), anyString(), anyList(), any(), anyMap(), any())).thenAnswer(call -> {
            assertThat(call.<List<String>>getArgument(2)).containsExactly("bash", "-c", script);
            started.countDown();
            release.await();
            return output(call.getArgument(5), "done", "warning", 0);
        });
        var result = callers.submit(() -> tools.runCommand(script, null, null));
        try {
            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(result.isDone()).isFalse();
            release.countDown();
            ToolOutput output = result.get(5, TimeUnit.SECONDS);
            assertThat(output.status()).isEqualTo(ToolOutput.Status.OK);
            assertThat(output.errorCode()).isNull();
            assertThat(output.text())
                .isEqualTo("Exit code: 0\n\nstdout:\ndone\n\nstderr:\nwarning");
        } finally { release.countDown(); }
    }

    @Test
    void emptyStdoutAndStderrSectionsAreOmitted() throws Exception {
        when(container.execute(any(), anyString(), anyList(), any(), anyMap(), any()))
            .thenAnswer(call -> output(call.getArgument(5), "only out", "", 0))
            .thenAnswer(call -> output(call.getArgument(5), "", "only err", 2))
            .thenAnswer(call -> output(call.getArgument(5), "", "", 0));

        ToolOutput stdoutOnly = tools.runCommand("out", null, null);
        assertThat(stdoutOnly.text()).isEqualTo("Exit code: 0\n\nstdout:\nonly out");
        assertThat(stdoutOnly.text()).doesNotContain("stderr:");

        ToolOutput stderrOnly = tools.runCommand("err", null, null);
        assertThat(stderrOnly.status()).isEqualTo(ToolOutput.Status.OK);
        assertThat(stderrOnly.text()).isEqualTo("Exit code: 2\n\nstderr:\nonly err");
        assertThat(stderrOnly.text()).doesNotContain("stdout:");

        ToolOutput empty = tools.runCommand("quiet", null, null);
        assertThat(empty.text()).isEqualTo("Exit code: 0");
        assertThat(empty.text()).doesNotContain("stdout:").doesNotContain("stderr:");
    }

    @Test
    void nonzeroProcessExitIsNotInfrastructureFailure() throws Exception {
        when(container.execute(any(), anyString(), anyList(), any(), anyMap(), any()))
            .thenAnswer(call -> output(call.getArgument(5), "", "test failed", 5));
        ToolOutput result = SandboxExecutionContext.within(99L, "call-nonzero",
            () -> tools.runCommand("test", null, null));
        assertThat(result.status()).isEqualTo(ToolOutput.Status.OK);
        assertThat(result.errorCode()).isNull();
        assertThat(result.text()).isEqualTo("Exit code: 5\n\nstderr:\ntest failed");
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
        ToolOutput result = tools.runCommand("slow", null, 1);
        assertThat(result.status()).isEqualTo(ToolOutput.Status.FAILED);
        assertThat(result.errorCode()).isEqualTo("TOOL_EXECUTION_TIMED_OUT");
        assertThat(result.text())
            .contains("Status: TIMED_OUT")
            .contains("stdout:\npartial stdout")
            .contains("stderr:\npartial stderr")
            .doesNotContain("/tmp/qgents-cmd-");
    }

    @Test
    void realLongOutputIsTruncatedToCombinedTailAndIncludesSandboxLogPathWithoutHostPath() throws Exception {
        String stdout = "EARLY_OUT\n" + "x".repeat(40_000) + "END";
        String stderr = "EARLY_ERR\n" + "e".repeat(40_000) + "ERR";
        when(container.execute(any(), anyString(), anyList(), any(), anyMap(), any()))
            .thenAnswer(call -> output(call.getArgument(5), stdout, stderr, 0));
        when(container.stageFullLog(any(), anyLong(), any()))
            .thenAnswer(call -> "/tmp/qgents-cmd-" + call.getArgument(1, Long.class) + ".log");

        ToolOutput result = tools.runCommand("verbose", null, null);
        assertThat(result.status()).isEqualTo(ToolOutput.Status.OK);
        assertThat(result.text())
            .contains("Exit code: 0")
            .contains("END")
            .contains("ERR")
            .doesNotContain("EARLY_OUT")
            .doesNotContain("EARLY_ERR")
            .doesNotContain(root.toString())
            .contains("/tmp/qgents-cmd-")
            .contains("rg");
        assertThat(result.text().getBytes(StandardCharsets.UTF_8).length)
            .isLessThanOrEqualTo(CommandOutput.MAX_TAIL_BYTES + 512);
    }

    @Test
    void invalidUtf8StillFitsModelBudgetAfterDecoding() throws Exception {
        when(container.execute(any(), anyString(), anyList(), any(), anyMap(), any())).thenAnswer(call -> {
            Path directory = call.getArgument(5);
            var exit = output(directory, "", "", 0);
            byte[] bytes = new byte[20_000];
            java.util.Arrays.fill(bytes, (byte) 0xff);
            Files.write(directory.resolve("stdout"), bytes);
            Files.writeString(directory.resolve("stdout"), "END", java.nio.file.StandardOpenOption.APPEND);
            return exit;
        });
        when(container.stageFullLog(any(), anyLong(), any())).thenReturn("/tmp/output.log");

        String text = tools.runCommand("binary", null, null).text();
        assertThat(text.getBytes(StandardCharsets.UTF_8).length)
            .isLessThanOrEqualTo(CommandOutput.MAX_TAIL_BYTES + 512);
        assertThat(text).contains("END", "/tmp/output.log", "Truncated");
    }

    @Test
    void stagingFailureStatesAvailableRangeAndNeverEmitsNonexistentPath() throws Exception {
        StringBuilder lines = new StringBuilder();
        for (int i = 1; i <= 2500; i++) {
            lines.append("line-").append(i).append('\n');
        }
        when(container.execute(any(), anyString(), anyList(), any(), anyMap(), any()))
            .thenAnswer(call -> output(call.getArgument(5), lines.toString(), "", 0));
        when(container.stageFullLog(any(), anyLong(), any()))
            .thenThrow(new CommandExecutor.LogStagingException(new java.io.IOException("No space left on device")));

        ToolOutput result = tools.runCommand("verbose", null, null);
        assertThat(result.status()).isEqualTo(ToolOutput.Status.OK);
        assertThat(result.text())
            .contains("line-2500")
            .doesNotContain("line-1\n")
            .contains("2000 lines")
            .contains("Failed to save full log to sandbox /tmp")
            .doesNotContain("/tmp/qgents-cmd-");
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
            () -> tools.runCommand("slow", null, null)));
        assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
        executions.stopAndAwaitByAgentRun(1L);
        assertThat(stopped.await(5, TimeUnit.SECONDS)).isTrue();
        ToolOutput output = result.get(5, TimeUnit.SECONDS);
        assertThat(output.status()).isEqualTo(ToolOutput.Status.FAILED);
        assertThat(output.text())
            .contains("Status: CANCELLED")
            .contains("stdout:\nbefore cancellation")
            .doesNotContain("stderr:");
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
        var result = callers.submit(() -> tools.runCommand("ignores-container-timeout", null, 1));
        ToolOutput output = result.get(9, TimeUnit.SECONDS);
        assertThat(output.status()).isEqualTo(ToolOutput.Status.FAILED);
        assertThat(output.text()).contains("Status: CANCELLED");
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
            try { tools.runCommand("slow", null, null); }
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
        assertThat(tools.runCommand("pwd", "src/../repo", null).text())
            .isEqualTo("Exit code: 0\n\nstdout:\n/workspace/repo:120");
        assertThat(tools.runCommand("pwd", null, 600).text())
            .isEqualTo("Exit code: 0\n\nstdout:\n/workspace:600");
        int count = rows.size();
        for (int timeout : new int[]{0, 601})
            assertThatThrownBy(() -> tools.runCommand("pwd", null, timeout)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> tools.runCommand("pwd", "../outside", null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> tools.runCommand(null, null, null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> tools.runCommand("", null, null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> tools.runCommand(" \t\n", null, null)).isInstanceOf(IllegalArgumentException.class);
        assertThat(rows).hasSize(count);
    }

    @Test
    void authenticatedRunPreservesDirectoryRedactsSecretsNeverStagesTempLogAndGitUsesRoot() throws Exception {
        Files.createDirectories(workspace.resolve("backend"));
        String hugeSecret = "token=" + "credential-value-12345 ".repeat(6000) + "TAIL";
        when(container.execute(any(), anyString(), anyList(), any(), anyMap())).thenAnswer(call -> {
            assertThat(call.getArgument(3, Duration.class)).isEqualTo(Duration.ofSeconds(600));
            assertThat(call.getArgument(4, Map.class)).containsEntry("AUTH", "credential-value-12345");
            List<String> cmd = call.getArgument(2);
            String out = cmd.contains("push") ? call.getArgument(1, String.class) + "\n" + hugeSecret : call.getArgument(1, String.class);
            return new CommandExecutionResult(0, List.of(out), List.of());
        });

        ToolOutput pushResult = commands.run(11L, "backend", List.of("git", "push"), Map.of("AUTH", "credential-value-12345"));
        assertThat(pushResult.status()).isEqualTo(ToolOutput.Status.OK);
        assertThat(pushResult.text())
            .contains("[redacted]")
            .contains("TAIL")
            .doesNotContain("credential-value-12345")
            .doesNotContain("/tmp/qgents-cmd-")
            .contains("credentialed commands");
        verify(container, never()).stageFullLog(any(), anyLong(), any());

        assertThat(commands.git(11L, List.of("git", "fetch"), Map.of("AUTH", "credential-value-12345")).stdout())
            .isEqualTo("/workspace");
    }

    @Test
    void runCommandDefinitionUsesConciseEnglishDescriptions() throws Exception {
        var json = new ObjectMapper();
        var registry = new ToolRegistry(json);
        registry.register(tools);
        var callback = registry.callbacks().stream()
            .filter(item -> item.name().equals("run_command"))
            .findFirst()
            .orElseThrow();
        assertThat(callback.description())
            .contains("sandbox")
            .contains("bash -c")
            .contains("2000 lines")
            .contains("50 KiB")
            .contains("rg");
        var schema = json.readTree(callback.inputSchema());
        assertThat(schema.path("properties").path("command").path("type").asText())
            .isEqualTo("string");
        assertThat(schema.path("properties").path("command").path("description").asText())
            .contains("Bash script")
            .contains("bash -c");
        assertThat(schema.path("required").size()).isEqualTo(1);
        assertThat(schema.path("required").get(0).asText()).isEqualTo("command");
        assertThat(schema.path("properties").path("directory").path("description").asText())
            .contains("Working directory");
        assertThat(schema.path("properties").path("timeoutSeconds").path("description").asText())
            .contains("Timeout in seconds");
        String legacyArray = json.writeValueAsString(Map.of("command", List.of("git", "status")));
        assertThatThrownBy(() -> callback.execute(legacyArray))
            .isInstanceOf(IllegalArgumentException.class);
        String blankCommand = json.writeValueAsString(Map.of("command", " \n\t"));
        assertThatThrownBy(() -> callback.execute(blankCommand))
            .isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(container);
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
