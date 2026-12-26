package qg.qgent.attachment.controller;

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Arrays;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.MediaType;
import qg.qgent.attachment.service.AttachmentKind;
import qg.qgent.attachment.mapper.AttachmentMapper;
import qg.qgent.attachment.service.AttachmentService;
import qg.qgent.attachment.storage.LocalAttachmentStorage;
import qg.qgent.attachment.web.AttachmentResponseFactory;
import qg.qgent.project.mapper.ProjectMapper;
import qg.qgent.project.mapper.ProjectMemberMapper;
import qg.qgent.project.service.ProjectAccessService;
import qg.qgent.support.HttpFlowFixture;
import qg.qgent.support.IsolatedMysql;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class AttachmentLifecycleFlowTest {
    @Test
    void uploadConfirmDownloadRangeAndReadUtf8Chunks(@TempDir Path root) throws Exception {
        try (var db = new IsolatedMysql(); var web = new HttpFlowFixture(db)) {
            try (var connection = db.openConnection(); var statement = connection.createStatement()) {
                statement.execute("""
                    INSERT INTO users(id,email,display_name,password_hash) VALUES (1,'a@example.org','A','unused');
                    INSERT INTO projects(id,created_by,name) VALUES (1,1,'Project');
                    INSERT INTO project_members(project_id,user_id,role) VALUES (1,1,'PROJECT_ADMIN');
                    """);
            }
            var session = db.transactionalSession(AttachmentMapper.class, ProjectMapper.class, ProjectMemberMapper.class);
            var rows = session.getMapper(AttachmentMapper.class);
            var access = new ProjectAccessService(session.getMapper(ProjectMapper.class),
                session.getMapper(ProjectMemberMapper.class));
            web.bean(AttachmentService.class, () -> new AttachmentService(rows,
                new LocalAttachmentStorage(root.toString(), 900), access, web.tokens, db.transactions(), 1024));
            web.bean(AttachmentController.class, () -> new AttachmentController(
                web.get(AttachmentService.class), new AttachmentResponseFactory()));
            var mvc = web.start();
            String auth = "Bearer " + web.tokens.access(1L);
            String text = "你好🙂 café\n附件内容结束";
            byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
            String base = "/api/v1/projects/1/attachments";

            JsonNode credential = web.json.readTree(mvc.perform(post(base).header("Authorization", auth)
                    .contentType(MediaType.APPLICATION_JSON).content(web.json.writeValueAsBytes(
                        new qg.qgent.attachment.dto.AttachmentCreateRequest("notes.txt", "text/plain", (long) bytes.length))))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsByteArray()).path("data");
            String id = credential.path("attachmentId").asText();
            String url = credential.path("uploadUrl").asText();
            assertThat(url).isEqualTo(base + "/" + id);
            assertThat(credential.path("method").asText()).isEqualTo("PUT");
            assertThat(credential.path("headers").path("Content-Type").asText()).isEqualTo("text/plain");

            mvc.perform(post(url + "/confirm").header("Authorization", auth))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.error.code").value("ATTACHMENT_NOT_UPLOADED"));
            assertThat(rows.selectById(Long.valueOf(id)).getStatus()).isEqualTo("PENDING");
            mvc.perform(put(url).header("Authorization", auth).contentType("text/plain").content(bytes))
                .andExpect(status().isNoContent());
            mvc.perform(post(url + "/confirm").header("Authorization", auth))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("READY"));
            var ready = rows.selectById(Long.valueOf(id));

            JsonNode info = web.json.readTree(mvc.perform(get(url).header("Authorization", auth))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray()).path("data");
            assertThat(info.path("sizeBytes").asLong()).isEqualTo(bytes.length);
            assertThat(info.path("fileName").asText()).isEqualTo("notes.txt");
            assertThat(info.path("previewType").asText()).isEqualTo("TEXT");
            String contentUrl = info.path("contentUrl").asText();
            assertThat(contentUrl).startsWith(url + "/content?token=");
            mvc.perform(get(contentUrl)).andExpect(status().isOk()).andExpect(content().bytes(bytes));
            mvc.perform(get(contentUrl).header("Range", "bytes=2-8"))
                .andExpect(status().isPartialContent())
                .andExpect(header().string("Accept-Ranges", "bytes"))
                .andExpect(header().string("Content-Range", "bytes 2-8/" + bytes.length))
                .andExpect(header().string("Content-Length", "7"))
                .andExpect(content().bytes(Arrays.copyOfRange(bytes, 2, 9)));
            mvc.perform(post(url + "/confirm").header("Authorization", auth))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("READY"));
            assertThat(rows.selectById(Long.valueOf(id))).isEqualTo(ready);
            mvc.perform(get(url).header("Authorization", auth))
                .andExpect(jsonPath("$.data.sizeBytes").value(bytes.length))
                .andExpect(jsonPath("$.data.fileName").value("notes.txt"));
            mvc.perform(get(contentUrl)).andExpect(status().isOk()).andExpect(content().bytes(bytes));

            var service = web.get(AttachmentService.class);
            assertThat(service.messagePreviews(1L, java.util.List.of(id)).get(id).kind()).isEqualTo(AttachmentKind.TEXT);
            var reconstructed = new StringBuilder();
            long offset = 0;
            while (offset < bytes.length) {
                var chunk = service.readTextChunk(1L, 1L, Long.valueOf(id), offset, 4);
                assertThat(chunk.content()).doesNotContain("�");
                int consumed = chunk.content().getBytes(StandardCharsets.UTF_8).length;
                assertThat(consumed).isBetween(1, 4);
                reconstructed.append(chunk.content());
                offset += consumed;
                if (offset == bytes.length) assertThat(chunk.nextOffset()).isNull();
                else assertThat(chunk.nextOffset()).isEqualTo(offset);
            }
            assertThat(reconstructed.toString()).isEqualTo(text);
            assertThat(service.readTextChunk(1L, 1L, Long.valueOf(id), offset, 4).content()).isEmpty();
        }
    }
}
