package qg.qgent.workspace.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import qg.qgent.workspace.entity.WorkspaceEntity;
import qg.qgent.workspace.mapper.WorkspaceMapper;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

/**
 * 管理工作区记录；实际目录及沙箱由 Sandbox 准备。
 */
@Service
@RequiredArgsConstructor
public class WorkspaceService {

    private final WorkspaceMapper workspaceMapper;

    /**
     * 只读查找会话自己的 Workspace；不存在时不自动创建记录。
     */
    public Optional<WorkspaceEntity> findByTopic(Long projectId, Long topicId) {
        if (topicId == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(
            workspaceMapper.selectOne(
                Wrappers.<WorkspaceEntity>lambdaQuery()
                    .eq(WorkspaceEntity::getProjectId, projectId)
                    .eq(WorkspaceEntity::getTopicId, topicId)));
    }

    /**
     * 只读查找归属当前项目的指定 Workspace；不存在或不属于该项目时返回空。
     */
    public Optional<WorkspaceEntity> find(Long projectId, Long workspaceId) {
        if (workspaceId == null) {
            return Optional.empty();
        }
        WorkspaceEntity workspace = workspaceMapper.selectById(workspaceId);
        if (workspace == null || !projectId.equals(workspace.getProjectId())) {
            return Optional.empty();
        }
        return Optional.of(workspace);
    }

    /**
     * 会话自有 Workspace：每个会话唯一，首次需要代码环境时创建，跨运行复用。
     * 并发首次调用时只有一个插入成功，其余读取已存在记录。
     */
    public WorkspaceEntity ensureForTopic(Long projectId, Long topicId) {
        WorkspaceEntity existing = findByTopic(projectId, topicId).orElse(null);
        if (existing != null) {
            return existing;
        }
        try {
            return insert(projectId, topicId);
        } catch (DuplicateKeyException exception) {
            return findByTopic(projectId, topicId)
                .orElseThrow(() -> new IllegalStateException("会话工作区并发创建后无法读取"));
        }
    }

    /**
     * 用户明确要求隔离时创建的额外 Workspace。
     */
    public WorkspaceEntity create(Long projectId) {
        return insert(projectId, null);
    }

    public List<WorkspaceEntity> list(Long projectId) {
        return workspaceMapper.selectList(
            Wrappers.<WorkspaceEntity>lambdaQuery()
                .eq(WorkspaceEntity::getProjectId, projectId)
                .orderByAsc(WorkspaceEntity::getId));
    }

    public WorkspaceEntity require(Long projectId, Long workspaceId) {
        return find(projectId, workspaceId)
            .orElseThrow(() -> new IllegalArgumentException("工作区不存在"));
    }

    /**
     * 沙箱与目录层使用的存储标识：<projectId>/workspaces/<workspaceId>。
     */
    public static String storageKey(WorkspaceEntity workspace) {
        return workspace.getProjectId() + "/workspaces/" + directoryName(workspace);
    }

    /**
     * Workspace 目录名统一使用 Workspace ID。
     */
    public static String directoryName(WorkspaceEntity workspace) {
        return workspace.getId().toString();
    }

    private WorkspaceEntity insert(Long projectId, Long topicId) {
        WorkspaceEntity workspace = new WorkspaceEntity();
        workspace.setProjectId(projectId);
        workspace.setTopicId(topicId);
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        workspace.setCreatedAt(now);
        workspace.setUpdatedAt(now);
        workspaceMapper.insert(workspace);
        return workspace;
    }
}
