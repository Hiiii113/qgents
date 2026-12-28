package qg.qgent.skill.service;

import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;
import qg.qgent.common.web.ApiException;
import qg.qgent.project.service.ProjectAccessService;
import qg.qgent.realtime.service.EventService;
import qg.qgent.skill.dto.ContextSkill;
import qg.qgent.skill.dto.SkillResponse;
import qg.qgent.skill.dto.SkillUpdateRequest;
import qg.qgent.skill.entity.SkillEntity;
import qg.qgent.skill.mapper.SkillMapper;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

@Service
@RequiredArgsConstructor
public class SkillService {
    private final SkillMapper skillMapper;
    private final ProjectAccessService access;
    private final SkillViews views;
    private final EventService eventService;

    public SkillDocument preview(Long actor, Long projectId, MultipartFile file) {
        access.requireProjectAdmin(projectId, actor);
        return SkillDocument.fromFile(file);
    }

    @Transactional
    public SkillResponse create(Long actor, Long projectId, MultipartFile file) {
        access.requireProjectAdmin(projectId, actor);
        SkillDocument document = SkillDocument.fromFile(file);
        SkillEntity skill = new SkillEntity();
        skill.setProjectId(projectId);
        skill.setCreatedBy(actor);
        skill.setName(document.name());
        skill.setDescription(document.description());
        skill.setContent(document.content());
        skill.setStatus("ACTIVE");
        skillMapper.insert(skill);
        publish("skill.created", projectId, skill.getId());
        return views.one(skillMapper.selectById(skill.getId()));
    }

    public List<SkillResponse> list(Long actor, Long projectId, String status) {
        String role = access.requireProjectMember(projectId, actor);
        return views.list(skillMapper.listSkills(projectId, blankToNull(status), "PROJECT_ADMIN".equals(role)));
    }

    public SkillResponse get(Long actor, Long projectId, Long skillId) {
        String role = access.requireProjectMember(projectId, actor);
        SkillEntity skill = requireSkillInProject(projectId, skillId);
        if (!"ACTIVE".equals(skill.getStatus()) && !"PROJECT_ADMIN".equals(role)) {
            throw skillNotFound();
        }
        return views.one(skill);
    }

    @Transactional
    public SkillResponse update(
        Long actor, Long projectId, Long skillId, SkillUpdateRequest request) {
        SkillEntity skill = requireManageableSkill(actor, projectId, skillId);
        SkillDocument document = request.content() == null ? null : SkillDocument.parse(request.content());
        return saved(skill, skillMapper.updateContent(skill, document), "skill.updated");
    }

    @Transactional
    public SkillResponse disable(Long actor, Long projectId, Long skillId) {
        return transition(actor, projectId, skillId, "DISABLED", "skill.disabled");
    }

    @Transactional
    public SkillResponse enable(Long actor, Long projectId, Long skillId) {
        return transition(actor, projectId, skillId, "ACTIVE", "skill.enabled");
    }

    private SkillResponse transition(Long actor, Long projectId, Long skillId, String target, String event) {
        SkillEntity skill = requireManageableSkill(actor, projectId, skillId);
        if (target.equals(skill.getStatus())) {
            throw new ApiException(
                HttpStatus.CONFLICT, "SKILL_STATE_CONFLICT", "Skill 当前状态不允许该操作: " + target);
        }
        return saved(skill, skillMapper.transition(skill, target), event);
    }

    private SkillResponse saved(SkillEntity skill, int changed, String event) {
        if (changed == 0) {
            throw new ApiException(HttpStatus.CONFLICT, "SKILL_CHANGED", "Skill 已变更，请刷新后重试");
        }
        publish(event, skill.getProjectId(), skill.getId());
        return views.one(skillMapper.selectById(skill.getId()));
    }

    /**
     * 发布状态变化，通知在线客户端刷新 Skill。
     */
    private void publish(String event, Long projectId, Long skillId) {
        eventService.publish(
            projectId,
            null,
            event,
            skillId.toString(),
            Map.of(
                "projectId",
                projectId.toString(),
                "resourceType",
                "SKILL",
                "resourceId",
                skillId.toString(),
                "eventVersion",
                1,
                "updatedAt",
                LocalDateTime.now(ZoneOffset.UTC).toInstant(ZoneOffset.UTC).toString()));
    }

    private SkillEntity requireSkillInProject(Long projectId, Long skillId) {
        SkillEntity skill = skillMapper.selectById(skillId);
        if (skill == null || !skill.getProjectId().equals(projectId)) {
            throw skillNotFound();
        }
        return skill;
    }

    private SkillEntity requireManageableSkill(Long actor, Long projectId, Long skillId) {
        access.requireProjectAdmin(projectId, actor);
        return requireSkillInProject(projectId, skillId);
    }

    private ApiException skillNotFound() {
        return new ApiException(HttpStatus.NOT_FOUND, "SKILL_NOT_FOUND", "Skill 不存在或无权访问");
    }

    private String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    /**
     * 目录仅包含项目内已启用的 Skill，正文在激活时读取。
     */
    public List<ContextSkill> publishedCatalog(Long actor, Long projectId) {
        access.requireProjectMember(projectId, actor);
        return skillMapper.listActiveCatalog(projectId);
    }

    public SkillEntity activateSkill(Long actor, Long projectId, Long skillId) {
        access.requireProjectMember(projectId, actor);
        SkillEntity skill = skillMapper.findActiveById(projectId, skillId);
        if (skill == null) {
            throw new ApiException(
                HttpStatus.NOT_FOUND, "SKILL_NOT_AVAILABLE", "Skill 不存在、已停用或无权访问");
        }
        return skill;
    }
}
