package qg.qgent.skill.controller;

import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import qg.qgent.common.web.ApiResponse;
import qg.qgent.skill.dto.SkillDetailResponse;
import qg.qgent.skill.dto.SkillFileContentResponse;
import qg.qgent.skill.dto.SkillImportResultResponse;
import qg.qgent.skill.service.SkillService;
import qg.qgent.skill.dto.SkillResponse;
import qg.qgent.skill.dto.SkillImportPreviewResponse;

import java.util.List;

/**
 * 项目 Skill 的查看、导入、启停与删除接口。
 */
@RestController
@RequestMapping("/api/v1/projects/{projectId}/skills")
@RequiredArgsConstructor
public class SkillController {

    private final SkillService skillService;

    /**
     * 查询 Skill（支持状态过滤）。
     */
    @GetMapping
    public ApiResponse<List<SkillResponse>> list(
        @AuthenticationPrincipal Long userId,
        @PathVariable Long projectId,
        @RequestParam(value = "status", required = false) String status) {
        return ApiResponse.ok(skillService.list(userId, projectId, status));
    }

    @PostMapping(
        value = "/preview",
        consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ApiResponse<SkillImportPreviewResponse> preview(
        @AuthenticationPrincipal Long userId,
        @PathVariable Long projectId,
        @RequestParam("file") MultipartFile file) {
        return ApiResponse.ok(skillService.preview(userId, projectId, file));
    }

    /**
     * 上传并启用 Skill。
     */
    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    public ApiResponse<SkillImportResultResponse> create(
        @AuthenticationPrincipal Long userId,
        @PathVariable Long projectId,
        @RequestParam("file") MultipartFile file) {
        return ApiResponse.ok(skillService.create(userId, projectId, file));
    }

    /**
     * 获取 Skill 详情。
     */
    @GetMapping("/{skillId}")
    public ApiResponse<SkillDetailResponse> get(
        @AuthenticationPrincipal Long userId,
        @PathVariable Long projectId,
        @PathVariable Long skillId) {
        return ApiResponse.ok(skillService.get(userId, projectId, skillId));
    }

    @GetMapping("/{skillId}/file")
    public ApiResponse<SkillFileContentResponse> readFile(
        @AuthenticationPrincipal Long userId,
        @PathVariable Long projectId,
        @PathVariable Long skillId,
        @RequestParam("path") String path) {
        return ApiResponse.ok(skillService.readFile(userId, projectId, skillId, path));
    }

    @DeleteMapping("/{skillId}")
    public ApiResponse<Void> delete(
        @AuthenticationPrincipal Long userId,
        @PathVariable Long projectId,
        @PathVariable Long skillId) {
        skillService.delete(userId, projectId, skillId);
        return ApiResponse.ok(null);
    }

    @PostMapping("/{skillId}/disable")
    public ApiResponse<SkillResponse> disable(
        @AuthenticationPrincipal Long userId,
        @PathVariable Long projectId,
        @PathVariable Long skillId) {
        return ApiResponse.ok(skillService.disable(userId, projectId, skillId));
    }

    @PostMapping("/{skillId}/enable")
    public ApiResponse<SkillResponse> enable(
        @AuthenticationPrincipal Long userId,
        @PathVariable Long projectId,
        @PathVariable Long skillId) {
        return ApiResponse.ok(skillService.enable(userId, projectId, skillId));
    }
}
