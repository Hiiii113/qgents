package qg.qgent.mcp.tool;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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

    public McpToolCallbacks(McpOperations operations, ObjectMapper json) {
        this(operations, json, new SimpleMeterRegistry());
    }

    @Autowired
    public McpToolCallbacks(McpOperations operations, ObjectMapper json, MeterRegistry registry) {
        this.operations = operations;
        this.json = json;
        this.registry = registry;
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
        String inputSchema = encode(tool.inputSchema());
        boolean parallel =
            tool.annotations() != null && Boolean.TRUE.equals(tool.annotations().readOnlyHint());
        return callback(name, description, inputSchema, parallel, arguments -> {
            long startNanos = System.nanoTime();
            try {
                var result = operations.call(run, server.id(), version, tool.name(), arguments);
                boolean isError = Boolean.TRUE.equals(result.isError());
                recordMcpCall(isError ? "tool_error" : "ok", System.nanoTime() - startNanos);
                String payload = renderResult(result);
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
        String inputSchema = encode(Map.of("type", "object", "properties", Map.of()));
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
        String inputSchema,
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

    private String renderResult(McpSchema.CallToolResult result) {
        String contentText = renderContent(result.content());
        Object structured = result.structuredContent();
        String structuredText = renderStructured(structured);
        if (contentText.isEmpty()) return structuredText;
        if (structuredText.isEmpty()) return contentText;
        if (sameJson(contentText, structured)) return contentText;
        return contentText + "\n\n" + structuredText;
    }

    private String renderContent(List<McpSchema.Content> blocks) {
        if (blocks == null || blocks.isEmpty()) return "";
        List<String> parts = new ArrayList<>(blocks.size());
        for (McpSchema.Content block : blocks) {
            if (block == null) continue;
            String rendered = renderBlock(block);
            if (!rendered.isEmpty()) parts.add(rendered);
        }
        return String.join("\n\n", parts);
    }

    private String renderBlock(McpSchema.Content block) {
        if (block instanceof McpSchema.TextContent text) {
            return text.text() == null ? "" : text.text();
        }
        if (block instanceof McpSchema.EmbeddedResource embedded) {
            return renderResource(embedded.resource());
        }
        if (block instanceof McpSchema.ResourceLink link) {
            return renderResourceLink(link);
        }
        if (block instanceof McpSchema.ImageContent image) {
            return renderBinary("Image", image.mimeType(), image.data());
        }
        if (block instanceof McpSchema.AudioContent audio) {
            return renderBinary("Audio", audio.mimeType(), audio.data());
        }
        return encode(block);
    }

    private String renderResource(McpSchema.ResourceContents resource) {
        if (resource instanceof McpSchema.TextResourceContents text) {
            String body = text.text() == null ? "" : text.text();
            if (text.uri() == null || text.uri().isBlank()) return body;
            return "[Resource: " + text.uri() + "]\n" + body;
        }
        if (resource instanceof McpSchema.BlobResourceContents blob) {
            StringBuilder out = new StringBuilder("[Binary resource");
            if (blob.uri() != null && !blob.uri().isBlank()) out.append(": ").append(blob.uri());
            if (blob.mimeType() != null && !blob.mimeType().isBlank()) out.append(", ").append(blob.mimeType());
            if (blob.blob() != null) out.append(", ").append(blob.blob().length()).append(" base64 chars");
            return out.append(']').toString();
        }
        return resource == null ? "" : encode(resource);
    }

    private String renderResourceLink(McpSchema.ResourceLink link) {
        StringBuilder out = new StringBuilder("[Resource link");
        String label = link.title() != null && !link.title().isBlank() ? link.title() : link.name();
        if (label != null && !label.isBlank()) out.append(": ").append(label);
        out.append(']');
        if (link.uri() != null && !link.uri().isBlank()) out.append(' ').append(link.uri());
        if (link.mimeType() != null && !link.mimeType().isBlank()) out.append(" (").append(link.mimeType()).append(')');
        if (link.description() != null && !link.description().isBlank()) out.append(" - ").append(link.description());
        return out.toString();
    }

    private String renderBinary(String kind, String mimeType, String data) {
        StringBuilder out = new StringBuilder("[").append(kind);
        if (mimeType != null && !mimeType.isBlank()) out.append(": ").append(mimeType);
        if (data != null) out.append(", ").append(data.length()).append(" base64 chars");
        return out.append(']').toString();
    }

    private String renderStructured(Object structured) {
        if (structured == null) return "";
        if (structured instanceof String text) return text;
        return encode(structured);
    }

    private boolean sameJson(String contentText, Object structured) {
        if (structured instanceof String text) return contentText.equals(text);
        String trimmed = contentText.trim();
        if (trimmed.isEmpty() || (trimmed.charAt(0) != '{' && trimmed.charAt(0) != '[')) return false;
        try {
            JsonNode left = json.readTree(trimmed);
            JsonNode right = json.valueToTree(structured);
            return left.equals(right);
        } catch (JsonProcessingException | IllegalArgumentException e) {
            return false;
        }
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

    private String encode(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Cannot encode MCP tool definition or result", e);
        }
    }
}
