package qg.qgent.sandbox.service;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import qg.qgent.harness.tool.ToolOutput;
import qg.qgent.sandbox.dto.SandboxExecutionContext;
import qg.qgent.sandbox.execution.entity.ExecutionStatus;
import qg.qgent.sandbox.execution.output.CommandOutput;
import qg.qgent.sandbox.execution.output.CommandTail;
import qg.qgent.sandbox.execution.service.CommandExecution;
import qg.qgent.sandbox.execution.service.CommandExecutionService;

import java.time.Duration;
import java.util.List;
import java.util.Map;

/** 同步等待命令终态；底层执行记录仍支持运行取消与审计。 */
@Service
@RequiredArgsConstructor
public class SandboxCommands {
    private final SandboxSessionManager sessions;
    private final CommandExecutionService executions;

    public record CommandResult(int exitCode, String stdout) { }

    public CommandResult git(Long id, List<String> command, Map<String, String> environment) {
        CommandExecution execution = await(id, ".", command, 600, environment);
        Object stdout = execution.result().get("stdout");
        String text = stdout instanceof Map<?, ?> value ? String.valueOf(value.get("text")) : "";
        return new CommandResult(execution.exitCode() == null ? -1 : execution.exitCode(), text);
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
        if (command == null || command.isEmpty()) throw new IllegalArgumentException("command must not be empty");
        SandboxSession session = sessions.require(id);
        CommandExecution execution = executions.start(session.sandboxId(),
            SandboxExecutionContext.currentAgentRunId(),
            SandboxExecutionContext.currentToolCallId(),
            id, directory, command,
            Duration.ofSeconds(timeoutSeconds), environment);
        try {
            execution = executions.await(execution.id(), Duration.ofSeconds(timeoutSeconds + 5L));
        } catch (RuntimeException exception) {
            // 等待中断不能留下无人持有的后台命令。
            executions.cancel(execution.id());
            throw exception;
        }
        if (!execution.terminal()) execution = executions.cancel(execution.id());
        if (!execution.terminal()) throw new IllegalStateException("命令取消后未进入终态");
        return execution;
    }

    private ToolOutput result(CommandExecution execution, boolean credentialed) {
        Map<String, Object> recorded = execution.result();
        CommandTail stdout;
        CommandTail stderr;
        if (recorded.containsKey("stdout") && recorded.containsKey("stderr")) {
            stdout = readTail(recorded.get("stdout"));
            stderr = readTail(recorded.get("stderr"));
        } else {
            // 超时/取消没有正常 Outcome，但流式命令可能已留下部分输出。
            CommandOutput.CombinedTail partial = executions.tailOutput(execution.id());
            stdout = partial.stdout();
            stderr = partial.stderr();
        }

        boolean failed = execution.status() != ExecutionStatus.SUCCEEDED;
        String errorCode = failed ? resolveErrorCode(execution) : null;
        StringBuilder body = new StringBuilder();
        if (!failed) {
            int exitCode = execution.exitCode() == null ? -1 : execution.exitCode();
            body.append("Exit code: ").append(exitCode);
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
            body.append("\n\n").append(formatTruncationNote(recorded, stdout, stderr, credentialed));
        }
        return failed ? ToolOutput.errorRaw(errorCode, body.toString()) : ToolOutput.ok(body.toString());
    }

    private static CommandTail readTail(Object value) {
        if (!(value instanceof Map<?, ?> map)) {
            return new CommandTail("", false);
        }
        String text = map.get("text") instanceof String s ? s : "";
        boolean truncated = Boolean.TRUE.equals(map.get("truncated"));
        return new CommandTail(text, truncated);
    }

    private static String resolveErrorCode(CommandExecution execution) {
        if (execution.failureCode() != null && !execution.failureCode().isBlank()) {
            return execution.failureCode();
        }
        return switch (execution.status()) {
            case TIMED_OUT -> "TOOL_EXECUTION_TIMED_OUT";
            case CANCELLED -> "COMMAND_CANCELLED";
            case INTERRUPTED -> "COMMAND_INTERRUPTED";
            default -> "COMMAND_FAILED";
        };
    }

    private static String formatFailureHeader(CommandExecution execution, String errorCode) {
        return switch (execution.status()) {
            case TIMED_OUT -> "Status: TIMED_OUT\nError: Command timed out";
            case CANCELLED -> "Status: CANCELLED\nError: Command was cancelled";
            case INTERRUPTED -> "Status: INTERRUPTED\nError: Command was interrupted";
            default -> "Status: " + execution.status().name() + " (" + errorCode + ")\nError: "
                + englishFailureReason(execution.failureReason(), errorCode);
        };
    }

    private static String englishFailureReason(String reason, String errorCode) {
        if ("DOCKER_EXEC_FAILED".equals(errorCode)) {
            return "Sandbox command execution failed";
        }
        if ("EXECUTION_QUEUE_UNAVAILABLE".equals(errorCode)) {
            return "Command execution queue is temporarily unavailable";
        }
        if (reason == null || reason.isBlank() || "工具执行失败".equals(reason)) {
            return "Command execution failed";
        }
        if ("工作目录必须在工作区内".equals(reason)) {
            return "Working directory must stay inside workspace";
        }
        if ("工作目录不存在".equals(reason)) {
            return "Working directory does not exist";
        }
        if ("命令不能为空".equals(reason)) {
            return "Command must not be empty";
        }
        return reason;
    }

    private static String formatTruncationNote(
        Map<String, Object> recorded, CommandTail stdout, CommandTail stderr, boolean credentialed) {
        int lines = CommandOutput.lineCount(stdout.text()) + CommandOutput.lineCount(stderr.text());
        int bytes = CommandOutput.byteCount(stdout.text()) + CommandOutput.byteCount(stderr.text());
        String range = lines + (lines == 1 ? " line, " : " lines, ") + bytes + " bytes";
        String fullLogPath =
            recorded.get("fullLogPath") instanceof String path && !path.isBlank() ? path : null;
        boolean saveFailed = Boolean.TRUE.equals(recorded.get("fullLogSaveFailed"));
        if (!credentialed && fullLogPath != null) {
            return "[Truncated: showing tail (" + range + "). Full log: " + fullLogPath + " (searchable with rg)]";
        }
        if (!credentialed && saveFailed) {
            return "[Truncated: showing tail (" + range + "). Failed to save full log to sandbox /tmp; only this tail is available.]";
        }
        if (credentialed) {
            return "[Truncated: showing redacted tail (" + range + "). Full log is not saved in sandbox for credentialed commands.]";
        }
        return "[Truncated: showing tail (" + range + "). Full log is unavailable in sandbox.]";
    }
}
