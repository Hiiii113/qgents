package qg.qgent.harness.tool;

import java.util.Objects;

/**
 * 工具边界返回结果：分离模型可见文本与内部执行状态及错误码。
 * <p>
 * {@code text} 直接发送给下一轮模型请求，不附加业务 JSON 外壳；
 * {@code status} 与 {@code errorCode} 供运行时记录 {@code agent_run_tools}、指标与前端步骤状态。
 */
public record ToolOutput(Status status, String errorCode, String text) {

    public enum Status {
        OK,
        FAILED,
        DONE
    }

    public ToolOutput {
        Objects.requireNonNull(status, "status");
        text = text == null ? "" : text;
        errorCode = status == Status.FAILED ? normalizeCode(errorCode) : null;
    }

    public static ToolOutput ok(String text) {
        return new ToolOutput(Status.OK, null, text);
    }

    public static ToolOutput error(String errorCode, String message) {
        String code = normalizeCode(errorCode);
        String body = (message == null || message.isBlank()) ? "Tool execution failed" : message.strip();
        String formatted = code == null ? "Error: " + body : "Error [" + code + "]: " + body;
        return new ToolOutput(Status.FAILED, code, formatted);
    }

    public static ToolOutput errorRaw(String errorCode, String text) {
        return new ToolOutput(Status.FAILED, normalizeCode(errorCode), text);
    }

    public static ToolOutput done(String text) {
        return new ToolOutput(Status.DONE, null, text);
    }

    public boolean isOk() {
        return status == Status.OK;
    }

    public boolean isFailed() {
        return status == Status.FAILED;
    }

    private static String normalizeCode(String code) {
        if (code == null || code.isBlank()) {
            return null;
        }
        return code.strip();
    }
}
