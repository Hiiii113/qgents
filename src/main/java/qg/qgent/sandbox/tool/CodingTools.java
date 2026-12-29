package qg.qgent.sandbox.tool;

import qg.qgent.harness.tool.ParallelTool;
import qg.qgent.harness.tool.Tool;
import qg.qgent.harness.tool.ToolOutput;
import qg.qgent.harness.tool.ToolParam;
import qg.qgent.sandbox.execution.handler.FileEditTool;
import qg.qgent.sandbox.execution.handler.FileReadTool;
import qg.qgent.sandbox.execution.handler.FileSearchTool;
import qg.qgent.sandbox.service.SandboxFiles;
import qg.qgent.skill.service.SkillDirectoryNames;
import qg.qgent.workspace.service.WorkSession;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import static qg.qgent.project.storage.ProjectDirectoryService.CONTAINER_SKILLS_ROOT;

/**
 * 面向模型的文件工具：直接返回原文和简洁英文结果，不维护文件版本缓存。
 */
public class CodingTools {
    private static final int MAX_PATH_LENGTH = 1024;
    private static final int MAX_GLOB_LENGTH = 512;
    private static final int MAX_PATTERN_LENGTH = 1024;
    private static final int MAX_WRITE_BYTES = 256 * 1024;
    private static final String WORKSPACE_NOT_READY = "WORKSPACE_NOT_READY";
    private static final String WORKSPACE_NOT_CREATED =
        "Workspace has not been created yet; call prepare_workspace first";
    private static final String FILE_PATH = "Workspace-relative file path or /qgents/skills/...";

    private final Long actorId;
    private final Long projectId;
    private final WorkSession session;
    private final SandboxFiles files;

    public CodingTools(Long actorId, Long projectId, WorkSession session, SandboxFiles files) {
        this.actorId = actorId;
        this.projectId = projectId;
        this.session = session;
        this.files = files;
    }

    @ParallelTool
    @Tool(
        name = "read_file",
        description =
            "Read raw UTF-8 text from a workspace or skill file without line numbers. "
                + "Returns at most 2000 lines or 50 KiB per call, whichever comes first. "
                + "Use startLine and lineCount to select a range, and follow the continuation hint "
                + "(startLine, plus byteOffset for ultra-long lines) to read further. "
                + "For workspace files, call prepare_workspace first.")
    public ToolOutput readFile(
        @ToolParam(description = FILE_PATH) String path,
        @ToolParam(description = "1-based starting line number (default 1)", required = false)
        Integer startLine,
        @ToolParam(description = "Maximum number of lines to return, 1-2000 (default 2000)", required = false)
        Integer lineCount,
        @ToolParam(
            description = "0-based UTF-8 byte offset within startLine to continue an ultra-long line (default 0)",
            required = false)
        Integer byteOffset) {
        path = resolveFile(path);
        int start = number(startLine, 1, 1, Integer.MAX_VALUE, "startLine");
        int count = number(lineCount, FileReadTool.DEFAULT_MAX_LINES, 1, FileReadTool.MAX_LINES, "lineCount");
        int offset = number(byteOffset, 0, 0, Integer.MAX_VALUE, "byteOffset");
        if (isSkillPath(path)) {
            return files.readSkillFile(actorId, projectId, relativeSkillPath(path), start, count, offset);
        }
        Long workspaceId = session.readableWorkspaceId();
        if (workspaceId == null) {
            return ToolOutput.error(WORKSPACE_NOT_READY, WORKSPACE_NOT_CREATED);
        }
        return files.readFile(workspaceId, path, start, count, offset);
    }

    @Tool(
        name = "write_file",
        description =
            "Create or completely overwrite a UTF-8 workspace or skill file, creating missing parent directories. "
                + "No prior read_file call is required.")
    public ToolOutput writeFile(
        @ToolParam(description = FILE_PATH) String path,
        @ToolParam(description = "Full UTF-8 file content (empty string allowed, max 256 KiB)")
        String content) {
        path = resolveFile(path);
        if (content == null) {
            throw new IllegalArgumentException("content must not be null");
        }
        if (content.getBytes(StandardCharsets.UTF_8).length > MAX_WRITE_BYTES) {
            return ToolOutput.error("TOOL_ARGUMENT_INVALID", "content must not exceed 256 KiB");
        }
        if (isSkillPath(path)) {
            return files.writeSkillFile(actorId, projectId, relativeSkillPath(path), content);
        }
        return files.writeFile(session.ensureLease(), path, content);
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
        @ToolParam(description = FILE_PATH) String path,
        @ToolParam(description = "Non-empty list of independent edits matched against the original file")
        List<EditSpec> edits) {
        path = resolveFile(path);
        List<FileEditTool.Edit> validated = validateEdits(edits);
        if (isSkillPath(path)) {
            return files.editSkillFile(actorId, projectId, relativeSkillPath(path), validated);
        }
        return files.editFile(session.ensureLease(), path, validated);
    }

    @ParallelTool
    @Tool(
        name = "find_files",
        description =
            "Find workspace or skill files by glob pattern and skip common "
                + "dependency/build directories. Returns sorted paths, default 200, max 1000; "
                + "output notes when truncated. For workspace searches, call prepare_workspace first.")
    public ToolOutput findFiles(
        @ToolParam(description = "Glob matched relative to the root or search directory, e.g. **/*.java")
        String glob,
        @ToolParam(description = "Workspace-relative directory (default root) or /qgents/skills directory", required = false)
        String path,
        @ToolParam(description = "Maximum paths to return, 1-1000 (default 200)", required = false)
        Integer limit) {
        String directory = resolveDirectory(path);
        String pattern = validateGlob(glob, "glob");
        int maximum = number(limit, FileSearchTool.DEFAULT_LIMIT, 1, FileSearchTool.MAX_LIMIT, "limit");
        if (isSkillPath(directory)) {
            return files.findSkillFiles(actorId, projectId, relativeSkillPath(directory), pattern, maximum);
        }
        Long workspaceId = session.readableWorkspaceId();
        if (workspaceId == null) {
            return ToolOutput.error(WORKSPACE_NOT_READY, WORKSPACE_NOT_CREATED);
        }
        return files.findFiles(workspaceId, directory, pattern, maximum);
    }

    @ParallelTool
    @Tool(
        name = "grep_search",
        description =
            "Search UTF-8 workspace or skill files by regular expression or literal string. Skips common "
                + "dependency/build directories and binary files. mode=content returns path:line:text "
                + "(context lines use path-line-text); mode=files lists matching files. Truncates at 200 results "
                + "or 50 KiB. For workspace searches, call prepare_workspace first.")
    public ToolOutput grepSearch(
        @ToolParam(description = "Regular expression, or literal text when fixedStrings=true")
        String pattern,
        @ToolParam(description = "Treat pattern as a literal string (default false)", required = false)
        Boolean fixedStrings,
        @ToolParam(description = "Workspace-relative or /qgents/skills path to search, in addition to paths", required = false)
        String path,
        @ToolParam(description = "Optional glob filter for relative paths or file names", required = false)
        String glob,
        @ToolParam(description = "Case-insensitive matching (default false)", required = false)
        Boolean ignoreCase,
        @ToolParam(description = "Output mode: content or files (default content)", required = false)
        String mode,
        @ToolParam(description = "Context lines before and after each match, 0-5 (default 0)", required = false)
        Integer contextLines,
        @ToolParam(
            description = "Additional workspace-relative or /qgents/skills paths. Defaults to the workspace root if both path and paths are omitted.",
            required = false)
        List<String> paths) {
        if (pattern == null || pattern.isBlank()) {
            throw new IllegalArgumentException("pattern must not be blank");
        }
        if (pattern.length() > MAX_PATTERN_LENGTH) {
            throw new IllegalArgumentException("pattern exceeds maximum length");
        }
        List<String> targets = resolveSearchPaths(path, paths);
        String fileGlob = glob == null || glob.isBlank() ? null : validateGlob(glob, "glob");
        int context = number(contextLines, 0, 0, FileSearchTool.MAX_CONTEXT_LINES, "contextLines");
        FileSearchTool.GrepMode grepMode = grepMode(mode);
        List<String> workspaceTargets = new ArrayList<>();
        List<String> skillTargets = new ArrayList<>();
        for (String target : targets) {
            if (isSkillPath(target)) {
                skillTargets.add(relativeSkillPath(target));
            } else {
                workspaceTargets.add(target);
            }
        }
        Long workspaceId = null;
        if (!workspaceTargets.isEmpty()) {
            workspaceId = session.readableWorkspaceId();
            if (workspaceId == null) {
                return ToolOutput.error(WORKSPACE_NOT_READY, WORKSPACE_NOT_CREATED);
            }
        }
        return files.grepSearch(
            actorId,
            projectId,
            workspaceId,
            pattern,
            Boolean.TRUE.equals(fixedStrings),
            workspaceTargets,
            skillTargets,
            fileGlob,
            Boolean.TRUE.equals(ignoreCase),
            grepMode,
            context);
    }

    private List<String> resolveSearchPaths(String path, List<String> paths) {
        List<String> targets = new ArrayList<>();
        if (path != null && !path.isBlank()) {
            targets.add(resolveDirectory(path));
        }
        if (paths != null) {
            for (String target : paths) {
                if (target == null || target.isBlank()) {
                    throw new IllegalArgumentException("paths must contain non-blank file or directory paths");
                }
                targets.add(resolveDirectory(target));
            }
        }
        return targets.isEmpty() ? List.of(".") : targets;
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
        String path = resolveDirectory(value);
        if (".".equals(path) || CONTAINER_SKILLS_ROOT.equals(path)) {
            throw new IllegalArgumentException("A file path is required");
        }
        return path;
    }

    private String resolveDirectory(String value) {
        String input = value == null ? "" : value.replace('\\', '/');
        String path = isSkillPath(input) ? normalizeSkillPath(input) : WorkSession.resolveDirectory(".", value);
        if (path.length() > MAX_PATH_LENGTH) {
            throw new IllegalArgumentException("path exceeds maximum length");
        }
        return path;
    }

    private static boolean isSkillPath(String path) {
        return path.equals(CONTAINER_SKILLS_ROOT) || path.startsWith(CONTAINER_SKILLS_ROOT + "/");
    }

    private static String relativeSkillPath(String path) {
        return path.equals(CONTAINER_SKILLS_ROOT) ? "." : path.substring(CONTAINER_SKILLS_ROOT.length() + 1);
    }

    private static String normalizeSkillPath(String path) {
        List<String> parts = new ArrayList<>();
        for (String part : relativeSkillPath(path).split("/")) {
            if (part.isEmpty() || part.equals(".")) continue;
            if (!SkillDirectoryNames.isSafeSegment(part)) {
                throw new IllegalArgumentException("Invalid path segment under /qgents/skills");
            }
            parts.add(part);
        }
        return parts.isEmpty() ? CONTAINER_SKILLS_ROOT : CONTAINER_SKILLS_ROOT + "/" + String.join("/", parts);
    }

    private static String validateGlob(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " must not be blank");
        }
        String trimmed = value.trim();
        if (trimmed.length() > MAX_GLOB_LENGTH) {
            throw new IllegalArgumentException(name + " exceeds maximum length");
        }
        return trimmed;
    }

    private static FileSearchTool.GrepMode grepMode(String value) {
        if (value == null || value.isBlank()) return FileSearchTool.GrepMode.CONTENT;
        return switch (value.trim().toLowerCase(Locale.ROOT)) {
            case "content" -> FileSearchTool.GrepMode.CONTENT;
            case "files" -> FileSearchTool.GrepMode.FILES;
            default -> throw new IllegalArgumentException("mode must be content or files");
        };
    }

    private static int number(Integer value, int fallback, int min, int max, String name) {
        int result = value == null ? fallback : value;
        if (result < min || result > max) {
            throw new IllegalArgumentException(name + " must be between " + min + " and " + max);
        }
        return result;
    }
}
