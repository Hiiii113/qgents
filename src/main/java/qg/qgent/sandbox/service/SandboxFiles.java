package qg.qgent.sandbox.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import qg.qgent.harness.tool.ToolOutput;
import qg.qgent.sandbox.exception.SandboxException;
import qg.qgent.sandbox.execution.handler.FileEditTool;
import qg.qgent.sandbox.execution.handler.FileReadTool;
import qg.qgent.sandbox.execution.handler.FileWriteTool;
import qg.qgent.sandbox.filesystem.service.WorkspacePathResolver;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

/**
 * Workspace 文件操作入口：校验工作区会话后直接调用进程内文件处理器，
 * 统一保留读取窗口、路径边界、执行结果和失败码。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SandboxFiles {
    private static final int MAX_WRITE_BYTES = 256 * 1024;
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
        if (content == null || content.getBytes(StandardCharsets.UTF_8).length > MAX_WRITE_BYTES) {
            return ToolOutput.error(
                "TOOL_ARGUMENT_INVALID", "content must not be null or exceed 256 KiB");
        }
        return mutate(id, (session, workspace) -> write.write(workspace, path, content));
    }

    public ToolOutput editFile(
        Long id, String path, String oldText, String newText, boolean replaceAll) {
        return mutate(id, (session, workspace) ->
            edit.edit(workspace, path, oldText, newText, replaceAll));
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
                exception.getMessage() == null ? "Sandbox execution failed" : exception.getMessage());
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
            return ToolOutput.error(
                exception.getCode(),
                exception.getMessage() == null ? "File operation failed" : exception.getMessage());
        } catch (IllegalArgumentException exception) {
            return ToolOutput.error(
                "TOOL_ARGUMENT_INVALID",
                exception.getMessage() == null ? "Invalid tool argument" : exception.getMessage());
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
