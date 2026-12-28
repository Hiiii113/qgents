package qg.qgent.skill.dto;

import java.util.List;

public record SkillImportResultResponse(
    List<SkillResponse> succeeded, List<SkillImportFailure> failed, int succeededCount, int failedCount) {
}
