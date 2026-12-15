package qg.qgent.workspace.tool;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import lombok.extern.slf4j.Slf4j;
import qg.qgent.harness.tool.ParallelTool;
import qg.qgent.harness.tool.Tool;
import qg.qgent.harness.tool.ToolOutput;
import qg.qgent.harness.tool.ToolParam;
import qg.qgent.sandbox.service.SandboxCommands;
import qg.qgent.workspace.entity.WorkspaceEntity;
import qg.qgent.workspace.service.WorkSession;
import qg.qgent.workspace.service.WorkspaceRepositoryService;
import qg.qgent.workspace.service.WorkspaceService;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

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
    @Tool(
        name = "list_workspaces",
        description =
            "List project workspaces with default/selected state and prepared repositories "
                + "(path, branch, short HEAD, status); does not start a sandbox.")
    public ToolOutput listWorkspaces() {
        Long current = session.workspaceId();
        List<WorkspaceEntity> all = workspaces.list(projectId);
        StringBuilder out = new StringBuilder();
        out.append("Current workspace: ")
            .append(current == null ? "none (default will be used on demand)" : current);
        if (all == null || all.isEmpty()) {
            out.append("\nWorkspaces: none");
            return ToolOutput.ok(out.toString());
        }
        for (WorkspaceEntity workspace : all) {
            out.append("\n- Workspace ").append(workspace.getId());
            List<String> flags = new ArrayList<>(2);
            if (Boolean.TRUE.equals(workspace.getIsDefault())) flags.add("default");
            if (workspace.getId().equals(current)) flags.add("selected");
            if (!flags.isEmpty()) {
                out.append(" (").append(String.join(", ", flags)).append(')');
            }
            List<WorkspaceRepositoryService.RepositoryView> repos =
                repositories == null ? List.of() : repositories.list(projectId, workspace);
            if (repos == null || repos.isEmpty()) {
                out.append("\n  repositories: none");
            } else {
                for (WorkspaceRepositoryService.RepositoryView repo : repos) {
                    out.append("\n  - ").append(formatListedRepository(repo));
                }
            }
        }
        return ToolOutput.ok(out.toString());
    }

    @Tool(
        name = "prepare_workspace",
        description =
            "Prepare imported repository worktrees in the current or specified workspace, or pass "
                + "create=true with instruction to create and switch to a new isolated workspace "
                + "when explicitly requested. Omits base to use the default workspace repo HEAD or "
                + "remote default branch. Reuses existing worktrees without resetting changes; fails "
                + "without overwriting on branch conflict. Never commits, pushes, or creates PRs.")
    public ToolOutput prepareWorkspace(
        @ToolParam(
            description =
                "Existing workspace ID; omit to use current or default workspace (cannot combine with create=true)",
            required = false)
            String workspaceId,
        @ToolParam(
            description = "Create and switch to a new isolated workspace (default false)",
            required = false)
            Boolean create,
        @ToolParam(description = "Required task intent when create=true", required = false)
            String instruction,
        @ToolParam(description = "Non-empty list of repositories to prepare")
            List<RepositorySpec> repositories) {
        boolean creating = Boolean.TRUE.equals(create);
        if (creating && (instruction == null || instruction.isBlank()))
            throw new IllegalArgumentException("instruction must not be blank when create=true");
        if (creating && workspaceId != null)
            throw new IllegalArgumentException("workspaceId cannot be specified when create=true");
        if (repositories == null || repositories.isEmpty())
            throw new IllegalArgumentException("At least one repository must be specified");
        List<RepositoryRequest> requests = repositoryRequests(repositories);
        WorkspaceEntity workspace = creating ? workspaces.create(projectId) : workspace(workspaceId);
        try {
            session.ensure(workspace.getId());
        } catch (RuntimeException exception) {
            log.error("工作区环境初始化失败 workspaceId={}", workspace.getId(), exception);
            return preparationFailure(
                "WORKSPACE_ENVIRONMENT_FAILED",
                describe(exception),
                workspace,
                creating,
                false,
                requests.stream()
                    .map(request -> blankItem(request.id(), WorkspaceRepositoryService.NOT_STARTED, null))
                    .toList());
        }
        if (creating) session.select(workspace.getId());
        List<WorkspaceRepositoryService.Preparation> items = new ArrayList<>();
        boolean ready = true;
        for (int index = 0; index < requests.size(); index++) {
            RepositoryRequest request = requests.get(index);
            try {
                var prepared =
                    this.repositories.prepare(
                        actor, projectId, workspace, request.id(), request.base(), request.branch());
                items.add(prepared);
                ready &= "READY".equals(prepared.state());
            } catch (RuntimeException exception) {
                log.error("准备仓库失败 workspaceId={} repositoryId={}", workspace.getId(), request.id(), exception);
                items.add(blankItem(request.id(), "FAILED", describe(exception)));
                for (var remaining : requests.subList(index + 1, requests.size()))
                    items.add(blankItem(remaining.id(), WorkspaceRepositoryService.NOT_STARTED, null));
                return preparationFailure(
                    "WORKSPACE_REPOSITORY_PREPARATION_FAILED",
                    describe(exception),
                    workspace,
                    creating,
                    creating,
                    items);
            }
        }
        if (ready) {
            return ToolOutput.ok(formatPreparation(null, null, workspace, creating, creating, items));
        }
        return preparationFailure(
            "WORKSPACE_REPOSITORY_NOT_READY",
            "Some repositories failed to prepare",
            workspace,
            creating,
            creating,
            items);
    }

    @Tool(
        name = "use_workspace",
        description =
            "Select an existing project workspace for subsequent file and command tools and return "
                + "its prepared repositories; does not start a sandbox.")
    public ToolOutput useWorkspace(
        @ToolParam(description = "Existing workspace ID") String workspaceId) {
        WorkspaceEntity workspace = workspaces.require(projectId, requiredResourceId(workspaceId));
        session.select(workspace.getId());
        List<WorkspaceRepositoryService.RepositoryView> repos =
            repositories == null ? List.of() : repositories.list(projectId, workspace);
        StringBuilder out = new StringBuilder();
        out.append("Selected workspace ").append(workspace.getId());
        if (Boolean.TRUE.equals(workspace.getIsDefault())) {
            out.append(" (default)");
        }
        out.append('.');
        List<WorkspaceRepositoryService.RepositoryView> ready =
            repos == null
                ? List.of()
                : repos.stream().filter(repo -> "READY".equals(repo.state())).toList();
        if (ready.isEmpty()) {
            out.append("\nPrepared repositories: none");
        } else {
            out.append("\nPrepared repositories:");
            for (WorkspaceRepositoryService.RepositoryView repo : ready) {
                out.append("\n- ").append(formatSelectedRepository(repo));
            }
        }
        return ToolOutput.ok(out.toString());
    }

    @Tool(
        name = "run_command",
        description = "Run a command argv array in the sandbox container and wait for completion or timeout. "
            + "Returns exit status and bounded tail output (up to 2000 lines or 50 KiB combined); "
            + "when truncated, includes a container /tmp log path searchable with rg. "
            + "Use rg/find to search files and code. directory is relative to workspace root.")
    public ToolOutput runCommand(
        @ToolParam(description = "Executable and arguments, e.g. [\"git\", \"status\"]") List<String> command,
        @ToolParam(description = "Working directory relative to workspace root (default: root)", required = false) String directory,
        @ToolParam(description = "Timeout in seconds (1-600, default: 120)", required = false) Integer timeoutSeconds) {
        if (command == null || command.isEmpty()) throw new IllegalArgumentException("command must not be empty");
        String cwd = WorkSession.resolveDirectory(".", directory);
        int timeout = timeoutSeconds == null ? 120 : timeoutSeconds;
        if (timeout < 1 || timeout > 600) throw new IllegalArgumentException("timeoutSeconds must be between 1 and 600");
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
            if (repository == null) throw new IllegalArgumentException("Repository entry must not be null");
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

    private ToolOutput preparationFailure(
        String errorCode,
        String message,
        WorkspaceEntity workspace,
        boolean creating,
        boolean switched,
        List<WorkspaceRepositoryService.Preparation> items) {
        return ToolOutput.errorRaw(
            errorCode, formatPreparation(errorCode, message, workspace, creating, switched, items));
    }

    private String formatPreparation(
        String errorCode,
        String errorMessage,
        WorkspaceEntity workspace,
        boolean creating,
        boolean switched,
        List<WorkspaceRepositoryService.Preparation> items) {
        StringBuilder out = new StringBuilder();
        if (errorCode != null) {
            out.append("Error [").append(errorCode).append("]: ").append(errorMessage).append('\n');
        }
        if (creating && switched) {
            out.append("Created and switched to workspace ").append(workspace.getId()).append(':');
        } else if (creating) {
            out.append("Workspace ").append(workspace.getId()).append(" (created, not selected):");
        } else if (workspace.getId().equals(session.workspaceId())) {
            out.append("Prepared existing workspace ")
                .append(workspace.getId())
                .append(" (currently selected):");
        } else {
            out.append("Prepared existing workspace ")
                .append(workspace.getId())
                .append(" (selection unchanged):");
        }
        for (WorkspaceRepositoryService.Preparation item : items) {
            out.append("\n- ").append(formatPreparationItem(item));
        }
        return out.toString();
    }

    private static String formatPreparationItem(WorkspaceRepositoryService.Preparation item) {
        StringBuilder line = new StringBuilder();
        line.append("repo ").append(item.providerRepositoryId());
        line.append(": state=").append(item.state());
        if (item.path() != null && !item.path().isBlank()) {
            line.append(", path=").append(item.path());
        }
        if (item.branch() != null && !item.branch().isBlank()) {
            line.append(", branch=").append(item.branch());
        }
        if (item.baseCommit() != null && !item.baseCommit().isBlank()) {
            line.append(", baseCommit=").append(item.baseCommit());
        }
        if (item.head() != null && !item.head().isBlank()) {
            line.append(", head=").append(item.head());
        }
        if (item.error() != null && !item.error().isBlank()) {
            line.append(", error=").append(item.error());
        }
        if (item.note() != null && !item.note().isBlank()) {
            line.append(", note=").append(item.note());
        }
        return line.toString();
    }

    private static String formatListedRepository(WorkspaceRepositoryService.RepositoryView repo) {
        StringBuilder line = new StringBuilder();
        line.append("path=").append(repo.path());
        List<String> tags = new ArrayList<>(3);
        if (repo.providerRepositoryId() != null) {
            tags.add("repoId=" + repo.providerRepositoryId());
        }
        if (repo.name() != null && !repo.name().isBlank() && !repo.name().equals(repo.path())) {
            tags.add(repo.name());
        }
        if (!repo.managed()) {
            tags.add("untracked");
        } else if (!repo.imported()) {
            tags.add("unimported");
        }
        if (!tags.isEmpty()) {
            line.append(" (").append(String.join(", ", tags)).append(')');
        }
        if ("READY".equals(repo.state())) {
            String branch =
                repo.branch() != null && !repo.branch().isBlank() ? repo.branch() : "(detached)";
            String head = WorkspaceRepositoryService.shortHead(repo.head());
            line.append(", branch=").append(branch);
            line.append(", head=").append(head == null ? "none" : head);
        }
        line.append(", state=").append(repo.state());
        return line.toString();
    }

    private static String formatSelectedRepository(WorkspaceRepositoryService.RepositoryView repo) {
        StringBuilder line = new StringBuilder();
        line.append("path=").append(repo.path());
        if (repo.name() != null && !repo.name().isBlank() && !repo.name().equals(repo.path())) {
            line.append(" (").append(repo.name()).append(')');
        }
        String branch =
            repo.branch() != null && !repo.branch().isBlank() ? repo.branch() : "(detached)";
        String head = WorkspaceRepositoryService.shortHead(repo.head());
        line.append(", branch=").append(branch);
        line.append(", head=").append(head == null ? "none" : head);
        return line.toString();
    }

    private WorkspaceRepositoryService.Preparation blankItem(Long id, String state, String error) {
        return new WorkspaceRepositoryService.Preparation(
            id.toString(), null, null, null, null, null, state, error, null);
    }

    private String describe(RuntimeException exception) {
        return exception.getMessage() == null ? "Workspace operation failed" : exception.getMessage();
    }

    /**
     * 单项仓库参数：ID 只接受 JSON 字符串，数字会被 Jackson 静默转成文本并可能丢精度。
     * 字段描述直接进入 prepare_workspace 的 items.properties。
     */
    public record RepositorySpec(
        @ToolParam(description = "Imported repository ID as a decimal string, e.g. \"42\"")
        @JsonDeserialize(using = TextOnlyDeserializer.class)
        String providerRepositoryId,
        @ToolParam(description = "Base commit or branch; omit to use default workspace HEAD or remote default branch", required = false)
        @JsonDeserialize(using = TextOnlyDeserializer.class)
        String base,
        @ToolParam(description = "Target branch to check out; omit to generate a workspace branch", required = false)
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
                        ? "providerRepositoryId must be a decimal string ID, e.g. \"42\""
                        : field + " must be a string");
            }
            return parser.getText();
        }
    }

    private record RepositoryRequest(Long id, String base, String branch) { }

    private Long requiredResourceId(String value) {
        try {
            return Long.valueOf(value == null ? "" : value);
        } catch (IllegalArgumentException exception) {
            throw new IllegalArgumentException("Invalid resource ID");
        }
    }
}
