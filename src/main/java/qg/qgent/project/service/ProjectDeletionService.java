package qg.qgent.project.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.Ordered;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import qg.qgent.agent.entity.AgentEntity;
import qg.qgent.agent.mapper.AgentMapper;
import qg.qgent.attachment.entity.AttachmentEntity;
import qg.qgent.attachment.mapper.AttachmentMapper;
import qg.qgent.attachment.storage.AttachmentStorageStrategy;
import qg.qgent.attachment.storage.AvatarStorageService;
import qg.qgent.chat.entity.DirectConversationEntity;
import qg.qgent.chat.entity.TopicEntity;
import qg.qgent.chat.mapper.DirectConversationMapper;
import qg.qgent.chat.mapper.TopicMapper;
import qg.qgent.chat.mapper.view.TopicMemberRow;
import qg.qgent.common.web.ApiException;
import qg.qgent.github.entity.ProjectRepositoryEntity;
import qg.qgent.github.mapper.ProjectRepositoryMapper;
import qg.qgent.github.service.GitHubItemCache;
import qg.qgent.harness.entity.AgentPlanEntity;
import qg.qgent.harness.entity.AgentRunEntity;
import qg.qgent.harness.entity.RunStatus;
import qg.qgent.harness.mapper.AgentPlanMapper;
import qg.qgent.harness.mapper.AgentRunMapper;
import qg.qgent.mcp.entity.McpServer;
import qg.qgent.mcp.mapper.McpMapper;
import qg.qgent.mcp.service.McpCatalogCache;
import qg.qgent.project.entity.ProjectEntity;
import qg.qgent.project.mapper.ProjectDeletionMapper;
import qg.qgent.project.mapper.ProjectMapper;
import qg.qgent.project.mapper.ProjectMemberMapper;
import qg.qgent.project.storage.ProjectDirectoryService;
import qg.qgent.realtime.service.EventService;
import qg.qgent.skill.entity.SkillEntity;
import qg.qgent.skill.mapper.SkillMapper;
import qg.qgent.workspace.entity.WorkspaceEntity;
import qg.qgent.workspace.mapper.WorkspaceMapper;

import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class ProjectDeletionService {
    private final ProjectDeletionMapper relations;
    private final ProjectMapper projects;
    private final ProjectMemberMapper members;
    private final AgentRunMapper runs;
    private final AgentPlanMapper plans;
    private final AttachmentMapper attachments;
    private final SkillMapper skills;
    private final WorkspaceMapper workspaces;
    private final DirectConversationMapper directConversations;
    private final TopicMapper topics;
    private final AgentMapper agents;
    private final McpMapper mcp;
    private final ProjectRepositoryMapper repositories;
    private final ProjectDirectoryService directories;
    private final AvatarStorageService avatars;
    private final AttachmentStorageStrategy attachmentStorage;
    private final GitHubItemCache githubCache;
    private final McpCatalogCache mcpCache;
    private final EventService events;

    void requireNoActiveRuns(Long projectId) {
        if (runs.exists(Wrappers.<AgentRunEntity>lambdaQuery()
            .eq(AgentRunEntity::getProjectId, projectId)
            .in(AgentRunEntity::getStatus, RunStatus.RUNNING, RunStatus.CANCELLING))) {
            throw new ApiException(HttpStatus.CONFLICT, "PROJECT_HAS_ACTIVE_RUNS",
                "项目仍有运行中的 Agent 任务，请稍后重试");
        }
    }

    void delete(ProjectEntity project) {
        Long projectId = project.getId();
        var recipients = members.selectMembers(projectId).stream()
            .map(TopicMemberRow::getUserId)
            .collect(Collectors.toUnmodifiableSet());
        String avatarKey = avatars.objectKey("projects", projectId, project.getAvatarUrl());
        List<String> attachmentKeys = attachments.selectObjs(Wrappers.<AttachmentEntity>lambdaQuery()
            .select(AttachmentEntity::getObjectKey)
            .eq(AttachmentEntity::getProjectId, projectId)
            .isNotNull(AttachmentEntity::getObjectKey));
        var mcpServerIds = mcp.list(projectId).stream().map(McpServer::id).toList();
        var staged = directories.stageDelete(projectId);
        registerPostCommitCleanup(projectId, staged, avatarKey, attachmentKeys, mcpServerIds);

        deleteRows(projectId);
        githubCache.evictProject(projectId);
        String id = projectId.toString();
        events.publishToUsers(recipients, projectId, "project.deleted", id, Map.of(
            "projectId", id,
            "resourceType", "PROJECT",
            "resourceId", id,
            "eventVersion", 1,
            "updatedAt", Instant.now().toString()));
    }

    private void registerPostCommitCleanup(
        Long projectId,
        ProjectDirectoryService.StagedDeletion staged,
        String avatarKey,
        List<String> attachmentKeys,
        List<Long> mcpServerIds) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public int getOrder() {
                // 回滚时先还原目录，再由 SandboxSessionManager 放开写租约。
                return Ordered.LOWEST_PRECEDENCE - 1;
            }

            @Override
            public void afterCommit() {
                if (staged != null) {
                    try {
                        staged.finish();
                    } catch (IOException | RuntimeException error) {
                        log.warn("Unable to remove staged directory for project {}", projectId, error);
                    }
                }
                if (avatarKey != null) {
                    try {
                        avatars.deleteObject(avatarKey);
                    } catch (RuntimeException error) {
                        log.warn("Unable to remove project avatar {} for project {}", avatarKey, projectId, error);
                    }
                }
                try {
                    attachmentStorage.deleteProjectObjects(projectId, attachmentKeys);
                } catch (RuntimeException error) {
                    log.warn("Unable to remove attachments for project {}", projectId, error);
                }
                for (Long serverId : mcpServerIds) {
                    try {
                        mcpCache.invalidate(serverId);
                    } catch (RuntimeException error) {
                        log.warn("Unable to invalidate MCP cache serverId={} for project {}", serverId, projectId, error);
                    }
                }
            }

            @Override
            public void afterCompletion(int status) {
                if (status != STATUS_COMMITTED && staged != null) {
                    try {
                        staged.restore();
                    } catch (IOException | RuntimeException error) {
                        log.warn("Unable to restore staged directory for project {}", projectId, error);
                    }
                }
            }
        });
    }

    private void deleteRows(Long projectId) {
        relations.deleteNotifications(projectId);
        relations.deleteReadStates(projectId);
        relations.deleteTopicPreferences(projectId);
        plans.delete(Wrappers.<AgentPlanEntity>lambdaQuery().eq(AgentPlanEntity::getProjectId, projectId));
        runs.delete(Wrappers.<AgentRunEntity>lambdaQuery().eq(AgentRunEntity::getProjectId, projectId));
        relations.clearMessageReplies(projectId);
        relations.deleteMessages(projectId);
        attachments.delete(Wrappers.<AttachmentEntity>lambdaQuery().eq(AttachmentEntity::getProjectId, projectId));
        skills.delete(Wrappers.<SkillEntity>lambdaQuery().eq(SkillEntity::getProjectId, projectId));
        workspaces.delete(Wrappers.<WorkspaceEntity>lambdaQuery().eq(WorkspaceEntity::getProjectId, projectId));
        directConversations.delete(Wrappers.<DirectConversationEntity>lambdaQuery()
            .eq(DirectConversationEntity::getProjectId, projectId));
        topics.delete(Wrappers.<TopicEntity>lambdaQuery().eq(TopicEntity::getProjectId, projectId));
        agents.delete(Wrappers.<AgentEntity>lambdaQuery().eq(AgentEntity::getProjectId, projectId));
        mcp.deleteByProject(projectId);
        repositories.delete(Wrappers.<ProjectRepositoryEntity>lambdaQuery()
            .eq(ProjectRepositoryEntity::getProjectId, projectId));
        members.deleteByProject(projectId);
        projects.deleteById(projectId);
    }
}
