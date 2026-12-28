package qg.qgent.sandbox.runtime;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.exception.DockerException;
import com.github.dockerjava.core.command.ExecStartResultCallback;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import qg.qgent.sandbox.config.SandboxProperties;
import qg.qgent.sandbox.exception.SandboxException;
import qg.qgent.sandbox.execution.output.CommandOutput;
import qg.qgent.sandbox.execution.output.CommandOutput.LimitedOutputStream;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * 使用 Docker Exec API 在既有沙箱容器内执行参数数组命令。
 * 原样传递调用方提供的参数数组，输出受本地字节上限保护。
 */
@Component
@RequiredArgsConstructor
@Slf4j
@ConditionalOnProperty(name = "sandbox.runtime", havingValue = "docker")
public class DockerCommandExecutor implements CommandExecutor {
    private final DockerClient docker;
    private final SandboxProperties properties;

    /**
     * 在沙箱内执行单条命令，超时或取消时停止本命令的进程树。
     */
    @Override
    public CommandExecutionResult execute(
        SandboxAllocation sandbox,
        String workingDirectory,
        List<String> command,
        Duration timeout)
        throws InterruptedException {
        return execute(sandbox, workingDirectory, command, timeout, Map.of());
    }

    @Override
    public CommandExecutionResult execute(
        SandboxAllocation sandbox,
        String workingDirectory,
        List<String> command,
        Duration timeout,
        Map<String, String> environment)
        throws InterruptedException {
        return execute(sandbox, workingDirectory, command, timeout, environment, null);
    }

    @Override
    public CommandExecutionResult execute(
        SandboxAllocation sandbox,
        String workingDirectory,
        List<String> command,
        Duration timeout,
        Map<String, String> environment,
        Path outputDirectory)
        throws InterruptedException {
        if (sandbox.getRuntimeHandle() == null) {
            throw new IllegalStateException("沙箱缺少底层容器编号");
        }
        UUID executionId = UUID.randomUUID();
        Map<String, String> markedEnvironment = new HashMap<>(environment);
        markedEnvironment.put(DockerExecutionProcesses.EXECUTION_ID, executionId.toString());
        return executeMarked(sandbox, workingDirectory, command, timeout, markedEnvironment, outputDirectory, executionId);
    }

    @Override
    public String stageFullLog(SandboxAllocation sandbox, UUID executionId, Path outputDirectory) {
        if (sandbox == null || sandbox.getRuntimeHandle() == null) {
            throw new IllegalStateException("Sandbox container handle is missing");
        }
        String fileName = "qgents-cmd-" + executionId + ".log";
        String containerPath = "/tmp/" + fileName;
        try (InputStream tar =
            CommandOutput.openFullLogTar(
                outputDirectory, fileName, properties.containerUid(), properties.containerGid())) {
            // Docker 的归档复制可能写到挂载点下层，必须在运行中的容器内解包到 tmpfs。
            String execId = docker.execCreateCmd(sandbox.getRuntimeHandle())
                .withAttachStdin(true)
                .withAttachStderr(true)
                .withEnv(List.of(DockerExecutionProcesses.EXECUTION_ID + "=" + executionId))
                // 每次读取一个 512 字节块，避免短归档等待 Docker Exec 关闭 stdin。
                .withCmd(DockerExecutionProcesses.launch(List.of("tar", "-xb", "1", "-C", "/tmp", "-f", "-")))
                .exec().getId();
            try (var callback =
                new ExecStartResultCallback(OutputStream.nullOutputStream(), OutputStream.nullOutputStream())) {
                if (!docker.execStartCmd(execId).withStdIn(tar).exec(callback).awaitCompletion(30, TimeUnit.SECONDS)) {
                    throw new IOException("Sandbox log extraction timed out");
                }
            }
            if (!Long.valueOf(0).equals(docker.inspectExecCmd(execId).exec().getExitCodeLong())) {
                throw new IOException("Sandbox log extraction failed");
            }
            return containerPath;
        } catch (InterruptedException | IOException | DockerException | java.io.UncheckedIOException exception) {
            if (exception instanceof InterruptedException) Thread.currentThread().interrupt();
            try {
                DockerExecutionProcesses.stop(docker, sandbox.getRuntimeHandle(), executionId);
            } catch (SandboxException cleanupFailure) {
                exception.addSuppressed(cleanupFailure);
            }
            log.warn(
                "sandbox full log copy failed executionId={} sandboxId={} category={}",
                executionId,
                sandbox.getId(),
                exception.getClass().getSimpleName());
            throw new LogStagingException(exception);
        }
    }

    private CommandExecutionResult executeMarked(
        SandboxAllocation sandbox,
        String workingDirectory,
        List<String> command,
        Duration timeout,
        Map<String, String> environment,
        Path outputDirectory,
        UUID executionId)
        throws InterruptedException {
        String execId;
        try {
            execId =
                docker.execCreateCmd(sandbox.getRuntimeHandle())
                    .withAttachStdout(true)
                    .withAttachStderr(true)
                    .withWorkingDir(workingDirectory)
                    .withEnv(
                        environment.entrySet().stream()
                            .map(e -> e.getKey() + "=" + e.getValue())
                            .toList())
                    .withCmd(DockerExecutionProcesses.launch(command))
                    .exec()
                    .getId();
        } catch (RuntimeException exception) {
            throw dockerFailure("create", sandbox, exception);
        }
        LimitedOutputStream stdout =
            new LimitedOutputStream(
                properties.getMaxOutputBytes(),
                outputDirectory == null ? null : outputDirectory.resolve("stdout"));
        LimitedOutputStream stderr =
            new LimitedOutputStream(
                properties.getMaxOutputBytes(),
                outputDirectory == null ? null : outputDirectory.resolve("stderr"));
        try (stdout;
             stderr;
             ExecStartResultCallback callback = new ExecStartResultCallback(stdout, stderr)) {
            boolean completed =
                docker.execStartCmd(execId)
                    .exec(callback)
                    .awaitCompletion(timeout.toMillis(), TimeUnit.MILLISECONDS);
            if (!completed) {
                throw new InterruptedException("Docker Exec 执行超时");
            }
        } catch (InterruptedException exception) {
            DockerExecutionProcesses.stop(docker, sandbox.getRuntimeHandle(), executionId);
            throw exception;
        } catch (Exception exception) {
            DockerExecutionProcesses.stop(docker, sandbox.getRuntimeHandle(), executionId);
            throw dockerFailure("start", sandbox, exception);
        }
        Long exitCode;
        try {
            exitCode = docker.inspectExecCmd(execId).exec().getExitCodeLong();
        } catch (RuntimeException exception) {
            throw dockerFailure("inspect", sandbox, exception);
        }
        return new CommandExecutionResult(
            exitCode == null ? -1 : exitCode.intValue(), stdout.lines(), stderr.lines());
    }

    /**
     * Docker 异常只记录内部类别，接口统一返回稳定错误码，避免把引擎详情或宿主路径暴露给用户。
     */
    private SandboxException dockerFailure(
        String phase, SandboxAllocation sandbox, Throwable exception) {
        log.warn(
            "docker exec failed phase={} sandboxId={} category={}",
            phase,
            sandbox == null ? null : sandbox.getId(),
            exception.getClass().getSimpleName());
        return new SandboxException(
            org.springframework.http.HttpStatus.BAD_GATEWAY,
            "DOCKER_EXEC_FAILED",
            "Docker Exec 执行失败");
    }
}
