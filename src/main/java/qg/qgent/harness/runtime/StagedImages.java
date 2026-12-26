package qg.qgent.harness.runtime;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import qg.qgent.harness.model.ModelMessage;

/** Collects images for one conversation under its lock and builds the next user message. */
final class StagedImages {
    private final List<StagedImage> pending = new ArrayList<>();

    void add(String attachmentId, String fileName, URI imageUri) {
        pending.add(new StagedImage(attachmentId, fileName, imageUri));
    }

    List<ModelMessage> takeMessage() {
        if (pending.isEmpty()) return List.of();
        StringBuilder text =
            new StringBuilder(
                "<staged_images source=\"read_attachment\">\n"
                    + "Images read via read_attachment, attached in tool call order:\n");
        List<URI> images = new ArrayList<>();
        for (StagedImage image : pending) {
            text.append("- attachment ").append(image.attachmentId());
            if (image.fileName() != null && !image.fileName().isBlank()) {
                text.append(' ').append(image.fileName());
            }
            text.append('\n');
            images.add(image.imageUri());
        }
        text.append("</staged_images>");
        pending.clear();
        return List.of(new ModelMessage.UserMessage(text.toString(), images));
    }

    void clear() {
        pending.clear();
    }

    private record StagedImage(String attachmentId, String fileName, URI imageUri) {
    }
}
