package qg.qgent.mcp.tool;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.modelcontextprotocol.spec.McpSchema;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import qg.qgent.common.web.ApiException;
import qg.qgent.harness.tool.ToolCallback;
import qg.qgent.harness.tool.ToolErrors;
import qg.qgent.harness.tool.ToolOutput;
import qg.qgent.mcp.entity.McpServer;
import qg.qgent.mcp.service.McpOperations;
import qg.qgent.mcp.service.McpOperations.CredentialVersion;
import qg.qgent.mcp.service.McpOperations.RunActor;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

@Component
public class McpToolCallbacks {
    private final McpOperations operations;
    private final ObjectMapper json;
    private final MeterRegistry registry;
    private final McpResultRenderer renderer;

    public McpToolCallbacks(McpOperations operations, ObjectMapper json) {
        this(operations, json, new SimpleMeterRegistry());
    }

    @Autowired
    public McpToolCallbacks(McpOperations operations, ObjectMapper json, MeterRegistry registry) {
        this.operations = operations;
        this.json = json;
        this.registry = registry;
        this.renderer = new McpResultRenderer(json);
    }

    public List<ToolCallback> forRun(Long projectId, Long agentId, Long actor) {
        RunActor run = new RunActor(projectId, agentId, actor);
        List<McpServer> servers = operations.assigned(run);
        if (servers.isEmpty()) {
            return List.of();
        }
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<List<ToolCallback>>> discoveries =
                servers.stream()
                    .map(server -> executor.submit(() -> discover(run, server)))
                    .toList();
            List<ToolCallback> callbacks = new ArrayList<>();
            for (Future<List<ToolCallback>> discovery : discoveries) {
                callbacks.addAll(await(discovery));
            }
            return List.copyOf(callbacks);
        }
    }

    public long catalogEpoch() {
        return operations.catalogEpoch();
    }

    private List<ToolCallback> discover(RunActor run, McpServer server) {
        List<ToolCallback> callbacks = new ArrayList<>();
        try {
            var catalog = operations.discover(run, server.id());
            for (McpSchema.Tool tool : catalog.tools()) {
                callbacks.add(tool(run, server, catalog.version(), tool));
            }
        } catch (ApiException e) {
            callbacks.add(status(server, e));
        }
        return List.copyOf(callbacks);
    }

    private List<ToolCallback> await(Future<List<ToolCallback>> discovery) {
        try {
            return discovery.get();
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("MCP tool discovery interrupted", exception);
        } catch (ExecutionException exception) {
            if (exception.getCause() instanceof RuntimeException runtime) {
                throw runtime;
            }
            if (exception.getCause() instanceof Error error) {
                throw error;
            }
            throw new IllegalStateException("MCP tool discovery failed", exception.getCause());
        }
    }

    private ToolCallback tool(RunActor run, McpServer server, CredentialVersion version, McpSchema.Tool tool) {
        String name = toolName(server, tool.name());
        String detail = tool.description() == null || tool.description().isBlank()
            ? tool.name() : tool.description().strip();
        String description = label(server) + ": " + detail;
        ObjectNode inputSchema = schema(tool.inputSchema());
        boolean parallel =
            tool.annotations() != null && Boolean.TRUE.equals(tool.annotations().readOnlyHint());
        return callback(name, description, inputSchema, parallel, arguments -> {
            long startNanos = System.nanoTime();
            try {
                var result = operations.call(run, server.id(), version, tool.name(), arguments);
                String payload = renderer.render(result);
                boolean isError = Boolean.TRUE.equals(result.isError());
                recordMcpCall(isError ? "tool_error" : "ok", System.nanoTime() - startNanos);
                if (isError) {
                    return payload.isBlank()
                        ? ToolOutput.error("MCP_TOOL_ERROR", "MCP tool reported an error")
                        : ToolOutput.errorRaw("MCP_TOOL_ERROR", payload);
                }
                return ToolOutput.ok(payload);
            } catch (ApiException e) {
                String outcome =
                    e.status() == HttpStatus.UNAUTHORIZED || e.status() == HttpStatus.FORBIDDEN
                        ? "auth_error"
                        : "error";
                recordMcpCall(outcome, System.nanoTime() - startNanos);
                return ToolOutput.error(e.code(), ToolErrors.englishMessage(e));
            } catch (RuntimeException e) {
                recordMcpCall("error", System.nanoTime() - startNanos);
                throw e;
            }
        });
    }

    private ToolCallback status(McpServer server, ApiException error) {
        String name = toolName(server, "") + "_status";
        String description = "Check why tools from " + label(server) + " could not be loaded.";
        ObjectNode inputSchema = schema(Map.of("type", "object", "properties", Map.of()));
        return callback(
            name,
            description,
            inputSchema,
            false,
            ignored -> ToolOutput.error(error.code(), ToolErrors.englishMessage(error)));
    }

    private ToolCallback callback(
        String name,
        String description,
        ObjectNode inputSchema,
        boolean parallel,
        Function<Map<String, Object>, ToolOutput> call) {
        return ToolCallback.of(name, description, inputSchema, parallel, input -> {
            Map<String, Object> arguments;
            try {
                arguments = json.readValue(input, new TypeReference<>() {});
            } catch (JsonProcessingException e) {
                return ToolOutput.error("INVALID_ARGUMENT", "MCP tool arguments must be a JSON object");
            }
            if (arguments == null) {
                return ToolOutput.error("INVALID_ARGUMENT", "MCP tool arguments must be a JSON object");
            }
            return call.apply(arguments);
        });
    }

    private String toolName(McpServer server, String name) {
        String slug = name.replaceAll("[^A-Za-z0-9_-]", "_");
        if (slug.length() > 26) slug = slug.substring(0, 26);
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(name.getBytes(StandardCharsets.UTF_8));
            return "mcp_" + Long.toString(server.id(), 36) + "_" + slug + "_" + HexFormat.of().formatHex(digest, 0, 6);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private String label(McpServer server) {
        return "Project shared MCP '" + server.name() + "'";
    }

    private void recordMcpCall(String outcome, long durationNanos) {
        Counter.builder("qgents.mcp.calls.total")
            .description("Total external MCP tool calls")
            .tag("outcome", outcome)
            .register(registry)
            .increment();
        Timer.builder("qgents.mcp.call.duration")
            .description("Duration of external MCP tool calls")
            .tag("outcome", outcome)
            .register(registry)
            .record(Math.max(0L, durationNanos), TimeUnit.NANOSECONDS);
    }

    private ObjectNode schema(Object value) {
        JsonNode schema = json.valueToTree(value);
        if (!(schema instanceof ObjectNode object)) {
            throw new IllegalArgumentException("MCP tool input schema must be a JSON object");
        }
        return object;
    }
}
