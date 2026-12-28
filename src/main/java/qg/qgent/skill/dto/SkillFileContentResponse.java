package qg.qgent.skill.dto;

public record SkillFileContentResponse(String path, long sizeBytes, boolean binary, String content) {
}
