package qg.qgent.attachment.storage;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import qg.qgent.attachment.dto.UploadCredential;
import qg.qgent.common.web.ApiException;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;

/**
 * 未启用 OSS 时，将附件存入本地磁盘。
 */
@Component
@ConditionalOnProperty(
    prefix = "aliyun.oss",
    name = "enabled",
    havingValue = "false",
    matchIfMissing = true)
public class LocalAttachmentStorage implements AttachmentStorageStrategy {

    private static final Logger log = LoggerFactory.getLogger(LocalAttachmentStorage.class);
    private static final String OBJECT_KEY_PATTERN = "projects/[0-9]+/attachments/[0-9]+";

    private final Path root;
    private final Duration expiry;

    public LocalAttachmentStorage(
        @Value("${app.attachment-local-root:./data/attachments}") String root,
        @Value("${app.attachment-upload-expiry-seconds:900}") long expirySeconds) {
        this.root = Path.of(root).toAbsolutePath().normalize();
        this.expiry = Duration.ofSeconds(expirySeconds);
    }

    @Override
    public UploadCredential createCredential(String objectKey, String mediaType) {
        LocalDateTime expiresAt = LocalDateTime.now(ZoneOffset.UTC).plus(expiry);
        // 代理上传：uploadUrl 指向后端代理端点（相对路径，前端按 API base origin 解析）。
        Map<String, String> headers =
            mediaType == null || mediaType.isBlank()
                ? Map.of()
                : Map.of("Content-Type", mediaType);
        return new UploadCredential("/api/v1/" + objectKey, "PUT", headers, expiresAt);
    }

    @Override
    public StagedUpload stageBytes(
        String objectKey, InputStream bytes, long expectedSize, long maxSize) {
        Path target = resolve(objectKey);
        Path temporary = null;
        boolean staged = false;
        try {
            Files.createDirectories(target.getParent());
            temporary = Files.createTempFile(target.getParent(), ".upload-", ".tmp");
            try (InputStream in = bytes;
                 var out = Files.newOutputStream(temporary)) {
                byte[] buffer = new byte[8192];
                long total = 0;
                int count;
                while ((count = in.read(buffer)) != -1) {
                    total += count;
                    if (total > maxSize) {
                        throw new ApiException(
                            HttpStatus.PAYLOAD_TOO_LARGE,
                            "ATTACHMENT_TOO_LARGE",
                            "文件大小超过上限 " + maxSize + " 字节");
                    }
                    out.write(buffer, 0, count);
                }
                if (total != expectedSize) {
                    throw new ApiException(
                        HttpStatus.CONFLICT, "ATTACHMENT_SIZE_MISMATCH", "实际文件大小与申请上传时不一致");
                }
            }
            staged = true;
            return new LocalStagedUpload(temporary, target);
        } catch (IOException e) {
            throw new IllegalStateException("Unable to store attachment locally: " + objectKey, e);
        } finally {
            if (!staged && temporary != null) deleteTemporary(temporary);
        }
    }

    private record LocalStagedUpload(Path temporary, Path target) implements StagedUpload {
        @Override
        public void promote() {
            try {
                Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException e) {
                throw new IllegalStateException("Unable to promote staged attachment: " + target, e);
            }
        }

        @Override
        public void close() {
            deleteTemporary(temporary);
        }
    }

    private static void deleteTemporary(Path temporary) {
        // 清理失败不能覆盖真正的失败原因：残留的 .upload-*.tmp 不在读取路径上。
        try {
            Files.deleteIfExists(temporary);
        } catch (IOException e) {
            log.warn("Unable to delete staged attachment {}", temporary, e);
        }
    }

    @Override
    public OptionalLong objectSize(String objectKey) {
        Path path = resolve(objectKey);
        try {
            return OptionalLong.of(Files.size(path));
        } catch (java.nio.file.NoSuchFileException e) {
            return OptionalLong.empty();
        } catch (IOException e) {
            throw new IllegalStateException("Unable to read attachment size: " + objectKey, e);
        }
    }

    @Override
    public AttachmentContent loadContent(String objectKey, String fileName, String contentType) {
        Path target = resolve(objectKey);
        String resolvedType =
            contentType == null || contentType.isBlank()
                ? "application/octet-stream"
                : contentType;
        try {
            long size = Files.size(target);
            return new AttachmentContent(
                Files.newInputStream(target), resolvedType, fileName, size);
        } catch (IOException e) {
            throw new IllegalStateException(
                "Unable to read attachment from local storage: " + objectKey, e);
        }
    }

    @Override
    public InputStream loadRange(String objectKey, long start, long end) {
        try {
            FileChannel channel = FileChannel.open(resolve(objectKey), StandardOpenOption.READ);
            try {
                channel.position(start);
            } catch (IOException | RuntimeException e) {
                channel.close();
                throw e;
            }
            // 定位后限制可读长度，避免为了读取尾段而扫描前面的文件内容。
            return new FilterInputStream(Channels.newInputStream(channel)) {
                private long remaining = end - start + 1;

                @Override
                public int read() throws IOException {
                    if (remaining == 0) return -1;
                    int value = super.read();
                    if (value != -1) remaining--;
                    return value;
                }

                @Override
                public int read(byte[] bytes, int offset, int length) throws IOException {
                    if (length == 0) return 0;
                    if (remaining == 0) return -1;
                    int count = in.read(bytes, offset, (int) Math.min(length, remaining));
                    if (count != -1) remaining -= count;
                    return count;
                }
            };
        } catch (IOException e) {
            throw new IllegalStateException("Unable to read attachment range: " + objectKey, e);
        }
    }

    @Override
    public void deleteProjectObjects(Long projectId, List<String> objectKeys) {
        Path projects = root.resolve("projects");
        Path project = projects.resolve(projectId.toString());
        Path attachments = project.resolve("attachments");
        try {
            Path realRoot = root.toRealPath();
            checkCleanupDirectory(projects, realRoot);
            checkCleanupDirectory(project, realRoot);
            try {
                checkCleanupDirectory(attachments, realRoot);
                for (String objectKey : objectKeys) {
                    deleteProjectObject(attachments, objectKey);
                }
                Files.deleteIfExists(attachments);
            } catch (NoSuchFileException ignored) {
                // 项目没有附件目录，仍可回收空的项目目录。
            }
            Files.deleteIfExists(project);
        } catch (NoSuchFileException | DirectoryNotEmptyException ignored) {
            // 项目没有本地文件，或目录仍有其他内容。
        } catch (IOException error) {
            log.warn("Unable to clean local attachment directories for project {}", projectId, error);
        }
    }

    private void checkCleanupDirectory(Path directory, Path realRoot) throws IOException {
        var attributes = Files.readAttributes(directory, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!attributes.isDirectory() || !directory.toRealPath().equals(realRoot.resolve(root.relativize(directory)))) {
            throw new IOException("Invalid local attachment directory: " + directory);
        }
    }

    private void deleteProjectObject(Path attachments, String objectKey) {
        try {
            Path target = resolve(objectKey);
            if (!attachments.equals(target.getParent()) || Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS)) {
                throw new IllegalArgumentException("Invalid project attachment object key");
            }
            Files.deleteIfExists(target);
        } catch (IOException | IllegalArgumentException error) {
            log.warn("Unable to delete local attachment {}", objectKey, error);
        }
    }

    private Path resolve(String objectKey) {
        if (objectKey == null || !objectKey.matches(OBJECT_KEY_PATTERN)) {
            throw new IllegalArgumentException("Invalid attachment object key");
        }
        Path target = root.resolve(objectKey).normalize();
        if (!target.startsWith(root)) {
            throw new IllegalArgumentException("Attachment path escapes configured root");
        }
        return target;
    }
}
