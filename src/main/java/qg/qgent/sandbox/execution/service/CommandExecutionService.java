package qg.qgent.sandbox.execution.service;

import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import qg.qgent.sandbox.config.SandboxProperties;
import qg.qgent.sandbox.exception.SandboxException;
import qg.qgent.sandbox.execution.handler.CommandRunTool;
import qg.qgent.sandbox.execution.output.CommandOutput;
import qg.qgent.sandbox.filesystem.service.WorkspacePathResolver;
import qg.qgent.sandbox.metrics.SandboxMetrics;
import qg.qgent.sandbox.runtime.SandboxAllocation;
import qg.qgent.sandbox.service.SandboxService;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Predicate;
import java.util.regex.Pattern;

@Service
@Slf4j
public class CommandExecutionService {
    private static final String TOOL_EXECUTION_TIMED_OUT = "TOOL_EXECUTION_TIMED_OUT";
    private static final String EXECUTION_QUEUE_UNAVAILABLE = "EXECUTION_QUEUE_UNAVAILABLE";
    private static final int MAX_FAILURE_REASON_LENGTH = 1024;
    private static final Pattern BEARER = Pattern.compile("(?i)\\bBearer\\s+[^\\s,;]+");
    private static final Pattern SENSITIVE_VALUE =
        Pattern.compile("(?i)\\b(token|password|secret|api[-_]?key|authorization)\\b\\s*[:=]\\s*([^\\s,;}]*)");
    private static final Pattern WINDOWS_HOST_PATH =
        Pattern.compile("(?i)(?<![A-Za-z0-9_])(?:[A-Za-z]:[\\\\/])[^\\s,;\\\"']+");
    private static final Pattern UNIX_HOST_PATH =
        Pattern.compile("(?<![A-Za-z0-9_/:])/(?:home|Users|root|tmp|var|etc|opt|srv)(?:/[^\\s,;\\\"']*)?");

    private final SandboxService sandboxes;
    private final WorkspacePathResolver paths;
    private final CommandRunTool commands;
    private final SandboxProperties properties;
    private final ExecutorService sandboxExecutionPool;
    private final SandboxMetrics metrics;
    private final Map<UUID, PendingCommand> active = new ConcurrentHashMap<>();

    public CommandExecutionService(
        SandboxService sandboxes,
        WorkspacePathResolver paths,
        CommandRunTool commands,
        SandboxProperties properties,
        ExecutorService sandboxExecutionPool,
        SandboxMetrics metrics) {
        this.sandboxes = sandboxes;
        this.paths = paths;
        this.commands = commands;
        this.properties = properties;
        this.sandboxExecutionPool = sandboxExecutionPool;
        this.metrics = metrics;
        metrics.bindActiveCommands(active::size);
    }

    public PendingCommand start(
        UUID sandboxId, Long agentRunId, String directory, List<String> command,
        Duration timeout, Map<String, String> environment) {
        if (command == null || command.isEmpty()) throw new IllegalArgumentException("命令不能为空");
        SandboxAllocation sandbox = sandboxes.findAllocation(sandboxId);
        // Admission and destruction share the allocation lock, so no worker can start after the drain.
        synchronized (sandbox) {
            sandboxes.findAllocation(sandboxId);
            var pending = new PendingCommand(sandbox, agentRunId, directory, command, timeout, environment);
            active.put(pending.id(), pending);
            try {
                sandboxExecutionPool.execute(pending::run);
            } catch (RejectedExecutionException exception) {
                active.remove(pending.id(), pending);
                metrics.recordCommand("rejected", 0L);
                throw new SandboxException(
                    HttpStatus.SERVICE_UNAVAILABLE, EXECUTION_QUEUE_UNAVAILABLE, "命令执行队列暂时不可用");
            }
            return pending;
        }
    }

    public CommandExecution await(PendingCommand pending, Duration wait) {
        try {
            try {
                return pending.task.get(wait.toNanos(), TimeUnit.NANOSECONDS);
            } catch (TimeoutException exception) {
                pending.cancel();
                return pending.task.get();
            }
        } catch (CancellationException exception) {
            return new CommandExecution(CommandExecution.Status.CANCELLED, null,
                commands.output(pending.sandbox, pending.id(), pending.workspace, pending.environment, false),
                "COMMAND_CANCELLED", null);
        } catch (InterruptedException exception) {
            pending.cancel();
            Thread.currentThread().interrupt();
            throw new IllegalStateException("等待命令执行被中断", exception);
        } catch (ExecutionException exception) {
            throw new IllegalStateException("命令执行失败", exception.getCause());
        }
    }

    public void cancel(UUID executionId) {
        PendingCommand pending = active.get(executionId);
        if (pending != null) pending.cancel();
    }

    public void destroySandbox(UUID sandboxId) {
        var sandbox = sandboxes.find(sandboxId).orElse(null);
        if (sandbox == null) return;
        synchronized (sandbox) {
            stopAndAwait(item -> sandboxId.equals(item.sandbox.getId()));
            // The workspace file lock used by destroy requires the interrupt flag to be clear.
            boolean interrupted = Thread.interrupted();
            try {
                sandboxes.destroy(sandboxId);
            } finally {
                if (interrupted) Thread.currentThread().interrupt();
            }
        }
    }

    public void drainSandbox(UUID sandboxId) {
        var sandbox = sandboxes.findAllocation(sandboxId);
        synchronized (sandbox) {
            stopAndAwait(item -> sandboxId.equals(item.sandbox.getId()));
            sandboxes.stopProcesses(sandbox);
        }
    }

    public void stopAndAwaitByAgentRun(Long agentRunId) {
        stopAndAwait(item -> agentRunId.equals(item.agentRunId));
    }

    public void cancelByAgentRun(Long agentRunId) {
        active.values().forEach(item -> {
            if (agentRunId.equals(item.agentRunId)) item.cancel();
        });
    }

    private void stopAndAwait(Predicate<PendingCommand> matches) {
        List<PendingCommand> pending = active.values().stream().filter(matches).toList();
        pending.forEach(PendingCommand::cancel);
        pending.forEach(item -> item.workerExited.join());
    }

    private CommandExecution runCommand(PendingCommand pending, String directory, List<String> command,
                                        Duration requestedTimeout) throws InterruptedException {
        var sandbox = pending.sandbox;
        UUID id = pending.id();
        log.debug("command start executionId={} sandboxId={} agentRunId={}", id, sandbox.getId(), pending.agentRunId);
        try {
            Duration timeout = cappedTimeout(requestedTimeout, sandbox.getExecutionTimeout());
            var outcome = commands.run(sandbox, pending.workspace, directory, command, timeout, pending.environment, id);
            return new CommandExecution(CommandExecution.Status.SUCCEEDED, outcome.exitCode(), outcome.output(), null, null);
        } catch (InterruptedException exception) {
            // Docker has already stopped the command. Only a timeout should archive the tail.
            if (pending.task.isCancelled() || Thread.currentThread().isInterrupted()) throw exception;
            var output = commands.output(sandbox, id, pending.workspace, pending.environment, pending.environment.isEmpty());
            return new CommandExecution(CommandExecution.Status.TIMED_OUT, null, output,
                TOOL_EXECUTION_TIMED_OUT, "工具执行超时或被中断");
        } catch (RuntimeException exception) {
            String code = failureCode(exception);
            String reason = failureReason(exception, pending.environment);
            log.error("command failed executionId={} sandboxId={} agentRunId={} failureCode={} category={} failureReason={}",
                id, sandbox.getId(), pending.agentRunId, code, exception.getClass().getSimpleName(), reason);
            return new CommandExecution(CommandExecution.Status.FAILED, null,
                commands.output(sandbox, id, pending.workspace, pending.environment, false), code, reason);
        }
    }

    private Duration cappedTimeout(Duration requested, Duration sandboxLimit) {
        Duration effective = requested == null || requested.compareTo(sandboxLimit) > 0 ? sandboxLimit : requested;
        Duration maximum = properties.getMaxExecutionTimeout();
        return effective.compareTo(maximum) <= 0 ? effective : maximum;
    }

    private static String failureCode(RuntimeException exception) {
        if (exception instanceof SandboxException sandboxException) return sandboxException.getCode();
        if (exception instanceof IllegalArgumentException) return "TOOL_ARGUMENT_INVALID";
        return "TOOL_EXECUTION_FAILED";
    }

    private static String failureReason(RuntimeException exception, Map<String, String> environment) {
        if (!(exception instanceof SandboxException || exception instanceof IllegalArgumentException)
            || exception.getMessage() == null || exception.getMessage().isBlank()) {
            return "工具执行失败";
        }
        String sanitized = CommandOutput.redact(exception.getMessage(), environment);
        sanitized = BEARER.matcher(sanitized).replaceAll("Bearer [redacted]");
        sanitized = SENSITIVE_VALUE.matcher(sanitized).replaceAll("$1=[redacted]");
        sanitized = WINDOWS_HOST_PATH.matcher(sanitized).replaceAll("[host path omitted]");
        sanitized = UNIX_HOST_PATH.matcher(sanitized).replaceAll("[host path omitted]");
        sanitized = sanitized.replaceAll("[\\r\\n]+", " ").strip();
        return sanitized.length() <= MAX_FAILURE_REASON_LENGTH
            ? sanitized
            : sanitized.substring(0, MAX_FAILURE_REASON_LENGTH - 3) + "...";
    }

    public final class PendingCommand {
        // Output files can outlive the process, so their IDs must survive restarts without reuse.
        private final UUID id = UUID.randomUUID();
        private final SandboxAllocation sandbox;
        private final Long agentRunId;
        private final Path workspace;
        private final Map<String, String> environment;
        private final FutureTask<CommandExecution> task;
        // FutureTask cancellation wakes callers before Docker interruption cleanup finishes.
        private final CompletableFuture<Void> workerExited = new CompletableFuture<>();
        private boolean started;
        private long startedNanos;

        private PendingCommand(SandboxAllocation sandbox, Long agentRunId, String directory,
                               List<String> command, Duration timeout, Map<String, String> environment) {
            this.sandbox = sandbox;
            this.agentRunId = agentRunId;
            this.workspace = paths.resolveLocal(sandbox.getWorkspaceStorageKey());
            this.environment = Map.copyOf(environment);
            List<String> arguments = List.copyOf(command);
            Map<String, String> context = MDC.getCopyOfContextMap();
            this.task = new FutureTask<>(() -> {
                Map<String, String> previous = MDC.getCopyOfContextMap();
                setMdc(context);
                try {
                    return runCommand(this, directory, arguments, timeout);
                } finally {
                    setMdc(previous);
                }
            });
        }

        public UUID id() {
            return id;
        }

        private void run() {
            synchronized (this) {
                if (task.isCancelled()) return;
                started = true;
                startedNanos = System.nanoTime();
            }
            try {
                task.run();
                if (!task.isCancelled()) {
                    String outcome = task.state() == FutureTask.State.SUCCESS
                        ? task.resultNow().status().metricOutcome() : "failed";
                    metrics.recordCommand(outcome, System.nanoTime() - startedNanos);
                }
            } finally {
                exited();
            }
        }

        private synchronized void cancel() {
            if (task.cancel(true)) {
                metrics.recordCommand("cancelled", started ? System.nanoTime() - startedNanos : 0L);
                if (!started) exited();
            }
        }

        private void exited() {
            active.remove(id, this);
            workerExited.complete(null);
        }
    }

    private static void setMdc(Map<String, String> context) {
        if (context == null) MDC.clear();
        else MDC.setContextMap(context);
    }
}
