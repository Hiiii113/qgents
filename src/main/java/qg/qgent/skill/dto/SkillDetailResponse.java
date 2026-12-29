package qg.qgent.skill.dto;

import qg.qgent.user.dto.UserSummary;

import java.time.LocalDateTime;
import java.util.List;

public record SkillDetailResponse(
    String id, String projectId, String directoryName, String name, String description,
    int fileCount, String status, UserSummary creator, LocalDateTime createdAt, LocalDateTime updatedAt,
    String content, List<SkillFileEntry> files) {

    public SkillDetailResponse(SkillResponse skill, String content, List<SkillFileEntry> files) {
        this(skill.id(), skill.projectId(), skill.directoryName(), skill.name(), skill.description(),
            skill.fileCount(), skill.status(), skill.creator(), skill.createdAt(), skill.updatedAt(),
            content, files);
    }
}
