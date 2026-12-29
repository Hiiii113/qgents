package qg.qgent.harness.tool;

import org.springframework.dao.DataAccessException;
import qg.qgent.common.web.ApiException;

import java.io.UncheckedIOException;
import java.util.function.Supplier;

/**
 * 工具执行失败映射：保留稳定错误码，并将域服务异常收敛为面向模型的简洁英文错误说明。
 * 仅拦截已知业务/参数/存储不可用异常，不吞掉未预期的编程错误。
 */
public final class ToolErrors {

    private static final String DEFAULT_FAILURE_MESSAGE = "Tool execution failed";

    public static ToolOutput execute(
        String unavailableCode, String unavailableMessage, Supplier<ToolOutput> action) {
        try {
            return action.get();
        } catch (ApiException e) {
            return ToolOutput.error(e.code(), englishMessage(e));
        } catch (IllegalArgumentException e) {
            return ToolOutput.error(
                "INVALID_ARGUMENT", englishMessage("INVALID_ARGUMENT", e.getMessage()));
        } catch (IllegalStateException | UncheckedIOException | DataAccessException e) {
            return ToolOutput.error(
                unavailableCode, unavailableMessage + ": " + e.getClass().getSimpleName());
        }
    }

    public static String englishMessage(ApiException exception) {
        return englishMessage(exception.code(), exception.getMessage(), DEFAULT_FAILURE_MESSAGE);
    }

    public static String englishMessage(String errorCode, String rawMessage) {
        return englishMessage(errorCode, rawMessage, DEFAULT_FAILURE_MESSAGE);
    }

    /**
     * 保证返回给模型的错误说明为简洁英文：原始文本已为非中文英文时原样保留，
     * 含中文的域服务异常优先按稳定错误码映射，未知错误码回退到英文摘要。
     */
    public static String englishMessage(String errorCode, String rawMessage, String fallback) {
        if (rawMessage != null && !rawMessage.isBlank() && !containsCjk(rawMessage)) {
            return rawMessage.strip();
        }
        String mapped = knownEnglishMessage(errorCode);
        if (mapped != null) {
            return mapped;
        }
        return (fallback == null || fallback.isBlank()) ? DEFAULT_FAILURE_MESSAGE : fallback.strip();
    }

    private static boolean containsCjk(String text) {
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            i += Character.charCount(cp);
            if (Character.UnicodeScript.of(cp) == Character.UnicodeScript.HAN) {
                return true;
            }
        }
        return false;
    }

    private static String knownEnglishMessage(String code) {
        if (code == null || code.isBlank()) {
            return null;
        }
        return switch (code.strip()) {
            case "PROJECT_NOT_FOUND", "PROJECT_ACCESS_DENIED" ->
                "Project does not exist or is not accessible";
            case "PROJECT_ADMIN_REQUIRED" -> "Project admin permission is required";

            case "WORKSPACE_NOT_FOUND" -> "Workspace does not exist";
            case "WORKSPACE_NOT_READY" ->
                "Workspace is not ready; call prepare_workspace first";
            case "WORKSPACE_WRITE_LEASE_HELD" ->
                "Workspace is currently in use by another AgentRun";
            case "WORKSPACE_PATH_INVALID" -> "Workspace storage path is invalid";

            case "ATTACHMENT_NOT_FOUND" -> "Attachment does not exist or is not accessible";
            case "ATTACHMENT_NOT_READY" -> "Attachment upload is not complete";
            case "ATTACHMENT_TYPE_UNSUPPORTED" ->
                "Attachment type is not supported for this read mode";
            case "ATTACHMENT_OFFSET_INVALID" -> "Attachment read offset is out of range";
            case "ATTACHMENT_READ_FAILED" -> "Failed to read attachment content";
            case "ATTACHMENT_IMAGE_TYPE_UNSUPPORTED" ->
                "Image media type is not supported (supported: png, jpeg, gif, webp)";
            case "ATTACHMENT_IMAGE_TOO_LARGE" ->
                "Image attachment exceeds the maximum allowed size";
            case "ATTACHMENT_ID_INVALID" -> "Invalid attachmentId";

            case "MEMORY_EDIT_ANCHOR_NOT_FOUND" ->
                "Anchor text not found in memory; call read_memory first and provide exact text";
            case "MEMORY_EDIT_ANCHOR_AMBIGUOUS" ->
                "Anchor text matches multiple locations in memory; include more surrounding context";
            case "MEMORY_CONTEXT_LIMIT_EXCEEDED" ->
                "Memory content exceeds the context character budget; shorten it and retry";
            case "MEMORY_TOPIC_REQUIRED" -> "Direct chats have no Topic memory";

            case "SKILL_NOT_AVAILABLE" ->
                "Skill does not exist, is disabled, or is not accessible";
            case "SKILL_NOT_FOUND" -> "Skill does not exist or is not accessible";
            case "SKILL_FILE_NOT_FOUND" -> "Skill directory or required file does not exist";
            case "INVALID_SKILL_PATH" -> "Use a direct directory under /qgents/skills containing SKILL.md";
            case "INVALID_SKILL_DOCUMENT" ->
                "SKILL.md must be valid UTF-8 up to 256 KiB with YAML name and description and a non-empty body";
            case "SKILL_NAME_CONFLICT" -> "A skill with this name already exists in the project";
            case "SKILL_DIRECTORY_CONFLICT" -> "This directory name conflicts with a registered skill directory";
            case "SKILL_CHANGED" -> "The skill changed while being saved; retry save_skill";

            case "TOPIC_NOT_FOUND" -> "Topic does not exist or is not accessible";
            case "DIRECT_CONVERSATION_NOT_FOUND" ->
                "Direct conversation does not exist or is not accessible";
            case "MESSAGE_NOT_FOUND" -> "Message does not exist or is not accessible";
            case "AGENT_NOT_IN_TOPIC" -> "Agent is not a member of the current Topic";
            case "AGENT_NOT_IN_CONVERSATION" ->
                "Agent is not a participant in the current conversation";
            case "DIRECT_MENTION_NOT_SUPPORTED" -> "Direct chats do not support mentions";
            case "REPLY_MESSAGE_NOT_FOUND" -> "Referenced reply message does not exist";
            case "MESSAGE_SEND_CONFLICT" -> "Message send conflicted; retry";
            case "MESSAGE_TYPE_INVALID" -> "Unsupported message type";
            case "MESSAGE_CONTENT_INVALID" -> "Invalid message content";
            case "CHAT_SEARCH_QUERY_REQUIRED" ->
                "Provide a search query or a startTime/endTime range";
            case "CHAT_SEARCH_TIME_INVALID" ->
                "Invalid time; use an ISO-8601 timestamp with UTC offset or a YYYY-MM-DD date";
            case "CHAT_SEARCH_TIME_RANGE_INVALID" ->
                "startTime must not be after endTime";

            case "AGENT_NOT_FOUND" -> "Agent does not exist or does not belong to this project";
            case "AGENT_NOT_ACTIVE" -> "Agent is not active or does not belong to this project";
            case "AGENT_LIMIT_REACHED" ->
                "Project Agent limit reached; ask a project admin to clean up applications";
            case "AGENT_APPLICATION_NOT_FOUND" ->
                "Agent application does not exist or does not belong to this project";
            case "AGENT_APPLICATION_NOT_PENDING" ->
                "Agent application has already been processed";
            case "AGENT_APPLICATION_INVALID" -> "Invalid agent application fields";
            case "AGENT_STATUS_CONFLICT" -> "Agent status conflict";
            case "AGENT_RUN_NOT_FOUND" -> "Agent run does not exist or is not accessible";
            case "INVALID_PLAN" -> "Invalid plan steps";
            case "PLAN_MULTIPLE_IN_PROGRESS" -> "At most one plan step may be IN_PROGRESS";

            case "REPOSITORY_NOT_IMPORTED" -> "Repository is not imported into this project";
            case "INSTALLATION_SUSPENDED" -> "GitHub App installation is suspended";
            case "GITHUB_INSTALLATION_NOT_FOUND" ->
                "GitHub App installation not found for this project";
            case "GITHUB_NOT_CONFIGURED",
                 "GITHUB_APP_NOT_CONFIGURED",
                 "GITHUB_APP_PRIVATE_KEY_INVALID" -> "GitHub App is not configured";
            case "INVALID_GITHUB_ARGUMENT" -> "Invalid GitHub argument";

            case "MCP_NOT_FOUND" -> "MCP connection not found";
            case "MCP_DISABLED" -> "MCP connection is disabled";
            case "MCP_NOT_ASSIGNED" ->
                "Current Agent is not authorized to use this MCP connection";
            case "MCP_CREDENTIAL_MISSING" ->
                "MCP credentials are missing; connect an account or configure credentials in project settings";
            case "MCP_CREDENTIAL_CHANGED" -> "MCP credentials changed; reauthorize and retry";
            case "MCP_REAUTH_REQUIRED" ->
                "MCP credentials expired; reconnect or update credentials in project settings";
            case "MCP_REMOTE_UNAUTHORIZED" -> "MCP server rejected the current credentials";
            case "MCP_REMOTE_FORBIDDEN" ->
                "Current credentials are not permitted to perform this MCP operation";
            case "MCP_REMOTE_TIMEOUT" -> "MCP server request timed out";
            case "MCP_REMOTE_ERROR" -> "MCP server request failed";
            case "MCP_CATALOG_INCOMPLETE" -> "MCP tool catalog pagination did not complete";
            case "MCP_UNREACHABLE" -> "MCP server address could not be resolved";
            case "MCP_NOT_CONFIGURED", "MCP_CREDENTIAL_CRYPTO_ERROR" ->
                "MCP credential service is not configured or unavailable";

            case "DOCKER_EXEC_FAILED" -> "Sandbox command execution failed";
            case "DOCKER_RECOVERY_PENDING" -> "Sandbox recovery is temporarily unavailable";
            case "EXECUTION_QUEUE_UNAVAILABLE" ->
                "Command execution queue is temporarily unavailable";
            case "SANDBOX_NOT_FOUND" -> "Sandbox does not exist";
            case "TOOL_EXECUTION_TIMED_OUT" -> "Tool execution timed out";
            case "TOOL_EXECUTION_FAILED", "TOOL_FAILED" -> DEFAULT_FAILURE_MESSAGE;
            case "TOOL_PATH_INVALID" -> "Invalid workspace path";
            case "TOOL_ARGUMENT_INVALID", "INVALID_ARGUMENT" -> "Invalid tool argument";
            default -> null;
        };
    }

    private ToolErrors() {
    }
}
