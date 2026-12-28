package qg.qgent.sandbox.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import qg.qgent.harness.tool.ToolErrors;
import qg.qgent.harness.tool.ToolOutput;
import qg.qgent.project.storage.ProjectDirectoryService;
import qg.qgent.sandbox.exception.SandboxException;
import qg.qgent.sandbox.execution.handler.FileEditTool;
import qg.qgent.sandbox.execution.handler.FileReadTool;
import qg.qgent.sandbox.execution.handler.FileSearchTool;
import qg.qgent.sandbox.execution.handler.FileWriteTool;
import qg.qgent.sandbox.filesystem.service.WorkspacePathResolver;
import qg.qgent.skill.service.ProjectSkillLock;
import qg.qgent.workspace.entity.WorkspaceEntity;
import qg.qgent.workspace.mapper.WorkspaceMapper;
import qg.qgent.workspace.service.WorkspaceService;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static qg.qgent.project.storage.ProjectDirectoryService.CONTAINER_SKILLS_ROOT;

/**
 * Workspace 文件操作入口：直接解析本地工作区并调用进程内文件处理器，
 * 不启动容器也不管理写租约，统一保留路径边界、执行结果和失败码。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SandboxFiles {
    private final WorkspacePathResolver paths;
    private final WorkspaceMapper workspaces;
    private final FileReadTool read;
    private final FileWriteTool write;
    private final FileEditTool edit;
    private final FileSearchTool search;
    private final ProjectDirectoryService projects;
    private final ProjectSkillLock skillLock;

    private static final String WORKSPACE_NOT_READY = "WORKSPACE_NOT_READY";
    private static final String WORKSPACE_NOT_CREATED =
        "Workspace has not been created yet; call prepare_workspace first";
    private static final String WORKSPACE_NOT_PREPARED =
        "No repository has been prepared in this workspace yet; call prepare_workspace first";

    public ToolOutput readFile(Long id, String path, int startLine, int lineCount, int byteOffset) {
        if (id == null) return ToolOutput.error(WORKSPACE_NOT_READY, WORKSPACE_NOT_CREATED);
        return execute(id, false, true, workspace ->
            read.read(workspace, path, startLine, lineCount, byteOffset));
    }

    public ToolOutput writeFile(Long id, String path, String content) {
        return mutate(id, workspace -> write.write(workspace, path, content));
    }

    public ToolOutput editFile(Long id, String path, List<FileEditTool.Edit> edits) {
        return mutate(id, workspace -> edit.edit(workspace, path, edits));
    }

    public ToolOutput readSkillFile(Long projectId, String path, int startLine, int lineCount, int byteOffset) {
        return execute(projectId, () -> read.read(projects.skillsRoot(projectId), path, startLine, lineCount, byteOffset));
    }

    public ToolOutput writeSkillFile(Long projectId, String path, String content) {
        return mutateSkills(projectId, root -> write.write(root, path, content));
    }

    public ToolOutput editSkillFile(Long projectId, String path, List<FileEditTool.Edit> edits) {
        return mutateSkills(projectId, root -> edit.edit(root, path, edits));
    }

    private ToolOutput mutateSkills(Long projectId, FileOperation operation) {
        return skillLock.withLock(projectId, () -> execute(projectId, () -> operation.apply(projects.skillsRoot(projectId))));
    }

    public ToolOutput findFiles(Long id, String path, String glob, int limit) {
        if (id == null) return ToolOutput.error(WORKSPACE_NOT_READY, WORKSPACE_NOT_CREATED);
        return execute(id, false, true, workspace -> search.find(workspace, "", path, glob, limit));
    }

    public ToolOutput findSkillFiles(Long projectId, String path, String glob, int limit) {
        return execute(projectId, () -> search.find(projects.skillsRoot(projectId), CONTAINER_SKILLS_ROOT + "/",
            path, glob, limit));
    }

    public ToolOutput grepSearch(
        Long projectId,
        Long workspaceId,
        String pattern,
        boolean fixedStrings,
        List<String> workspaceTargets,
        List<String> skillTargets,
        String glob,
        boolean ignoreCase,
        FileSearchTool.GrepMode mode,
        int contextLines) {
        return execute(projectId, () -> {
            var scopes = new ArrayList<FileSearchTool.SearchScope>(2);
            if (!workspaceTargets.isEmpty()) {
                Path workspace = workspacePath(workspaceId, false);
                if (isUnprepared(workspace)) return ToolOutput.error(WORKSPACE_NOT_READY, WORKSPACE_NOT_PREPARED);
                scopes.add(new FileSearchTool.SearchScope(workspace, "", workspaceTargets));
            }
            if (!skillTargets.isEmpty()) {
                scopes.add(new FileSearchTool.SearchScope(projects.skillsRoot(projectId),
                    CONTAINER_SKILLS_ROOT + "/", skillTargets));
            }
            return search.grep(scopes, pattern, fixedStrings, glob, ignoreCase, mode, contextLines);
        });
    }

    /**
     * 写入类操作把会话问题也转换为模型可见的失败结果，读取类操作直接抛出。
     */
    private ToolOutput mutate(Long id, FileOperation operation) {
        try {
            return execute(id, true, false, operation);
        } catch (RuntimeException exception) {
            return ToolOutput.error(
                "TOOL_FAILED",
                ToolErrors.englishMessage("TOOL_FAILED", exception.getMessage(), "Sandbox execution failed"));
        }
    }

    private ToolOutput execute(
        Long id, boolean createDirectory, boolean requirePrepared, FileOperation operation) {
        return execute(id, () -> {
            Path workspace = workspacePath(id, createDirectory);
            if (requirePrepared && isUnprepared(workspace)) {
                return ToolOutput.error(WORKSPACE_NOT_READY, WORKSPACE_NOT_PREPARED);
            }
            return operation.apply(workspace);
        });
    }

    private Path workspacePath(Long id, boolean createDirectory) {
        WorkspaceEntity entity = workspaces.selectById(id);
        if (entity == null) {
            throw new SandboxException(HttpStatus.NOT_FOUND, "WORKSPACE_NOT_FOUND", "Workspace does not exist");
        }
        String key = WorkspaceService.storageKey(entity);
        return createDirectory ? paths.resolveLocal(key) : paths.resolveLocalPath(key);
    }

    private ToolOutput execute(Long storageId, FileCall operation) {
        try {
            return operation.run();
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            return ToolOutput.error("TOOL_EXECUTION_TIMED_OUT", "Tool execution timed out or was interrupted");
        } catch (SandboxException exception) {
            String message =
                exception.getCode().startsWith("EDIT_")
                    ? exception.getMessage()
                    : ToolErrors.englishMessage(exception.getCode(), exception.getMessage(), "File operation failed");
            return ToolOutput.error(exception.getCode(), message);
        } catch (IllegalArgumentException exception) {
            return ToolOutput.error(
                "TOOL_ARGUMENT_INVALID",
                ToolErrors.englishMessage("TOOL_ARGUMENT_INVALID", exception.getMessage(), "Invalid tool argument"));
        } catch (RuntimeException exception) {
            log.error("file operation failed storageId={}", storageId, exception);
            return ToolOutput.error("TOOL_EXECUTION_FAILED", "Tool execution failed");
        }
    }

    private boolean isUnprepared(Path workspace) {
        if (!Files.isDirectory(workspace)) {
            return true;
        }
        try (Stream<Path> entries = Files.list(workspace)) {
            return entries.findAny().isEmpty();
        } catch (IOException exception) {
            return false;
        }
    }

    @FunctionalInterface
    private interface FileOperation {
        ToolOutput apply(Path workspace) throws InterruptedException;
    }

    @FunctionalInterface
    private interface FileCall {
        ToolOutput run() throws InterruptedException;
    }
}
