package qg.qgent.harness.runtime;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import qg.qgent.harness.dto.ExecutionStepStatus;
import qg.qgent.harness.entity.RunStatus;

import java.util.Locale;

/**
 * 将工具调用记录映射为简短可读的执行步骤摘要与展示状态，不暴露原始工具入参或输出。
 */
final class ToolStepSummary {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int MAX_LABEL_CHARS = 40;

    private ToolStepSummary() {
    }

    static String summary(String toolName, String rawInput) {
        if (toolName == null || toolName.isBlank()) {
            return "执行工具";
        }
        String name = toolName.trim();
        if (name.startsWith("mcp__")) {
            return "调用外部工具";
        }
        if (name.startsWith("github_")) {
            return switch (name) {
                case "github_list_repositories" -> "查看 GitHub 仓库";
                case "github_git" -> "执行 Git 远端操作";
                default -> "访问 GitHub";
            };
        }
        return switch (name) {
            case "read_file" -> withFileTarget("读取文件", rawInput);
            case "find_files" -> "查找文件";
            case "grep_search" -> "搜索代码";
            case "write_file" -> withFileTarget("写入文件", rawInput);
            case "edit_file" -> withFileTarget("编辑文件", rawInput);
            case "run_command" -> withCommandExecutable(rawInput);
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
        };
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

    private static String withCommandExecutable(String rawInput) {
        JsonNode root = parseJson(rawInput);
        if (root == null) {
            return "执行命令";
        }
        JsonNode command = root.get("command");
        if (command != null && command.isArray() && !command.isEmpty()) {
            String first = command.get(0).asText("");
            String exe = shortExecutable(first);
            if (exe != null) {
                return "执行命令 " + exe;
            }
        }
        return "执行命令";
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

    private static String shortExecutable(String raw) {
        String base = shortFileName(raw);
        if (base == null || base.length() > 24) {
            return null;
        }
        for (int i = 0; i < base.length(); i++) {
            char ch = base.charAt(i);
            boolean safe = (ch >= 'a' && ch <= 'z')
                || (ch >= 'A' && ch <= 'Z')
                || (ch >= '0' && ch <= '9')
                || ch == '-'
                || ch == '_'
                || ch == '.';
            if (!safe) {
                return null;
            }
        }
        return base;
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
