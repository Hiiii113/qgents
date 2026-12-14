package qg.qgent.sandbox.execution.handler;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import qg.qgent.harness.tool.ToolOutput;
import qg.qgent.sandbox.config.SandboxProperties;
import qg.qgent.sandbox.exception.SandboxException;

import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;

import static org.springframework.http.HttpStatus.CONFLICT;
import static org.springframework.http.HttpStatus.UNPROCESSABLE_ENTITY;

/**
 * 基于当前文件文本的精确替换；不要求模型提供 Diff 行号或文件哈希，并保持原始行尾。
 */
@Component
@RequiredArgsConstructor
public class FileEditTool {
    private static final int MAX_TEXT_BYTES = 256 * 1024;
    private final RepositoryFileResolver files;
    private final SandboxProperties properties;

    /**
     * 将唯一匹配的 oldText 替换为 newText；replaceAll 为 true 时替换全部匹配。
     */
    public ToolOutput edit(
        Path workspace,
        String path,
        String oldText,
        String newText,
        boolean replaceAll) {
        if (path == null || path.isBlank() || path.length() > 1024) {
            throw new IllegalArgumentException("Invalid path");
        }
        if (oldText == null || oldText.isEmpty()) {
            throw new IllegalArgumentException("oldText must not be empty");
        }
        if (oldText.length() > MAX_TEXT_BYTES) {
            throw new IllegalArgumentException("oldText exceeds maximum length");
        }
        String replacement = newText == null ? "" : newText;
        if (replacement.length() > MAX_TEXT_BYTES) {
            throw new IllegalArgumentException("newText exceeds maximum length");
        }
        Path target = files.resolveExisting(workspace, path);
        if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
            throw new SandboxException(
                UNPROCESSABLE_ENTITY, "TOOL_PATH_INVALID", "Target path is not a regular file");
        }
        try {
            if (Files.size(target) > 2 * 1024 * 1024) {
                throw new IllegalArgumentException("File exceeds 2 MiB edit limit");
            }
            byte[] bytes = Files.readAllBytes(target);
            String before = FileWriteTool.decodeUtf8(bytes);
            // 编辑 CRLF 文件时把参数里的 LF 同步为 CRLF，保留磁盘行尾风格。
            if (isCrLf(bytes)) {
                oldText = oldText.replace("\r\n", "\n").replace("\n", "\r\n");
                replacement = replacement.replace("\r\n", "\n").replace("\n", "\r\n");
            }
            int position = before.indexOf(oldText);
            if (position < 0) {
                throw new SandboxException(
                    CONFLICT,
                    "EDIT_TEXT_NOT_FOUND",
                    "oldText not found in " + path + "; read the file and provide exact text");
            }
            int second = before.indexOf(oldText, position + oldText.length());
            if (!replaceAll && second >= 0) {
                throw new SandboxException(
                    CONFLICT,
                    "EDIT_TEXT_AMBIGUOUS",
                    "oldText matches multiple locations in "
                        + path
                        + "; include more surrounding context or set replaceAll=true");
            }
            int count = replaceAll ? countOccurrences(before, oldText) : 1;
            String after =
                replaceAll
                    ? before.replace(oldText, replacement)
                    : before.substring(0, position)
                        + replacement
                        + before.substring(position + oldText.length());
            boolean changed = !before.equals(after);
            if (changed) {
                FileWriteTool.atomicReplace(target, after.getBytes(StandardCharsets.UTF_8), properties);
            }
            // 不回显 oldText/newText：调用方已持有这两段文本，回显只会重复进入永久历史。
            if (!changed) {
                return ToolOutput.ok("No changes to " + path + ".");
            }
            if (count > 1) {
                return ToolOutput.ok("Edited " + path + " (" + count + " replacements).");
            }
            return ToolOutput.ok("Edited " + path + ".");
        } catch (SandboxException exception) {
            throw exception;
        } catch (CharacterCodingException exception) {
            throw new SandboxException(
                UNPROCESSABLE_ENTITY, "TOOL_PATH_INVALID", "File is not valid UTF-8");
        } catch (Exception exception) {
            throw new IllegalStateException("Failed to edit file: " + exception.getMessage(), exception);
        }
    }

    private static boolean isCrLf(byte[] bytes) {
        for (int i = 1; i < bytes.length; i++) {
            if (bytes[i] == 10 && bytes[i - 1] == 13) {
                return true;
            }
        }
        return false;
    }

    private static int countOccurrences(String text, String needle) {
        int count = 0;
        int index = 0;
        while ((index = text.indexOf(needle, index)) >= 0) {
            count++;
            index += needle.length();
        }
        return count;
    }
}
