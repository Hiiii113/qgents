package qg.qgent.harness.model;

import com.openai.errors.OpenAIServiceException;
import java.io.EOFException;
import java.net.ProtocolException;
import java.net.SocketException;
import java.util.List;
import java.util.Locale;
import qg.qgent.harness.entity.FailureCode;

/**
 * 可分类的上游模型失败；识别 429、5xx、HTTP 200 流内错误、连接中断以及 HTTP 400 上下文长度超限，其余错误保持原样。
 */
public final class ModelFailureException extends RuntimeException {
    private static final List<String> CONTEXT_LENGTH_CODES =
        List.of("context_length_exceeded", "context_window_exceeded");
    private static final List<String> CONTEXT_LENGTH_PHRASES =
        List.of(
            "context_length_exceeded",
            "context_window_exceeded",
            "maximum context length",
            "context length exceeded",
            "context window exceeded",
            "please reduce the length of the messages",
            "prompt is too long",
            "input is too long",
            "too many tokens",
            "exceeds the context window",
            "exceeds the maximum context");

    private final FailureCode code;
    private final boolean contextLengthExceeded;

    public ModelFailureException(FailureCode code, Throwable cause) {
        this(code, false, cause);
    }

    private ModelFailureException(
        FailureCode code, boolean contextLengthExceeded, Throwable cause) {
        super(contextLengthExceeded ? "CONTEXT_LENGTH_EXCEEDED" : code.name(), cause);
        this.code = code;
        this.contextLengthExceeded = contextLengthExceeded;
    }

    public static ModelFailureException contextLengthExceeded(Throwable cause) {
        return new ModelFailureException(FailureCode.AGENT_FAILURE, true, cause);
    }

    public FailureCode code() {
        return code;
    }

    public boolean isContextLengthExceeded() {
        return contextLengthExceeded;
    }

    /**
     * 把 SDK 的 HTTP 状态错误翻译成可识别分类（429、5xx、连接中断、400 上下文超限），其他异常原样返回。
     */
    public static Throwable translate(Throwable error) {
        Throwable current = error;
        for (int depth = 0; current != null && depth < 8; depth++) {
            if (current instanceof OpenAIServiceException service) {
                int status = service.statusCode();
                if (status == 429) {
                    return new ModelFailureException(FailureCode.UPSTREAM_RATE_LIMITED, error);
                }
                if (status >= 500 && status < 600) {
                    return new ModelFailureException(FailureCode.UPSTREAM_SERVER_ERROR, error);
                }
                if (status == 200) {
                    if (isContextLengthError(service)) {
                        return contextLengthExceeded(error);
                    }
                    return new ModelFailureException(FailureCode.UPSTREAM_SERVER_ERROR, error);
                }
                if (status == 400 && isContextLengthError(service)) {
                    return contextLengthExceeded(error);
                }
                return error;
            }
            if (current instanceof SocketException
                || current instanceof EOFException
                || isTruncatedStreamProtocolError(current)) {
                return new ModelFailureException(FailureCode.UPSTREAM_SERVER_ERROR, error);
            }
            current = current.getCause();
        }
        return error;
    }

    private static boolean isTruncatedStreamProtocolError(Throwable error) {
        if (!(error instanceof ProtocolException) || error.getMessage() == null) {
            return false;
        }
        String message = error.getMessage().toLowerCase(Locale.ROOT);
        return message.contains("unexpected end of stream") || message.contains("unexpected eof");
    }

    private static boolean isContextLengthError(OpenAIServiceException service) {
        String code = service.code().map(value -> value.toLowerCase(Locale.ROOT)).orElse("");
        if (CONTEXT_LENGTH_CODES.contains(code)) {
            return true;
        }
        String message = service.getMessage() == null ? "" : service.getMessage();
        String body = service.body() == null ? "" : service.body().toString();
        String combined = (message + "\n" + body).toLowerCase(Locale.ROOT);
        for (String phrase : CONTEXT_LENGTH_PHRASES) {
            if (combined.contains(phrase)) {
                return true;
            }
        }
        return false;
    }
}
