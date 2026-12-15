package qg.qgent.sandbox.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import qg.qgent.harness.tool.ToolErrors;
import qg.qgent.harness.tool.ToolOutput;
import qg.qgent.sandbox.exception.SandboxException;
import qg.qgent.sandbox.execution.handler.FileEditTool;
import qg.qgent.sandbox.execution.handler.FileReadTool;
import qg.qgent.sandbox.execution.handler.FileWriteTool;
import qg.qgent.sandbox.filesystem.service.WorkspacePathResolver;

import java.nio.file.Path;
import java.util.List;

/**
 * Workspace 文件操作入口：校验工作区会话后直接调用进程内文件处理器，
 * 统一保留读取窗口、路径边界、执行结果和失败码。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SandboxFiles {
    private final SandboxSessionManager sessions;
    private final WorkspacePathResolver paths;
    private final FileReadTool read;
    private final FileWriteTool write;
    private final FileEditTool edit;

    public ToolOutput readFile(Long id, String path, int startLine, int lineCount, int byteOffset) {
        return execute(id, (session, workspace) ->
            read.read(workspace, path, startLine, lineCount, byteOffset));
    }

    public ToolOutput writeFile(Long id, String path, String content) {
        return mutate(id, (session, workspace) -> write.write(workspace, path, content));
    }

    public ToolOutput editFile(Long id, String path, List<FileEditTool.Edit> edits) {
        return mutate(id, (session, workspace) -> edit.edit(workspace, path, edits));
    }

    /**
     * 写入类操作把会话问题也转换为模型可见的失败结果，读取类操作直接抛出。
     */
    private ToolOutput mutate(Long id, FileOperation operation) {
        try {
            return execute(id, operation);
        } catch (RuntimeException exception) {
            return ToolOutput.error(
                "TOOL_FAILED",
                ToolErrors.englishMessage("TOOL_FAILED", exception.getMessage(), "Sandbox execution failed"));
        }
    }

    private ToolOutput execute(Long id, FileOperation operation) {
        SandboxSession session = sessions.require(id);
        Path workspace = paths.resolveLocal(session.storageKey());
        try {
            return operation.apply(session, workspace);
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
        ToolOutput apply(SandboxSession session, Path workspace) throws InterruptedException;
    }
}
