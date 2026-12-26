package qg.qgent.sandbox.service;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import qg.qgent.harness.tool.ToolErrors;
import qg.qgent.harness.tool.ToolOutput;
import qg.qgent.sandbox.dto.SandboxExecutionContext;
import qg.qgent.sandbox.execution.output.CommandOutput;
import qg.qgent.sandbox.execution.output.CommandOutputWindow;
import qg.qgent.sandbox.execution.output.CommandTail;
import qg.qgent.sandbox.execution.service.CommandExecution;
import qg.qgent.sandbox.execution.service.CommandExecutionService;

import java.time.Duration;
import java.util.List;
import java.util.Map;

/** 同步等待命令终态；执行期间允许按 AgentRun 取消。 */
@Service
@RequiredArgsConstructor
public class SandboxCommands {
    private final SandboxSessionManager sessions;
    private final CommandExecutionService executions;

    public record CommandResult(int exitCode, String stdout) { }

    public CommandResult git(Long id, List<String> command, Map<String, String> environment) {
        CommandExecution execution = await(id, ".", command, 600, environment == null ? Map.of() : environment);
        return execution.exitCode() == null
            ? new CommandResult(-1, "")
            : new CommandResult(execution.exitCode(), execution.output().stdout().text());
    }

    public ToolOutput run(Long id, String directory, List<String> command, Map<String, String> environment) {
        Map<String, String> credentials = environment == null ? Map.of() : environment;
        return result(await(id, directory, command, 600, credentials), !credentials.isEmpty());
    }

    public ToolOutput run(Long id, String directory, List<String> command, int timeoutSeconds) {
        return result(await(id, directory, command, timeoutSeconds, Map.of()), false);
    }

    private CommandExecution await(Long id, String directory, List<String> command,
                                   int timeoutSeconds, Map<String, String> environment) {
        SandboxSession session = sessions.require(id);
        var pending = executions.start(session.sandboxId(), SandboxExecutionContext.currentAgentRunId(),
            directory, command, Duration.ofSeconds(timeoutSeconds), environment);
        return executions.await(pending, Duration.ofSeconds(timeoutSeconds + 5L));
    }

    private ToolOutput result(CommandExecution execution, boolean credentialed) {
        CommandOutputWindow output = execution.output();
        CommandTail stdout = output.stdout();
        CommandTail stderr = output.stderr();

        boolean failed = execution.status() != CommandExecution.Status.SUCCEEDED;
        String errorCode = execution.failureCode();
        StringBuilder body = new StringBuilder();
        if (!failed) {
            body.append("Exit code: ").append(execution.exitCode());
        } else {
            body.append(formatFailureHeader(execution, errorCode));
        }
        if (!stdout.text().isEmpty()) {
            body.append("\n\nstdout:\n").append(stdout.text());
        }
        if (!stderr.text().isEmpty()) {
            body.append("\n\nstderr:\n").append(stderr.text());
        }
        if (stdout.truncated() || stderr.truncated()) {
            body.append("\n\n").append(formatTruncationNote(output, credentialed));
        }
        return failed ? ToolOutput.errorRaw(errorCode, body.toString()) : ToolOutput.ok(body.toString());
    }

    private static String formatFailureHeader(CommandExecution execution, String errorCode) {
        return switch (execution.status()) {
            case TIMED_OUT -> "Status: TIMED_OUT\nError: Command timed out";
            case CANCELLED -> "Status: CANCELLED\nError: Command was cancelled";
            default -> "Status: " + execution.status().name() + " (" + errorCode + ")\nError: "
                + englishFailureReason(execution.failureReason(), errorCode);
        };
    }

    private static String englishFailureReason(String reason, String errorCode) {
        if ("DOCKER_EXEC_FAILED".equals(errorCode)) {
            return "Sandbox command execution failed";
        }
        return ToolErrors.englishMessage(errorCode, reason, "Command execution failed");
    }

    private static String formatTruncationNote(
        CommandOutputWindow output, boolean credentialed) {
        int lines = CommandOutput.lineCount(output.stdout().text()) + CommandOutput.lineCount(output.stderr().text());
        int bytes = CommandOutput.byteCount(output.stdout().text()) + CommandOutput.byteCount(output.stderr().text());
        String range = lines + (lines == 1 ? " line, " : " lines, ") + bytes + " bytes";
        if (output.fullLogPath() != null) {
            return "[Truncated: showing tail (" + range + "). Full log: " + output.fullLogPath() + " (searchable with rg)]";
        }
        if (output.fullLogSaveFailed()) {
            return "[Truncated: showing tail (" + range + "). Failed to save full log to sandbox /tmp; only this tail is available.]";
        }
        if (credentialed) {
            return "[Truncated: showing redacted tail (" + range + "). Full log is not saved in sandbox for credentialed commands.]";
        }
        return "[Truncated: showing tail (" + range + "). Full log is unavailable in sandbox.]";
    }
}
