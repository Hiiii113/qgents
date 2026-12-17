package qg.qgent.harness.runtime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.modelcontextprotocol.spec.McpSchema;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import qg.qgent.harness.model.ModelMessage.ToolCall;
import qg.qgent.harness.tool.ToolCallback;
import qg.qgent.mcp.entity.McpServer;
import qg.qgent.mcp.entity.McpServer.AuthMode;
import qg.qgent.mcp.service.McpOperations;
import qg.qgent.mcp.service.McpOperations.Catalog;
import qg.qgent.mcp.service.McpOperations.CredentialVersion;
import qg.qgent.mcp.service.McpOperations.RunActor;
import qg.qgent.mcp.tool.McpToolCallbacks;
import qg.qgent.support.TestIds;

@Timeout(15)
class McpToolParallelFlowTest {
    private static final Long PROJECT = 12L;
    private static final Long AGENT = 34L;
    private static final Long ALICE = 100L;
    private static final Long SERVER_ID = 56L;
    private static final CredentialVersion VERSION = new CredentialVersion(7L, 1);
    private static final McpServer SERVER =
        new McpServer(
            SERVER_ID,
            PROJECT,
            "Docs",
            "https://docs.example.com/mcp",
            AuthMode.BEARER,
            true,
            null);

    private final ObjectMapper json = new ObjectMapper();
    private final McpOperations operations = mock(McpOperations.class);
    private final ToolCallExecutor executor = new ToolCallExecutor(2);
    private final RunActor actor = new RunActor(PROJECT, AGENT, ALICE);

    @Test
    void readOnlyMcpToolsOverlapAndKeepModelOrder() throws Exception {
        CountDownLatch bothStarted = new CountDownLatch(2);
        CountDownLatch betaReturning = new CountDownLatch(1);
        when(operations.assigned(actor)).thenReturn(List.of(SERVER));
        when(operations.discover(actor, SERVER_ID))
            .thenReturn(
                new Catalog(
                    VERSION,
                    List.of(tool("read.alpha", true), tool("read.beta", true))));
        when(operations.call(actor, SERVER_ID, VERSION, "read.alpha", Map.of()))
            .thenAnswer(
                ignored -> {
                    bothStarted.countDown();
                    if (!bothStarted.await(3, TimeUnit.SECONDS)) {
                        throw new AssertionError("read-only MCP tools did not start concurrently");
                    }
                    if (!betaReturning.await(3, TimeUnit.SECONDS)) {
                        throw new AssertionError("beta read-only MCP tool did not run");
                    }
                    Thread.sleep(100);
                    return ok("alpha");
                });
        when(operations.call(actor, SERVER_ID, VERSION, "read.beta", Map.of()))
            .thenAnswer(
                ignored -> {
                    bothStarted.countDown();
                    if (!bothStarted.await(3, TimeUnit.SECONDS)) {
                        throw new AssertionError("read-only MCP tools did not start concurrently");
                    }
                    betaReturning.countDown();
                    return ok("beta");
                });

        var callbacks = callbacks();
        ToolCallback alpha = find(callbacks, "read.alpha");
        ToolCallback beta = find(callbacks, "read.beta");
        var result =
            executor.execute(
                TestIds.next(),
                List.of(
                    new ToolCall("c-alpha", alpha.name(), "{}"),
                    new ToolCall("c-beta", beta.name(), "{}")),
                Map.of(alpha.name(), alpha, beta.name(), beta),
                () -> false);

        assertThat(result.failedCalls()).isZero();
        assertThat(result.responses())
            .extracting(response -> response.responseData())
            .containsExactly("alpha", "beta");
    }

    @Test
    void writeMcpToolFormsSerialBarrierBetweenReadOnlyTools() throws Exception {
        CountDownLatch alphaStarted = new CountDownLatch(1);
        CountDownLatch releaseAlpha = new CountDownLatch(1);
        CountDownLatch writeStarted = new CountDownLatch(1);
        AtomicInteger phase = new AtomicInteger();
        var events = Collections.synchronizedList(new ArrayList<String>());
        when(operations.assigned(actor)).thenReturn(List.of(SERVER));
        when(operations.discover(actor, SERVER_ID))
            .thenReturn(
                new Catalog(
                    VERSION,
                    List.of(
                        tool("read.alpha", true),
                        tool("write.gamma", false),
                        tool("read.beta", true))));
        when(operations.call(actor, SERVER_ID, VERSION, "read.alpha", Map.of()))
            .thenAnswer(
                ignored -> {
                    if (phase.get() != 0) throw new AssertionError("alpha started out of order");
                    events.add("alpha:start");
                    alphaStarted.countDown();
                    if (!releaseAlpha.await(3, TimeUnit.SECONDS)) {
                        throw new AssertionError("alpha was not released");
                    }
                    phase.compareAndSet(0, 1);
                    events.add("alpha:end");
                    return ok("alpha");
                });
        when(operations.call(actor, SERVER_ID, VERSION, "write.gamma", Map.of()))
            .thenAnswer(
                ignored -> {
                    if (phase.get() != 1) throw new AssertionError("write did not wait for alpha");
                    events.add("write");
                    phase.set(2);
                    writeStarted.countDown();
                    return ok("write");
                });
        when(operations.call(actor, SERVER_ID, VERSION, "read.beta", Map.of()))
            .thenAnswer(
                ignored -> {
                    if (phase.get() != 2) throw new AssertionError("beta did not wait for write");
                    events.add("beta");
                    return ok("beta");
                });

        var callbacks = callbacks();
        ToolCallback alpha = find(callbacks, "read.alpha");
        ToolCallback write = find(callbacks, "write.gamma");
        ToolCallback beta = find(callbacks, "read.beta");
        var calls =
            List.of(
                new ToolCall("c-alpha", alpha.name(), "{}"),
                new ToolCall("c-write", write.name(), "{}"),
                new ToolCall("c-beta", beta.name(), "{}"));
        var callbacksByName =
            Map.of(alpha.name(), alpha, write.name(), write, beta.name(), beta);
        try (var caller = Executors.newSingleThreadExecutor()) {
            var running =
                caller.submit(
                    () ->
                        executor.execute(
                            TestIds.next(), calls, callbacksByName, () -> false));
            assertThat(alphaStarted.await(3, TimeUnit.SECONDS)).isTrue();
            assertThat(writeStarted.await(200, TimeUnit.MILLISECONDS)).isFalse();
            releaseAlpha.countDown();
            var result = running.get(5, TimeUnit.SECONDS);

            assertThat(result.failedCalls()).isZero();
            assertThat(result.responses())
                .extracting(response -> response.responseData())
                .containsExactly("alpha", "write", "beta");
            assertThat(events).containsExactly("alpha:start", "alpha:end", "write", "beta");
        }
    }

    private List<ToolCallback> callbacks() {
        return new McpToolCallbacks(operations, json).forRun(PROJECT, AGENT, ALICE);
    }

    private McpSchema.Tool tool(String name, boolean readOnly) {
        return McpSchema.Tool.builder(name, Map.of("type", "object"))
            .description(name)
            .annotations(
                McpSchema.ToolAnnotations.builder().readOnlyHint(readOnly).build())
            .build();
    }

    private ToolCallback find(List<ToolCallback> callbacks, String originalName) {
        return callbacks.stream()
            .filter(callback -> callback.description().endsWith(": " + originalName))
            .findFirst()
            .orElseThrow();
    }

    private McpSchema.CallToolResult ok(String text) {
        return McpSchema.CallToolResult.builder()
            .content(List.of(new McpSchema.TextContent(text)))
            .isError(false)
            .build();
    }
}
