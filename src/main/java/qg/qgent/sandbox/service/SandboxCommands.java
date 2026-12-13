package qg.qgent.sandbox.service;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import qg.qgent.harness.tool.ToolResult;
import qg.qgent.sandbox.dto.SandboxExecutionContext;
import qg.qgent.sandbox.execution.entity.ExecutionStatus;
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

    public ToolResult run(Long id, String directory, List<String> command, Map<String, String> environment) {
        return result(await(id, directory, command, 600, environment));
    }

    public ToolResult run(Long id, String directory, List<String> command, int timeoutSeconds) {
        return result(await(id, directory, command, timeoutSeconds, Map.of()));
    }

    private CommandExecution await(Long id, String directory, List<String> command,
                                   int timeoutSeconds, Map<String, String> environment) {
        if (command == null || command.isEmpty()) throw new IllegalArgumentException("命令不能为空");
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

    private ToolResult result(CommandExecution execution) {
        boolean failed = execution.status() != ExecutionStatus.SUCCEEDED;
        ToolResult value = failed ? ToolResult.error(
            execution.failureCode() == null ? "COMMAND_FAILED" : execution.failureCode(),
            execution.failureReason() == null ? "命令执行失败" : execution.failureReason()) : ToolResult.ok();
        value.putAll(execution.result());
        if (!value.containsKey("stdout") || !value.containsKey("stderr")) {
            // 超时/取消没有正常 Outcome，但流式命令可能已留下部分输出。
            var output = executions.output(execution.id(), 0, 0, 16000);
            value.put("stdout", Map.of("text", output.stdout().text(), "truncated", output.stdout().truncated()));
            value.put("stderr", Map.of("text", output.stderr().text(), "truncated", output.stderr().truncated()));
        }
        value.put("status", execution.status().name());
        value.put("running", false);
        value.put("exitCode", execution.exitCode() == null ? -1 : execution.exitCode());
        return value;
    }
}
