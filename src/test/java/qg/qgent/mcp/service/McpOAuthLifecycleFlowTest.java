package qg.qgent.mcp.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import qg.qgent.agent.mapper.AgentMapper;
import qg.qgent.agent.service.AgentService;
import qg.qgent.mcp.controller.McpOAuthController;
import qg.qgent.mcp.controller.ProjectMcpController;
import qg.qgent.mcp.entity.McpServer.AuthMode;
import qg.qgent.mcp.mapper.McpMapper;
import qg.qgent.project.mapper.ProjectMapper;
import qg.qgent.project.mapper.ProjectMemberMapper;
import qg.qgent.project.service.ProjectAccessService;
import qg.qgent.support.HttpFlowFixture;
import qg.qgent.support.IsolatedMysql;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class McpOAuthLifecycleFlowTest {
    private static final String CALLBACK = "https://api.example.test" + McpOAuthFlow.CALLBACK;

    @Test
    void authorizePersistReuseRegistrationAndDeclineThroughPublicEndpoints() throws Exception {
        try (var db = new IsolatedMysql(); var web = new HttpFlowFixture(db)) {
            var provider = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            String origin = "http://127.0.0.1:" + provider.getAddress().getPort();
            List<String> requests = new CopyOnWriteArrayList<>();
            List<Map<String, String>> exchanges = new CopyOnWriteArrayList<>();
            List<JsonNode> registrations = new CopyOnWriteArrayList<>();
            provider.createContext("/", exchange -> {
                try {
                    String path = exchange.getRequestURI().getPath();
                    requests.add(exchange.getRequestMethod() + " " + path);
                    switch (path) {
                        case "/mcp" -> {
                            exchange.getResponseHeaders().set("WWW-Authenticate",
                                "Bearer resource_metadata=\"" + origin + "/resource\"");
                            respond(exchange, 401, "{}");
                        }
                        case "/resource" -> respond(exchange, 200, web.json.writeValueAsString(Map.of(
                            "resource", origin + "/mcp", "authorization_servers", List.of(origin))));
                        case "/.well-known/oauth-authorization-server" -> respond(exchange, 200,
                            web.json.writeValueAsString(Map.of("issuer", origin,
                                "authorization_endpoint", origin + "/authorize", "token_endpoint", origin + "/token",
                                "registration_endpoint", origin + "/register", "response_types_supported", List.of("code"),
                                "grant_types_supported", List.of("authorization_code", "refresh_token"),
                                "code_challenge_methods_supported", List.of("S256"),
                                "token_endpoint_auth_methods_supported", List.of("none"))));
                        case "/register" -> {
                            registrations.add(web.json.readTree(exchange.getRequestBody()));
                            respond(exchange, 201, """
                                {"client_id":"registered-client","token_endpoint_auth_method":"none"}
                                """);
                        }
                        case "/token" -> {
                            exchanges.add(form(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
                            respond(exchange, 200, """
                                {"access_token":"provider-access","refresh_token":"provider-refresh","token_type":"Bearer","expires_in":3600}
                                """);
                        }
                        default -> respond(exchange, 404, "{}");
                    }
                } finally {
                    exchange.close();
                }
            });
            provider.start();
            try {
                seed(db);
                var session = db.transactionalSession(McpMapper.class, ProjectMapper.class,
                    ProjectMemberMapper.class, AgentMapper.class);
                var rows = session.getMapper(McpMapper.class);
                var oauth = new McpOAuthClient(uri -> uri.getHost().equals("127.0.0.1"));
                var credentials = new McpCredentials(rows,
                    new McpTokenCipher(Base64.getEncoder().encodeToString(new byte[32])), oauth, web.json);
                var access = new ProjectAccessService(session.getMapper(ProjectMapper.class),
                    session.getMapper(ProjectMemberMapper.class));
                var cache = new McpCatalogCache(Duration.ofMinutes(3), 256);
                web.bean(McpConnections.class, () -> new McpConnections(rows, access,
                    new AgentService(session.getMapper(AgentMapper.class)), credentials, cache));
                var states = new ConcurrentHashMap<String, String>();
                var redis = stateStore(states);
                web.bean(McpOAuthFlow.class, () -> new McpOAuthFlow(web.get(McpConnections.class), credentials,
                    rows, oauth, redis, web.json, "https://api.example.test", "https://web.example.test"));
                web.bean(ProjectMcpController.class, () -> new ProjectMcpController(web.get(McpConnections.class),
                    web.get(McpOAuthFlow.class), new McpOperations(web.get(McpConnections.class), credentials,
                        new McpRemote(), cache)));
                web.bean(McpOAuthController.class, () -> new McpOAuthController(web.get(McpOAuthFlow.class)));
                long id = db.transactions().execute(status -> rows.create(1L, "Provider", origin + "/mcp", AuthMode.OAUTH));
                var mvc = web.start();
                String auth = "Bearer " + web.tokens.access(1L);
                String base = "/api/v1/projects/1/mcp";
                mvc.perform(get(base).header("Authorization", auth))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data[0].credentialStatus").value("MISSING"));

                Map<String, String> first = start(web, mvc, auth, id);
                String state = first.get("state");
                assertThat(states).containsKey("mcp:oauth:" + state);
                assertThat(first).containsEntry("client_id", "registered-client").containsEntry("redirect_uri", CALLBACK)
                    .containsEntry("code_challenge_method", "S256");
                mvc.perform(get(McpOAuthFlow.CALLBACK).param("state", state).param("code", "a+b/c"))
                    .andExpect(status().isSeeOther()).andExpect(header().string("Location",
                        "https://web.example.test/projects/1/mcp#mcpState=" + state + "&mcpCode=a%2Bb%2Fc"))
                    .andExpect(header().string("Cache-Control", "no-store"))
                    .andExpect(header().string("Referrer-Policy", "no-referrer"));
                complete(web, mvc, auth, state, "a+b/c");
                assertThat(states).isEmpty();
                assertThat(exchanges).hasSize(1);
                assertThat(exchanges.getFirst()).containsEntry("code", "a+b/c")
                    .containsEntry("grant_type", "authorization_code").containsEntry("client_id", "registered-client")
                    .containsEntry("resource", origin + "/mcp").containsEntry("redirect_uri", CALLBACK);
                assertThat(exchanges.getFirst().get("code_verifier")).hasSize(43);
                var stored = rows.credential(id, false).orElseThrow();
                assertThat(stored.accessToken()).isNotEqualTo("provider-access");
                assertThat(credentials.currentToken(stored)).isEqualTo("provider-access");
                assertThat(stored.refreshToken()).isNotNull().isNotEqualTo("provider-refresh");
                assertThat(stored.expiresAt()).isAfter(java.time.Instant.now());
                mvc.perform(get(base).header("Authorization", auth))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data[0].credentialStatus").value("CONNECTED"));
                mvc.perform(post(base + "/oauth/complete").header("Authorization", auth)
                        .contentType(MediaType.APPLICATION_JSON).content(web.json.writeValueAsBytes(Map.of("state", state, "code", "replay"))))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.error.code").value("MCP_OAUTH_STATE_INVALID"));

                List<String> beforeSecondStart = List.copyOf(requests);
                Map<String, String> second = start(web, mvc, auth, id);
                assertThat(second.get("state")).isNotEqualTo(state);
                assertThat(second.get("client_id")).isEqualTo("registered-client");
                assertThat(requests).isEqualTo(beforeSecondStart);
                assertThat(registrations).hasSize(1);
                assertThat(registrations.getFirst().path("redirect_uris").get(0).asText()).isEqualTo(CALLBACK);
                assertThat(rows.credential(id, false).orElseThrow()).isEqualTo(stored);
                String declined = second.get("state");
                mvc.perform(get(McpOAuthFlow.CALLBACK).param("state", declined)
                        .param("error", "access_denied").param("code", "must-be-ignored"))
                    .andExpect(status().isSeeOther()).andExpect(header().string("Location",
                        "https://web.example.test/projects/1/mcp#mcpState=" + declined));
                complete(web, mvc, auth, declined, "");
                assertThat(exchanges).hasSize(1);
                assertThat(states).isEmpty();
                assertThat(rows.credential(id, false).orElseThrow()).isEqualTo(stored);
            } finally {
                provider.stop(0);
            }
        }
    }

    private static Map<String, String> start(HttpFlowFixture web, MockMvc mvc, String auth, long id) throws Exception {
        JsonNode data = web.json.readTree(mvc.perform(post("/api/v1/projects/1/mcp/" + id + "/oauth")
                .header("Authorization", auth)).andExpect(status().isOk())
            .andReturn().getResponse().getContentAsByteArray()).path("data");
        URI uri = URI.create(data.path("authorizationUrl").asText());
        assertThat(uri.getPath()).isEqualTo("/authorize");
        return form(uri.getRawQuery());
    }

    private static void complete(HttpFlowFixture web, MockMvc mvc, String auth, String state, String code) throws Exception {
        mvc.perform(post("/api/v1/projects/1/mcp/oauth/complete").header("Authorization", auth)
                .contentType(MediaType.APPLICATION_JSON).content(web.json.writeValueAsBytes(Map.of("state", state, "code", code))))
            .andExpect(status().isNoContent());
    }

    @SuppressWarnings("unchecked")
    private static StringRedisTemplate stateStore(Map<String, String> states) {
        var redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        doAnswer(call -> { states.put(call.getArgument(0), call.getArgument(1)); return null; })
            .when(values).set(anyString(), anyString(), eq(Duration.ofMinutes(10)));
        when(values.get(anyString())).thenAnswer(call -> states.get(call.getArgument(0)));
        when(redis.delete(anyString())).thenAnswer(call -> states.remove(call.getArgument(0)) != null);
        return redis;
    }

    private static Map<String, String> form(String query) {
        var fields = new LinkedHashMap<String, String>();
        for (String pair : query.split("&")) {
            String[] parts = pair.split("=", 2);
            fields.put(URLDecoder.decode(parts[0], StandardCharsets.UTF_8), URLDecoder.decode(parts[1], StandardCharsets.UTF_8));
        }
        return fields;
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    private static void seed(IsolatedMysql db) throws Exception {
        try (var connection = db.openConnection(); var statement = connection.createStatement()) {
            statement.execute("""
                INSERT INTO users(id,email,display_name,password_hash) VALUES (1,'a@example.org','A','unused');
                INSERT INTO projects(id,created_by,name) VALUES (1,1,'Project');
                INSERT INTO project_members(project_id,user_id,role) VALUES (1,1,'PROJECT_ADMIN');
                """);
        }
    }
}
