package qg.qgent.skill.service;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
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

    SkillResponse one(SkillEntity skill) {
        return list(List.of(skill)).getFirst();
    }

    List<SkillResponse> list(List<SkillEntity> skills) {
        var ids = new LinkedHashSet<Long>();
        for (var skill : skills) {
            if (skill.getCreatedBy() != null) ids.add(skill.getCreatedBy());
            if (skill.getReviewerId() != null) ids.add(skill.getReviewerId());
        }
        Map<Long, UserSummary> summaries = new HashMap<>();
        if (!ids.isEmpty()) {
            for (var user : users.selectBatchIds(ids)) {
                summaries.put(user.getId(), new UserSummary(
                    user.getId().toString(), user.getDisplayName(), user.getAvatarUrl()));
            }
        }
        return skills.stream().map(skill -> new SkillResponse(
            skill.getId().toString(), skill.getProjectId().toString(), skill.getName(),
            skill.getDescription(), skill.getContent(), skill.getTags(), skill.getVisibility(),
            skill.getStatus(), summaries.get(skill.getCreatedBy()), summaries.get(skill.getReviewerId()),
            skill.getRejectionReason(), skill.getReviewedAt(), skill.getCreatedAt(), skill.getUpdatedAt()))
            .toList();
    }
}
