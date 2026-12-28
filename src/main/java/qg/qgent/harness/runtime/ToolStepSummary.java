package qg.qgent.harness.runtime;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import qg.qgent.harness.dto.ExecutionStepStatus;
import qg.qgent.harness.entity.RunStatus;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * 将工具调用记录映射为简短可读的执行步骤摘要与展示状态，不暴露原始工具输出或敏感凭证。
 */
final class ToolStepSummary {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int MAX_LABEL_CHARS = 80;
    private static final int MAX_COMMAND_PREVIEW_CHARS = 120;
    private static final Pattern SECRET_ASSIGNMENT =
        Pattern.compile(
            "(?i)\\b(token|password|passwd|pwd|secret|api[_-]?key|access[_-]?key|authorization)\\s*([:=])\\s*(\"[^\"]*\"|'[^']*'|\\S+)");
    private static final Pattern BEARER_TOKEN = Pattern.compile("(?i)\\b(Bearer)\\s+\\S+");
    private static final Pattern URL_CREDENTIALS = Pattern.compile("(https?://)([^/\\s:@]+:[^@\\s]+)@");
    private static final Pattern KNOWN_KEY_PREFIX =
        Pattern.compile("\\b(?:sk-[A-Za-z0-9_-]{8,}|gh[pousr]_[A-Za-z0-9_]{8,})");
    private static final Pattern SHELL_WRAPPER =
        Pattern.compile("\\s*(?:bash|sh|zsh)\\s+-(?:lc|cl|c)\\s+(?:'([^']*)'|\"((?:\\\\.|[^\"\\\\])*)\")\\s*");

    private ToolStepSummary() {
    }

    record StepText(String running, String succeeded, String other) {
        static StepText constant(String text) {
            return new StepText(text, text, text);
        }

        String forStatus(ExecutionStepStatus status) {
            if (status == ExecutionStepStatus.RUNNING) {
                return running;
            }
            if (status == ExecutionStepStatus.SUCCEEDED) {
                return succeeded;
            }
            return other;
        }
    }

    static String summary(String toolName, String rawInput) {
        return summary(toolName, rawInput, ExecutionStepStatus.RUNNING);
    }

    static String summary(String toolName, String rawInput, ExecutionStepStatus status) {
        return stepText(toolName, rawInput).forStatus(status);
    }

    static StepText stepText(String toolName, String rawInput) {
        if (toolName == null || toolName.isBlank()) {
            return StepText.constant("执行工具");
        }
        String name = toolName.trim();
        if (name.startsWith("mcp__")) {
            return StepText.constant("调用外部工具");
        }
        if (name.startsWith("github_")) {
            return StepText.constant(switch (name) {
                case "github_list_repositories" -> "查看 GitHub 仓库";
                case "github_git" -> "执行 Git 远端操作";
                default -> "访问 GitHub";
            });
        }
        if ("run_command".equals(name)) {
            return commandStepText(rawInput);
        }
        return StepText.constant(switch (name) {
            case "read_file" -> withFileTarget("读取文件", rawInput);
            case "find_files" -> withTextField("查找文件", rawInput, "glob");
            case "grep_search" -> withTextField("搜索代码", rawInput, "pattern");
            case "write_file" -> withFileTarget("写入文件", rawInput);
            case "edit_file" -> withFileTarget("编辑文件", rawInput);
            case "list_workspaces" -> "查看工作区列表";
            case "prepare_workspace" -> "准备工作区";
            case "use_workspace" -> "切换工作区";
            case "read_memory" -> withMemoryScope("读取", rawInput);
            case "edit_memory" -> withMemoryScope("更新", rawInput);
            case "write_memory" -> withMemoryScope("写入", rawInput);
            case "search_chat_history" -> "检索聊天记录";
            case "read_chat_message" -> "读取聊天消息";
            case "read_attachment" -> "读取附件";
            case "activate_skill" -> "加载 Skill";
            case "save_skill" -> "保存 Skill";
            case "send_topic_message" -> "发送 Topic 消息";
            case "send_direct_message" -> "发送私聊消息";
            case "update_plan" -> "更新计划";
            case "read_agent_plan" -> "查看成员计划";
            case "start_subagent" -> "派发子任务";
            case "wait_subagent" -> "等待子任务";
            case "get_subagent_result" -> "查看子任务结果";
            case "message_subagent" -> "向子任务补充说明";
            case "stop_subagent" -> "停止子任务";
            case "cancel_agent" -> "取消运行";
            case "submit_agent_application" -> "提交 Agent 申请";
            case "list_pending_agent_applications" -> "查看待审批申请";
            case "approve_agent_application" -> "通过 Agent 申请";
            case "reject_agent_application" -> "拒绝 Agent 申请";
            default -> "执行工具";
        });
    }

    /**
     * 将 agent_run_tools.state 与所属运行状态映射为展示步骤状态（口径与 #59 一致）。
     */
    static ExecutionStepStatus stepStatus(String storedState, RunStatus runStatus) {
        if (storedState == null || storedState.isBlank()) {
            return ExecutionStepStatus.UNKNOWN;
        }
        String normalized = storedState.trim().toLowerCase(Locale.ROOT);
        return switch (normalized) {
            case "running" -> {
                if (runStatus == RunStatus.CANCELLED) {
                    yield ExecutionStepStatus.CANCELLED;
                }
                if (runStatus == RunStatus.FAILED || runStatus == RunStatus.SUCCEEDED) {
                    yield ExecutionStepStatus.UNKNOWN;
                }
                yield ExecutionStepStatus.RUNNING;
            }
            case "ok", "succeeded" -> ExecutionStepStatus.SUCCEEDED;
            case "failed" -> ExecutionStepStatus.FAILED;
            case "cancelled" -> ExecutionStepStatus.CANCELLED;
            default -> ExecutionStepStatus.UNKNOWN;
        };
    }

    static ExecutionStepStatus fromToolState(String toolState) {
        return stepStatus(toolState, RunStatus.FAILED);
    }

    private static String withFileTarget(String verb, String rawInput) {
        String path = readStringField(rawInput, "path");
        String file = shortFileName(path);
        return file == null ? verb : verb + " " + file;
    }

    private static String withTextField(String verb, String rawInput, String field) {
        String preview = sanitizePreview(readStringField(rawInput, field), MAX_LABEL_CHARS);
        return preview == null ? verb : verb + " " + preview;
    }

    private static StepText commandStepText(String rawInput) {
        String preview = extractCommandPreview(rawInput);
        if (preview == null) {
            return new StepText("正在运行命令", "已运行命令", "运行命令");
        }
        return new StepText("正在运行 " + preview, "已运行 " + preview, "运行 " + preview);
    }

    private static String extractCommandPreview(String rawInput) {
        JsonNode root = parseJson(rawInput);
        if (root == null) {
            return null;
        }
        JsonNode command = root.get("command");
        if (command != null && command.isTextual()) {
            String text = command.asText();
            var wrapper = SHELL_WRAPPER.matcher(text);
            if (wrapper.matches()) text = wrapper.group(1) != null ? wrapper.group(1) : wrapper.group(2);
            return sanitizePreview(text, MAX_COMMAND_PREVIEW_CHARS);
        }
        if (command == null || !command.isArray() || command.isEmpty()) {
            return null;
        }
        List<String> argv = new ArrayList<>(command.size());
        for (JsonNode item : command) {
            String text = item.asText("");
            if (!text.isBlank()) {
                argv.add(text.trim());
            }
        }
        if (argv.isEmpty()) {
            return null;
        }
        String rawPreview = unwrapShellScript(argv);
        return sanitizePreview(rawPreview, MAX_COMMAND_PREVIEW_CHARS);
    }

    /**
     * 当命令是 `bash -lc "..."` 或 `sh -c "..."` 时，直接展示实际执行的脚本开头，避免整行只看到 `bash -lc`。
     */
    private static String unwrapShellScript(List<String> argv) {
        String exe = shortFileName(argv.getFirst());
        if (argv.size() >= 3
            && ("bash".equals(exe) || "sh".equals(exe) || "zsh".equals(exe))
            && isShellCommandFlag(argv.get(1))) {
            return argv.get(2);
        }
        return String.join(" ", argv);
    }

    private static boolean isShellCommandFlag(String arg) {
        return "-c".equals(arg) || "-lc".equals(arg) || "-cl".equals(arg);
    }

    private static String sanitizePreview(String raw, int maxChars) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String singleLine = raw.replace('\r', ' ').replace('\n', ' ').replace('\t', ' ').trim();
        singleLine = singleLine.replaceAll("\\s+", " ");
        if (singleLine.isEmpty() || containsControlChar(singleLine)) {
            return null;
        }
        String redacted = SECRET_ASSIGNMENT.matcher(singleLine).replaceAll("$1$2***");
        redacted = BEARER_TOKEN.matcher(redacted).replaceAll("$1 ***");
        redacted = URL_CREDENTIALS.matcher(redacted).replaceAll("$1***@");
        redacted = KNOWN_KEY_PREFIX.matcher(redacted).replaceAll("***");
        return redacted.length() <= maxChars ? redacted : redacted.substring(0, maxChars) + "…";
    }

    private static String withMemoryScope(String verb, String rawInput) {
        String scope = readStringField(rawInput, "scope");
        if (scope == null) {
            return verb + "记忆";
        }
        return switch (scope.trim().toLowerCase(Locale.ROOT)) {
            case "project" -> verb + "项目记忆";
            case "topic" -> verb + " Topic 记忆";
            case "agent" -> verb + "私有记忆";
            default -> verb + "记忆";
        };
    }

    private static String readStringField(String rawInput, String field) {
        JsonNode root = parseJson(rawInput);
        if (root == null) {
            return null;
        }
        JsonNode node = root.get(field);
        return node != null && node.isTextual() ? node.asText() : null;
    }

    private static JsonNode parseJson(String rawInput) {
        if (rawInput == null || rawInput.isBlank() || rawInput.charAt(0) != '{') {
            return null;
        }
        try {
            return JSON.readTree(rawInput);
        } catch (JsonProcessingException malformedInput) {
            // 数据库存的是有界摘要，截断后可能不再是完整 JSON。
            return null;
        }
    }

    private static String shortFileName(String path) {
        if (path == null || path.isBlank()) {
            return null;
        }
        String cleaned = path.replace('\\', '/').trim();
        while (cleaned.endsWith("/")) {
            cleaned = cleaned.substring(0, cleaned.length() - 1);
        }
        if (cleaned.isEmpty()) {
            return null;
        }
        int slash = cleaned.lastIndexOf('/');
        String base = slash >= 0 ? cleaned.substring(slash + 1) : cleaned;
        if (base.isBlank() || ".".equals(base) || "..".equals(base)) {
            return null;
        }
        if (containsControlChar(base)) {
            return null;
        }
        return base.length() <= MAX_LABEL_CHARS ? base : base.substring(0, MAX_LABEL_CHARS) + "…";
    }

    private static boolean containsControlChar(String text) {
        for (int i = 0; i < text.length(); i++) {
            if (Character.isISOControl(text.charAt(i))) {
                return true;
            }
        }
        return false;
    }
}
