package qg.qgent.sandbox.tool;

import qg.qgent.harness.tool.ParallelTool;
import qg.qgent.harness.tool.Tool;
import qg.qgent.harness.tool.ToolOutput;
import qg.qgent.harness.tool.ToolParam;
import qg.qgent.sandbox.execution.handler.FileEditTool;
import qg.qgent.sandbox.execution.handler.FileReadTool;
import qg.qgent.sandbox.service.SandboxFiles;
import qg.qgent.workspace.service.WorkSession;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * 面向模型的文件工具：直接返回原文和简洁英文结果，不维护文件版本缓存。
 */
public class CodingTools {
    private static final int MAX_PATH_LENGTH = 1024;
    private static final int MAX_WRITE_BYTES = 256 * 1024;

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
        if (content.getBytes(StandardCharsets.UTF_8).length > MAX_WRITE_BYTES) {
            return ToolOutput.error("TOOL_ARGUMENT_INVALID", "content must not exceed 256 KiB");
        }
        return files.writeFile(session.ensure(), path, content);
    }

    public record EditSpec(
        @ToolParam(description = "Exact text to replace (must match uniquely in the original file)")
        String oldText,
        @ToolParam(description = "Replacement text (empty string deletes the matched text)")
        String newText) {}

    @Tool(
        name = "edit_file",
        description =
            "Apply one or more exact text edits to an existing UTF-8 file in a single atomic write, preserving line endings. "
                + "Every edit's oldText must match uniquely in the original file and matched ranges must not overlap. "
                + "If any edit fails validation, the file is left unchanged. Pass empty newText to delete matched text.")
    public ToolOutput editFile(
        @ToolParam(description = "Workspace-relative file path") String path,
        @ToolParam(description = "Non-empty list of independent edits matched against the original file")
        List<EditSpec> edits) {
        path = resolveFile(path);
        List<FileEditTool.Edit> validated = validateEdits(edits);
        return files.editFile(session.ensure(), path, validated);
    }

    private static List<FileEditTool.Edit> validateEdits(List<EditSpec> edits) {
        if (edits == null || edits.isEmpty()) {
            throw new IllegalArgumentException("edits must not be empty");
        }
        List<FileEditTool.Edit> result = new ArrayList<>(edits.size());
        for (int i = 0; i < edits.size(); i++) {
            EditSpec item = edits.get(i);
            if (item == null) {
                throw new IllegalArgumentException("edits[" + i + "] must not be null");
            }
            if (item.oldText() == null || item.oldText().isEmpty()) {
                throw new IllegalArgumentException("edits[" + i + "].oldText must not be empty");
            }
            if (item.oldText().length() > MAX_WRITE_BYTES) {
                throw new IllegalArgumentException("edits[" + i + "].oldText exceeds maximum length");
            }
            if (item.newText() == null) {
                throw new IllegalArgumentException("edits[" + i + "].newText must not be null");
            }
            if (item.newText().length() > MAX_WRITE_BYTES) {
                throw new IllegalArgumentException("edits[" + i + "].newText exceeds maximum length");
            }
            result.add(new FileEditTool.Edit(item.oldText(), item.newText()));
        }
        return result;
    }

    private String resolveFile(String value) {
        String path = WorkSession.resolveDirectory(".", value);
        if (".".equals(path) || path.length() > MAX_PATH_LENGTH) {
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
