package qg.qgent.harness.runtime;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;

import static org.assertj.core.api.Assertions.*;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.MDC;
import qg.qgent.harness.model.ModelMessage.ToolCall;
import qg.qgent.harness.tool.ToolCallback;
import qg.qgent.harness.tool.ToolOutput;
import qg.qgent.sandbox.dto.SandboxExecutionContext;
import qg.qgent.support.TestIds;

@Timeout(10)
class ToolCallExecutorTest {
    private final ToolCallExecutor executor = new ToolCallExecutor(2);

    @Test
    void replenishesAfterAnyCompletionAndReturnsModelOrderWithinLimit() throws Exception {
        var releaseFirst = new CountDownLatch(1);
        var firstStarted = new CountDownLatch(1);
        var thirdStarted = new CountDownLatch(1);
        var active = new AtomicInteger();
        var peak = new AtomicInteger();
        ToolCallback read =
                callback(
                        "read",
                        true,
                        input -> {
                            int count = active.incrementAndGet();
                            peak.accumulateAndGet(count, Math::max);
                            try {
                                if (input.equals("0")) {
                                    firstStarted.countDown();
                                    await(releaseFirst);
                                } else await(firstStarted);
                                if (input.equals("2")) thirdStarted.countDown();
                                return input;
                            } finally {
                                active.decrementAndGet();
                            }
                        });
        try (var caller = Executors.newSingleThreadExecutor()) {
            var running =
                    caller.submit(() ->
                            executor.execute(
                                    TestIds.next(),
                                    List.of(
                                            call("0", "read"),
                                            call("1", "read"),
                                            call("2", "read"),
                                            call("3", "read")),
                                    Map.of("read", read),
                                    () -> false));
            try {
                await(thirdStarted);
                assertThat(running.isDone()).isFalse();
                assertThat(peak.get()).isEqualTo(2);
            } finally {
                releaseFirst.countDown();
            }
            var result = running.get(5, TimeUnit.SECONDS);
            assertThat(result.cancelled()).isFalse();
            assertThat(result.responses())
                    .extracting(r -> r.id())
                    .containsExactly("0", "1", "2", "3");
            assertThat(result.responses())
                    .extracting(r -> r.responseData())
                    .containsExactly("0", "1", "2", "3");
            assertThat(peak.get()).isEqualTo(2);
        }
    }

    @Test
    void exclusiveCallsWaitForPriorReadsAndFinishBeforeLaterReads() throws Exception {
        var started = new CountDownLatch(2);
        var release = new CountDownLatch(1);
        var finished = new AtomicInteger();
        var written = new AtomicBoolean();
        ToolCallback read =
                callback(
                        "read",
                        true,
                        input -> {
                            if (input.equals("after")) {
                                assertThat(written.get()).isTrue();
                                return input;
                            }
                            started.countDown();
                            await(release);
                            assertThat(written.get()).isFalse();
                            finished.incrementAndGet();
                            return input;
                        });
        ToolCallback write =
                callback(
                        "write",
                        false,
                        input -> {
                            assertThat(finished.get()).isEqualTo(2);
                            written.set(true);
                            return "written";
                        });
        try (var caller = Executors.newSingleThreadExecutor()) {
            var running =
                    caller.submit(() ->
                            executor.execute(
                                    TestIds.next(),
                                    List.of(
                                            call("a", "read"),
                                            call("b", "read"),
                                            call("write", "write"),
                                            call("after", "read")),
                                    Map.of("read", read, "write", write),
                                    () -> false));
            try {
                await(started);
                assertThat(written.get()).isFalse();
            } finally {
                release.countDown();
            }
            assertThat(running.get(5, TimeUnit.SECONDS).responses()).hasSize(4);
            assertThat(written.get()).isTrue();
        }
    }

    @Test
    void conditionalParallelKeepsNonMatchingCallsAsBarriers() throws Exception {
        var started = new CountDownLatch(2);
        var release = new CountDownLatch(1);
        var finished = new AtomicInteger();
        var written = new AtomicBoolean();
        ToolCallback api =
                ToolCallback.of(
                        "api",
                        "api",
                        JsonNodeFactory.instance.objectNode(),
                        arguments -> arguments.startsWith("GET "),
                        arguments -> {
                            if (arguments.equals("POST /pulls")) {
                                assertThat(finished.get()).isEqualTo(2);
                                written.set(true);
                                return ToolOutput.ok(arguments);
                            }
                            if (arguments.equals("GET after")) {
                                assertThat(written.get()).isTrue();
                                return ToolOutput.ok(arguments);
                            }
                            started.countDown();
                            try {
                                await(release);
                            } catch (InterruptedException exception) {
                                Thread.currentThread().interrupt();
                                throw new IllegalStateException(exception);
                            }
                            assertThat(written.get()).isFalse();
                            finished.incrementAndGet();
                            return ToolOutput.ok(arguments);
                        });
        try (var caller = Executors.newSingleThreadExecutor()) {
            var running =
                    caller.submit(() ->
                            executor.execute(
                                    TestIds.next(),
                                    List.of(
                                            new ToolCall("a", "api", "GET pulls"),
                                            new ToolCall("b", "api", "GET issues"),
                                            new ToolCall("w", "api", "POST /pulls"),
                                            new ToolCall("c", "api", "GET after")),
                                    Map.of("api", api),
                                    () -> false));
            try {
                await(started);
                assertThat(written.get()).isFalse();
            } finally {
                release.countDown();
            }
            assertThat(running.get(5, TimeUnit.SECONDS).responses()).hasSize(4);
            assertThat(written.get()).isTrue();
        }
    }

    @Test
    void failedAndUnknownCallsRetainTheirOwnIdsWithoutDroppingOtherResults() {
        ToolCallback broken =
                callback(
                        "broken",
                        true,
                        input -> {
                            throw new IllegalArgumentException("bad arguments");
                        });
        ToolCallback read = callback("read", true, input -> "ok");
        var result =
                executor.execute(
                        TestIds.next(),
                        List.of(call("0", "broken"), call("1", "read"), call("2", "missing")),
                        Map.of("broken", broken, "read", read),
                        () -> false);
        assertThat(result.responses()).extracting(r -> r.id()).containsExactly("0", "1", "2");
        assertThat(result.responses().get(0).responseData())
                .isEqualTo("Error [INVALID_ARGUMENT]: bad arguments");
        assertThat(result.responses().get(1).responseData()).isEqualTo("ok");
        assertThat(result.responses().get(2).responseData())
                .isEqualTo("Error [TOOL_NOT_FOUND]: Unknown tool: missing");
    }

    @Test
    void cancellationStopsReplenishmentAndDrainsAlreadyStartedCalls() throws Exception {
        var started = new CountDownLatch(2);
        var releaseFirst = new CountDownLatch(1);
        var releaseSecond = new CountDownLatch(1);
        var firstFinished = new CountDownLatch(1);
        var cancelled = new AtomicBoolean();
        var count = new AtomicInteger();
        ToolCallback read =
                callback(
                        "read",
                        true,
                        input -> {
                            count.incrementAndGet();
                            started.countDown();
                            if (input.equals("0")) {
                                await(releaseFirst);
                                firstFinished.countDown();
                            } else await(releaseSecond);
                            return input;
                        });
        try (var caller = Executors.newSingleThreadExecutor()) {
            var running =
                    caller.submit(() ->
                            executor.execute(
                                    TestIds.next(),
                                    List.of(
                                            call("0", "read"),
                                            call("1", "read"),
                                            call("2", "read")),
                                    Map.of("read", read),
                                    cancelled::get));
            try {
                await(started);
                cancelled.set(true);
                releaseFirst.countDown();
                await(firstFinished);
                assertThat(running.isDone()).isFalse();
            } finally {
                releaseFirst.countDown();
                releaseSecond.countDown();
            }
            assertThat(running.get(5, TimeUnit.SECONDS).cancelled()).isTrue();
            assertThat(count.get()).isEqualTo(2);
        }
    }

    @Test
    void propagatesRunIdentityAndLoggingContextToEveryParallelCall() {
        Long runId = TestIds.next();
        Map<String, String> previous = MDC.getCopyOfContextMap();
        MDC.put("requestId", "parallel-request");
        try {
            ToolCallback read =
                    callback(
                            "read",
                            true,
                            input -> {
                                assertThat(SandboxExecutionContext.currentAgentRunId())
                                        .isEqualTo(runId);
                                assertThat(MDC.get("requestId")).isEqualTo("parallel-request");
                                return input;
                            });
            var result =
                    executor.execute(
                            runId,
                            List.of(call("0", "read"), call("1", "read")),
                            Map.of("read", read),
                            () -> false);
            assertThat(result.responses())
                    .extracting(r -> r.responseData())
                    .containsExactly("0", "1");
            assertThat(SandboxExecutionContext.currentAgentRunId()).isNull();
            assertThat(MDC.get("requestId")).isEqualTo("parallel-request");
        } finally {
            if (previous == null) MDC.clear();
            else MDC.setContextMap(previous);
        }
    }

    @Test
    void reportsToolLifecycleWithCallIdsAndFailureOutcome() {
        var events = new java.util.ArrayList<String>();
        var outputs = new java.util.HashMap<String, String>();
        RunStreamSink sink =
                new RunStreamSink() {
                    public void roundStarted() {}

                    public void delta(String text) {}

                    public void toolStarted(String toolCallId, String toolName, String input) {
                        events.add("started:" + toolCallId + ":" + toolName + ":" + input);
                    }

                    public void toolFinished(
                            String toolCallId,
                            String toolName,
                            String state,
                            String errorCode,
                            String output) {
                        events.add(
                                "finished:"
                                        + toolCallId
                                        + ":"
                                        + toolName
                                        + ":"
                                        + state
                                        + ":"
                                        + errorCode);
                        outputs.put(toolCallId, output);
                    }

                    public void finished() {}
                };
        ToolCallback failing =
                callback(
                        "boom",
                        false,
                        input -> {
                            throw new IllegalStateException("炸了");
                        });
        ToolCallback softFailure =
                ToolCallback.of("soft", "soft", JsonNodeFactory.instance.objectNode(), false, input -> ToolOutput.error("X", "soft failed"));
        ToolCallback success = ToolCallback.of("good", "good", JsonNodeFactory.instance.objectNode(), false, input -> ToolOutput.ok("good output"));
        ToolCallback neutral = ToolCallback.of("plain", "plain", JsonNodeFactory.instance.objectNode(), false, input -> ToolOutput.done("{\"value\":42}"));

        var result =
                executor.execute(
                        TestIds.next(),
                        List.of(
                                new ToolCall("call-x", "boom", "{}"),
                                new ToolCall("call-y", "missing", "{}"),
                                new ToolCall("call-z", "soft", "{}"),
                                new ToolCall("call-w", "good", "{}"),
                                new ToolCall("call-n", "plain", "{}")),
                        Map.of(
                                "boom", failing,
                                "soft", softFailure,
                                "good", success,
                                "plain", neutral),
                        () -> false,
                        sink);

        assertThat(result.responses())
                .extracting(r -> r.id())
                .containsExactly("call-x", "call-y", "call-z", "call-w", "call-n");
        assertThat(result.responses().get(0).responseData())
                .isEqualTo("Error [TOOL_FAILED]: Tool execution failed")
                .doesNotContain("炸了");
        assertThat(result.responses().get(1).responseData())
                .isEqualTo("Error [TOOL_NOT_FOUND]: Unknown tool: missing");
        assertThat(result.responses().get(2).responseData()).isEqualTo("Error [X]: soft failed");
        assertThat(result.responses().get(3).responseData()).isEqualTo("good output");
        assertThat(result.responses().get(4).responseData()).isEqualTo("{\"value\":42}");
        assertThat(events)
                .containsExactly(
                        "started:call-x:boom:{}",
                        "finished:call-x:boom:failed:TOOL_FAILED",
                        "started:call-y:missing:{}",
                        "finished:call-y:missing:failed:TOOL_NOT_FOUND",
                        "started:call-z:soft:{}",
                        "finished:call-z:soft:failed:X",
                        "started:call-w:good:{}",
                        "finished:call-w:good:ok:null",
                        "started:call-n:plain:{}",
                        "finished:call-n:plain:done:null");
        assertThat(outputs)
                .containsEntry("call-z", "Error [X]: soft failed")
                .containsEntry("call-w", "good output")
                .containsEntry("call-n", "{\"value\":42}");
        assertThat(outputs.get("call-x")).contains("TOOL_FAILED");
        assertThat(outputs.get("call-y")).contains("TOOL_NOT_FOUND");
    }

    @Test
    void extractsStructuredErrorCodeBeforeTruncationAndMapsApiExceptionCode() {
        var states = new java.util.HashMap<String, String>();
        var errorCodes = new java.util.HashMap<String, String>();
        RunStreamSink sink =
                new RunStreamSink() {
                    public void roundStarted() {}
                    public void delta(String text) {}
                    public void toolStarted(String toolCallId, String toolName, String input) {}
                    public void toolFinished(
                            String toolCallId,
                            String toolName,
                            String state,
                            String errorCode,
                            String output) {
                        states.put(toolCallId, state);
                        errorCodes.put(toolCallId, errorCode);
                    }
                    public void finished() {}
                };
        String hugePayload = "a".repeat(3000);
        ToolCallback hugeFailure =
                ToolCallback.of(
                        "edit_file",
                        "edit",
                        JsonNodeFactory.instance.objectNode(),
                        false,
                        input -> ToolOutput.errorRaw("EDIT_CONFLICT", hugePayload));
        ToolCallback apiFailure =
                callback(
                        "api_tool",
                        false,
                        input -> {
                            throw new qg.qgent.common.web.ApiException(
                                    org.springframework.http.HttpStatus.NOT_FOUND,
                                    "ATTACHMENT_NOT_FOUND",
                                    "附件不存在或无权访问");
                        });

        var result =
                executor.execute(
                        TestIds.next(),
                        List.of(
                                new ToolCall("call-huge", "edit_file", "{}"),
                                new ToolCall("call-api", "api_tool", "{}")),
                        Map.of("edit_file", hugeFailure, "api_tool", apiFailure),
                        () -> false,
                        sink);

        assertThat(result.failedCalls()).isEqualTo(2);
        assertThat(states)
                .containsEntry("call-huge", "failed")
                .containsEntry("call-api", "failed");
        assertThat(errorCodes)
                .containsEntry("call-huge", "EDIT_CONFLICT")
                .containsEntry("call-api", "ATTACHMENT_NOT_FOUND");
        assertThat(result.responses().get(1).responseData())
                .isEqualTo("Error [ATTACHMENT_NOT_FOUND]: Attachment does not exist or is not accessible")
                .doesNotContain("附件");
    }

    @Test
    void cancelledInFlightToolsSettleAsCancelledWithoutCountingAsFailed() {
        var states = new java.util.HashMap<String, String>();
        var errorCodes = new java.util.HashMap<String, String>();
        RunStreamSink sink =
                new RunStreamSink() {
                    public void roundStarted() {}
                    public void delta(String text) {}
                    public void toolStarted(String toolCallId, String toolName, String input) {}
                    public void toolFinished(
                            String toolCallId,
                            String toolName,
                            String state,
                            String errorCode,
                            String output) {
                        states.put(toolCallId, state);
                        errorCodes.put(toolCallId, errorCode);
                    }
                    public void finished() {}
                };
        AtomicBoolean cancelled = new AtomicBoolean();
        ToolCallback cancelledCommand =
                ToolCallback.of(
                        "run_command",
                        "run_command",
                        JsonNodeFactory.instance.objectNode(),
                        false,
                        input -> {
                            cancelled.set(true);
                            return ToolOutput.error("EXECUTION_CANCELLED", "Command cancelled");
                        });
        AtomicBoolean secondCancelled = new AtomicBoolean();
        ToolCallback interruptedTool =
                callback(
                        "slow_tool",
                        false,
                        input -> {
                            secondCancelled.set(true);
                            throw new IllegalStateException("等待命令执行被中断");
                        });

        var first =
                executor.execute(
                        TestIds.next(),
                        List.of(new ToolCall("call-cmd", "run_command", "{\"command\":\"sleep 30\"}")),
                        Map.of("run_command", cancelledCommand),
                        cancelled::get,
                        sink);
        var second =
                executor.execute(
                        TestIds.next(),
                        List.of(new ToolCall("call-slow", "slow_tool", "{}")),
                        Map.of("slow_tool", interruptedTool),
                        secondCancelled::get,
                        sink);

        assertThat(first.cancelled()).isTrue();
        assertThat(first.failedCalls()).isZero();
        assertThat(second.cancelled()).isTrue();
        assertThat(second.failedCalls()).isZero();
        assertThat(states)
                .containsEntry("call-cmd", "cancelled")
                .containsEntry("call-slow", "cancelled");
        assertThat(errorCodes)
                .containsEntry("call-cmd", null)
                .containsEntry("call-slow", null);
    }

    @Test
    void structuredToolOutputSeparatesModelTextFromInternalStateAndErrorCode() {
        var events = new java.util.ArrayList<String>();
        var outputs = new java.util.HashMap<String, String>();
        RunStreamSink sink =
                new RunStreamSink() {
                    public void roundStarted() {}

                    public void delta(String text) {}

                    public void toolStarted(String toolCallId, String toolName, String input) {}

                    public void toolFinished(
                            String toolCallId,
                            String toolName,
                            String state,
                            String errorCode,
                            String output) {
                        events.add(toolCallId + ":" + state + ":" + errorCode);
                        outputs.put(toolCallId, output);
                    }

                    public void finished() {}
                };
        ToolCallback okJsonLookingText =
                ToolCallback.of(
                        "read_memory",
                        "Read memory",
                        JsonNodeFactory.instance.objectNode(),
                        true,
                        args -> ToolOutput.ok("{\"ok\":false,\"errorCode\":\"NOT_AN_ERROR\"}"));
        ToolCallback plainFailure =
                ToolCallback.of(
                        "write_memory",
                        "Write memory",
                        JsonNodeFactory.instance.objectNode(),
                        false,
                        args -> ToolOutput.error("MEMORY_WRITE_FORBIDDEN", "Admin approval required"));
        ToolCallback rawFailure =
                ToolCallback.of(
                        "mcp_tool",
                        "External tool",
                        JsonNodeFactory.instance.objectNode(),
                        false,
                        args -> ToolOutput.errorRaw("MCP_TOOL_ERROR", "upstream rate limited"));
        ToolCallback doneOutput =
                ToolCallback.of(
                        "neutral_tool",
                        "Neutral",
                        JsonNodeFactory.instance.objectNode(),
                        false,
                        args -> ToolOutput.done("neutral body"));

        var result =
                executor.execute(
                        TestIds.next(),
                        List.of(
                                new ToolCall("c1", "read_memory", "{}"),
                                new ToolCall("c2", "write_memory", "{}"),
                                new ToolCall("c3", "mcp_tool", "{}"),
                                new ToolCall("c4", "neutral_tool", "{}")),
                        Map.of(
                                "read_memory", okJsonLookingText,
                                "write_memory", plainFailure,
                                "mcp_tool", rawFailure,
                                "neutral_tool", doneOutput),
                        () -> false,
                        sink);

        assertThat(result.failedCalls()).isEqualTo(2);
        assertThat(result.responses().get(0).responseData())
                .isEqualTo("{\"ok\":false,\"errorCode\":\"NOT_AN_ERROR\"}");
        assertThat(result.responses().get(1).responseData())
                .isEqualTo("Error [MEMORY_WRITE_FORBIDDEN]: Admin approval required");
        assertThat(result.responses().get(2).responseData())
                .isEqualTo("upstream rate limited");
        assertThat(result.responses().get(3).responseData())
                .isEqualTo("neutral body");
        assertThat(events)
                .containsExactly(
                        "c1:ok:null",
                        "c2:failed:MEMORY_WRITE_FORBIDDEN",
                        "c3:failed:MCP_TOOL_ERROR",
                        "c4:done:null");
        assertThat(outputs)
                .containsEntry("c1", "{\"ok\":false,\"errorCode\":\"NOT_AN_ERROR\"}")
                .containsEntry("c2", "Error [MEMORY_WRITE_FORBIDDEN]: Admin approval required")
                .containsEntry("c3", "upstream rate limited")
                .containsEntry("c4", "neutral body");
    }

    @Test
    void oneSlotAndUnmarkedToolsRemainSerialAndInvalidLimitsAreRejected() {
        var thread = Thread.currentThread();
        ToolCallback serial =
                callback(
                        "serial",
                        false,
                        input -> {
                            assertThat(Thread.currentThread()).isSameAs(thread);
                            return input;
                        });
        var one = new ToolCallExecutor(1);
        assertThat(
                        one.execute(
                                        TestIds.next(),
                                        List.of(call("0", "serial")),
                                        Map.of("serial", serial),
                                        () -> false)
                                .cancelled())
                .isFalse();
        assertThatThrownBy(() -> new ToolCallExecutor(0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ToolCallExecutor(17))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static ToolCall call(String id, String name) {
        return new ToolCall(id, name, id);
    }

    private static void await(CountDownLatch latch) throws InterruptedException {
        assertThat(latch.await(5, TimeUnit.SECONDS)).as("工具执行同步点").isTrue();
    }

    private static ToolCallback callback(String name, boolean parallel, Body body) {
        return ToolCallback.of(
                name,
                name,
                JsonNodeFactory.instance.objectNode(),
                parallel,
                input -> {
                    try {
                        return ToolOutput.done(body.call(input));
                    } catch (RuntimeException exception) {
                        throw exception;
                    } catch (Exception exception) {
                        throw new IllegalStateException(exception);
                    }
                });
    }

    @FunctionalInterface
    private interface Body {
        String call(String input) throws Exception;
    }
}
