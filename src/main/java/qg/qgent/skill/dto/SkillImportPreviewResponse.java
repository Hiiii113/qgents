package qg.qgent.skill.dto;

import java.util.List;

public record SkillImportPreviewResponse(List<SkillPreviewItem> items, int validCount, int invalidCount) {
}
