package qg.qgent.sandbox.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import qg.qgent.harness.tool.ToolErrors;
import qg.qgent.harness.tool.ToolOutput;
import qg.qgent.sandbox.exception.SandboxException;
import qg.qgent.sandbox.execution.handler.FileEditTool;
import qg.qgent.sandbox.execution.handler.FileReadTool;
import qg.qgent.sandbox.execution.handler.FileSearchTool;
import qg.qgent.sandbox.execution.handler.FileWriteTool;
import qg.qgent.sandbox.filesystem.service.WorkspacePathResolver;
import qg.qgent.workspace.entity.WorkspaceEntity;
import qg.qgent.workspace.mapper.WorkspaceMapper;
import qg.qgent.workspace.service.WorkspaceService;

import java.nio.file.Path;
import java.util.List;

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

    public ToolOutput readFile(Long id, String path, int startLine, int lineCount, int byteOffset) {
        if (id == null) return ToolOutput.error("TOOL_PATH_INVALID", "File not found");
        return execute(id, false, workspace ->
            read.read(workspace, path, startLine, lineCount, byteOffset));
    }

    public ToolOutput writeFile(Long id, String path, String content) {
        return mutate(id, workspace -> write.write(workspace, path, content));
    }

    public ToolOutput editFile(Long id, String path, List<FileEditTool.Edit> edits) {
        return mutate(id, workspace -> edit.edit(workspace, path, edits));
    }

    public ToolOutput findFiles(Long id, String path, String glob, int limit) {
        if (id == null) return ToolOutput.ok("No files found.");
        return execute(id, false, workspace -> search.find(workspace, path, glob, limit));
    }

    public ToolOutput grepSearch(
        Long id,
        String pattern,
        boolean fixedStrings,
        String path,
        String glob,
        boolean ignoreCase,
        FileSearchTool.GrepMode mode,
        int contextLines) {
        if (id == null) return ToolOutput.ok("No matches found.");
        return execute(
            id,
            false,
            workspace ->
                search.grep(
                    workspace,
                    pattern,
                    fixedStrings,
                    path,
                    glob,
                    ignoreCase,
                    mode,
                    contextLines));
    }

    /**
     * 写入类操作把会话问题也转换为模型可见的失败结果，读取类操作直接抛出。
     */
    private ToolOutput mutate(Long id, FileOperation operation) {
        try {
            return execute(id, true, operation);
        } catch (RuntimeException exception) {
            return ToolOutput.error(
                "TOOL_FAILED",
                ToolErrors.englishMessage("TOOL_FAILED", exception.getMessage(), "Sandbox execution failed"));
        }
    }

    private ToolOutput execute(Long id, boolean createDirectory, FileOperation operation) {
        try {
            WorkspaceEntity entity = workspaces.selectById(id);
            if (entity == null) {
                throw new SandboxException(
                    HttpStatus.NOT_FOUND,
                    "WORKSPACE_NOT_FOUND",
                    "Workspace does not exist");
            }
            String key = WorkspaceService.storageKey(entity);
            Path workspace =
                createDirectory ? paths.resolveLocal(key) : paths.resolveLocalPath(key);
            return operation.apply(workspace);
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
            log.error("sandbox file operation failed workspaceId={}", id, exception);
            return ToolOutput.error("TOOL_EXECUTION_FAILED", "Tool execution failed");
        }
    }

    @FunctionalInterface
    private interface FileOperation {
        ToolOutput apply(Path workspace) throws InterruptedException;
    }
}
