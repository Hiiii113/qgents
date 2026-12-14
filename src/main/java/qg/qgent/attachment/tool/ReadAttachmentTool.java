package qg.qgent.attachment.tool;

import org.springframework.http.HttpStatus;
import org.springframework.util.MimeTypeUtils;
import qg.qgent.attachment.service.AttachmentService;
import qg.qgent.common.web.ApiException;
import qg.qgent.harness.tool.Tool;
import qg.qgent.harness.tool.ToolOutput;
import qg.qgent.harness.tool.ToolParam;

import java.net.URI;
import java.util.Base64;
import java.util.StringJoiner;

/**
 * 按需读取项目附件：文本和代码分段返回，图片暂存到当前 Agent 会话。
 */
public class ReadAttachmentTool {
    public static final int TEXT_CHUNK_BYTES = 64 * 1024;

    private final AttachmentService attachments;
    private final Long actor;
    private final Long projectId;
    private final ImageSink images;

    public ReadAttachmentTool(
        AttachmentService attachments, Long actor, Long projectId, ImageSink images) {
        this.attachments = attachments;
        this.actor = actor;
        this.projectId = projectId;
        this.images = images;
    }

    @Tool(
        name = "read_attachment",
        description =
            "Read an image or text/code attachment in the current project by attachmentId. "
                + "Chat context only contains attachment references; call this tool to inspect contents. "
                + "Text/code is returned in byte chunks (pass next offset to continue); images are attached to the next model turn.")
    public ToolOutput readAttachment(
        @ToolParam(description = "Attachment ID from chat context or read_chat_message")
        String attachmentId,
        @ToolParam(
            description = "Byte offset for text/code attachments; omit or pass 0 for the start, or pass the returned next offset to continue",
            required = false)
        Long offset) {
        Long id = parseId(attachmentId);
        AttachmentService.AttachmentPreviewMetadata meta =
            attachments.previewMetadata(actor, projectId, id);
        if (meta.kind().readableAsImage()) {
            return readImage(id);
        }
        return readText(id, offset == null ? 0 : offset);
    }

    private ToolOutput readText(Long id, long offset) {
        AttachmentService.AttachmentTextChunk chunk =
            attachments.readTextChunk(actor, projectId, id, offset, TEXT_CHUNK_BYTES);
        StringBuilder out = new StringBuilder();
        out.append("Attachment ").append(id);
        if (chunk.fileName() != null && !chunk.fileName().isBlank()) {
            out.append(": ").append(chunk.fileName());
        }
        StringJoiner details = new StringJoiner(", ");
        if (chunk.mediaType() != null && !chunk.mediaType().isBlank()) {
            details.add(chunk.mediaType());
        }
        details.add(chunk.sizeBytes() + " bytes");
        if (chunk.nextOffset() != null) {
            details.add("offset " + chunk.offset() + ".." + chunk.nextOffset());
            details.add(
                "truncated; call read_attachment with attachmentId="
                    + id
                    + " offset="
                    + chunk.nextOffset()
                    + " to continue");
        } else {
            details.add("offset " + chunk.offset() + "..end");
        }
        out.append(" (").append(details).append(')');
        if (chunk.content() != null && !chunk.content().isEmpty()) {
            out.append('\n').append(chunk.content());
        }
        return ToolOutput.ok(out.toString());
    }

    private ToolOutput readImage(Long id) {
        AttachmentService.AttachmentImage image = attachments.readImage(actor, projectId, id);
        var mime = MimeTypeUtils.parseMimeType(image.mediaType());
        String dataUri =
            "data:" + mime + ";base64," + Base64.getEncoder().encodeToString(image.bytes());
        images.stage(id.toString(), image.fileName(), URI.create(dataUri));
        StringBuilder out = new StringBuilder();
        out.append("Staged image attachment ").append(id);
        if (image.fileName() != null && !image.fileName().isBlank()) {
            out.append(": ").append(image.fileName());
        }
        if (image.mediaType() != null && !image.mediaType().isBlank()) {
            out.append(" (").append(image.mediaType()).append(')');
        }
        out.append(". It will be attached to the next model turn.");
        return ToolOutput.ok(out.toString());
    }

    private Long parseId(String value) {
        try {
            return Long.valueOf(value);
        } catch (NumberFormatException exception) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "ATTACHMENT_ID_INVALID", "Invalid attachmentId");
        }
    }

    @FunctionalInterface
    public interface ImageSink {
        void stage(String attachmentId, String fileName, URI imageUri);
    }
}
