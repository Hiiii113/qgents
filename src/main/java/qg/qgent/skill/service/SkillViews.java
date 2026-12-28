package qg.qgent.skill.service;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import qg.qgent.common.web.ApiException;
import qg.qgent.skill.dto.SkillResponse;
import qg.qgent.skill.entity.SkillEntity;
import qg.qgent.user.dto.UserSummary;
import qg.qgent.user.mapper.UserMapper;

import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

@Component
@RequiredArgsConstructor
class SkillViews {
    private final UserMapper users;
    private final SkillStorage storage;

    SkillResponse one(SkillEntity skill) {
        return list(List.of(skill)).getFirst();
    }

    SkillResponse one(SkillEntity skill, int fileCount) {
        return summary(skill, fileCount, creators(List.of(skill)).get(skill.getCreatedBy()));
    }

    List<SkillResponse> list(List<SkillEntity> skills) {
        var summaries = creators(skills);
        return skills.stream().map(skill -> summary(skill, fileCount(skill),
            summaries.get(skill.getCreatedBy()))).toList();
    }

    private int fileCount(SkillEntity skill) {
        try {
            return storage.files(skill).size();
        } catch (ApiException error) {
            if ("SKILL_FILE_NOT_FOUND".equals(error.code()) || "INVALID_SKILL_PATH".equals(error.code())) {
                return 0;
            }
            throw error;
        }
    }

    private Map<Long, UserSummary> creators(List<SkillEntity> skills) {
        var ids = new LinkedHashSet<Long>();
        for (var skill : skills) {
            if (skill.getCreatedBy() != null) ids.add(skill.getCreatedBy());
        }
        Map<Long, UserSummary> summaries = new HashMap<>();
        if (!ids.isEmpty()) {
            for (var user : users.selectBatchIds(ids)) {
                summaries.put(user.getId(), new UserSummary(
                    user.getId().toString(), user.getDisplayName(), user.getAvatarUrl()));
            }
        }
        return summaries;
    }

    private SkillResponse summary(SkillEntity skill, int fileCount, UserSummary creator) {
        return new SkillResponse(
            skill.getId().toString(), skill.getProjectId().toString(), skill.getDirectoryName(),
            skill.getName(), skill.getDescription(), fileCount, skill.getStatus(), creator,
            skill.getCreatedAt(), skill.getUpdatedAt());
    }
}
