package qg.qgent.harness.model;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Duration;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

public interface ModelClient {
    String complete(String systemPrompt, String userPrompt);

    /**
     * 同步等待一轮回复，同时转发非空正文增量。取消会关闭正在进行的请求并抛出 CancellationException。
     */
    default Reply stream(
        Request request, Consumer<String> textDelta, BooleanSupplier cancelled, Duration timeout) {
        return ModelStream.run(this, request, textDelta, cancelled, timeout);
    }

    /**
     * 传输层执行一次请求，使用 stream 的截止时间和取消信号等待响应。
     */
    Reply streamAttempt(Request request, Consumer<String> textDelta, ModelStream stream);

    default String modelName() {
        return null;
    }

    default String baseUrl() {
        return null;
    }

    default long contextWindow() {
        return AiModelProperties.DEFAULT_CONTEXT_WINDOW;
    }

    default long maxTokens() {
        return AiModelProperties.DEFAULT_MAX_TOKENS;
    }

    default ModelStream.RetryPolicy retryPolicy() {
        return ModelStream.RetryPolicy.DEFAULT;
    }

    record Request(List<ModelMessage> messages, List<ToolDefinition> tools) {
        public Request {
            messages = List.copyOf(messages);
            tools = List.copyOf(tools);
        }
    }

    record ToolDefinition(String name, String description, ObjectNode inputSchema) {}

    record Usage(
        long promptTokens, long completionTokens, long cachedTokens, long reasoningTokens) {
        public static final Usage ZERO = new Usage(0, 0, 0, 0);

        public Usage plus(Usage other) {
            if (other == null) return this;
            return new Usage(
                promptTokens + other.promptTokens,
                completionTokens + other.completionTokens,
                cachedTokens + other.cachedTokens,
                reasoningTokens + other.reasoningTokens);
        }
    }

    record Reply(ModelMessage.AssistantMessage message, String finishReason, Usage usage) {
        public Reply {
            usage = usage == null ? Usage.ZERO : usage;
        }

        public Reply(ModelMessage.AssistantMessage message, String finishReason) {
            this(message, finishReason, Usage.ZERO);
        }
    }
}
