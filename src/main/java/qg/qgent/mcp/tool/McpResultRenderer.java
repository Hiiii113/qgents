package qg.qgent.mcp.tool;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.modelcontextprotocol.spec.McpSchema;

import java.util.ArrayList;
import java.util.List;

final class McpResultRenderer {
    private final ObjectMapper json;

    McpResultRenderer(ObjectMapper json) {
        this.json = json;
    }

    String render(McpSchema.CallToolResult result) {
        String contentText = renderContent(result.content());
        Normalized structured = normalize(result.structuredContent());
        if (contentText.isEmpty()) return structured.text();
        if (structured.text().isEmpty()) return contentText;
        Normalized content = normalize(contentText);
        if (contentText.equals(structured.text())
            || content.value() != null && content.value().equals(structured.value())) return contentText;
        return contentText + "\n\n" + structured.text();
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

    private Normalized normalize(Object value) {
        if (value == null) return new Normalized("", null);
        if (!(value instanceof String text)) {
            JsonNode node = json.valueToTree(value);
            return new Normalized(encode(node), node);
        }
        try {
            return new Normalized(text, json.readTree(text));
        } catch (JsonProcessingException e) {
            return new Normalized(text, null);
        }
    }

    private record Normalized(String text, JsonNode value) { }

    private String encode(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Cannot encode MCP tool result", e);
        }
    }
}
