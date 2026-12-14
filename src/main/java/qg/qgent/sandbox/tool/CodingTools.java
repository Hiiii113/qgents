package qg.qgent.sandbox.tool;

import qg.qgent.harness.tool.ParallelTool;
import qg.qgent.harness.tool.Tool;
import qg.qgent.harness.tool.ToolOutput;
import qg.qgent.harness.tool.ToolParam;
import qg.qgent.sandbox.execution.handler.FileReadTool;
import qg.qgent.sandbox.service.SandboxFiles;
import qg.qgent.workspace.service.WorkSession;

/**
 * 面向模型的文件工具：直接返回原文和简洁英文结果，不维护文件版本缓存。
 */
public class CodingTools {
    private final WorkSession session;
    private final SandboxFiles files;

    public CodingTools(WorkSession session, SandboxFiles files) {
        this.session = session;
        this.files = files;
    }

    @ParallelTool
    @Tool(
        name = "read_file",
        description =
            "Read raw UTF-8 text from a workspace file without line numbers. "
                + "Returns at most 2000 lines or 50 KiB per call, whichever comes first. "
                + "Use startLine and lineCount to select a range, and follow the continuation hint "
                + "(startLine, plus byteOffset for ultra-long lines) to read further.")
    public ToolOutput readFile(
        @ToolParam(description = "Workspace-relative file path") String path,
        @ToolParam(description = "1-based starting line number (default 1)", required = false)
        Integer startLine,
        @ToolParam(description = "Maximum number of lines to return, 1-2000 (default 2000)", required = false)
        Integer lineCount,
        @ToolParam(
            description = "0-based UTF-8 byte offset within startLine to continue an ultra-long line (default 0)",
            required = false)
        Integer byteOffset) {
        path = resolveFile(path);
        return files.readFile(
            session.ensure(),
            path,
            number(startLine, 1, 1, Integer.MAX_VALUE, "startLine"),
            number(lineCount, FileReadTool.DEFAULT_MAX_LINES, 1, FileReadTool.MAX_LINES, "lineCount"),
            number(byteOffset, 0, 0, Integer.MAX_VALUE, "byteOffset"));
    }

    @Tool(
        name = "write_file",
        description =
            "Create or completely overwrite a UTF-8 file in the workspace, creating missing parent directories. "
                + "No prior read_file call is required.")
    public ToolOutput writeFile(
        @ToolParam(description = "Workspace-relative file path") String path,
        @ToolParam(description = "Full UTF-8 file content (empty string allowed, max 256 KiB)")
        String content) {
        path = resolveFile(path);
        if (content == null) {
            throw new IllegalArgumentException("content must not be null");
        }
        return files.writeFile(session.ensure(), path, content);
    }

    @Tool(
        name = "edit_file",
        description =
            "Replace exact text in an existing UTF-8 file while preserving line endings. "
                + "By default oldText must match once; add surrounding context or set replaceAll=true for multiple matches. "
                + "Pass empty newText to delete matched text.")
    public ToolOutput editFile(
        @ToolParam(description = "Workspace-relative file path") String path,
        @ToolParam(description = "Exact text to replace (may span multiple lines)") String oldText,
        @ToolParam(description = "Replacement text (empty string deletes the matched text)") String newText,
        @ToolParam(description = "Replace all matches instead of requiring a unique match (default false)", required = false)
        Boolean replaceAll) {
        path = resolveFile(path);
        if (oldText == null || oldText.isEmpty() || newText == null) {
            throw new IllegalArgumentException("oldText must not be empty and newText must not be null");
        }
        return files.editFile(
            session.ensure(), path, oldText, newText, Boolean.TRUE.equals(replaceAll));
    }

    private String resolveFile(String value) {
        String path = WorkSession.resolveDirectory(".", value);
        if (".".equals(path)) {
            throw new IllegalArgumentException("A workspace-relative file path is required");
        }
        return path;
    }

    private static int number(Integer value, int fallback, int min, int max, String name) {
        int result = value == null ? fallback : value;
        if (result < min || result > max) {
            throw new IllegalArgumentException(name + " must be between " + min + " and " + max);
        }
        return result;
    }
}
