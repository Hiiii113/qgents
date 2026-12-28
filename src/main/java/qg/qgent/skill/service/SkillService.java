package qg.qgent.skill.service;

import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.multipart.MultipartFile;
import qg.qgent.common.web.ApiException;
import qg.qgent.project.service.ProjectAccessService;
import qg.qgent.realtime.service.EventService;
import qg.qgent.skill.dto.*;
import qg.qgent.skill.entity.SkillEntity;
import qg.qgent.skill.mapper.SkillMapper;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

@Slf4j
@Service
public class SkillService {
    private final SkillMapper skillMapper;
    private final ProjectAccessService access;
    private final SkillViews views;
    private final EventService eventService;
    private final SkillStorage storage;
    private final ProjectSkillLock lock;
    private final TransactionTemplate transactions;

    public SkillService(SkillMapper skillMapper, ProjectAccessService access, SkillViews views,
                        EventService eventService, SkillStorage storage, ProjectSkillLock lock,
                        PlatformTransactionManager transactionManager) {
        this.skillMapper = skillMapper;
        this.access = access;
        this.views = views;
        this.eventService = eventService;
        this.storage = storage;
        this.lock = lock;
        this.transactions = new TransactionTemplate(transactionManager);
        this.transactions.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public SkillImportPreviewResponse preview(Long actor, Long projectId, MultipartFile file) {
        access.requireProjectMember(projectId, actor);
        var candidates = SkillImportArchive.read(file);
        return lock.withLock(projectId, () -> preview(projectId, candidates));
    }

    private SkillImportPreviewResponse preview(Long projectId, List<SkillImportArchive.Package> candidates) {
        List<SkillPreviewItem> items = new ArrayList<>();
        List<String> validNames = new ArrayList<>();
        for (var candidate : candidates) {
            SkillDocument document = null;
            ApiException failure = null;
            try {
                document = candidate.document();
                String name = document.name();
                if (skillMapper.nameExists(projectId, name)
                    || !validNames.isEmpty() && skillMapper.matchesImportedName(name, validNames)) {
                    throw nameConflict();
                }
                validNames.add(name);
            } catch (ApiException error) {
                failure = error;
            }
            items.add(new SkillPreviewItem(candidate.sourcePath(),
                document == null ? null : document.name(), document == null ? null : document.description(),
                candidate.files().size(), failure == null, failure == null ? null : failure.code(),
                failure == null ? null : failure.getMessage()));
        }
        return new SkillImportPreviewResponse(items, validNames.size(), items.size() - validNames.size());
    }

    public SkillImportResultResponse create(Long actor, Long projectId, MultipartFile file) {
        access.requireProjectMember(projectId, actor);
        var candidates = SkillImportArchive.read(file);
        return lock.withLock(projectId, () -> importSkills(actor, projectId, candidates));
    }

    private SkillImportResultResponse importSkills(Long actor, Long projectId,
                                                   List<SkillImportArchive.Package> candidates) {
        List<SkillEntity> succeeded = new ArrayList<>();
        List<SkillImportFailure> failed = new ArrayList<>();
        for (var candidate : candidates) {
            String name = null;
            try {
                SkillDocument document = candidate.document();
                name = document.name();
                SkillEntity skill = createOne(actor, projectId, candidate, document);
                succeeded.add(skill);
                publish("skill.created", projectId, skill.getId());
            } catch (ApiException error) {
                failed.add(new SkillImportFailure(candidate.sourcePath(), name, error.code(), error.getMessage()));
            } catch (IOException error) {
                log.warn("Skill import storage failed projectId={} sourcePath={}", projectId,
                    candidate.sourcePath(), error);
                failed.add(new SkillImportFailure(candidate.sourcePath(), name,
                    "SKILL_STORAGE_ERROR", "写入 Skill 文件失败"));
            }
        }
        return new SkillImportResultResponse(views.list(succeeded), failed, succeeded.size(), failed.size());
    }

    private SkillEntity createOne(Long actor, Long projectId, SkillImportArchive.Package candidate,
                                  SkillDocument document) throws IOException {
        if (skillMapper.nameExists(projectId, document.name())) {
            throw nameConflict();
        }
        var directory = storage.create(projectId, document.name(), candidate.files(),
            name -> skillMapper.directoryExists(projectId, name));
        SkillEntity skill = new SkillEntity();
        skill.setProjectId(projectId);
        skill.setCreatedBy(actor);
        skill.setDirectoryName(directory.getFileName().toString());
        skill.setName(document.name());
        skill.setDescription(document.description());
        skill.setStatus("ACTIVE");
        try {
            return transactions.execute(status -> {
                skillMapper.insert(skill);
                return skillMapper.selectById(skill.getId());
            });
        } catch (RuntimeException error) {
            SkillStorage.cleanUpAfterFailure(directory, error);
            if (error instanceof DuplicateKeyException && skillMapper.nameExists(projectId, document.name())) {
                throw nameConflict();
            }
            throw error;
        }
    }

    public List<SkillResponse> list(Long actor, Long projectId, String status) {
        access.requireProjectMember(projectId, actor);
        String filter = status == null || status.isBlank() ? null : status.trim();
        return lock.withLock(projectId, () -> views.list(skillMapper.listSkills(projectId, filter)));
    }

    public SkillDetailResponse get(Long actor, Long projectId, Long skillId) {
        access.requireProjectMember(projectId, actor);
        return lock.withLock(projectId, () -> {
            SkillEntity skill = requireSkillInProject(projectId, skillId);
            var files = storage.files(skill);
            return new SkillDetailResponse(views.one(skill, files.size()), storage.document(skill), files);
        });
    }

    public SkillFileContentResponse readFile(Long actor, Long projectId, Long skillId, String path) {
        access.requireProjectMember(projectId, actor);
        return lock.withLock(projectId, () -> storage.read(requireSkillInProject(projectId, skillId), path));
    }

    public SkillResponse disable(Long actor, Long projectId, Long skillId) {
        return transition(actor, projectId, skillId, "DISABLED", "skill.disabled");
    }

    public SkillResponse enable(Long actor, Long projectId, Long skillId) {
        return transition(actor, projectId, skillId, "ACTIVE", "skill.enabled");
    }

    private SkillResponse transition(Long actor, Long projectId, Long skillId, String target, String event) {
        access.requireProjectMember(projectId, actor);
        return lock.withLock(projectId, () -> {
            SkillResponse saved = transactions.execute(status -> {
                SkillEntity skill = requireSkillInProject(projectId, skillId);
                if (target.equals(skill.getStatus())) {
                    throw new ApiException(HttpStatus.CONFLICT, "SKILL_STATE_CONFLICT",
                        "Skill 当前状态不允许该操作: " + target);
                }
                requireChanged(skillMapper.transition(skill, target));
                return views.one(skillMapper.selectById(skillId));
            });
            publish(event, projectId, skillId);
            return saved;
        });
    }

    public void delete(Long actor, Long projectId, Long skillId) {
        access.requireProjectMember(projectId, actor);
        lock.withLock(projectId, () -> {
            delete(requireSkillInProject(projectId, skillId));
            return null;
        });
    }

    private void delete(SkillEntity skill) {
        try {
            // Move the exact directory aside so a database rollback can restore it intact.
            var removal = storage.stageRemoval(skill);
            try {
                transactions.executeWithoutResult(status -> requireChanged(skillMapper.deleteById(skill.getId())));
            } catch (RuntimeException error) {
                if (removal != null) {
                    removal.restoreAfterFailure(error);
                }
                throw error;
            }
            try {
                if (removal != null) {
                    removal.finish();
                }
            } finally {
                publish("skill.deleted", skill.getProjectId(), skill.getId());
            }
        } catch (IOException error) {
            throw new UncheckedIOException("删除 Skill 目录失败", error);
        }
    }

    private void requireChanged(int changed) {
        if (changed == 0) {
            throw new ApiException(HttpStatus.CONFLICT, "SKILL_CHANGED", "Skill 已变更，请刷新后重试");
        }
    }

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
                Instant.now().toString()));
    }

    private SkillEntity requireSkillInProject(Long projectId, Long skillId) {
        SkillEntity skill = skillMapper.selectById(skillId);
        if (skill == null || !skill.getProjectId().equals(projectId)) {
            throw new ApiException(HttpStatus.NOT_FOUND, "SKILL_NOT_FOUND", "Skill 不存在或无权访问");
        }
        return skill;
    }

    private ApiException nameConflict() {
        return new ApiException(HttpStatus.CONFLICT, "SKILL_NAME_CONFLICT", "项目内已存在同名 Skill");
    }

    public List<ContextSkill> publishedCatalog(Long actor, Long projectId) {
        access.requireProjectMember(projectId, actor);
        return skillMapper.listActiveCatalog(projectId);
    }

    public String activateSkill(Long actor, Long projectId, Long skillId) {
        access.requireProjectMember(projectId, actor);
        return lock.withLock(projectId, () -> {
            SkillEntity skill = skillMapper.findActiveById(projectId, skillId);
            if (skill == null) {
                throw new ApiException(
                    HttpStatus.NOT_FOUND, "SKILL_NOT_AVAILABLE", "Skill 不存在、已停用或无权访问");
            }
            return storage.document(skill);
        });
    }
}
