package qg.qgent.attachment.tool;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import qg.qgent.attachment.service.AttachmentKind;
import qg.qgent.attachment.service.AttachmentService;
import qg.qgent.attachment.service.AttachmentService.AttachmentImage;
import qg.qgent.attachment.service.AttachmentService.AttachmentPreviewMetadata;
import qg.qgent.attachment.service.AttachmentService.AttachmentTextChunk;
import qg.qgent.common.web.ApiException;
import qg.qgent.harness.tool.ToolOutput;

class ReadAttachmentToolTest {
    private final AttachmentService attachments = mock(AttachmentService.class);
    private final List<Staged> staged = new ArrayList<>();
    private final ReadAttachmentTool tool =
            new ReadAttachmentTool(
                    attachments,
                    1L,
                    2L,
                    (attachmentId, fileName, imageUri) ->
                            staged.add(new Staged(attachmentId, fileName, imageUri)));

    @Test
    void textAttachmentReturnsPlainTextChunkWithExecutableContinuationCursor() {
        when(attachments.previewMetadata(1L, 2L, 9L))
                .thenReturn(new AttachmentPreviewMetadata(AttachmentKind.TEXT, 100L));
        when(attachments.readTextChunk(1L, 2L, 9L, 0L, ReadAttachmentTool.TEXT_CHUNK_BYTES))
                .thenReturn(
                        new AttachmentTextChunk("notes.txt", "text/plain", 100L, 0L, "hello\n中文原文", 5L));

        ToolOutput result = tool.readAttachment("9", null);

        assertThat(result.isOk()).isTrue();
        assertThat(result.text())
                .contains("Attachment 9", "notes.txt", "text/plain", "100 bytes", "offset 0..5", "truncated", "offset=5", "hello\n中文原文")
                .doesNotContain("\"ok\"", "null");
    }

    @Test
    void imageAttachmentIsStagedWithoutPuttingBytesInToolResult() {
        byte[] bytes = "image".getBytes(StandardCharsets.UTF_8);
        when(attachments.previewMetadata(1L, 2L, 9L))
                .thenReturn(new AttachmentPreviewMetadata(AttachmentKind.IMAGE, 5L));
        when(attachments.readImage(1L, 2L, 9L))
                .thenReturn(new AttachmentImage("photo.png", "image/png", bytes));

        ToolOutput result = tool.readAttachment("9", null);

        String expectedBase64 = Base64.getEncoder().encodeToString(bytes);
        assertThat(result.isOk()).isTrue();
        assertThat(result.text())
                .contains("9", "photo.png", "image/png", "next model turn")
                .doesNotContain(expectedBase64, "\"ok\"");
        assertThat(staged).hasSize(1);
        assertThat(staged.getFirst().attachmentId()).isEqualTo("9");
        assertThat(staged.getFirst().fileName()).isEqualTo("photo.png");
        assertThat(staged.getFirst().imageUri().toString())
                .isEqualTo("data:image/png;base64," + expectedBase64);
    }

    @Test
    void unsupportedAttachmentTypePropagatesServiceFailure() {
        when(attachments.previewMetadata(1L, 2L, 9L))
                .thenReturn(new AttachmentPreviewMetadata(AttachmentKind.PDF, 100L));
        when(attachments.readTextChunk(1L, 2L, 9L, 0L, ReadAttachmentTool.TEXT_CHUNK_BYTES))
                .thenThrow(
                        new ApiException(
                                HttpStatus.UNSUPPORTED_MEDIA_TYPE,
                                "ATTACHMENT_TYPE_UNSUPPORTED",
                                "暂不支持读取该附件类型（PDF）"));

        assertThatThrownBy(() -> tool.readAttachment("9", null))
                .isInstanceOf(ApiException.class)
                .satisfies(exception ->
                        assertThat(((ApiException) exception).code())
                                .isEqualTo("ATTACHMENT_TYPE_UNSUPPORTED"));
        assertThat(staged).isEmpty();
    }

    @Test
    void invalidAttachmentIdIsRejectedBeforeReading() {
        assertThatThrownBy(() -> tool.readAttachment("not-an-id", null))
                .isInstanceOf(ApiException.class)
                .satisfies(exception ->
                        assertThat(((ApiException) exception).code())
                                .isEqualTo("ATTACHMENT_ID_INVALID"));
        verifyNoInteractions(attachments);
    }

    @Test
    void offsetIsPassedThroughAndOmitsContinuationAtEndOfFile() {
        when(attachments.previewMetadata(1L, 2L, 9L))
                .thenReturn(new AttachmentPreviewMetadata(AttachmentKind.CODE, 100L));
        when(attachments.readTextChunk(1L, 2L, 9L, 5L, ReadAttachmentTool.TEXT_CHUNK_BYTES))
                .thenReturn(
                        new AttachmentTextChunk(
                                "Main.java", "text/x-java", 100L, 5L, "tail", null));

        ToolOutput result = tool.readAttachment("9", 5L);

        assertThat(result.isOk()).isTrue();
        assertThat(result.text())
                .contains("Attachment 9", "Main.java", "offset 5..end", "tail")
                .doesNotContain("truncated", "nextOffset", "null");
        verify(attachments).readTextChunk(1L, 2L, 9L, 5L, ReadAttachmentTool.TEXT_CHUNK_BYTES);
    }

    private record Staged(String attachmentId, String fileName, URI imageUri) {}
}
