package qg.qgent.attachment.storage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import qg.qgent.attachment.dto.UploadCredential;
import qg.qgent.support.TestIds;

/** 本地磁盘附件存储单测：凭证代理路径、字节落盘/回读/存在性、对象键路径逃逸防护。 */
class LocalAttachmentStorageTest {

    @TempDir Path root;

    private LocalAttachmentStorage storage() {
        return new LocalAttachmentStorage(root.toString(), 900);
    }

    @Test
    void credentialPointsToProxyUploadPath() {
        Long projectId = TestIds.next();
        Long attachmentId = TestIds.next();
        String objectKey = "projects/" + projectId + "/attachments/" + attachmentId;

        UploadCredential credential = storage().createCredential(objectKey, "image/png");

        assertThat(credential.uploadUrl()).isEqualTo("/api/v1/" + objectKey);
        assertThat(credential.method()).isEqualTo("PUT");
        assertThat(credential.headers()).containsEntry("Content-Type", "image/png");
        assertThat(credential.expiresAt()).isNotNull();
    }

    @Test
    void storesAndLoadsBytesAndChecksExistence() throws Exception {
        LocalAttachmentStorage storage = storage();
        Long projectId = TestIds.next();
        Long attachmentId = TestIds.next();
        String objectKey = "projects/" + projectId + "/attachments/" + attachmentId;
        byte[] payload = "hello qwen".getBytes(StandardCharsets.UTF_8);

        assertThat(storage.objectSize(objectKey)).isEmpty();

        try (var staged = storage.stageBytes(objectKey, new ByteArrayInputStream(payload), payload.length, 1024)) {
            assertThat(storage.objectSize(objectKey)).isEmpty();
            staged.promote();
        }

        assertThat(storage.objectSize(objectKey)).hasValue(payload.length);
        AttachmentContent content = storage.loadContent(objectKey, "notes.txt", "text/plain");
        assertThat(content.fileName()).isEqualTo("notes.txt");
        assertThat(content.contentType()).isEqualTo("text/plain");
        try (var stream = content.stream()) {
            assertThat(stream.readAllBytes()).isEqualTo(payload);
        }
    }

    @Test
    void rejectsPathTraversalObjectKey() {
        LocalAttachmentStorage storage = storage();
        assertThatThrownBy(() ->
                        storage.stageBytes(
                                "../evil.txt", new ByteArrayInputStream(new byte[0]), 0, 1024))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> storage.loadContent("../../etc/passwd", null, null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void deletesKnownFilesAndPrunesOnlyEmptyProjectDirectories() throws IOException {
        Path project = Files.createDirectories(root.resolve("projects/1/attachments"));
        Path file = Files.writeString(project.resolve("5"), "delete me");
        Path untracked = Files.writeString(project.resolve("6"), "keep me");
        Path sibling = Files.createDirectories(root.resolve("projects/2/attachments"));
        Path siblingFile = Files.writeString(sibling.resolve("7"), "sibling");

        storage().deleteProjectObjects(1L, List.of(
            "projects/2/attachments/7", "projects/1/attachments/../7",
            "projects/1/attachments/5", "projects/1/attachments/99"));

        assertThat(file).doesNotExist();
        assertThat(untracked).hasContent("keep me");
        assertThat(siblingFile).hasContent("sibling");
        storage().deleteProjectObjects(1L, List.of("projects/1/attachments/6"));
        assertThat(project.getParent()).doesNotExist();
        assertThat(siblingFile).hasContent("sibling");
    }

    @Test
    void doesNotDeleteThroughLinkedAttachmentDirectory() throws IOException {
        Path project = Files.createDirectories(root.resolve("projects/1"));
        Path sibling = Files.createDirectories(root.resolve("projects/2/attachments"));
        Path siblingFile = Files.writeString(sibling.resolve("7"), "sibling");
        try {
            Files.createSymbolicLink(project.resolve("attachments"), sibling);
        } catch (UnsupportedOperationException | IOException | SecurityException error) {
            Assumptions.assumeTrue(false, "Symbolic links unavailable: " + error.getMessage());
        }

        storage().deleteProjectObjects(1L, List.of("projects/1/attachments/7"));

        assertThat(siblingFile).hasContent("sibling");
    }

    @Test
    void readsOnlyTheRequestedFileRegion() throws Exception {
        LocalAttachmentStorage storage = storage();
        String key = "projects/" + TestIds.next() + "/attachments/" + TestIds.next();
        byte[] payload = "0123456789".getBytes(StandardCharsets.UTF_8);
        try (var staged = storage.stageBytes(key, new ByteArrayInputStream(payload), payload.length, 1024)) {
            staged.promote();
        }
        try (var stream = storage.loadRange(key, 6, 8)) {
            assertThat(stream.read()).isEqualTo('6');
            assertThat(stream.readAllBytes()).isEqualTo("78".getBytes(StandardCharsets.UTF_8));
            assertThat(stream.read()).isEqualTo(-1);
        }
        try (var stream = storage.loadRange(key, 0, 0)) {
            assertThat(stream.readAllBytes()).containsExactly((byte) '0');
        }
    }

    @Test
    void failedUploadsNeverPublishPartialFiles() throws Exception {
        LocalAttachmentStorage storage = storage();
        String key = "projects/" + TestIds.next() + "/attachments/" + TestIds.next();
        assertThatThrownBy(
                        () -> storage.stageBytes(key, new ByteArrayInputStream(new byte[5]), 6, 10))
                .isInstanceOf(qg.qgent.common.web.ApiException.class);
        assertThat(storage.objectSize(key)).isEmpty();
        assertThatThrownBy(() ->
                        storage.stageBytes(key, new ByteArrayInputStream(new byte[11]), 11, 10))
                .isInstanceOf(qg.qgent.common.web.ApiException.class);
        assertThat(storage.objectSize(key)).isEmpty();
        java.io.InputStream broken =
                new java.io.InputStream() {
                    @Override
                    public int read() throws java.io.IOException {
                        throw new java.io.IOException("interrupted");
                    }
                };
        assertThatThrownBy(() -> storage.stageBytes(key, broken, 6, 10))
                .isInstanceOf(IllegalStateException.class);
        assertThat(storage.objectSize(key)).isEmpty();
        try (var files = java.nio.file.Files.walk(root)) {
            assertThat(files.filter(java.nio.file.Files::isRegularFile).toList()).isEmpty();
        }
    }

    @Test
    void closingUnpromotedUploadPreservesExistingBytesAndDeletesTemporaryFile() throws Exception {
        LocalAttachmentStorage storage = storage();
        String key = "projects/" + TestIds.next() + "/attachments/" + TestIds.next();
        byte[] original = "first".getBytes(StandardCharsets.UTF_8);
        try (var staged = storage.stageBytes(key, new ByteArrayInputStream(original), original.length, 1024)) {
            staged.promote();
        }

        try (var staged = storage.stageBytes(key, new ByteArrayInputStream(new byte[5]), 5, 1024)) {
            assertThat(Files.readAllBytes(root.resolve(key))).isEqualTo(original);
        }

        assertThat(Files.readAllBytes(root.resolve(key))).isEqualTo(original);
        try (var files = Files.walk(root)) {
            assertThat(files.filter(Files::isRegularFile).toList()).containsExactly(root.resolve(key));
        }
    }
}
