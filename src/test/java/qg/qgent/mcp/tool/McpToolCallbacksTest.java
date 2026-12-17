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
    private static final Long BOB = 101L;
    private static final McpServer SERVER =
        new McpServer(56L, PROJECT, "Docs", "https://docs.example.com/mcp", AuthMode.BEARER, true, null);
    private static final CredentialVersion VERSION = new CredentialVersion(7L, 1);

    private final ObjectMapper json = new ObjectMapper();
    private final McpOperations operations = mock(McpOperations.class);
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final McpToolCallbacks callbacks = new McpToolCallbacks(operations, json, meters);

    private ToolCallback registerSingleTool(String toolName, String description) {
        RunActor actor = new RunActor(PROJECT, AGENT, ALICE);
        when(operations.assigned(actor)).thenReturn(List.of(SERVER));
        McpSchema.Tool schemaTool = McpSchema.Tool.builder(toolName, Map.of("type", "object"))
            .description(description)
            .build();
        when(operations.discover(actor, SERVER.id())).thenReturn(new Catalog(VERSION, List.of(schemaTool)));
        List<ToolCallback> list = callbacks.forRun(PROJECT, AGENT, ALICE);
        assertThat(list).hasSize(1);
        return list.getFirst();
    }

    @Test
    void passesThroughTextContentDirectlyWithoutBusinessJsonWrapper() {
        ToolCallback callback = registerSingleTool("docs.read", "Read a documentation page");
        RunActor actor = new RunActor(PROJECT, AGENT, ALICE);
        // Even if third-party text looks like a legacy error JSON, it must stay OK and untouched.
        String rawPayload = "{\"ok\":false,\"errorCode\":\"NOT_AN_ERROR\",\"body\":\"原文\"}";
        when(operations.call(actor, SERVER.id(), VERSION, "docs.read", Map.of("slug", "intro")))
            .thenReturn(McpSchema.CallToolResult.builder()
                .content(List.of(new McpSchema.TextContent(rawPayload)))
                .isError(false)
                .build());

        assertThat(callback.description()).contains("Docs", "Read a documentation page").doesNotContain("项目共享连接");

        ToolOutput output = callback.execute("{\"slug\":\"intro\"}");
        assertThat(output.status()).isEqualTo(ToolOutput.Status.OK);
        assertThat(output.errorCode()).isNull();
        assertThat(output.text()).isEqualTo(rawPayload);
        assertThat(callback.call("{\"slug\":\"intro\"}")).isEqualTo(rawPayload);
        assertThat(meters.counter("qgents.mcp.calls.total", "outcome", "ok").count()).isEqualTo(2.0);
    }

    @Test
    void passesThroughMultiPartContentBlocksWithoutBusinessWrapper() {
        ToolCallback callback = registerSingleTool("docs.bundle", "Fetch multi-part doc");
        RunActor actor = new RunActor(PROJECT, AGENT, ALICE);
        McpSchema.EmbeddedResource embedded = new McpSchema.EmbeddedResource(
            null, new McpSchema.TextResourceContents("docs://api/v1", "text/markdown", "# API\nDetails"));
        McpSchema.ResourceLink link = McpSchema.ResourceLink.builder()
            .name("changelog")
            .uri("https://docs.example.com/changelog")
            .mimeType("text/markdown")
            .description("Release notes")
            .build();
        McpSchema.ImageContent image = new McpSchema.ImageContent(null, "ZmFrZQ==", "image/png");
        when(operations.call(actor, SERVER.id(), VERSION, "docs.bundle", Map.of()))
            .thenReturn(McpSchema.CallToolResult.builder()
                .content(List.of(
                    new McpSchema.TextContent("Section 1"),
                    new McpSchema.TextContent("Section 2"),
                    embedded,
                    link,
                    image))
                .isError(false)
                .build());

        ToolOutput output = callback.execute("{}");
        assertThat(output.status()).isEqualTo(ToolOutput.Status.OK);
        assertThat(output.text())
            .contains("Section 1", "Section 2", "docs://api/v1", "# API\nDetails",
                "changelog", "https://docs.example.com/changelog", "image/png")
            .doesNotContain("\"ok\":true", "\"content\":[");
    }

    @Test
    void preservesStructuredOnlyResponseWithoutWrapping() {
        ToolCallback callback = registerSingleTool("metrics.query", "Run metrics query");
        RunActor actor = new RunActor(PROJECT, AGENT, ALICE);
        when(operations.call(actor, SERVER.id(), VERSION, "metrics.query", Map.of()))
            .thenReturn(McpSchema.CallToolResult.builder()
                .content(List.of())
                .structuredContent(Map.of("total", 42, "status", "healthy"))
                .isError(false)
                .build());

        ToolOutput output = callback.execute("{}");
        assertThat(output.status()).isEqualTo(ToolOutput.Status.OK);
        assertThat(output.text())
            .contains("\"total\":42", "\"status\":\"healthy\"")
            .doesNotContain("\"ok\":true", "\"structuredContent\"");
    }

    @Test
    void preservesBothTextAndStructuredContentWhenDistinctAndDeduplicatesWhenIdentical() {
        ToolCallback callback = registerSingleTool("search.docs", "Search docs");
        RunActor actor = new RunActor(PROJECT, AGENT, ALICE);
        when(operations.call(actor, SERVER.id(), VERSION, "search.docs", Map.of("q", "diff")))
            .thenReturn(McpSchema.CallToolResult.builder()
                .content(List.of(new McpSchema.TextContent("Found 2 matches")))
                .structuredContent(Map.of("count", 2, "ids", List.of("a", "b")))
                .isError(false)
                .build());
        when(operations.call(actor, SERVER.id(), VERSION, "search.docs", Map.of("q", "same")))
            .thenReturn(McpSchema.CallToolResult.builder()
                .content(List.of(new McpSchema.TextContent("{\"count\": 2}")))
                .structuredContent(Map.of("count", 2))
                .isError(false)
                .build());

        ToolOutput distinct = callback.execute("{\"q\":\"diff\"}");
        assertThat(distinct.status()).isEqualTo(ToolOutput.Status.OK);
        assertThat(distinct.text())
            .contains("Found 2 matches", "\"count\":2", "\"ids\":[\"a\",\"b\"]")
            .doesNotContain("\"ok\":true", "\"structuredContent\"");

        ToolOutput same = callback.execute("{\"q\":\"same\"}");
        assertThat(same.status()).isEqualTo(ToolOutput.Status.OK);
        assertThat(same.text()).isEqualTo("{\"count\": 2}");
    }

    @Test
    void mapsMcpToolIsErrorTrueToFailedWithRawContentAndRecordsToolErrorMetric() {
        ToolCallback callback = registerSingleTool("docs.write", "Write doc");
        RunActor actor = new RunActor(PROJECT, AGENT, ALICE);
        when(operations.call(actor, SERVER.id(), VERSION, "docs.write", Map.of("mode", "text")))
            .thenReturn(McpSchema.CallToolResult.builder()
                .content(List.of(new McpSchema.TextContent("Quota exceeded for workspace")))
                .isError(true)
                .build());
        when(operations.call(actor, SERVER.id(), VERSION, "docs.write", Map.of("mode", "structured")))
            .thenReturn(McpSchema.CallToolResult.builder()
                .content(List.of())
                .structuredContent(Map.of("reason", "conflict", "revision", 9))
                .isError(true)
                .build());
        when(operations.call(actor, SERVER.id(), VERSION, "docs.write", Map.of("mode", "empty")))
            .thenReturn(McpSchema.CallToolResult.builder()
                .content(List.of())
                .isError(true)
                .build());

        ToolOutput textErr = callback.execute("{\"mode\":\"text\"}");
        assertThat(textErr.status()).isEqualTo(ToolOutput.Status.FAILED);
        assertThat(textErr.errorCode()).isEqualTo("MCP_TOOL_ERROR");
        assertThat(textErr.text()).isEqualTo("Quota exceeded for workspace");

        ToolOutput structuredErr = callback.execute("{\"mode\":\"structured\"}");
        assertThat(structuredErr.status()).isEqualTo(ToolOutput.Status.FAILED);
        assertThat(structuredErr.errorCode()).isEqualTo("MCP_TOOL_ERROR");
        assertThat(structuredErr.text())
            .contains("\"reason\":\"conflict\"", "\"revision\":9")
            .doesNotContain("\"ok\":false");

        ToolOutput emptyErr = callback.execute("{\"mode\":\"empty\"}");
        assertThat(emptyErr.status()).isEqualTo(ToolOutput.Status.FAILED);
        assertThat(emptyErr.errorCode()).isEqualTo("MCP_TOOL_ERROR");
        assertThat(emptyErr.text()).contains("MCP_TOOL_ERROR");

        assertThat(meters.counter("qgents.mcp.calls.total", "outcome", "tool_error").count()).isEqualTo(3.0);
    }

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

    @Test
    void enforcesAdr0005ProjectSharedConnectionAcrossMembersAndBlocksUnassignedAgent() {
        RunActor alice = new RunActor(PROJECT, AGENT, ALICE);
        RunActor bob = new RunActor(PROJECT, AGENT, BOB);
        RunActor unassigned = new RunActor(PROJECT, 99L, BOB);
        McpSchema.Tool schemaTool = McpSchema.Tool.builder("docs.search", Map.of("type", "object")).build();

        when(operations.assigned(alice)).thenReturn(List.of(SERVER));
        when(operations.assigned(bob)).thenReturn(List.of(SERVER));
        when(operations.assigned(unassigned)).thenReturn(List.of());
        when(operations.discover(alice, SERVER.id())).thenReturn(new Catalog(VERSION, List.of(schemaTool)));
        when(operations.discover(bob, SERVER.id())).thenReturn(new Catalog(VERSION, List.of(schemaTool)));
        when(operations.call(alice, SERVER.id(), VERSION, "docs.search", Map.of("q", "adr")))
            .thenReturn(McpSchema.CallToolResult.builder()
                .content(List.of(new McpSchema.TextContent("ADR-0005 result")))
                .isError(false)
                .build());
        when(operations.call(bob, SERVER.id(), VERSION, "docs.search", Map.of("q", "adr")))
            .thenReturn(McpSchema.CallToolResult.builder()
                .content(List.of(new McpSchema.TextContent("ADR-0005 result")))
                .isError(false)
                .build());

        List<ToolCallback> aliceTools = callbacks.forRun(PROJECT, AGENT, ALICE);
        List<ToolCallback> bobTools = callbacks.forRun(PROJECT, AGENT, BOB);
        List<ToolCallback> unassignedTools = callbacks.forRun(PROJECT, 99L, BOB);

        assertThat(aliceTools).hasSize(1);
        assertThat(bobTools).hasSize(1);
        assertThat(unassignedTools).isEmpty();
        assertThat(aliceTools.getFirst().execute("{\"q\":\"adr\"}").text()).isEqualTo("ADR-0005 result");
        assertThat(bobTools.getFirst().execute("{\"q\":\"adr\"}").text()).isEqualTo("ADR-0005 result");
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
