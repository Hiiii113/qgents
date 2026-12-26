package qg.qgent.mcp.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import qg.qgent.common.web.ApiException;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class McpRemoteTest {
    private final ObjectMapper json = new ObjectMapper();
    private final McpRemote remote = new McpRemote(endpoint -> {});
    private final List<JsonNode> requests = new CopyOnWriteArrayList<>();
    private HttpServer server;
    private URI endpoint;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/remote/mcp", this::respond);
        server.start();
        endpoint = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/remote/mcp?workspace=demo");
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    @Test
    void reportsRejectedCredentialWithoutRepeatingAnUnauthorizedCall() {
        assertThatThrownBy(() -> remote.list(endpoint, "revoked"))
            .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo(McpRemote.UNAUTHORIZED));
        assertThat(requests).hasSize(1);
    }

    private void respond(HttpExchange exchange) throws IOException {
        try (exchange) {
            requests.add(json.readTree(exchange.getRequestBody()));
            exchange.getResponseHeaders().set("WWW-Authenticate", "Bearer error=\"invalid_token\"");
            exchange.sendResponseHeaders(401, -1);
        }
    }
}
