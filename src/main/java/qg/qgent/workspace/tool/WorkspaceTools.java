package qg.qgent.workspace.tool;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import lombok.extern.slf4j.Slf4j;
import qg.qgent.harness.tool.ParallelTool;
import qg.qgent.harness.tool.Tool;
import qg.qgent.harness.tool.ToolParam;
import qg.qgent.harness.tool.ToolResult;
import qg.qgent.sandbox.service.SandboxCommands;
import qg.qgent.workspace.entity.WorkspaceEntity;
import qg.qgent.workspace.service.WorkSession;
import qg.qgent.workspace.service.WorkspaceRepositoryService;
import qg.qgent.workspace.service.WorkspaceService;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 工作区选择、批量仓库准备与同步命令执行。 */
@Slf4j
public final class WorkspaceTools {
    private final Long actor;
    private final Long projectId;
    private final WorkspaceService workspaces;
    private final WorkspaceRepositoryService repositories;
    private final SandboxCommands commands;
    private final WorkSession session;

    public WorkspaceTools(Long actor, Long projectId, WorkspaceService workspaces,
                          WorkspaceRepositoryService repositories, SandboxCommands commands,
                          WorkSession session) {
        this.actor = actor;
        this.projectId = projectId;
        this.workspaces = workspaces;
        this.repositories = repositories;
        this.commands = commands;
        this.session = session;
    }

    @ParallelTool
    @Tool(name = "list_workspaces", description = "列出当前项目全部 Workspace、默认与选中状态，以及每个 Workspace 已准备的 repositories（仓库标识、名称、路径、分支、提交与状态）；不启动沙箱。")
    public ToolResult listWorkspaces() {
        Long current = session.workspaceId();
        ToolResult result = ToolResult.ok();
        result.put("currentWorkspaceId", current == null ? null : current.toString());
        result.put("workspaces", workspaces.list(projectId).stream().map(workspace -> {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("workspaceId", workspace.getId().toString());
            item.put("isDefault", Boolean.TRUE.equals(workspace.getIsDefault()));
            item.put("selected", workspace.getId().equals(current));
            item.put("repositories", repositories.list(projectId, workspace));
            return item;
        }).toList());
        return result;
    }

    @Tool(name = "prepare_workspace", description = "在当前或指定 Workspace 批量准备已导入仓库 worktree；仅用户明确要求隔离工作时传 create=true 并提供 instruction，创建并选中新 Workspace。repositories 至少一项，base 省略时用默认 Workspace 已准备仓库的 HEAD，否则远端默认分支。复用既有工作树不重置、不清理修改，base/branch 未生效时返回 note；分支冲突失败不覆盖。不自动 commit/push/PR。返回 path/baseCommit/head/branch/state/note，须向用户说明。")
    public ToolResult prepareWorkspace(
        @ToolParam(description = "已有 Workspace ID，省略用当前；不能与 create=true 同传", required = false) String workspaceId,
        @ToolParam(description = "是否新建隔离 Workspace，默认 false", required = false) Boolean create,
        @ToolParam(description = "create=true 时必填的用户任务意图", required = false) String instruction,
        @ToolParam(description = "仓库列表，至少一项") List<RepositorySpec> repositories) {
        boolean creating = Boolean.TRUE.equals(create);
        if (creating && (instruction == null || instruction.isBlank()))
            throw new IllegalArgumentException("新建 Workspace 的任务意图不能为空");
        if (creating && workspaceId != null)
            throw new IllegalArgumentException("新建 Workspace 不能指定 workspaceId");
        if (repositories == null || repositories.isEmpty()) throw new IllegalArgumentException("至少指定一个仓库");
        List<RepositoryRequest> requests = repositoryRequests(repositories);
        WorkspaceEntity workspace = creating ? workspaces.create(projectId) : workspace(workspaceId);
        try {
            session.ensure(workspace.getId());
        } catch (RuntimeException exception) {
            log.error("工作区环境初始化失败 workspaceId={}", workspace.getId(), exception);
            return preparation(workspace, ToolResult.error("WORKSPACE_ENVIRONMENT_FAILED", describe(exception)),
                requests.stream().map(request -> blankItem(request.id(), WorkspaceRepositoryService.NOT_STARTED, null)).toList());
        }
        if (creating) session.select(workspace.getId());
        List<Map<String, Object>> items = new ArrayList<>();
        boolean ready = true;
        for (int index = 0; index < requests.size(); index++) {
            RepositoryRequest request = requests.get(index);
            try {
                var prepared = this.repositories.prepare(actor, projectId, workspace, request.id(), request.base(), request.branch());
                items.add(item(prepared));
                ready &= "READY".equals(prepared.state());
            } catch (RuntimeException exception) {
                log.error("准备仓库失败 workspaceId={} repositoryId={}", workspace.getId(), request.id(), exception);
                items.add(blankItem(request.id(), "FAILED", describe(exception)));
                for (var remaining : requests.subList(index + 1, requests.size()))
                    items.add(blankItem(remaining.id(), WorkspaceRepositoryService.NOT_STARTED, null));
                return preparation(workspace, ToolResult.error("WORKSPACE_REPOSITORY_PREPARATION_FAILED", describe(exception)), items);
            }
        }
        return preparation(workspace, ready ? ToolResult.ok()
            : ToolResult.error("WORKSPACE_REPOSITORY_NOT_READY", "部分仓库未准备完成，见 repositories 中的 state 与 error"), items);
    }

    @Tool(name = "use_workspace", description = "选择当前项目已有 Workspace，后续代码与命令工具使用该工作区；不会启动沙箱。")
    public ToolResult useWorkspace(@ToolParam(description = "Workspace ID") String workspaceId) {
        Long id = workspaces.require(projectId, requiredResourceId(workspaceId)).getId();
        session.select(id);
        ToolResult result = ToolResult.ok();
        result.put("workspaceId", id.toString());
        return result;
    }

    @Tool(name = "run_command", description = "在 Docker 沙箱执行 argv 数组，同步等待到结束或超时，返回终态 exitCode 与有界截断的 stdout/stderr。找文件与搜索代码用 rg/find 等命令。directory 相对 Workspace 根，省略为根目录。")
    public ToolResult runCommand(
        @ToolParam(description = "可执行文件与参数，如 [git,status]") List<String> command,
        @ToolParam(description = "相对 Workspace 根的工作目录", required = false) String directory,
        @ToolParam(description = "超时秒数，1～600，默认 120", required = false) Integer timeoutSeconds) {
        if (command == null || command.isEmpty()) throw new IllegalArgumentException("命令不能为空");
        String cwd = WorkSession.resolveDirectory(".", directory);
        int timeout = timeoutSeconds == null ? 120 : timeoutSeconds;
        if (timeout < 1 || timeout > 600) throw new IllegalArgumentException("超时秒数须为 1～600");
        return commands.run(session.ensure(), cwd, command, timeout);
    }

    private WorkspaceEntity workspace(String workspaceId) {
        if (workspaceId != null && !workspaceId.isBlank()) return workspaces.require(projectId, requiredResourceId(workspaceId));
        Long selected = session.workspaceId();
        return selected == null ? workspaces.defaultWorkspace(projectId) : workspaces.require(projectId, selected);
    }

    private List<RepositoryRequest> repositoryRequests(List<RepositorySpec> repositories) {
        List<RepositoryRequest> requests = new ArrayList<>();
        for (RepositorySpec repository : repositories) {
            if (repository == null) throw new IllegalArgumentException("仓库条目不能为空");
            requests.add(new RepositoryRequest(
                requiredResourceId(repository.providerRepositoryId()),
                optionalText(repository.base()),
                optionalText(repository.branch())));
        }
        return requests;
    }

    private String optionalText(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    private ToolResult preparation(WorkspaceEntity workspace, ToolResult result, List<Map<String, Object>> items) {
        result.put("workspaceId", workspace.getId().toString());
        result.put("repositories", items);
        return result;
    }

    private Map<String, Object> item(WorkspaceRepositoryService.Preparation preparation) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("providerRepositoryId", preparation.providerRepositoryId());
        item.put("path", preparation.path());
        item.put("baseCommit", preparation.baseCommit());
        item.put("head", preparation.head());
        item.put("branch", preparation.branch());
        item.put("state", preparation.state());
        item.put("error", preparation.error());
        item.put("note", preparation.note());
        return item;
    }

    private Map<String, Object> blankItem(Long id, String state, String error) {
        return item(new WorkspaceRepositoryService.Preparation(id.toString(), null, null, null, null, null, state, error, null));
    }

    private String describe(RuntimeException exception) {
        return exception.getMessage() == null ? "工作区操作失败" : exception.getMessage();
    }

    /**
     * 单项仓库参数：ID 只接受 JSON 字符串，数字会被 Jackson 静默转成文本并可能丢精度。
     * 字段描述直接进入 prepare_workspace 的 items.properties。
     */
    public record RepositorySpec(
        @ToolParam(description = "已导入仓库 ID，十进制字符串，例如 \"42\"")
        @JsonDeserialize(using = TextOnlyDeserializer.class)
        String providerRepositoryId,
        @ToolParam(description = "起始提交；省略时用默认 Workspace 已准备仓库的 HEAD，否则用远端默认分支", required = false)
        @JsonDeserialize(using = TextOnlyDeserializer.class)
        String base,
        @ToolParam(description = "要检出的分支；省略时用仓库默认分支", required = false)
        @JsonDeserialize(using = TextOnlyDeserializer.class)
        String branch) { }

    /** 只接受 JSON 字符串，不接受数字等会被静默转成文本的值。 */
    static final class TextOnlyDeserializer extends JsonDeserializer<String> {
        @Override
        public String deserialize(JsonParser parser, DeserializationContext context) throws IOException {
            if (!parser.hasToken(JsonToken.VALUE_STRING)) {
                String field = parser.currentName();
                throw new IllegalArgumentException(
                    "providerRepositoryId".equals(field)
                        ? "providerRepositoryId 必须是十进制字符串 ID，例如 \"42\""
                        : field + " 必须是字符串");
            }
            return parser.getText();
        }
    }

    private record RepositoryRequest(Long id, String base, String branch) { }

    private Long requiredResourceId(String value) {
        try {
            return Long.valueOf(value == null ? "" : value);
        } catch (IllegalArgumentException exception) {
            throw new IllegalArgumentException("资源 ID 无效");
        }
    }
}
