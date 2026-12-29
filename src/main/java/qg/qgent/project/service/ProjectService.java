package qg.qgent.project.service;

import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import qg.qgent.agent.service.AgentService;
import qg.qgent.common.dto.KeysetPagination;
import qg.qgent.common.dto.PageSlice;
import qg.qgent.attachment.storage.AvatarStorageService;
import qg.qgent.common.web.ApiException;
import qg.qgent.notification.service.NotificationService;
import qg.qgent.project.dto.*;
import qg.qgent.project.entity.ProjectEntity;
import qg.qgent.project.entity.ProjectMemberEntity;
import qg.qgent.project.event.ProjectCreatedEvent;
import qg.qgent.project.mapper.ProjectMapper;
import qg.qgent.project.mapper.ProjectMemberMapper;
import qg.qgent.project.mapper.view.ProjectMemberView;
import qg.qgent.project.mapper.view.ProjectMembershipView;
import qg.qgent.realtime.service.EventService;
import qg.qgent.sandbox.service.SandboxSessionManager;
import qg.qgent.user.dto.AvatarConfirmResponse;
import qg.qgent.user.mapper.UserMapper;

import java.util.List;
import java.util.Locale;
import java.util.Map;

@Service
@RequiredArgsConstructor
public class ProjectService {
    private final ProjectMapper projectMapper;
    private final ProjectMemberMapper memberMapper;
    private final UserMapper userMapper;
    private final ProjectAccessService access;
    private final ApplicationEventPublisher eventPublisher;
    private final NotificationService notificationService;
    private final EventService eventService;
    private final AvatarStorageService avatarStorage;
    private final AgentService agentService;
    private final SandboxSessionManager sandboxSessions;
    private final ProjectDeletionService deletion;

    /**
     * 创建项目并初始化默认 Agent、默认 Topic 和创建者的管理员关系。
     */
    @Transactional
    public ProjectResponse create(Long actor, ProjectCreateRequest request) {
        ProjectEntity project = new ProjectEntity();
        project.setCreatedBy(actor);
        project.setName(request.name().trim());
        project.setDescription(request.description());
        project.setStatus("ACTIVE");
        projectMapper.insert(project);
        // 每个项目拥有自己的默认 Agent；默认 Topic 在同一事务里把它加为成员。
        agentService.createDefaultAgent(project.getId());

        insertMember(project.getId(), actor, "PROJECT_ADMIN");
        eventPublisher.publishEvent(
            new ProjectCreatedEvent(project.getId(), project.getName(), actor));
        eventService.publish(
            project.getId(),
            null,
            "project.created",
            project.getId().toString(),
            Map.of(
                "projectId",
                project.getId().toString(),
                "name",
                project.getName(),
                "createdBy",
                actor.toString()));
        return ProjectViews.response(
            project, "PROJECT_ADMIN", memberMapper.countMembers(project.getId()));
    }

    public PageSlice<ProjectResponse> list(Long actor, String cursor, Integer limit) {
        int size = KeysetPagination.pageSize(limit);
        String scope = "projects:" + actor;
        Long anchor = KeysetPagination.decodeCursor(cursor, scope);
        List<ProjectMembershipView> rows =
            projectMapper.selectAccessiblePage(actor, anchor, size + 1);
        return KeysetPagination.keysetPage(
            rows, size, scope, ProjectMembershipView::getId, ProjectViews::response);
    }

    public ProjectResponse get(Long actor, Long projectId) {
        ProjectEntity project = requireActiveProject(projectId);
        return ProjectViews.response(
            project,
            access.requireAccess(project, actor),
            memberMapper.countMembers(project.getId()));
    }

    @Transactional
    public ProjectResponse update(Long actor, Long projectId, ProjectUpdateRequest request) {
        ProjectEntity project = requireProjectForUpdate(projectId);
        access.requireAdmin(project, actor);
        requireActive(project);
        // PATCH 语义：name/description/avatarUrl 均可单独更新；全 null 时拒绝空更新
        if (request.name() == null
            && request.description() == null
            && request.avatarUrl() == null) {
            throw invalid("至少需要提供 name、description 或 avatarUrl");
        }
        if (request.name() != null) {
            if (request.name().isBlank()) {
                throw invalid("项目名称不能为空");
            }
            project.setName(request.name().trim());
        }
        if (request.description() != null) {
            project.setDescription(request.description());
        }
        // 头像只能通过上传确认接口设置；空串表示清空
        if (request.avatarUrl() != null) {
            if (!request.avatarUrl().isBlank()) {
                throw invalid("头像只能通过头像上传接口设置");
            }
            String previousAvatar = project.getAvatarUrl();
            project.setAvatarUrl(null);
            avatarStorage.deleteReplacedAfterCommit("projects", projectId, previousAvatar, null);
        }
        projectMapper.updateById(project);
        return ProjectViews.response(
            project, "PROJECT_ADMIN", memberMapper.countMembers(project.getId()));
    }

    /**
     * 签发项目头像直传凭证；权限与修改项目资料一致。
     */
    public AvatarStorageService.AvatarCredential avatarCredential(
        Long actor, Long projectId, String mediaType, Long sizeBytes) {
        ProjectEntity project = requireProjectForUpdate(projectId);
        access.requireAdmin(project, actor);
        requireActive(project);
        return avatarStorage.createCredential("projects", projectId, mediaType, sizeBytes);
    }

    /**
     * 确认项目头像上传：直接写入头像 URL 并返回，前端无需再调修改接口。
     */
    @Transactional
    public AvatarConfirmResponse updateAvatar(Long actor, Long projectId, String objectKey) {
        ProjectEntity project = requireProjectForUpdate(projectId);
        access.requireAdmin(project, actor);
        requireActive(project);
        String publicUrl = avatarStorage.confirm("projects", projectId, objectKey);
        String previousAvatar = project.getAvatarUrl();
        project.setAvatarUrl(publicUrl);
        projectMapper.updateById(project);
        avatarStorage.deleteReplacedAfterCommit("projects", projectId, previousAvatar, objectKey);
        return new AvatarConfirmResponse(publicUrl);
    }

    @Transactional
    public ProjectResponse archive(Long actor, Long projectId) {
        return transition(actor, projectId, "ARCHIVED");
    }

    @Transactional
    public ProjectResponse restore(Long actor, Long projectId) {
        return transition(actor, projectId, "ACTIVE");
    }

    @Transactional
    public void delete(Long actor, Long projectId) {
        ProjectEntity project = requireProjectForUpdate(projectId);
        access.requireAdmin(project, actor);
        if (!"ARCHIVED".equals(project.getStatus())) {
            throw conflict("PROJECT_NOT_ARCHIVED", "仅已归档项目支持永久删除，请先归档");
        }
        deletion.requireNoActiveRuns(projectId);
        sandboxSessions.withIdleProject(projectId, () -> {
            deletion.delete(project);
            return null;
        });
    }

    public PageSlice<ProjectMemberResponse> members(
        Long actor, Long projectId, String cursor, Integer limit) {
        ProjectEntity project = requireActiveProject(projectId);
        access.requireAccess(project, actor);
        int size = KeysetPagination.pageSize(limit);
        String scope = "project-members:" + projectId;
        Long anchor = KeysetPagination.decodeCursor(cursor, scope);
        List<ProjectMemberView> rows = memberMapper.selectMemberPage(projectId, anchor, size + 1);
        return KeysetPagination.keysetPage(
            rows, size, scope, ProjectMemberView::getUserId, ProjectService::memberResponse);
    }

    @Transactional
    public ProjectMemberResponse addMember(
        Long actor, Long projectId, ProjectMemberAddRequest request) {
        ProjectEntity project = requireProjectForUpdate(projectId);
        access.requireAdmin(project, actor);
        requireActive(project);
        String role = request.role() == null ? "PROJECT_MEMBER" : requireMemberRole(request.role());
        var user = userMapper.selectByEmail(request.email().trim().toLowerCase(Locale.ROOT));
        if (user == null) {
            throw new ApiException(HttpStatus.NOT_FOUND, "USER_NOT_FOUND", "该邮箱尚未注册");
        }
        Long userId = user.getId();
        if (memberMapper.selectByProjectAndUser(projectId, userId) != null) {
            throw conflict("PROJECT_MEMBER_ALREADY_EXISTS", "用户已是项目成员");
        }
        insertMember(projectId, userId, role);
        notificationService.notify(
            userId,
            projectId,
            null,
            "PROJECT_ADDED",
            "你被加入项目 " + project.getName(),
            null,
            projectId.toString());
        eventService.publish(
            projectId,
            null,
            "project.member.added",
            projectId.toString(),
            Map.of("projectId", projectId.toString(), "userId", userId.toString()));
        return new ProjectMemberResponse(
            userId.toString(), user.getDisplayName(), user.getEmail(), user.getAvatarUrl(), role);
    }

    @Transactional
    public ProjectMemberResponse updateMember(
        Long actor, Long projectId, Long userId, ProjectMemberUpdateRequest request) {
        ProjectEntity project = requireProjectForUpdate(projectId);
        access.requireAdmin(project, actor);
        requireActive(project);
        String role = requireMemberRole(request.role());
        ProjectMemberView member = requireMemberView(projectId, userId);
        if (!"PROJECT_ADMIN".equals(role)) {
            requireAnotherAdmin(projectId, member);
        }
        memberMapper.updateRole(projectId, userId, role);
        member.setRole(role);
        return memberResponse(member);
    }

    @Transactional
    public ProjectMemberResponse removeMember(Long actor, Long projectId, Long userId) {
        ProjectEntity project = requireProjectForUpdate(projectId);
        access.requireAdmin(project, actor);
        requireActive(project);
        ProjectMemberView member = requireMemberView(projectId, userId);
        requireAnotherAdmin(projectId, member);
        memberMapper.deleteByProjectAndUser(projectId, userId);
        return memberResponse(member);
    }

    private void requireAnotherAdmin(Long projectId, ProjectMemberView member) {
        if ("PROJECT_ADMIN".equals(member.getRole()) && memberMapper.countAdmins(projectId) <= 1) {
            throw conflict("LAST_PROJECT_ADMIN", "项目必须保留至少一名管理员");
        }
    }

    private String requireMemberRole(String role) {
        if (!"PROJECT_ADMIN".equals(role) && !"PROJECT_MEMBER".equals(role)) {
            throw invalid("项目角色仅支持 PROJECT_ADMIN 或 PROJECT_MEMBER");
        }
        return role;
    }

    private static ProjectMemberResponse memberResponse(ProjectMemberView member) {
        return new ProjectMemberResponse(member.getUserId().toString(), member.getDisplayName(),
            member.getEmail(), member.getAvatarUrl(), member.getRole());
    }

    private ProjectResponse transition(Long actor, Long projectId, String targetStatus) {
        ProjectEntity project = requireProjectForUpdate(projectId);
        access.requireAdmin(project, actor);
        if (!List.of("ACTIVE", "ARCHIVED").contains(project.getStatus())) {
            throw conflict("INVALID_PROJECT_STATE", "项目状态不允许变更");
        }
        // 重复归档或恢复返回当前结果，不制造额外状态变化。
        if (!targetStatus.equals(project.getStatus())) {
            if ("ARCHIVED".equals(targetStatus)) {
                sandboxSessions.withIdleProject(projectId, () -> {
                    project.setStatus(targetStatus);
                    return projectMapper.updateById(project);
                });
            } else {
                project.setStatus(targetStatus);
                projectMapper.updateById(project);
            }
        }
        return ProjectViews.response(
            project, "PROJECT_ADMIN", memberMapper.countMembers(project.getId()));
    }

    private void insertMember(Long projectId, Long userId, String role) {
        ProjectMemberEntity member = new ProjectMemberEntity();
        member.setProjectId(projectId);
        member.setUserId(userId);
        member.setRole(role);
        memberMapper.insert(member);
    }

    private ProjectMemberView requireMemberView(Long projectId, Long userId) {
        ProjectMemberView member = memberMapper.selectMemberView(projectId, userId);
        if (member == null) {
            throw new ApiException(HttpStatus.NOT_FOUND, "PROJECT_MEMBER_NOT_FOUND", "项目成员不存在");
        }
        return member;
    }

    private ProjectEntity requireActiveProject(Long projectId) {
        ProjectEntity project = projectMapper.selectById(projectId);
        if (project == null || !"ACTIVE".equals(project.getStatus())) {
            throw new ApiException(HttpStatus.NOT_FOUND, "PROJECT_NOT_FOUND", "项目不存在或不可见");
        }
        return project;
    }

    private ProjectEntity requireProjectForUpdate(Long projectId) {
        ProjectEntity project = projectMapper.selectByIdForUpdate(projectId);
        if (project == null) {
            throw new ApiException(HttpStatus.NOT_FOUND, "PROJECT_NOT_FOUND", "项目不存在或不可见");
        }
        return project;
    }

    private void requireActive(ProjectEntity project) {
        if (!"ACTIVE".equals(project.getStatus())) {
            throw conflict("PROJECT_ARCHIVED", "归档项目不可执行该操作");
        }
    }

    private ApiException invalid(String message) {
        return new ApiException(
            HttpStatus.UNPROCESSABLE_ENTITY, "INVALID_PROJECT_OPERATION", message);
    }

    private ApiException conflict(String code, String message) {
        return new ApiException(HttpStatus.CONFLICT, code, message);
    }
}
