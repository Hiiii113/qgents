package qg.qgent.mcp.tool;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.modelcontextprotocol.spec.McpSchema;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import qg.qgent.common.web.ApiException;
import qg.qgent.harness.tool.ToolCallback;
import qg.qgent.harness.tool.ToolOutput;
import qg.qgent.mcp.entity.McpServer;
import qg.qgent.mcp.entity.McpServer.AuthMode;
import qg.qgent.mcp.service.McpOperations;
import qg.qgent.mcp.service.McpOperations.Catalog;
import qg.qgent.mcp.service.McpOperations.CredentialVersion;
import qg.qgent.mcp.service.McpOperations.RunActor;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class McpToolCallbacksTest {
    private static final Long PROJECT = 12L;
    private static final Long AGENT = 34L;
    private static final Long ALICE = 100L;
    private static final McpServer SERVER =
        new McpServer(56L, PROJECT, "Docs", "https://docs.example.com/mcp", AuthMode.BEARER, true, null);
    private static final CredentialVersion VERSION = new CredentialVersion(7L, 1);

    private final ObjectMapper json = new ObjectMapper();
    private final McpOperations operations = mock(McpOperations.class);
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final McpToolCallbacks callbacks = new McpToolCallbacks(operations, json, meters);

    @Test
    void preservesAuthConnectionDiscoveryAndArgumentErrorCodes() {
        RunActor actor = new RunActor(PROJECT, AGENT, ALICE);
        McpServer failingServer =
            new McpServer(57L, PROJECT, "Broken", "https://broken.example.com/mcp", AuthMode.BEARER, true, null);
        when(operations.assigned(actor)).thenReturn(List.of(SERVER, failingServer));
        McpSchema.Tool schemaTool = McpSchema.Tool.builder("docs.read", Map.of("type", "object")).build();
        when(operations.discover(actor, SERVER.id())).thenReturn(new Catalog(VERSION, List.of(schemaTool)));
        when(operations.discover(actor, failingServer.id()))
            .thenThrow(new ApiException(HttpStatus.UNAUTHORIZED, "MCP_UNAUTHORIZED", "Token expired"));
        when(operations.call(actor, SERVER.id(), VERSION, "docs.read", Map.of("a", 1)))
            .thenThrow(new ApiException(HttpStatus.FORBIDDEN, "MCP_NOT_ASSIGNED", "Connection not assigned"));

        List<ToolCallback> list = callbacks.forRun(PROJECT, AGENT, ALICE);
        assertThat(list).hasSize(2);

        ToolCallback working = list.get(0);
        ToolOutput invalid = working.execute("not-json");
        assertThat(invalid.status()).isEqualTo(ToolOutput.Status.FAILED);
        assertThat(invalid.errorCode()).isEqualTo("INVALID_ARGUMENT");

        ToolOutput authFail = working.execute("{\"a\":1}");
        assertThat(authFail.status()).isEqualTo(ToolOutput.Status.FAILED);
        assertThat(authFail.errorCode()).isEqualTo("MCP_NOT_ASSIGNED");
        assertThat(authFail.text()).contains("MCP_NOT_ASSIGNED", "Connection not assigned");
        assertThat(meters.counter("qgents.mcp.calls.total", "outcome", "auth_error").count()).isEqualTo(1.0);

        ToolCallback statusTool = list.get(1);
        assertThat(statusTool.name()).endsWith("_status");
        assertThat(statusTool.description()).contains("Broken").doesNotContain("项目共享连接");
        assertThat(statusTool.parallel("{}")).isFalse();
        ToolOutput statusOut = statusTool.execute("{}");
        assertThat(statusOut.status()).isEqualTo(ToolOutput.Status.FAILED);
        assertThat(statusOut.errorCode()).isEqualTo("MCP_UNAUTHORIZED");
        assertThat(statusOut.text()).contains("MCP_UNAUTHORIZED", "Token expired");
    }

    @Test
    void discoversAssignedConnectionsInParallelAndPreservesServerOrder() throws Exception {
        RunActor actor = new RunActor(PROJECT, AGENT, ALICE);
        McpServer second =
            new McpServer(57L, PROJECT, "Metrics", "https://metrics.example.com/mcp", AuthMode.BEARER, true, null);
        when(operations.assigned(actor)).thenReturn(List.of(SERVER, second));
        CountDownLatch started = new CountDownLatch(2);
        when(operations.discover(actor, SERVER.id()))
            .thenAnswer(
                ignored -> {
                    started.countDown();
                    assertThat(started.await(2, TimeUnit.SECONDS)).isTrue();
                    return new Catalog(
                        VERSION,
                        List.of(
                            McpSchema.Tool.builder("docs.read", Map.of("type", "object"))
                                .description("First catalog")
                                .build()));
                });
        when(operations.discover(actor, second.id()))
            .thenAnswer(
                ignored -> {
                    started.countDown();
                    assertThat(started.await(2, TimeUnit.SECONDS)).isTrue();
                    return new Catalog(
                        VERSION,
                        List.of(
                            McpSchema.Tool.builder("metrics.query", Map.of("type", "object"))
                                .description("Second catalog")
                                .build()));
                });

        List<ToolCallback> tools = callbacks.forRun(PROJECT, AGENT, ALICE);

        assertThat(tools).hasSize(2);
        assertThat(tools.get(0).description()).contains("Docs", "First catalog");
        assertThat(tools.get(1).description()).contains("Metrics", "Second catalog");
    }

    @Test
    void onlyExplicitReadOnlyHintMarksToolCallbackParallel() {
        RunActor actor = new RunActor(PROJECT, AGENT, ALICE);
        when(operations.assigned(actor)).thenReturn(List.of(SERVER));
        when(operations.discover(actor, SERVER.id()))
            .thenReturn(
                new Catalog(
                    VERSION,
                    List.of(
                        tool(
                            "docs.read",
                            McpSchema.ToolAnnotations.builder().readOnlyHint(true).build()),
                        tool(
                            "docs.write",
                            McpSchema.ToolAnnotations.builder().readOnlyHint(false).build()),
                        tool("docs.delete", null),
                        tool(
                            "docs.search",
                            McpSchema.ToolAnnotations.builder().title("Search docs").build()))));

        List<ToolCallback> tools = callbacks.forRun(PROJECT, AGENT, ALICE);

        assertThat(tools)
            .extracting(callback -> callback.parallel("{}"))
            .containsExactly(true, false, false, false);
    }

    private McpSchema.Tool tool(String name, McpSchema.ToolAnnotations annotations) {
        var builder =
            McpSchema.Tool.builder(name, Map.of("type", "object")).description(name);
        if (annotations != null) {
            builder.annotations(annotations);
        }
        return builder.build();
    }
}
