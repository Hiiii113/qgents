package qg.qgent.sandbox.service;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import qg.qgent.sandbox.execution.entity.ExecutionStatus;
import qg.qgent.sandbox.execution.service.CommandExecution;
import qg.qgent.sandbox.execution.service.CommandExecutionService;

class SandboxCommandsTest {
    private final UUID sandbox = UUID.randomUUID();
    private final CommandExecutionService executions = mock(CommandExecutionService.class);
    private final SandboxSessionManager sessions = mock(SandboxSessionManager.class);
    private final SandboxCommands commands = new SandboxCommands(sessions, executions);

    @BeforeEach
    void session() {
        when(sessions.require(1L)).thenReturn(new SandboxSession(2L, 1L, sandbox, "key"));
        when(executions.start(eq(sandbox), any(), eq(1L), any(), any(), any(), anyMap())).thenReturn(execution(ExecutionStatus.RUNNING, null));
    }

    private CommandExecution execution(ExecutionStatus status, Integer code) {
        return new CommandExecution(3L, sandbox, "command.run", status, code,
            Map.of("stdout", Map.of("text", "tail", "truncated", true), "stderr", Map.of("text", "err", "truncated", false)), null, null);
    }

    @Test
    void synchronousRunWaitsForTerminalAndReturnsBoundedOutputAndExitCode() {
        when(executions.await(3L, Duration.ofSeconds(125))).thenReturn(execution(ExecutionStatus.SUCCEEDED, 0));
        var result = commands.run(1L, "repo", List.of("npm", "test"), 120);
        assertThat(result).containsEntry("exitCode", 0).containsEntry("running", false).containsEntry("status", "SUCCEEDED")
            .containsEntry("stdout", Map.of("text", "tail", "truncated", true)).containsEntry("stderr", Map.of("text", "err", "truncated", false));
        verify(executions).start(eq(sandbox), isNull(), eq(1L), eq("repo"), eq(List.of("npm", "test")), eq(Duration.ofSeconds(120)), eq(Map.of()));
    }

    @Test
    void nonzeroExitRemainsCompletedCommandNotSuccessfulTest() {
        when(executions.await(anyLong(), any())).thenReturn(execution(ExecutionStatus.SUCCEEDED, 5));
        assertThat(commands.run(1L, ".", List.of("false"), 120)).containsEntry("exitCode", 5).containsEntry("running", false);
    }

    @Test
    void timeoutIsTerminalAndAlwaysHasExitCode() {
        when(executions.await(anyLong(), any())).thenReturn(new CommandExecution(3L, sandbox,
            "command.run", ExecutionStatus.TIMED_OUT, null, Map.of(), null, null));
        when(executions.output(3L, 0, 0, 16000)).thenReturn(new qg.qgent.sandbox.execution.output.CommandOutputWindow(
            new qg.qgent.sandbox.execution.output.CommandStreamWindow("partial", 16000L, true),
            new qg.qgent.sandbox.execution.output.CommandStreamWindow("", 0L, false)));
        assertThat(commands.run(1L, ".", List.of("sleep", "9"), 1))
            .containsEntry("ok", false).containsEntry("status", "TIMED_OUT").containsEntry("exitCode", -1)
            .containsEntry("running", false).containsEntry("stdout", Map.of("text", "partial", "truncated", true));
    }

    @Test
    void waitOverrunCancelsCommandRatherThanReturningRunningHandle() {
        when(executions.await(anyLong(), any())).thenReturn(execution(ExecutionStatus.RUNNING, null));
        when(executions.cancel(3L)).thenReturn(execution(ExecutionStatus.CANCELLED, null));
        assertThat(commands.run(1L, ".", List.of("sleep", "9"), 1)).containsEntry("status", "CANCELLED").containsEntry("exitCode", -1).containsEntry("running", false);
    }

    @Test
    void interruptedWaitCancelsAndPropagatesFailure() {
        when(executions.await(anyLong(), any())).thenThrow(new IllegalStateException("等待命令执行被中断"));
        assertThatThrownBy(() -> commands.run(1L, ".", List.of("sleep", "9"), 1)).hasMessageContaining("中断");
        verify(executions).cancel(3L);
    }

    @Test
    void authenticatedRunPreservesDirectoryAndEnvironmentAndGitUsesRoot() {
        when(executions.await(anyLong(), any())).thenReturn(execution(ExecutionStatus.SUCCEEDED, 0));
        commands.run(1L, "backend", List.of("git", "push"), Map.of("AUTH", "value"));
        verify(executions).start(eq(sandbox), isNull(), eq(1L), eq("backend"), eq(List.of("git", "push")), eq(Duration.ofSeconds(600)), eq(Map.of("AUTH", "value")));
        assertThat(commands.git(1L, List.of("git", "fetch"), Map.of()).stdout()).isEqualTo("tail");
        verify(executions).start(eq(sandbox), isNull(), eq(1L), eq("."), eq(List.of("git", "fetch")), eq(Duration.ofSeconds(600)), eq(Map.of()));
    }

    @Test
    void emptyCommandIsRejectedBeforeSubmission() {
        assertThatThrownBy(() -> commands.run(1L, ".", List.of(), 120)).isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(executions);
    }
}
