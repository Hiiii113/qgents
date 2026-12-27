package qg.qgent.attachment.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import qg.qgent.attachment.dto.AttachmentCreateRequest;
import qg.qgent.attachment.mapper.AttachmentMapper;
import qg.qgent.attachment.storage.LocalAttachmentStorage;
import qg.qgent.auth.service.TokenService;
import qg.qgent.common.web.ApiException;
import qg.qgent.project.mapper.ProjectMapper;
import qg.qgent.project.mapper.ProjectMemberMapper;
import qg.qgent.project.service.ProjectAccessService;
import qg.qgent.support.IsolatedMysql;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.mock;

class AttachmentUploadMysqlIntegrationTest {
    @Test
    void onlyUploaderCanMutateAndConfirmingDuringStagingPreservesReadyBytes(@TempDir Path root) throws Exception {
        try (var db = new IsolatedMysql()) {
            try (var connection = db.openConnection(); var statement = connection.createStatement()) {
                statement.execute("""
                    INSERT INTO users(id,email,display_name,password_hash)
                      VALUES (1,'first@example.org','First','unused'),(2,'second@example.org','Second','unused');
                    INSERT INTO projects(id,created_by,name) VALUES (1,1,'Project');
                    INSERT INTO project_members(project_id,user_id,role)
                      VALUES (1,1,'PROJECT_ADMIN'),(1,2,'PROJECT_MEMBER');
                    """);
            }
            var session = db.transactionalSession(AttachmentMapper.class, ProjectMapper.class, ProjectMemberMapper.class);
            var tx = db.transactions();
            var access = new ProjectAccessService(session.getMapper(ProjectMapper.class),
                session.getMapper(ProjectMemberMapper.class));
            var storage = new LocalAttachmentStorage(root.toString(), 900);
            var service = new AttachmentService(session.getMapper(AttachmentMapper.class), storage,
                access, mock(TokenService.class), tx, 1024);
            var created = tx.execute(status -> service.createCredential(1L, 1L,
                new AttachmentCreateRequest("hello.txt", "text/plain", 5L)));
            long id = Long.parseLong(created.attachmentId());

            assertThatThrownBy(() -> service.uploadBytes(2L, 1L, id, bytes("other")))
                .isInstanceOf(ApiException.class).extracting("code").isEqualTo("ATTACHMENT_UPLOADER_REQUIRED");
            service.uploadBytes(1L, 1L, id, bytes("first"));
            assertThatThrownBy(() -> tx.execute(status -> service.confirmUpload(2L, 1L, id)))
                .isInstanceOf(ApiException.class).extracting("code").isEqualTo("ATTACHMENT_UPLOADER_REQUIRED");

            var started = new CountDownLatch(1);
            var resume = new CountDownLatch(1);
            try (var worker = Executors.newVirtualThreadPerTaskExecutor()) {
                var lateBytes = new ByteArrayInputStream("later".getBytes(StandardCharsets.UTF_8)) {
                    @Override
                    public synchronized int read(byte[] bytes, int offset, int length) {
                        started.countDown();
                        try {
                            assertThat(resume.await(5, TimeUnit.SECONDS)).isTrue();
                        } catch (InterruptedException exception) {
                            Thread.currentThread().interrupt();
                            throw new AssertionError(exception);
                        }
                        return super.read(bytes, offset, length);
                    }
                };
                var upload = worker.submit(() -> service.uploadBytes(1L, 1L, id, lateBytes));
                try {
                    assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
                    var ready = tx.execute(status -> service.confirmUpload(1L, 1L, id));
                    assertThat(ready.status()).isEqualTo("READY");
                } finally {
                    resume.countDown();
                }
                assertThatThrownBy(() -> upload.get(5, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class).cause().isInstanceOf(ApiException.class)
                    .extracting("code").isEqualTo("ATTACHMENT_NOT_PENDING");
            }

            assertThat(service.readTextChunk(2L, 1L, id, 0, 10).content()).isEqualTo("first");
            try (var files = java.nio.file.Files.list(root.resolve("projects/1/attachments"))) {
                assertThat(files.map(path -> path.getFileName().toString()).toList()).containsExactly(Long.toString(id));
            }
        }
    }

    private static ByteArrayInputStream bytes(String value) {
        return new ByteArrayInputStream(value.getBytes(StandardCharsets.UTF_8));
    }
}
