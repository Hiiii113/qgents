package qg.qgent.skill.dto;

public record SkillPreviewItem(
    String sourcePath, String name, String description, int fileCount,
    boolean valid, String errorCode, String errorMessage) {
}
