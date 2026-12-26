package qg.qgent.chat.controller;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import qg.qgent.chat.dto.TopicCreateRequest;
import qg.qgent.chat.dto.TopicInviteRequest;
import qg.qgent.chat.dto.TopicPinRequest;
import qg.qgent.chat.dto.TopicUpdateRequest;
import qg.qgent.chat.service.TopicService;
import qg.qgent.common.web.ApiResponse;
import qg.qgent.common.web.RequestIdFilter;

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
    public ApiResponse<?> list(
        @AuthenticationPrincipal Long userId,
        @PathVariable Long projectId,
        HttpServletRequest request) {
        return ok(topicService.list(userId, projectId), request);
    }

    /**
     * 创建项目内Topic，创建者自动加入 Topic。
     */
    @PostMapping("/projects/{projectId}/topics")
    public ApiResponse<?> create(
        @AuthenticationPrincipal Long userId,
        @PathVariable Long projectId,
        @Valid @RequestBody TopicCreateRequest body,
        HttpServletRequest request) {
        return ok(topicService.create(userId, projectId, body), request);
    }

    /**
     * Topic 成员可追加邀请项目成员和可用 Agent；默认 Topic用户仍与项目同步。
     */
    @PostMapping("/projects/{projectId}/topics/{topicId}/members")
    public ApiResponse<?> invite(
        @AuthenticationPrincipal Long userId,
        @PathVariable Long projectId,
        @PathVariable Long topicId,
        @Valid @RequestBody TopicInviteRequest body,
        HttpServletRequest request) {
        return ok(topicService.invite(userId, projectId, topicId, body), request);
    }

    /**
     * 查询指定Topic的基本信息，以及当前用户的未读和置顶状态。
     */
    @GetMapping("/projects/{projectId}/topics/{topicId}")
    public ApiResponse<?> get(
        @AuthenticationPrincipal Long userId,
        @PathVariable Long projectId,
        @PathVariable Long topicId,
        HttpServletRequest request) {
        return ok(topicService.get(userId, projectId, topicId), request);
    }

    /**
     * 修改Topic 名称和描述；仅Topic 创建者或项目管理员可操作，未提供的字段保持原值。
     */
    @PatchMapping("/projects/{projectId}/topics/{topicId}")
    public ApiResponse<?> update(
        @AuthenticationPrincipal Long userId,
        @PathVariable Long projectId,
        @PathVariable Long topicId,
        @Valid @RequestBody TopicUpdateRequest body,
        HttpServletRequest request) {
        return ok(topicService.update(userId, projectId, topicId, body), request);
    }

    /**
     * 查询该 Topic的用户成员和 Agent，供成员展示及选择提及对象使用。
     */
    @GetMapping("/projects/{projectId}/topics/{topicId}/members")
    public ApiResponse<?> members(
        @AuthenticationPrincipal Long userId,
        @PathVariable Long projectId,
        @PathVariable Long topicId,
        HttpServletRequest request) {
        return ok(topicService.members(userId, projectId, topicId), request);
    }

    /**
     * 将当前用户的已读位置推进到Topic 内最新消息序号。
     */
    @PostMapping("/projects/{projectId}/topics/{topicId}/read")
    public ApiResponse<?> markRead(
        @AuthenticationPrincipal Long userId,
        @PathVariable Long projectId,
        @PathVariable Long topicId,
        HttpServletRequest request) {
        return ok(topicService.markRead(userId, projectId, topicId), request);
    }

    /**
     * 设置或取消当前用户的Topic置顶偏好，不影响其他用户。
     */
    @PutMapping("/projects/{projectId}/topics/{topicId}/pin")
    public ApiResponse<?> setPinned(
        @AuthenticationPrincipal Long userId,
        @PathVariable Long projectId,
        @PathVariable Long topicId,
        @Valid @RequestBody TopicPinRequest body,
        HttpServletRequest request) {
        return ok(topicService.setPinned(userId, projectId, topicId, body.getPinned()), request);
    }

    private ApiResponse<?> ok(Object data, HttpServletRequest request) {
        return ApiResponse.ok(data, (String) request.getAttribute(RequestIdFilter.ATTRIBUTE));
    }
}
