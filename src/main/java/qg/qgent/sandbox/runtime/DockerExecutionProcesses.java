package qg.qgent.sandbox.runtime;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.exception.DockerException;
import com.github.dockerjava.core.command.ExecStartResultCallback;
import qg.qgent.sandbox.exception.SandboxException;

import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.springframework.http.HttpStatus.BAD_GATEWAY;

final class DockerExecutionProcesses {
    static final String EXECUTION_ID = "QGENTS_EXECUTION_ID";
    private static final String SCRIPT = loadScript();

    private DockerExecutionProcesses() {}

    static String[] launch(List<String> command) {
        List<String> arguments = new ArrayList<>(List.of("/usr/bin/python3", "-IS", "-c", SCRIPT, "launch"));
        arguments.addAll(command);
        return arguments.toArray(String[]::new);
    }

    static void stop(DockerClient docker, String containerId, UUID executionId) {
        List<String> arguments = new ArrayList<>(List.of("/usr/bin/python3", "-IS", "-c", SCRIPT, "stop"));
        if (executionId != null) arguments.add(executionId.toString());
        // FutureTask cancellation may interrupt a worker that is already cleaning up a timeout.
        boolean interrupted = Thread.interrupted();
        try {
            while (true) {
                try {
                    stop(docker, containerId, arguments);
                    return;
                } catch (InterruptedException exception) {
                    interrupted = true;
                }
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    private static void stop(DockerClient docker, String containerId, List<String> arguments)
        throws InterruptedException {
        try {
            String execId = docker.execCreateCmd(containerId)
                .withAttachStderr(true)
                .withCmd(arguments.toArray(String[]::new))
                .exec().getId();
            try (var callback =
                     new ExecStartResultCallback(OutputStream.nullOutputStream(), OutputStream.nullOutputStream())) {
                if (docker.execStartCmd(execId).exec(callback).awaitCompletion(6, TimeUnit.SECONDS)
                    && Long.valueOf(0).equals(docker.inspectExecCmd(execId).exec().getExitCodeLong())) {
                    return;
                }
            }
        } catch (IOException | DockerException exception) {
            throw cleanupFailure(exception);
        }
        throw cleanupFailure(null);
    }

    private static SandboxException cleanupFailure(Throwable cause) {
        return new SandboxException(
            BAD_GATEWAY, "DOCKER_PROCESS_CLEANUP_FAILED", "无法停止沙箱命令进程", cause);
    }

    private static String loadScript() {
        try (var stream = DockerExecutionProcesses.class.getResourceAsStream("/sandbox/command-processes.py")) {
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException exception) {
            throw new UncheckedIOException(exception);
        }
    }
}
