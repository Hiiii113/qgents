package qg.qgent.project.service;

import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import qg.qgent.common.web.ApiException;
import qg.qgent.project.entity.ProjectEntity;
import qg.qgent.project.entity.ProjectMemberEntity;
import qg.qgent.project.mapper.ProjectMapper;
import qg.qgent.project.mapper.ProjectMemberMapper;

/**
 * 服务端项目访问边界，不信任客户端提交的角色或用户标识。
 */
@Service
@RequiredArgsConstructor
public class ProjectAccessService {
    private final ProjectMapper projectMapper;
    private final ProjectMemberMapper projectMemberMapper;

    public String requireProjectMember(Long projectId, Long userId) {
        ProjectEntity project = requireProject(projectId);
        return requireAccess(project, userId);
    }

    public void requireProjectAdmin(Long projectId, Long userId) {
        requireAdmin(requireProject(projectId), userId);
    }

    public String requireAccess(ProjectEntity project, Long userId) {
        ProjectMemberEntity member =
            projectMemberMapper.selectByProjectAndUser(project.getId(), userId);
        if (member == null) {
            throw notFound();
        }
        return member.getRole();
    }

    public void requireAdmin(ProjectEntity project, Long userId) {
        if (!"PROJECT_ADMIN".equals(requireAccess(project, userId))) {
            throw new ApiException(HttpStatus.FORBIDDEN, "PROJECT_ADMIN_REQUIRED", "需要项目 Admin 权限");
        }
    }

    /**
     * 判断当前用户是否为项目 Admin。
     */
    public boolean isProjectAdmin(Long projectId, Long userId) {
        try {
            requireProjectAdmin(projectId, userId);
            return true;
        } catch (ApiException e) {
            return false;
        }
    }

    private ProjectEntity requireProject(Long projectId) {
        ProjectEntity project = projectMapper.selectById(projectId);
        if (project == null || !"ACTIVE".equals(project.getStatus())) {
            throw notFound();
        }
        return project;
    }

    public void requireActiveProjectForUpdate(Long projectId) {
        ProjectEntity project = projectMapper.selectByIdForUpdate(projectId);
        if (project == null || !"ACTIVE".equals(project.getStatus())) {
            throw notFound();
        }
    }

    private ApiException notFound() {
        return new ApiException(HttpStatus.NOT_FOUND, "PROJECT_NOT_FOUND", "项目不存在或不可见");
    }
}
