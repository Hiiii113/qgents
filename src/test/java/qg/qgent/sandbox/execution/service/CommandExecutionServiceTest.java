package qg.qgent.sandbox.execution.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.MDC;
import org.springframework.http.HttpStatus;
import qg.qgent.sandbox.config.SandboxProperties;
import qg.qgent.sandbox.exception.SandboxException;
import qg.qgent.sandbox.execution.handler.CommandRunTool;
import qg.qgent.sandbox.execution.output.CommandOutput;
import qg.qgent.sandbox.filesystem.service.WorkspacePathResolver;
import qg.qgent.sandbox.metrics.SandboxMetrics;
import qg.qgent.sandbox.runtime.CommandExecutionResult;
import qg.qgent.sandbox.runtime.CommandExecutor;
import qg.qgent.sandbox.runtime.FakeContainerRuntime;
import qg.qgent.sandbox.service.SandboxService;
import qg.qgent.workspace.service.WorkspaceOperationLock;

class CommandExecutionServiceTest {
    private static final Duration WAIT = Duration.ofSeconds(5);
    private static final UUID SANDBOX = UUID.randomUUID();
    private static final UUID OTHER_SANDBOX = UUID.randomUUID();

    @TempDir Path root;
    private final ThreadPoolExecutor workers =
        new ThreadPoolExecutor(2, 2, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(1));
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final SandboxProperties properties = new SandboxProperties();
    private final CommandExecutor container = mock(CommandExecutor.class);
    private SandboxService sandboxes;
    private CommandExecutionService executions;
    private Path workspace;

    @BeforeEach
    void setUp() throws Exception {
        workspace = Files.createDirectory(root.resolve("workspace"));
        properties.setWorkspaceMetadataRoot(root.resolve("metadata").toString());
        properties.setDefaultExecutionTimeout(Duration.ofSeconds(3));
        sandboxes = new SandboxService(
            new FakeContainerRuntime(), properties, Clock.systemUTC(), new WorkspaceOperationLock(properties));
        sandboxes.create(SANDBOX, 1L, "1/workspaces/1", "dev-tools");
        sandboxes.create(OTHER_SANDBOX, 2L, "1/workspaces/2", "dev-tools");
        var paths = mock(WorkspacePathResolver.class);
        when(paths.resolveLocal(anyString())).thenReturn(workspace);
        executions = new CommandExecutionService(
            sandboxes, paths, new CommandRunTool(container), properties, workers, new SandboxMetrics(meters));
    }

    @AfterEach
    void stopWorkersBeforeCleaningFiles() throws Exception {
        workers.shutdownNow();
        assertThat(workers.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        meters.close();
    }

    @Test
    void returnsDistinctResultsAfterWorkersExitAndRestoresMdc() throws Exception {
        workers.setCorePoolSize(1);
        when(container.execute(any(), anyString(), anyList(), any(), anyMap(), any())).thenAnswer(call -> {
            writeOutput(call.getArgument(5), call.<List<String>>getArgument(2).getFirst()
                + ":" + MDC.get("requestId"), "warning");
            return new CommandExecutionResult(7, List.of(), List.of());
        });

        CommandExecutionService.PendingCommand first;
        try (var ignored = MDC.putCloseable("requestId", "request-1")) {
            first = start(SANDBOX, 1L, "first");
        }
        var firstResult = executions.await(first, WAIT);
        assertThat(workers.submit(() -> MDC.get("requestId")).get(5, TimeUnit.SECONDS)).isNull();
        assertThat(meters.get("qgents.sandbox.commands.active").gauge().value()).isZero();
        var second = start(SANDBOX, 1L, "second");
        assertThat(second.id()).isNotEqualTo(first.id());
        assertThat(executions.await(second, WAIT).output().stdout().text()).isEqualTo("second:null");
        assertThat(executions.await(first, WAIT)).isEqualTo(firstResult);
        assertThat(firstResult.status()).isEqualTo(CommandExecution.Status.SUCCEEDED);
        assertThat(firstResult.exitCode()).isEqualTo(7);
        assertThat(firstResult.output().stdout().text()).isEqualTo("first:request-1");
        assertThat(firstResult.output().stderr().text()).isEqualTo("warning");
    }

    @Test
    void capsTimeoutAtBothLimitsAndArchivesTheTruncatedPartialOutput() throws Exception {
        properties.setMaxExecutionTimeout(Duration.ofSeconds(2));
        when(container.execute(any(), anyString(), anyList(), any(), anyMap(), any())).thenAnswer(call -> {
            writeOutput(call.getArgument(5), "early marker\n" + "x".repeat(60_000) + "\nlast line", "warning");
            throw new InterruptedException("container timeout");
        });
        when(container.stageFullLog(any(), any(), any())).thenAnswer(call -> {
            UUID id = call.getArgument(1);
            assertThat(Files.readString(call.<Path>getArgument(2).resolve("stdout"))).startsWith("early marker");
            return "/tmp/qgents-cmd-" + id + ".log";
        });

        var first = start(SANDBOX, 1L, "slow");
        var timedOut = executions.await(first, WAIT);
        assertThat(timedOut.status()).isEqualTo(CommandExecution.Status.TIMED_OUT);
        assertThat(timedOut.failureCode()).isEqualTo("TOOL_EXECUTION_TIMED_OUT");
        assertThat(timedOut.exitCode()).isNull();
        assertThat(timedOut.output().stdout().truncated()).isTrue();
        assertThat(timedOut.output().stdout().text()).endsWith("last line").doesNotContain("early marker");
        assertThat(timedOut.output().stderr().text()).isEqualTo("warning");
        assertThat(timedOut.output().fullLogPath()).isEqualTo("/tmp/qgents-cmd-" + first.id() + ".log");
        verify(container).execute(any(), anyString(), anyList(), eq(Duration.ofSeconds(2)), anyMap(), any());

        properties.setMaxExecutionTimeout(Duration.ofSeconds(20));
        assertThat(executions.await(start(SANDBOX, 1L, "slow"), WAIT).status())
            .isEqualTo(CommandExecution.Status.TIMED_OUT);
        verify(container).execute(any(), anyString(), anyList(), eq(Duration.ofSeconds(3)), anyMap(), any());
    }

    @Test
    void credentialedCommandsRedactOutputAndBoundAndSanitizeFailureReasons() throws Exception {
        String secret = "temporary-credential-value";
        Map<String, String> environment = Map.of("TOKEN", secret);
        when(container.execute(any(), anyString(), eq(List.of("verbose")), any(), eq(environment)))
            .thenReturn(new CommandExecutionResult(0, List.of(("line " + secret + "\n").repeat(5000)), List.of(secret)));
        when(container.execute(any(), anyString(), eq(List.of("fail")), any(), eq(environment)))
            .thenThrow(new SandboxException(HttpStatus.BAD_REQUEST, "TOOL_PATH_INVALID",
                "Invalid C:\\Users\\developer\\repo /home/developer/repo " + secret + "\n"
                    + "Bearer bearer-value token=secret " + "x".repeat(2000)));

        var completed = executions.start(SANDBOX, 1L, ".", List.of("verbose"), WAIT, environment);
        var output = executions.await(completed, WAIT).output();
        assertThat(output.stdout().truncated()).isTrue();
        assertThat(output.stdout().text()).contains("[redacted]").doesNotContain(secret);
        assertThat(output.stderr().text()).isEqualTo("[redacted]");
        assertThat(output.fullLogPath()).isNull();
        assertThat(Files.readString(CommandOutput.directory(workspace, completed.id()).resolve("stdout")))
            .doesNotContain(secret);
        verify(container, never()).stageFullLog(any(), any(), any());

        var failed = executions.await(executions.start(SANDBOX, 1L, ".", List.of("fail"), WAIT, environment), WAIT);
        assertThat(failed.status()).isEqualTo(CommandExecution.Status.FAILED);
        assertThat(failed.failureCode()).isEqualTo("TOOL_PATH_INVALID");
        assertThat(failed.failureReason()).hasSize(1024)
            .contains("Invalid [host path omitted] [host path omitted] [redacted]", "Bearer [redacted]", "token=[redacted]")
            .doesNotContain(secret, "developer", "bearer-value", "\n");
    }

    @Test
    void unexpectedExecutorFailureReturnsAGenericReason() throws Exception {
        when(container.execute(any(), anyString(), anyList(), any(), anyMap(), any()))
            .thenThrow(new IllegalStateException("internal detail"));
        var failed = executions.await(start(SANDBOX, 1L, "fail"), WAIT);
        assertThat(failed.status()).isEqualTo(CommandExecution.Status.FAILED);
        assertThat(failed.failureCode()).isEqualTo("TOOL_EXECUTION_FAILED");
        assertThat(failed.failureReason()).isEqualTo("工具执行失败");
    }

    @Test
    void cancellationByIdWakesWaiterAndSandboxDestructionStillWaitsForWorker() throws Exception {
        BlockedCommand blocked = block("active", true);
        var pending = start(SANDBOX, 1L, "active");
        await(blocked.started);
        try (var callers = Executors.newFixedThreadPool(2)) {
            try {
                var result = callers.submit(() -> executions.await(pending, WAIT));
                executions.cancel(pending.id());
                executions.cancel(pending.id());
                await(blocked.interrupted);
                var cancelled = result.get(5, TimeUnit.SECONDS);
                assertThat(cancelled.status()).isEqualTo(CommandExecution.Status.CANCELLED);
                assertThat(cancelled.output().stdout().text()).isEqualTo("partial active");
                assertThat(meters.get("qgents.sandbox.commands.active").gauge().value()).isEqualTo(1);

                var destroying = callers.submit(() -> executions.destroySandbox(SANDBOX));
                assertThatThrownBy(() -> destroying.get(100, TimeUnit.MILLISECONDS))
                    .isInstanceOf(TimeoutException.class);
                assertThat(sandboxes.find(SANDBOX)).isPresent();
                blocked.release.countDown();
                destroying.get(5, TimeUnit.SECONDS);
                assertThat(sandboxes.find(SANDBOX)).isEmpty();
                assertThat(sandboxes.find(OTHER_SANDBOX)).isPresent();
                assertThat(meters.get("qgents.sandbox.command.duration").tag("outcome", "cancelled").timer().count())
                    .isEqualTo(1);
            } finally {
                blocked.release.countDown();
            }
        }
    }

    @Test
    void sandboxDestructionCancelsItsCommandsAndRejectsLateSubmissions() throws Exception {
        BlockedCommand running = block("destroyed", true);
        BlockedCommand other = block("other", false);
        var pending = start(SANDBOX, 1L, "destroyed");
        var unaffected = start(OTHER_SANDBOX, 1L, "other");
        await(running.started);
        await(other.started);
        try (var callers = Executors.newFixedThreadPool(2)) {
            try {
                var destroying = callers.submit(() -> executions.destroySandbox(SANDBOX));
                await(running.interrupted);
                assertThat(executions.await(pending, WAIT).status()).isEqualTo(CommandExecution.Status.CANCELLED);
                var late = callers.submit(() -> start(SANDBOX, 1L, "late"));
                assertThatThrownBy(() -> late.get(100, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
                running.release.countDown();
                destroying.get(5, TimeUnit.SECONDS);
                assertThatThrownBy(() -> late.get(5, TimeUnit.SECONDS))
                    .hasCauseInstanceOf(SandboxException.class);
                assertThat(other.interrupted.getCount()).isEqualTo(1);
                other.release.countDown();
                assertThat(executions.await(unaffected, WAIT).status()).isEqualTo(CommandExecution.Status.SUCCEEDED);
                verify(container, never()).execute(any(), anyString(), eq(List.of("late")), any(), anyMap(), any());
            } finally {
                running.release.countDown();
                other.release.countDown();
            }
        }
    }

    @Test
    void agentRunCancellationAndDrainOnlyStopCommandsForThatRun() throws Exception {
        BlockedCommand child = block("child", true);
        BlockedCommand sibling = block("sibling", false);
        var childCommand = start(SANDBOX, 2L, "child");
        var siblingCommand = start(SANDBOX, 3L, "sibling");
        await(child.started);
        await(sibling.started);
        try (var caller = Executors.newSingleThreadExecutor()) {
            try {
                caller.submit(() -> executions.cancelByAgentRun(2L)).get(5, TimeUnit.SECONDS);
                await(child.interrupted);
                assertThat(executions.await(childCommand, WAIT).status()).isEqualTo(CommandExecution.Status.CANCELLED);

                var stopping = caller.submit(() -> executions.stopAndAwaitByAgentRun(2L));
                assertThatThrownBy(() -> stopping.get(100, TimeUnit.MILLISECONDS))
                    .isInstanceOf(TimeoutException.class);
                child.release.countDown();
                stopping.get(5, TimeUnit.SECONDS);
                assertThat(sibling.interrupted.getCount()).isEqualTo(1);
                sibling.release.countDown();
                assertThat(executions.await(siblingCommand, WAIT).status()).isEqualTo(CommandExecution.Status.SUCCEEDED);
            } finally {
                child.release.countDown();
                sibling.release.countDown();
            }
        }
    }

    @Test
    void rejectedSubmissionDoesNotLeakAndCancelledQueuedCommandNeverRuns() throws Exception {
        BlockedCommand one = block("one", false);
        BlockedCommand two = block("two", false);
        var first = start(SANDBOX, 1L, "one");
        var second = start(OTHER_SANDBOX, 2L, "two");
        await(one.started);
        await(two.started);
        var queued = start(SANDBOX, 1L, "queued");
        assertThatThrownBy(() -> start(SANDBOX, 1L, "rejected"))
            .isInstanceOfSatisfying(SandboxException.class,
                failure -> assertThat(failure.getCode()).isEqualTo("EXECUTION_QUEUE_UNAVAILABLE"));
        assertThat(meters.get("qgents.sandbox.commands.active").gauge().value()).isEqualTo(3);
        assertThat(meters.get("qgents.sandbox.command.duration").tag("outcome", "rejected").timer().count())
            .isEqualTo(1);

        executions.cancel(queued.id());
        assertThat(executions.await(queued, WAIT).status()).isEqualTo(CommandExecution.Status.CANCELLED);
        assertThat(meters.get("qgents.sandbox.commands.active").gauge().value()).isEqualTo(2);
        one.release.countDown();
        two.release.countDown();
        assertThat(executions.await(first, WAIT).status()).isEqualTo(CommandExecution.Status.SUCCEEDED);
        assertThat(executions.await(second, WAIT).status()).isEqualTo(CommandExecution.Status.SUCCEEDED);
        workers.shutdown();
        assertThat(workers.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        verify(container, never()).execute(any(), anyString(), eq(List.of("queued")), any(), anyMap(), any());
        verify(container, never()).execute(any(), anyString(), eq(List.of("rejected")), any(), anyMap(), any());
    }

    private BlockedCommand block(String name, boolean finishAfterInterrupt) throws Exception {
        var blocked = new BlockedCommand(new CountDownLatch(1), new CountDownLatch(1), new CountDownLatch(1));
        when(container.execute(any(), anyString(), eq(List.of(name)), any(), anyMap(), any())).thenAnswer(call -> {
            writeOutput(call.getArgument(5), "partial " + name, "");
            blocked.started.countDown();
            try {
                await(blocked.release);
            } catch (InterruptedException exception) {
                blocked.interrupted.countDown();
                if (finishAfterInterrupt) await(blocked.release);
                throw exception;
            }
            return new CommandExecutionResult(0, List.of(), List.of());
        });
        return blocked;
    }

    private CommandExecutionService.PendingCommand start(UUID sandboxId, Long runId, String command) {
        return executions.start(sandboxId, runId, ".", List.of(command), WAIT, Map.of());
    }

    private static void writeOutput(Path output, String stdout, String stderr) throws Exception {
        Files.createDirectories(output);
        Files.writeString(output.resolve("stdout"), stdout);
        Files.writeString(output.resolve("stderr"), stderr);
    }

    private static void await(CountDownLatch latch) throws InterruptedException {
        assertThat(latch.await(5, TimeUnit.SECONDS)).isTrue();
    }

    private record BlockedCommand(CountDownLatch started, CountDownLatch interrupted, CountDownLatch release) {
    }
}
