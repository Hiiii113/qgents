package qg.qgent.chat.controller;

import jakarta.validation.Valid;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import qg.qgent.chat.dto.TopicCreateRequest;
import qg.qgent.chat.dto.TopicInviteRequest;
import qg.qgent.chat.dto.TopicPinRequest;
import qg.qgent.chat.dto.TopicUpdateRequest;
import qg.qgent.chat.service.TopicService;
import qg.qgent.common.web.ApiResponse;
import qg.qgent.chat.dto.TopicResponse;
import qg.qgent.chat.dto.TopicMemberResponse;
import qg.qgent.chat.dto.TopicReadResponse;
import qg.qgent.chat.dto.TopicPinResponse;
import java.util.List;

/**
 * 项目Topic接口：查询Topic 信息与成员、修改Topic 资料，以及管理当前用户的已读和置顶状态。
 * 默认 Topic随项目创建，也支持受限 Topic及邀请项目成员和 Agent。
 */
@RestController
@RequestMapping("/api/v1")
public class TopicController {

    private final TopicService topicService;

    public TopicController(TopicService topicService) {
        this.topicService = topicService;
    }

    /**
     * 查询项目Topic，包含最新消息摘要、当前用户的未读数、被提及未读数和置顶状态。
     */
    @GetMapping("/projects/{projectId}/topics")
    public ApiResponse<List<TopicResponse>> list(
        @AuthenticationPrincipal Long userId,
        @PathVariable Long projectId) {
        return ApiResponse.ok(topicService.list(userId, projectId));
    }

    /**
     * 创建项目内Topic，创建者自动加入 Topic。
     */
    @PostMapping("/projects/{projectId}/topics")
    public ApiResponse<TopicResponse> create(
        @AuthenticationPrincipal Long userId,
        @PathVariable Long projectId,
        @Valid @RequestBody TopicCreateRequest body) {
        return ApiResponse.ok(topicService.create(userId, projectId, body));
    }

    /**
     * Topic 成员可追加邀请项目成员和可用 Agent；默认 Topic用户仍与项目同步。
     */
    @PostMapping("/projects/{projectId}/topics/{topicId}/members")
    public ApiResponse<List<TopicMemberResponse>> invite(
        @AuthenticationPrincipal Long userId,
        @PathVariable Long projectId,
        @PathVariable Long topicId,
        @Valid @RequestBody TopicInviteRequest body) {
        return ApiResponse.ok(topicService.invite(userId, projectId, topicId, body));
    }

    /**
     * 查询指定Topic的基本信息，以及当前用户的未读和置顶状态。
     */
    @GetMapping("/projects/{projectId}/topics/{topicId}")
    public ApiResponse<TopicResponse> get(
        @AuthenticationPrincipal Long userId,
        @PathVariable Long projectId,
        @PathVariable Long topicId) {
        return ApiResponse.ok(topicService.get(userId, projectId, topicId));
    }

    /**
     * 修改Topic 名称和描述；仅Topic 创建者或项目管理员可操作，未提供的字段保持原值。
     */
    @PatchMapping("/projects/{projectId}/topics/{topicId}")
    public ApiResponse<TopicResponse> update(
        @AuthenticationPrincipal Long userId,
        @PathVariable Long projectId,
        @PathVariable Long topicId,
        @Valid @RequestBody TopicUpdateRequest body) {
        return ApiResponse.ok(topicService.update(userId, projectId, topicId, body));
    }

    /**
     * 查询该 Topic的用户成员和 Agent，供成员展示及选择提及对象使用。
     */
    @GetMapping("/projects/{projectId}/topics/{topicId}/members")
    public ApiResponse<List<TopicMemberResponse>> members(
        @AuthenticationPrincipal Long userId,
        @PathVariable Long projectId,
        @PathVariable Long topicId) {
        return ApiResponse.ok(topicService.members(userId, projectId, topicId));
    }

    /**
     * 将当前用户的已读位置推进到Topic 内最新消息序号。
     */
    @PostMapping("/projects/{projectId}/topics/{topicId}/read")
    public ApiResponse<TopicReadResponse> markRead(
        @AuthenticationPrincipal Long userId,
        @PathVariable Long projectId,
        @PathVariable Long topicId) {
        return ApiResponse.ok(topicService.markRead(userId, projectId, topicId));
    }

    /**
     * 设置或取消当前用户的Topic置顶偏好，不影响其他用户。
     */
    @PutMapping("/projects/{projectId}/topics/{topicId}/pin")
    public ApiResponse<TopicPinResponse> setPinned(
        @AuthenticationPrincipal Long userId,
        @PathVariable Long projectId,
        @PathVariable Long topicId,
        @Valid @RequestBody TopicPinRequest body) {
        return ApiResponse.ok(topicService.setPinned(userId, projectId, topicId, body.pinned()));
    }
}
