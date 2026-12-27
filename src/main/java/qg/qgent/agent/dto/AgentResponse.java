package qg.qgent.agent.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import qg.qgent.agent.entity.AgentEntity;

/**
 * 项目内 Agent 视图：列表默认返回已启用的 Agent，管理员可包含已停用的 Agent，提交申请返回新建的待审批申请。
 */
public record AgentResponse(
    // Agent ID。
    @Schema(description = "Agent ID")
    String id,

    @Schema(description = "Agent 名称")
    String name,

    @Schema(description = "Agent 职责描述")
    String description,

    @Schema(description = "Agent 头像 URL，可为空")
    String avatarUrl,

    @Schema(description = "是否项目默认 Agent")
    boolean defaultAgent,

    @Schema(description = "状态枚举：PENDING（刚提交的申请）/ACTIVE（已启用，可邀请加入 Topic、发起私聊和运行）/DISABLED（已停用，保留历史与绑定但不能使用）；列表默认返回 ACTIVE，管理员可包含 DISABLED")
    String status) {

    public static AgentResponse of(AgentEntity agent) {
        return new AgentResponse(
            agent.getId().toString(),
            agent.getName(),
            agent.getDescription(),
            agent.getAvatarUrl(),
            Boolean.TRUE.equals(agent.getDefaultAgent()),
            agent.getStatus());
    }
}
