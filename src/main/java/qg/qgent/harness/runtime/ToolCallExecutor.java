package qg.qgent.harness.runtime;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.MDC;
import qg.qgent.harness.entity.AgentRunToolEntity;
import qg.qgent.harness.metrics.HarnessMetrics;
import qg.qgent.harness.model.ModelMessage.ToolCall;
import qg.qgent.harness.model.ModelMessage.ToolResponse;
import qg.qgent.harness.tool.ToolCallback;
import qg.qgent.harness.tool.ToolOutput;
import qg.qgent.sandbox.dto.SandboxExecutionContext;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;

/**
 * 连续的并行工具使用有界执行池；其他调用形成屏障，结果保持模型顺序。
 * 能否并行由 {@link ToolCallback#parallel(String)} 按本次调用参数判定。
 */
final class ToolCallExecutor {
    private final ObjectMapper json;
    private final int maxParallel;
    private final HarnessMetrics metrics;

    ToolCallExecutor(ObjectMapper json, int maxParallel) {
        this(json, maxParallel, HarnessMetrics.noop());
    }

    ToolCallExecutor(ObjectMapper json, int maxParallel, HarnessMetrics metrics) {
        if (maxParallel < 1 || maxParallel > 16)
            throw new IllegalArgumentException("max-parallel-tool-calls 必须为 1～16");
        this.json = json;
        this.maxParallel = maxParallel;
        this.metrics = metrics;
    }

    Result execute(
        Long runId,
        List<ToolCall> calls,
        Map<String, ToolCallback> callbacks,
        BooleanSupplier cancelled) {
        return execute(runId, calls, callbacks, cancelled, RunStreamSink.NONE);
    }

    Result execute(
        Long runId,
        List<ToolCall> calls,
        Map<String, ToolCallback> callbacks,
        BooleanSupplier cancelled,
        RunStreamSink sink) {
        return SandboxExecutionContext.within(
            runId, () -> dispatch(runId, calls, callbacks, cancelled, sink));
    }

    private Result dispatch(
        Long runId,
        List<ToolCall> calls,
        Map<String, ToolCallback> callbacks,
        BooleanSupplier cancelled,
        RunStreamSink sink) {
        List<ToolResponse> results = new ArrayList<>(Collections.nCopies(calls.size(), null));
        java.util.concurrent.atomic.AtomicInteger invoked = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicInteger failed = new java.util.concurrent.atomic.AtomicInteger();
        Map<String, String> context = MDC.getCopyOfContextMap();
        try (ExecutorService pool =
                 Executors.newFixedThreadPool(
                     maxParallel, Thread.ofVirtual().name("agent-tool-", 0).factory())) {
            for (int next = 0; next < calls.size(); ) {
                if (stopped(cancelled)) return new Result(results, true, invoked.get(), failed.get());
                if (!parallel(callbacks, calls.get(next))) {
                    results.set(
                        next, invoke(runId, calls.get(next), callbacks, cancelled, sink, invoked, failed));
                    next++;
                    continue;
                }
                int end = next;
                while (end < calls.size() && parallel(callbacks, calls.get(end))) end++;
                if (parallel(
                    pool, calls, callbacks, next, end, results, cancelled, runId, context, sink, invoked, failed))
                    return new Result(results, true, invoked.get(), failed.get());
                next = end;
            }
        }
        return new Result(results, stopped(cancelled), invoked.get(), failed.get());
    }

    private boolean parallel(
        ExecutorService pool,
        List<ToolCall> calls,
        Map<String, ToolCallback> callbacks,
        int start,
        int end,
        List<ToolResponse> results,
        BooleanSupplier cancelled,
        Long runId,
        Map<String, String> context,
        RunStreamSink sink,
        java.util.concurrent.atomic.AtomicInteger invoked,
        java.util.concurrent.atomic.AtomicInteger failed) {
        var completed = new ExecutorCompletionService<CompletedCall>(pool);
        int next = start, active = 0;
        boolean stopped = false;
        while (next < end || active > 0) {
            stopped |= stopped(cancelled);
            while (!stopped && next < end && active < maxParallel) {
                int index = next++;
                completed.submit(() -> {
                    Map<String, String> previousContext = MDC.getCopyOfContextMap();
                    setMdc(context);
                    try {
                        return SandboxExecutionContext.within(
                            runId,
                            () ->
                                new CompletedCall(
                                    index,
                                    invoke(
                                        runId,
                                        calls.get(index),
                                        callbacks,
                                        cancelled,
                                        sink,
                                        invoked,
                                        failed)));
                    } finally {
                        setMdc(previousContext);
                    }
                });
                active++;
                stopped |= stopped(cancelled);
            }
            if (active == 0) break;
            try {
                var future = completed.poll(100, TimeUnit.MILLISECONDS);
                if (future == null) continue;
                CompletedCall result = future.get();
                results.set(result.index(), result.response());
                active--;
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                return true;
            } catch (ExecutionException exception) {
                throw new IllegalStateException("工具调度失败", exception.getCause());
            }
        }
        // 取消后不补入新调用，已启动的调用全部结算后才释放根运行环境。
        return stopped;
    }

    private ToolResponse invoke(
        Long runId,
        ToolCall call,
        Map<String, ToolCallback> callbacks,
        BooleanSupplier cancelled,
        RunStreamSink sink,
        java.util.concurrent.atomic.AtomicInteger invoked,
        java.util.concurrent.atomic.AtomicInteger failed) {
        invoked.incrementAndGet();
        long startNanos = System.nanoTime();
        sink.toolStarted(call.id(), call.name(), call.arguments());
        // 未知工具与异常一定是失败；正常返回时只信 ToolResult 的 ok 字段，其他结果不声称成功。
        String state = AgentRunToolEntity.STATE_FAILED;
        String errorCode = "TOOL_FAILED";
        String outcome = "error";
        // 声明在 try 之外：finally 要用到最后的结果，未正常返回时按空结果上报。
        String result = null;
        try {
            ToolCallback callback = callbacks.get(call.name());
            if (callback == null) {
                outcome = "unknown";
                errorCode = "TOOL_NOT_FOUND";
                result = ToolOutput.error(errorCode, "Unknown tool: " + call.name()).text();
            } else {
                try {
                    ToolOutput output =
                        SandboxExecutionContext.within(
                            runId, call.id(), () -> invokeCallback(callback, call.arguments()));
                    result = output.text();
                    switch (output.status()) {
                        case OK -> {
                            state = AgentRunToolEntity.STATE_OK;
                            errorCode = null;
                            outcome = "ok";
                        }
                        case DONE -> {
                            state = AgentRunToolEntity.STATE_DONE;
                            errorCode = null;
                            outcome = "ok";
                        }
                        case FAILED -> {
                            if (stopped(cancelled)) {
                                state = AgentRunToolEntity.STATE_CANCELLED;
                                errorCode = null;
                                outcome = "cancelled";
                            } else {
                                state = AgentRunToolEntity.STATE_FAILED;
                                errorCode = output.errorCode();
                                outcome = "error";
                            }
                        }
                    }
                } catch (RuntimeException exception) {
                    if (stopped(cancelled)) {
                        state = AgentRunToolEntity.STATE_CANCELLED;
                        errorCode = null;
                        outcome = "cancelled";
                        result = ToolOutput.error("RUN_CANCELLED", "Agent run cancelled").text();
                    } else {
                        state = AgentRunToolEntity.STATE_FAILED;
                        outcome = "error";
                        // 已知业务错误保留稳定错误码，便于模型按代码而不是文案判断处置方式
                        errorCode =
                            exception instanceof qg.qgent.common.web.ApiException api
                                ? api.code()
                                : exception instanceof IllegalArgumentException
                                    ? "INVALID_ARGUMENT"
                                    : "TOOL_FAILED";
                        String message =
                            exception.getMessage() == null || exception.getMessage().isBlank()
                                ? "Tool execution failed"
                                : exception.getMessage();
                        result = ToolOutput.error(errorCode, message).text();
                    }
                }
            }
        } finally {
            if (AgentRunToolEntity.STATE_FAILED.equals(state)) {
                failed.incrementAndGet();
            }
            metrics.recordToolCall(call.name(), outcome, System.nanoTime() - startNanos);
            sink.toolFinished(call.id(), call.name(), state, errorCode, result);
        }
        return new ToolResponse(call.id(), call.name(), result);
    }

    private ToolOutput invokeCallback(ToolCallback callback, String arguments) {
        if (callback.structured()) {
            return callback.execute(arguments);
        }
        String raw = callback.call(arguments);
        JsonNode node = parseJson(raw);
        Boolean ok = extractOk(node);
        if (Boolean.TRUE.equals(ok)) {
            return ToolOutput.ok(raw);
        }
        if (Boolean.FALSE.equals(ok)) {
            return ToolOutput.errorRaw(extractErrorCode(node), raw);
        }
        return ToolOutput.done(raw);
    }

    private JsonNode parseJson(String result) {
        if (result == null) return null;
        try {
            return json.readTree(result);
        } catch (JsonProcessingException exception) {
            return null;
        }
    }

    /**
     * 工具结果里显式的 ok 字段；不是 ToolResult 形状时返回 null，由日志与前端按中性状态记录。
     */
    private static Boolean extractOk(JsonNode node) {
        var ok = node == null ? null : node.get("ok");
        return ok != null && ok.isBoolean() ? ok.booleanValue() : null;
    }

    private static String extractErrorCode(JsonNode node) {
        var code = node == null ? null : node.get("errorCode");
        if (code == null || !code.isTextual()) return null;
        String value = code.textValue().strip();
        return value.isEmpty() ? null : value;
    }

    private static boolean parallel(
        Map<String, ToolCallback> callbacks, ToolCall call) {
        ToolCallback callback = callbacks.get(call.name());
        return callback != null && callback.parallel(call.arguments());
    }

    private static boolean stopped(BooleanSupplier cancelled) {
        return Thread.currentThread().isInterrupted() || cancelled.getAsBoolean();
    }

    private static void setMdc(Map<String, String> context) {
        if (context == null) MDC.clear();
        else MDC.setContextMap(context);
    }

    record Result(List<ToolResponse> responses, boolean cancelled, int totalCalls, int failedCalls) {
        Result(List<ToolResponse> responses, boolean cancelled) {
            this(responses, cancelled, 0, 0);
        }
    }

    private record CompletedCall(int index, ToolResponse response) {
    }
}
