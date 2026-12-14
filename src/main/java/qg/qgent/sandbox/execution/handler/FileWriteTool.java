package qg.qgent.sandbox.execution.handler;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import qg.qgent.harness.tool.ToolOutput;
import qg.qgent.sandbox.config.SandboxProperties;
import qg.qgent.sandbox.exception.SandboxException;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.util.Arrays;
import java.util.Set;

import static org.springframework.http.HttpStatus.UNPROCESSABLE_ENTITY;

/**
 * 原子写入 UTF-8 文本文件；支持直接创建或整篇覆盖，并保留普通文件与路径边界校验。
 */
@Component
@RequiredArgsConstructor
public class FileWriteTool {
    private static final Set<PosixFilePermission> DEFAULT_FILE_PERMISSIONS =
        Set.of(
            PosixFilePermission.OWNER_READ,
            PosixFilePermission.OWNER_WRITE,
            PosixFilePermission.GROUP_READ,
            PosixFilePermission.OTHERS_READ);

    private final RepositoryFileResolver files;
    private final SandboxProperties properties;

    /**
     * 创建或整篇覆盖 UTF-8 文件。
     */
    public ToolOutput write(Path workspace, String path, String content) {
        if (path == null || path.isBlank() || path.length() > 1024) {
            throw new IllegalArgumentException("Invalid path");
        }
        String text = content == null ? "" : content;
        if (text.length() > 2 * 1024 * 1024) {
            throw new IllegalArgumentException("Content exceeds maximum length");
        }
        Path target = files.resolveForWrite(workspace, path);
        try {
            boolean existed = Files.exists(target, LinkOption.NOFOLLOW_LINKS);
            if (existed
                && (Files.isSymbolicLink(target)
                || !Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS))) {
                throw new SandboxException(
                    UNPROCESSABLE_ENTITY, "TOOL_PATH_INVALID", "Target must be a regular UTF-8 file");
            }
            byte[] previous = existed ? Files.readAllBytes(target) : new byte[0];
            if (existed) {
                decodeUtf8(previous);
            }
            byte[] next = text.getBytes(StandardCharsets.UTF_8);
            // 新建空文件时 previous 与 next 都为空字节数组，存在性已变化，必须实际创建并记为变更。
            boolean changed = !existed || !Arrays.equals(previous, next);
            if (changed) {
                atomicReplace(target, next, properties);
            }
            if (!existed) {
                return ToolOutput.ok("Created " + path + " (" + next.length + " bytes).");
            }
            if (changed) {
                return ToolOutput.ok("Wrote " + path + " (" + next.length + " bytes).");
            }
            return ToolOutput.ok("No changes to " + path + " (" + next.length + " bytes).");
        } catch (SandboxException exception) {
            throw exception;
        } catch (CharacterCodingException exception) {
            throw new SandboxException(
                UNPROCESSABLE_ENTITY, "TOOL_PATH_INVALID", "Existing target file is not valid UTF-8");
        } catch (Exception exception) {
            throw new IllegalStateException("Failed to write file", exception);
        }
    }

    static String decodeUtf8(byte[] bytes) throws CharacterCodingException {
        CharsetDecoder decoder =
            StandardCharsets.UTF_8
                .newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        return decoder.decode(ByteBuffer.wrap(bytes)).toString();
    }

    /**
     * 通过临时文件 + 原子替换写入目标，并保留/修复目标文件的 POSIX 权限与配置的容器运行用户属主；
     * 容器以 root 运行时跳过 chown。
     * 任一步骤失败都保证目标文件要么保持原样，要么已被完整替换（不会出现部分写入）。
     */
    static void atomicReplace(Path target, byte[] next, SandboxProperties properties)
        throws IOException {
        Set<PosixFilePermission> permissions = existingPermissions(target);
        Path temporary = Files.createTempFile(target.getParent(), ".qgents-", ".tmp");
        try {
            Files.write(temporary, next);
            Files.move(
                temporary,
                target,
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING);
            applySandboxOwnership(target, permissions, properties);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private static Set<PosixFilePermission> existingPermissions(Path target) {
        try {
            return Files.getPosixFilePermissions(target, LinkOption.NOFOLLOW_LINKS);
        } catch (UnsupportedOperationException | IOException exception) {
            return DEFAULT_FILE_PERMISSIONS;
        }
    }

    private static void applySandboxOwnership(
        Path target, Set<PosixFilePermission> permissions, SandboxProperties properties)
        throws IOException {
        // 先设置权限（保证 group/others 可读），即使后续 chown 失败，沙箱进程仍能读取文件。
        try {
            Files.setPosixFilePermissions(target, permissions);
        } catch (UnsupportedOperationException e) {
            // 非 POSIX 文件系统（如 Windows 挂载）不支持权限设置，跳过。
        }
        // 容器以 root 运行时无需调整属主，也避免对每个文件做一次无效 chown。
        if (properties.runsAsRoot()) {
            return;
        }
        PosixFileAttributeView view =
            Files.getFileAttributeView(
                target, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
        if (view == null) {
            return;
        }
        try {
            Files.setAttribute(
                target, "unix:uid", properties.containerUid(), LinkOption.NOFOLLOW_LINKS);
            Files.setAttribute(
                target, "unix:gid", properties.containerGid(), LinkOption.NOFOLLOW_LINKS);
        } catch (IOException | UnsupportedOperationException e) {
            // chown 需要特权，失败不阻断写入；文件权限已在上方保证可读。
        }
    }
}
