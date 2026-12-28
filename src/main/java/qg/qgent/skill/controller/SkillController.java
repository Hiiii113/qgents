package qg.qgent.skill.controller;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import qg.qgent.common.web.ApiException;
import qg.qgent.common.web.ApiResponse;
import qg.qgent.skill.dto.SkillUpdateRequest;
import qg.qgent.skill.service.SkillService;
import qg.qgent.skill.dto.SkillResponse;
import qg.qgent.skill.service.SkillDocument;

import java.util.List;

/**
 * 项目 Skill 的查询、创建、编辑、停用与启用接口。
 */
@RestController
@RequestMapping("/api/v1")
@RequiredArgsConstructor
public class SkillController {

    private final SkillService skillService;
    private final ObjectMapper json;

    /**
     * 查询 Skill（支持状态、标签过滤）。
     */
    @GetMapping("/projects/{projectId}/skills")
    public ApiResponse<List<SkillResponse>> list(
        @AuthenticationPrincipal Long userId,
        @PathVariable Long projectId,
        @RequestParam(value = "status", required = false) String status,
        @RequestParam(value = "tag", required = false) String tag) {
        return ApiResponse.ok(skillService.list(userId, projectId, status, tag));
    }

    @PostMapping(
        value = "/projects/{projectId}/skills/preview",
        consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ApiResponse<SkillDocument> preview(
        @AuthenticationPrincipal Long userId,
        @PathVariable Long projectId,
        @RequestParam("file") MultipartFile file) {
        return ApiResponse.ok(skillService.preview(userId, projectId, file));
    }

    /**
     * 上传并启用 Skill。
     */
    @PostMapping(
        value = "/projects/{projectId}/skills",
        consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    public ApiResponse<SkillResponse> create(
        @AuthenticationPrincipal Long userId,
        @PathVariable Long projectId,
        @RequestParam("file") MultipartFile file,
        @RequestParam(value = "visibility", required = false) String visibility,
        @RequestParam(value = "tags", defaultValue = "[]") String tags) {
        List<String> parsedTags;
        try {
            parsedTags = json.readValue(tags, new TypeReference<List<String>>() {
            });
        } catch (JsonProcessingException exception) {
            throw new ApiException(
                HttpStatus.UNPROCESSABLE_ENTITY, "INVALID_SKILL_TAGS", "标签必须是字符串数组");
        }
        if (parsedTags == null || parsedTags.stream().anyMatch(java.util.Objects::isNull)) {
            throw new ApiException(
                HttpStatus.UNPROCESSABLE_ENTITY, "INVALID_SKILL_TAGS", "标签必须是字符串数组");
        }
        return ApiResponse.ok(skillService.create(userId, projectId, file, visibility, parsedTags));
    }

    /**
     * 获取 Skill 详情。
     */
    @GetMapping("/projects/{projectId}/skills/{skillId}")
    public ApiResponse<SkillResponse> get(
        @AuthenticationPrincipal Long userId,
        @PathVariable Long projectId,
        @PathVariable Long skillId) {
        return ApiResponse.ok(skillService.get(userId, projectId, skillId));
    }

    /**
     * 编辑 Skill 内容和标签。
     */
    @PatchMapping("/projects/{projectId}/skills/{skillId}")
    public ApiResponse<SkillResponse> update(
        @AuthenticationPrincipal Long userId,
        @PathVariable Long projectId,
        @PathVariable Long skillId,
        @Valid @RequestBody SkillUpdateRequest body) {
        return ApiResponse.ok(skillService.update(userId, projectId, skillId, body));
    }

    @PostMapping("/projects/{projectId}/skills/{skillId}/disable")
    public ApiResponse<SkillResponse> disable(
        @AuthenticationPrincipal Long userId,
        @PathVariable Long projectId,
        @PathVariable Long skillId) {
        return ApiResponse.ok(skillService.disable(userId, projectId, skillId));
    }

    @PostMapping("/projects/{projectId}/skills/{skillId}/enable")
    public ApiResponse<SkillResponse> enable(
        @AuthenticationPrincipal Long userId,
        @PathVariable Long projectId,
        @PathVariable Long skillId) {
        return ApiResponse.ok(skillService.enable(userId, projectId, skillId));
    }
}
