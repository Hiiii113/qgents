package qg.qgent.sandbox.execution.handler;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import qg.qgent.harness.tool.ToolOutput;
import qg.qgent.sandbox.config.SandboxProperties;
import qg.qgent.sandbox.exception.SandboxException;

import java.io.IOException;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

import static org.springframework.http.HttpStatus.CONFLICT;
import static org.springframework.http.HttpStatus.UNPROCESSABLE_ENTITY;

/**
 * 单文件批量精确替换：所有编辑项都在同一份原始文本上唯一匹配并校验无重叠后一次原子写回，保持原始行尾。
 */
@Component
@RequiredArgsConstructor
public class FileEditTool {
    private static final int MAX_TEXT_BYTES = 256 * 1024;
    private static final long MAX_FILE_BYTES = 2L * 1024 * 1024;
    private final RepositoryFileResolver files;
    private final SandboxProperties properties;

    public record Edit(String oldText, String newText) {}

    private record MatchedEdit(int index, int start, int end, String replacement) {}

    public ToolOutput edit(Path workspace, String path, List<Edit> edits) {
        validateArguments(path, edits);
        Path target = files.resolveExisting(workspace, path);
        if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
            throw new SandboxException(
                UNPROCESSABLE_ENTITY, "TOOL_PATH_INVALID", "Target path is not a regular file");
        }
        try {
            if (Files.size(target) > MAX_FILE_BYTES) {
                throw new IllegalArgumentException("File exceeds 2 MiB edit limit");
            }
            byte[] bytes = Files.readAllBytes(target);
            String before = FileWriteTool.decodeUtf8(bytes);
            boolean crlf = isCrLf(bytes);

            List<MatchedEdit> matched = matchAllAgainstOriginal(before, path, edits, crlf);
            List<MatchedEdit> sorted = sortAndRejectOverlaps(matched, path);
            String after = applyAll(before, sorted);

            if (before.equals(after)) {
                return ToolOutput.ok("No changes to " + path + ".");
            }
            FileWriteTool.atomicReplace(target, after.getBytes(StandardCharsets.UTF_8), properties);
            // 不回显 oldText/newText：调用方已持有这些文本，回显只会重复进入永久历史。
            int count = edits.size();
            return ToolOutput.ok(
                "Edited " + path + " (" + count + (count == 1 ? " edit" : " edits") + ").");
        } catch (CharacterCodingException exception) {
            throw new SandboxException(
                UNPROCESSABLE_ENTITY, "TOOL_PATH_INVALID", "File is not valid UTF-8");
        } catch (IOException exception) {
            throw new IllegalStateException("Failed to edit file: " + exception.getMessage(), exception);
        }
    }

    private static void validateArguments(String path, List<Edit> edits) {
        if (path == null || path.isBlank() || path.length() > 1024) {
            throw new IllegalArgumentException("Invalid path");
        }
        if (edits == null || edits.isEmpty()) {
            throw new IllegalArgumentException("edits must not be empty");
        }
        for (int i = 0; i < edits.size(); i++) {
            Edit item = edits.get(i);
            if (item == null) {
                throw new IllegalArgumentException("edits[" + i + "] must not be null");
            }
            if (item.oldText() == null || item.oldText().isEmpty()) {
                throw new IllegalArgumentException("edits[" + i + "].oldText must not be empty");
            }
            if (item.oldText().length() > MAX_TEXT_BYTES) {
                throw new IllegalArgumentException("edits[" + i + "].oldText exceeds maximum length");
            }
            if (item.newText() == null) {
                throw new IllegalArgumentException("edits[" + i + "].newText must not be null");
            }
            if (item.newText().length() > MAX_TEXT_BYTES) {
                throw new IllegalArgumentException("edits[" + i + "].newText exceeds maximum length");
            }
        }
    }

    private static List<MatchedEdit> matchAllAgainstOriginal(
        String original, String path, List<Edit> edits, boolean crlf) {
        List<MatchedEdit> matched = new ArrayList<>(edits.size());
        for (int i = 0; i < edits.size(); i++) {
            Edit item = edits.get(i);
            String oldText = normalizeLineEndings(item.oldText(), crlf);
            String newText = normalizeLineEndings(item.newText(), crlf);
            int start = original.indexOf(oldText);
            if (start < 0) {
                throw new SandboxException(
                    CONFLICT,
                    "EDIT_TEXT_NOT_FOUND",
                    "edits[" + i + "].oldText not found in " + path + "; read the file and provide exact text");
            }
            // 从 start + 1 继续查找，确保像 "aa" 在 "aaa" 中的自重叠重复也能被判为歧义。
            if (original.indexOf(oldText, start + 1) >= 0) {
                throw new SandboxException(
                    CONFLICT,
                    "EDIT_TEXT_AMBIGUOUS",
                    "edits[" + i + "].oldText matches multiple locations in "
                        + path
                        + "; include more surrounding context");
            }
            matched.add(new MatchedEdit(i, start, start + oldText.length(), newText));
        }
        return matched;
    }

    private static List<MatchedEdit> sortAndRejectOverlaps(List<MatchedEdit> matched, String path) {
        List<MatchedEdit> sorted = new ArrayList<>(matched);
        sorted.sort(
            Comparator.comparingInt(MatchedEdit::start)
                .thenComparingInt(MatchedEdit::end)
                .thenComparingInt(MatchedEdit::index));
        for (int i = 1; i < sorted.size(); i++) {
            MatchedEdit prev = sorted.get(i - 1);
            MatchedEdit curr = sorted.get(i);
            if (curr.start() < prev.end()) {
                int first = Math.min(prev.index(), curr.index());
                int second = Math.max(prev.index(), curr.index());
                throw new SandboxException(
                    CONFLICT,
                    "EDIT_RANGE_OVERLAP",
                    "edits[" + first + "] and edits[" + second
                        + "] match overlapping ranges in " + path
                        + "; combine or narrow them so matched ranges do not overlap");
            }
        }
        return sorted;
    }

    private static String applyAll(String original, List<MatchedEdit> sortedNonOverlapping) {
        StringBuilder out = new StringBuilder(original.length());
        int cursor = 0;
        for (MatchedEdit match : sortedNonOverlapping) {
            out.append(original, cursor, match.start());
            out.append(match.replacement());
            cursor = match.end();
        }
        out.append(original, cursor, original.length());
        return out.toString();
    }

    private static String normalizeLineEndings(String text, boolean crlf) {
        String lf = text.replace("\r\n", "\n");
        return crlf ? lf.replace("\n", "\r\n") : lf;
    }

    private static boolean isCrLf(byte[] bytes) {
        for (int i = 1; i < bytes.length; i++) {
            if (bytes[i] == 10 && bytes[i - 1] == 13) {
                return true;
            }
        }
        return false;
    }
}
