package qg.qgent.project.controller;

import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import qg.qgent.attachment.storage.AvatarStorageService;
import qg.qgent.common.web.ApiResponse;
import qg.qgent.common.web.PagedApiResponse;
import qg.qgent.project.dto.*;
import qg.qgent.project.service.ProjectService;
import qg.qgent.user.dto.AvatarConfirmRequest;
import qg.qgent.user.dto.AvatarConfirmResponse;
import qg.qgent.user.dto.AvatarCredentialRequest;
import qg.qgent.user.dto.AvatarCredentialResponse;

/**
 * 项目与项目成员接口 项目资料的创建、查询、修改、归档/恢复与项目成员管理。
 */
@RestController
@RequestMapping("/api/v1")
@RequiredArgsConstructor
public class ProjectController {
    private final ProjectService projects;

    /**
     * 创建项目，创建者自动成为 PROJECT_ADMIN。
     */
    @PostMapping("/projects")
    @ResponseStatus(HttpStatus.CREATED)
    public ApiResponse<ProjectResponse> create(
        @AuthenticationPrincipal Long actor,
        @Valid @RequestBody ProjectCreateRequest body) {
        return ApiResponse.ok(projects.create(actor, body));
    }

    /**
     * 分页获取当前用户可见的项目。
     */
    @GetMapping("/projects")
    public PagedApiResponse<ProjectResponse> list(
        @AuthenticationPrincipal Long actor,
        @RequestParam(required = false) String cursor,
        @RequestParam(required = false) Integer limit) {
        return PagedApiResponse.ok(projects.list(actor, cursor, limit));
    }

    /**
     * 获取项目资料。
     */
    @GetMapping("/projects/{projectId}")
    public ApiResponse<ProjectResponse> get(
        @AuthenticationPrincipal Long actor,
        @PathVariable Long projectId) {
        return ApiResponse.ok(projects.get(actor, projectId));
    }

    /**
     * 修改项目资料（Project Admin）。
     */
    @PatchMapping("/projects/{projectId}")
    public ApiResponse<ProjectResponse> update(
        @AuthenticationPrincipal Long actor,
        @PathVariable Long projectId,
        @Valid @RequestBody ProjectUpdateRequest body) {
        return ApiResponse.ok(projects.update(actor, projectId, body));
    }

    /**
     * 签发项目头像直传凭证（与修改项目资料同权限；对象键 projects/{projectId}/{uuid}.{ext}）。
     */
    @PostMapping("/projects/{projectId}/avatar/credential")
    @ResponseStatus(HttpStatus.CREATED)
    public ApiResponse<AvatarCredentialResponse> avatarCredential(
        @PathVariable Long projectId,
        @AuthenticationPrincipal Long actor,
        @Valid @RequestBody AvatarCredentialRequest body) {
        AvatarStorageService.AvatarCredential credential =
            projects.avatarCredential(
                actor, projectId, body.mediaType(), body.sizeBytes());
        return ApiResponse.ok(new AvatarCredentialResponse(credential));
    }

    /**
     * 确认上传，直接写入项目头像并返回公共读 URL。
     */
    @PostMapping("/projects/{projectId}/avatar/confirm")
    public ApiResponse<AvatarConfirmResponse> avatarConfirm(
        @PathVariable Long projectId,
        @AuthenticationPrincipal Long actor,
        @Valid @RequestBody AvatarConfirmRequest body) {
        return ApiResponse.ok(projects.updateAvatar(actor, projectId, body.objectKey()));
    }

    /**
     * 归档项目。
     */
    @PostMapping("/projects/{projectId}/archive")
    public ApiResponse<ProjectResponse> archive(
        @AuthenticationPrincipal Long actor,
        @PathVariable Long projectId) {
        return ApiResponse.ok(projects.archive(actor, projectId));
    }

    /**
     * 恢复已归档项目。
     */
    @PostMapping("/projects/{projectId}/restore")
    public ApiResponse<ProjectResponse> restore(
        @AuthenticationPrincipal Long actor,
        @PathVariable Long projectId) {
        return ApiResponse.ok(projects.restore(actor, projectId));
    }

    @DeleteMapping("/projects/{projectId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@AuthenticationPrincipal Long actor, @PathVariable Long projectId) {
        projects.delete(actor, projectId);
    }

    /**
     * 分页获取项目成员与角色。
     */
    @GetMapping("/projects/{projectId}/members")
    public PagedApiResponse<ProjectMemberResponse> members(
        @AuthenticationPrincipal Long actor,
        @PathVariable Long projectId,
        @RequestParam(required = false) String cursor,
        @RequestParam(required = false) Integer limit) {
        return PagedApiResponse.ok(projects.members(actor, projectId, cursor, limit));
    }

    /**
     * 按注册邮箱添加项目成员，默认角色为 PROJECT_MEMBER。
     */
    @PostMapping("/projects/{projectId}/members")
    @ResponseStatus(HttpStatus.CREATED)
    public ApiResponse<ProjectMemberResponse> addMember(
        @AuthenticationPrincipal Long actor,
        @PathVariable Long projectId,
        @Valid @RequestBody ProjectMemberAddRequest body) {
        return ApiResponse.ok(projects.addMember(actor, projectId, body));
    }

    /**
     * 调整项目成员角色。
     */
    @PatchMapping("/projects/{projectId}/members/{userId}")
    public ApiResponse<ProjectMemberResponse> updateMember(
        @AuthenticationPrincipal Long actor,
        @PathVariable Long projectId,
        @PathVariable Long userId,
        @Valid @RequestBody ProjectMemberUpdateRequest body) {
        return ApiResponse.ok(projects.updateMember(actor, projectId, userId, body));
    }

    /**
     * 移除项目成员。
     */
    @DeleteMapping("/projects/{projectId}/members/{userId}")
    public ApiResponse<ProjectMemberResponse> removeMember(
        @AuthenticationPrincipal Long actor,
        @PathVariable Long projectId,
        @PathVariable Long userId) {
        return ApiResponse.ok(projects.removeMember(actor, projectId, userId));
    }
}
