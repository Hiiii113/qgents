package qg.qgent.mcp.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import qg.qgent.agent.mapper.AgentMapper;
import qg.qgent.agent.service.AgentService;
import qg.qgent.harness.tool.ToolCallback;
import qg.qgent.harness.tool.ToolOutput;
import qg.qgent.mcp.entity.McpServer.AuthMode;
import qg.qgent.mcp.mapper.McpMapper;
import qg.qgent.mcp.tool.McpToolCallbacks;
import qg.qgent.project.mapper.ProjectMapper;
import qg.qgent.project.mapper.ProjectMemberMapper;
import qg.qgent.project.service.ProjectAccessService;
import qg.qgent.support.IsolatedMysql;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;

class McpToolFlowTest {
    private static final String RAW = "{\"ok\":false,\"errorCode\":\"NOT_AN_ERROR\",\"body\":\"原文\"}";
    private static final String SAME = "{ \"count\" : 2, \"ids\" : [\"a\", \"b\"] }";
    private final ObjectMapper json = new ObjectMapper();
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final List<Request> requests = new CopyOnWriteArrayList<>();
    private IsolatedMysql db;
    private HttpServer server;
    private McpToolCallbacks callbacks;

    @BeforeEach
    void setUp() throws Exception {
        db = new IsolatedMysql();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/remote/mcp", this::respond);
        server.start();
        var endpoint = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/remote/mcp?project=demo");
        try (var connection = db.openConnection(); var statement = connection.createStatement()) {
            statement.execute("""
                INSERT INTO users(id,email,display_name,password_hash) VALUES
                    (1,'admin@example.test','Admin','unused'),(2,'member@example.test','Member','unused');
                INSERT INTO projects(id,created_by,name) VALUES (1,1,'Project');
                INSERT INTO project_members(project_id,user_id,role) VALUES
                    (1,1,'PROJECT_ADMIN'),(1,2,'PROJECT_MEMBER');
                INSERT INTO agents(id,project_id,name,status) VALUES (1,1,'Assigned','ACTIVE'),(2,1,'Other','ACTIVE');
                """);
        }
        var session = db.transactionalSession(McpMapper.class, AgentMapper.class,
            ProjectMapper.class, ProjectMemberMapper.class);
        var mapper = session.getMapper(McpMapper.class);
        var credentials = new McpCredentials(mapper,
            new McpTokenCipher(Base64.getEncoder().encodeToString(new byte[32])), new McpOAuthClient(json), json);
        var cache = new McpCatalogCache(Duration.ofMinutes(3), 256);
        var access = new ProjectAccessService(session.getMapper(ProjectMapper.class),
            session.getMapper(ProjectMemberMapper.class));
        var connections = new McpConnections(mapper, access, new AgentService(session.getMapper(AgentMapper.class)),
            credentials, cache);
        db.transactions().executeWithoutResult(status -> {
            long id = mapper.create(1L, "Docs", endpoint.toString(), AuthMode.BEARER);
            connections.saveBearer(1L, 1L, id, "shared-token");
            connections.assign(1L, 1L, id, List.of(1L));
        });
        var remote = new McpRemote(uri -> assertThat(uri).isEqualTo(endpoint));
        callbacks = new McpToolCallbacks(new McpOperations(connections, credentials, remote, cache), json, meters);
    }

    @AfterEach
    void tearDown() throws Exception {
        if (server != null) server.stop(0);
        meters.close();
        if (db != null) db.close();
    }

    @Test
    void discoversPagesAndRendersRealRemoteResultsWithOriginalNamesArgumentsAndMetrics() throws Exception {
        var tools = discover();
        assertThat(tools).hasSize(2);
        assertThat(tools).extracting(ToolCallback::description).containsExactly(
            "Project shared MCP 'Docs': Search documents", "Project shared MCP 'Docs': Read documents");
        assertThat(tools).extracting(tool -> tool.parallel("{}")).containsExactly(false, true);
        ToolCallback read = tools.get(1);

        assertThat(successful(read, "raw").text()).isEqualTo(RAW);
        assertThat(read.call("{\"mode\":\"raw\",\"id\":\"page-1\"}")).isEqualTo(RAW);
        String mixed = successful(read, "mixed").text();
        assertThat(mixed).isEqualTo("Section 1\n\nSection 2\n\n[Resource: docs://api/v1]\n# API\nDetails"
            + "\n\n[Resource link: Changelog] https://docs.example.test/changelog (text/markdown) - Release notes"
            + "\n\n[Image: image/png, 8 base64 chars]\n\n[Audio: audio/wav, 8 base64 chars]"
            + "\n\n[Binary resource: docs://binary, application/octet-stream, 8 base64 chars]");
        assertThat(mixed).doesNotContain("ZmFrZQ==");
        assertThat(json.readTree(successful(read, "structured").text())).isEqualTo(json.readTree("{\"count\":2,\"ids\":[\"a\",\"b\"]}"));
        assertThat(successful(read, "same").text()).isEqualTo(SAME);
        assertThat(successful(read, "same-string").text()).isEqualTo(SAME);
        String distinct = successful(read, "distinct").text();
        assertThat(distinct).startsWith("Found 2 matches\n\n");
        assertThat(json.readTree(distinct.substring(distinct.indexOf('\n') + 2)).path("count").asInt()).isEqualTo(2);
        assertThat(successful(read, "empty").text()).isEmpty();
        assertError(call(read, "ordinary"), "MCP_TOOL_ERROR", "Tool docs.read failed: document not found");
        var structuredError = call(read, "error-structured");
        assertThat(structuredError.errorCode()).isEqualTo("MCP_TOOL_ERROR");
        assertThat(structuredError.isFailed()).isTrue();
        assertThat(json.readTree(structuredError.text()).path("reason").asText()).isEqualTo("conflict");
        assertError(call(read, "error-empty"), "MCP_TOOL_ERROR", "Error [MCP_TOOL_ERROR]: MCP tool reported an error");
        assertThat(meters.counter("qgents.mcp.calls.total", "outcome", "ok").count()).isEqualTo(8);
        assertThat(meters.counter("qgents.mcp.calls.total", "outcome", "tool_error").count()).isEqualTo(3);
        assertThat(meters.timer("qgents.mcp.call.duration", "outcome", "ok").count()).isEqualTo(8);
        assertThat(meters.timer("qgents.mcp.call.duration", "outcome", "tool_error").count()).isEqualTo(3);
        assertThat(method("tools/list")).extracting(request -> request.body().at("/params/cursor").asText())
            .containsExactly("", "page-2");
        assertThat(method("tools/call")).allSatisfy(request -> {
            assertThat(request.body().at("/params/name").asText()).isEqualTo("docs.read");
            assertThat(request.body().at("/params/arguments/id").asText()).isEqualTo("page-1");
            assertThat(request.session()).isEqualTo("test-session");
        });
        assertThat(requests).allSatisfy(request -> {
            assertThat(request.authorization()).isEqualTo("Bearer shared-token");
            assertThat(request.query()).isEqualTo("project=demo");
        });
    }

    @ParameterizedTest
    @CsvSource({"missing, true, MCP_TOOL_ERROR", "missing-rpc, true, MCP_REMOTE_ERROR",
        "ordinary, false, MCP_TOOL_ERROR", "ordinary-rpc, false, MCP_REMOTE_ERROR"})
    void reloadsOnlyForExplicitMissingTools(String mode, boolean reload, String code) throws Exception {
        ToolCallback tool = discover().get(1);
        assertThat(method("tools/list")).hasSize(2);
        long epoch = callbacks.catalogEpoch();
        ToolOutput result = call(tool, mode);
        assertThat(result.isFailed()).isTrue();
        assertThat(result.errorCode()).isEqualTo(code);
        if (mode.equals("missing")) assertThat(result.text()).isEqualTo("Tool 'docs.read' was not found");
        if (mode.equals("ordinary")) assertThat(result.text()).isEqualTo("Tool docs.read failed: document not found");
        assertThat(callbacks.catalogEpoch()).isEqualTo(epoch + (reload ? 1 : 0));
        assertThat(discover()).hasSize(2);
        assertThat(method("tools/list")).hasSize(reload ? 4 : 2);
        String outcome = code.equals("MCP_TOOL_ERROR") ? "tool_error" : "error";
        assertThat(meters.counter("qgents.mcp.calls.total", "outcome", outcome).count()).isEqualTo(1);
    }

    @Test
    void malformedArgumentsNeverReachTheRemoteServer() {
        ToolCallback tool = discover().get(1);
        long before = requests.stream().filter(request -> request.body().has("id")).count();
        for (String input : List.of("not-json", "[", "[]", "null", "\"text\"", "1", "true")) {
            ToolOutput result = tool.execute(input);
            assertThat(result.isFailed()).isTrue();
            assertThat(result.errorCode()).isEqualTo("INVALID_ARGUMENT");
        }
        assertThat(method("tools/call")).isEmpty();
        assertThat(requests.stream().filter(request -> request.body().has("id")).count()).isEqualTo(before);
        assertThat(meters.find("qgents.mcp.calls.total").counter()).isNull();
    }

    @Test
    void sharedCredentialServesMembersAndUnassignedAgentsHaveNoCallbacks() throws Exception {
        ToolCallback admin = callbacks.forRun(1L, 1L, 1L).get(1);
        ToolCallback member = discover().get(1);
        assertThat(callbacks.forRun(1L, 2L, 2L)).isEmpty();
        assertThat(successful(admin, "raw").text()).isEqualTo(RAW);
        assertThat(successful(member, "raw").text()).isEqualTo(RAW);
        assertThat(method("tools/list")).hasSize(2);
    }

    private List<ToolCallback> discover() {
        return callbacks.forRun(1L, 1L, 2L);
    }

    private ToolOutput call(ToolCallback tool, String mode) throws Exception {
        return tool.execute(json.writeValueAsString(Map.of("mode", mode, "id", "page-1")));
    }

    private ToolOutput successful(ToolCallback tool, String mode) throws Exception {
        ToolOutput result = call(tool, mode);
        assertThat(result.isOk()).isTrue();
        assertThat(result.errorCode()).isNull();
        return result;
    }

    private void assertError(ToolOutput output, String code, String text) {
        assertThat(output.isFailed()).isTrue();
        assertThat(output.errorCode()).isEqualTo(code);
        assertThat(output.text()).isEqualTo(text);
    }

    private List<Request> method(String name) {
        return requests.stream().filter(request -> request.body().path("method").asText().equals(name)).toList();
    }

    private void respond(HttpExchange exchange) throws IOException {
        try (exchange) {
            if (exchange.getRequestMethod().equals("GET")) {
                exchange.sendResponseHeaders(405, -1);
                return;
            }
            JsonNode body = exchange.getRequestMethod().equals("DELETE")
                ? json.createObjectNode() : json.readTree(exchange.getRequestBody());
            var headers = exchange.getRequestHeaders();
            requests.add(new Request(headers.getFirst("Authorization"), headers.getFirst("Mcp-Session-Id"),
                exchange.getRequestURI().getRawQuery(), body));
            String method = body.path("method").asText();
            if (method.equals("notifications/initialized") || exchange.getRequestMethod().equals("DELETE")) {
                exchange.sendResponseHeaders(202, -1);
                return;
            }
            if (method.equals("initialize")) exchange.getResponseHeaders().set("Mcp-Session-Id", "test-session");
            String mode = body.at("/params/arguments/mode").asText();
            Object payload;
            if (method.equals("tools/call") && mode.endsWith("-rpc")) {
                String message = mode.equals("missing-rpc") ? "Unknown tool: docs.read" : "Tool docs.read failed: resource not found";
                payload = Map.of("id", body.get("id"), "jsonrpc", "2.0", "error", Map.of("code", -32602, "message", message));
            } else {
                Object result = switch (method) {
                    case "initialize" -> Map.of("protocolVersion", body.at("/params/protocolVersion").asText(),
                        "capabilities", Map.of("tools", Map.of()), "serverInfo", Map.of("name", "Fixture", "version", "1"));
                    case "tools/list" -> toolPage(body.at("/params/cursor").asText());
                    case "tools/call" -> toolResult(mode);
                    default -> throw new IllegalArgumentException(method);
                };
                payload = Map.of("id", body.get("id"), "jsonrpc", "2.0", "result", result);
            }
            String response = json.writeValueAsString(payload);
            boolean sse = method.equals("tools/list");
            exchange.getResponseHeaders().set("Content-Type", sse ? "text/event-stream" : "application/json");
            byte[] bytes = (sse ? "event: message\ndata: " + response + "\n\n" : response).getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
        }
    }

    private Map<String, Object> toolPage(String cursor) {
        var schema = Map.of("type", "object", "properties", Map.of());
        return cursor.equals("page-2")
            ? Map.of("tools", List.of(Map.of("name", "docs.read", "description", "Read documents", "inputSchema", schema,
                "annotations", Map.of("readOnlyHint", true))))
            : Map.of("tools", List.of(Map.of("name", "docs.search", "description", "Search documents", "inputSchema", schema)),
                "nextCursor", "page-2");
    }

    private Object toolResult(String mode) {
        var structured = Map.of("count", 2, "ids", List.of("a", "b"));
        return switch (mode) {
            case "raw" -> Map.of("isError", false, "content", List.of(text(RAW)));
            case "mixed" -> Map.of("isError", false, "content", List.of(text("Section 1"), text("Section 2"),
                Map.of("type", "resource", "resource", Map.of("uri", "docs://api/v1", "mimeType", "text/markdown", "text", "# API\nDetails")),
                Map.of("type", "resource_link", "name", "changelog", "title", "Changelog", "uri", "https://docs.example.test/changelog",
                    "mimeType", "text/markdown", "description", "Release notes"),
                Map.of("type", "image", "mimeType", "image/png", "data", "ZmFrZQ=="),
                Map.of("type", "audio", "mimeType", "audio/wav", "data", "ZmFrZQ=="),
                Map.of("type", "resource", "resource", Map.of("uri", "docs://binary", "mimeType", "application/octet-stream", "blob", "ZmFrZQ=="))));
            case "structured" -> Map.of("isError", false, "content", List.of(), "structuredContent", structured);
            case "same" -> Map.of("isError", false, "content", List.of(text(SAME)), "structuredContent", structured);
            case "same-string" -> Map.of("isError", false, "content", List.of(text(SAME)), "structuredContent", "{\"ids\":[\"a\",\"b\"],\"count\":2}");
            case "distinct" -> Map.of("isError", false, "content", List.of(text("Found 2 matches")), "structuredContent", structured);
            case "empty" -> Map.of("isError", false, "content", List.of());
            case "ordinary" -> Map.of("isError", true, "content", List.of(text("Tool docs.read failed: document not found")));
            case "missing" -> Map.of("isError", true, "content", List.of(text("Tool 'docs.read' was not found")));
            case "error-structured" -> Map.of("isError", true, "content", List.of(), "structuredContent", Map.of("reason", "conflict", "revision", 9));
            case "error-empty" -> Map.of("isError", true, "content", List.of());
            default -> throw new IllegalArgumentException(mode);
        };
    }

    private Map<String, String> text(String text) {
        return Map.of("type", "text", "text", text);
    }

    private record Request(String authorization, String session, String query, JsonNode body) { }
}
