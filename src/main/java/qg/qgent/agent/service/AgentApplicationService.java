package qg.qgent.agent.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import qg.qgent.agent.dto.AgentApplicationRequest;
import qg.qgent.agent.entity.AgentEntity;
import qg.qgent.agent.mapper.AgentMapper;
import qg.qgent.chat.mapper.MessageMapper;
import qg.qgent.common.web.ApiException;
import qg.qgent.project.mapper.ProjectMapper;
import qg.qgent.project.service.ProjectAccessService;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 自定义 Agent 申请与审批：任一项目成员提交，项目管理员按申请 ID 审批后生效。
 * <p>
 * 服务端核验项目管理员身份、申请状态与默认 Topic 中的确认消息。
 * 待审批申请也计入项目 Agent 数量上限，被拒绝的申请释放名额；申请与计数在同一项目行锁内完成。
 */
@Service
public class AgentApplicationService {
    private static final Pattern REVIEW_COMMAND = Pattern.compile(
        "(?:@" + Pattern.quote(AgentService.DEFAULT_AGENT_NAME)
            + "\\h+)?/agent-application\\h+(approve|reject)\\h+([1-9][0-9]*)");

    private final AgentMapper agents;
    private final ProjectAccessService access;
    private final ProjectMapper projects;
    private final MessageMapper messages;
    private final int maxAgentsPerProject;

    public AgentApplicationService(
        AgentMapper agents,
        ProjectAccessService access,
        ProjectMapper projects,
        MessageMapper messages,
        @Value("${app.agent.max-per-project:10}") int maxAgentsPerProject) {
        if (maxAgentsPerProject < 1) throw new IllegalArgumentException("max-per-project 必须大于 0");
        this.agents = agents;
        this.access = access;
        this.projects = projects;
        this.messages = messages;
        this.maxAgentsPerProject = maxAgentsPerProject;
    }

    /**
     * 提交自定义 Agent 申请，保存为待审批记录，此时还不能邀请加入 Topic或运行。
     */
    @Transactional
    public AgentEntity apply(Long actor, Long projectId, AgentApplicationRequest request) {
        // 需要是项目成员
        access.requireProjectMember(projectId, actor);
        // 获取参数
        String name = required(request.name(), 120, "Agent 申请需要 1～120 字符的名称");
        String systemPrompt =
            required(request.systemPrompt(), 20000, "Agent 申请需要不超过 20000 字符的系统提示词");
        String description = optional(request.description(), 2000, "Agent 申请的描述不能超过 2000 字符");
        String avatarUrl = optional(request.avatarUrl(), 2048, "Agent 申请的头像地址不能超过 2048 字符");
        // 项目行锁串行化同项目的申请；计数本身是加锁读，才看得到刚提交的申请。
        projects.selectByIdForUpdate(projectId);
        if (agents.countCountedByProject(projectId) >= maxAgentsPerProject) {
            throw new ApiException(
                HttpStatus.CONFLICT,
                "AGENT_LIMIT_REACHED",
                "项目内 Agent 已达上限 " + maxAgentsPerProject + "，请联系项目管理员清理申请");
        }
        // 添加记录
        AgentEntity application = new AgentEntity();
        application.setProjectId(projectId);
        application.setName(name);
        application.setDescription(description);
        application.setSystemPrompt(systemPrompt);
        application.setAvatarUrl(avatarUrl);
        application.setDefaultAgent(false);
        application.setStatus(AgentEntity.STATUS_PENDING);
        application.setProposedBy(actor);
        application.setCreatedAt(LocalDateTime.now(ZoneOffset.UTC));
        agents.insert(application);
        return application;
    }

    /**
     * 默认仅列出已启用的 Agent；管理员可同时查看已停用的 Agent。
     */
    public List<AgentEntity> listAgents(Long actor, Long projectId, boolean includeDisabled) {
        String role = access.requireProjectMember(projectId, actor);
        List<String> statuses = includeDisabled && "PROJECT_ADMIN".equals(role)
            ? List.of(AgentEntity.STATUS_ACTIVE, AgentEntity.STATUS_DISABLED)
            : List.of(AgentEntity.STATUS_ACTIVE);
        return agents.selectList(Wrappers.<AgentEntity>lambdaQuery()
            .eq(AgentEntity::getProjectId, projectId)
            .in(AgentEntity::getStatus, statuses)
            .orderByDesc(AgentEntity::getDefaultAgent)
            .orderByAsc(AgentEntity::getName));
    }

    /**
     * 项目待审批的申请：只有项目管理员需要处理队列，申请原文不外泄给其他成员。
     */
    public List<AgentEntity> pendingApplications(Long actor, Long projectId) {
        access.requireProjectAdmin(projectId, actor);
        return agents.selectPendingByProject(projectId);
    }

    /**
     * 管理员按申请 ID 审批通过；身份、所属项目与申请状态由服务端核验。
     */
    @Transactional
    public AgentEntity approve(Long actor, Long projectId, Long applicationId, Long triggerMessageId) {
        requireReview(actor, projectId, applicationId, triggerMessageId, "approve");
        if (agents.activate(applicationId, actor) == 0) {
            throw notPending();
        }
        return agents.selectById(applicationId);
    }

    /**
     * 管理员停用已启用的自定义 Agent；默认 Agent 是项目Topic的保底成员，不能停用。
     * 只改状态，Topic 成员、MCP 绑定和历史消息都保留。
     */
    @Transactional
    public AgentEntity disable(Long actor, Long projectId, Long agentId) {
        access.requireProjectAdmin(projectId, actor);
        AgentEntity agent = requireProjectAgent(projectId, agentId);
        if (Boolean.TRUE.equals(agent.getDefaultAgent())) {
            throw new ApiException(
                HttpStatus.CONFLICT, "DEFAULT_AGENT_REQUIRED", "默认 Agent 不能停用");
        }
        if (!AgentEntity.STATUS_ACTIVE.equals(agent.getStatus())) {
            throw statusConflict("只有已启用的 Agent 可以停用");
        }
        if (agents.disable(agentId) == 0) {
            throw statusConflict("Agent 状态已变化，请刷新后重试");
        }
        return agents.selectById(agentId);
    }

    /**
     * 管理员重新启用已停用的自定义 Agent；原有的Topic 成员与 MCP 绑定立即恢复可用。
     */
    @Transactional
    public AgentEntity enable(Long actor, Long projectId, Long agentId) {
        access.requireProjectAdmin(projectId, actor);
        AgentEntity agent = requireProjectAgent(projectId, agentId);
        if (!AgentEntity.STATUS_DISABLED.equals(agent.getStatus())) {
            throw statusConflict("只有已停用的 Agent 可以重新启用");
        }
        if (agents.enable(agentId) == 0) {
            throw statusConflict("Agent 状态已变化，请刷新后重试");
        }
        return agents.selectById(agentId);
    }

    /**
     * 管理员拒绝申请：被拒绝的申请不能激活，也不再占用数量上限。
     */
    @Transactional
    public AgentEntity reject(Long actor, Long projectId, Long applicationId, Long triggerMessageId) {
        requireReview(actor, projectId, applicationId, triggerMessageId, "reject");
        if (agents.reject(applicationId, actor) == 0) {
            throw notPending();
        }
        return agents.selectById(applicationId);
    }

    public static boolean isReviewCommand(String text) {
        return REVIEW_COMMAND.matcher(text.strip()).matches();
    }

    private void requireReview(
        Long actor, Long projectId, Long applicationId, Long triggerMessageId, String action) {
        projects.selectByIdForUpdate(projectId);
        access.requireProjectAdmin(projectId, actor);
        requirePendingApplication(projectId, applicationId);
        String text = triggerMessageId == null ? null
            : messages.selectDefaultTopicUserText(projectId, triggerMessageId, actor);
        if (text != null) {
            var command = REVIEW_COMMAND.matcher(text.strip());
            if (command.matches() && action.equals(command.group(1)) && applicationId.toString().equals(command.group(2))) {
                return;
            }
        }
        throw new ApiException(
            HttpStatus.FORBIDDEN, "AGENT_APPLICATION_CONFIRMATION_REQUIRED", "请在默认 Topic 确认这条 Agent 申请");
    }

    private void requirePendingApplication(Long projectId, Long applicationId) {
        AgentEntity application = agents.selectById(applicationId);
        if (application == null || !projectId.equals(application.getProjectId())) {
            throw applicationNotFound();
        }
        if (!AgentEntity.STATUS_PENDING.equals(application.getStatus())) {
            throw notPending();
        }
    }

    private AgentEntity requireProjectAgent(Long projectId, Long agentId) {
        AgentEntity agent = agents.selectById(agentId);
        if (agent == null || !projectId.equals(agent.getProjectId())) {
            throw new ApiException(
                HttpStatus.NOT_FOUND, "AGENT_NOT_FOUND", "Agent 不存在或不属于当前项目");
        }
        return agent;
    }

    private String required(String value, int maxLength, String message) {
        String text = trimmed(value);
        if (text == null || text.length() > maxLength) {
            throw new ApiException(
                HttpStatus.UNPROCESSABLE_ENTITY, "AGENT_APPLICATION_INVALID", message);
        }
        return text;
    }

    private String optional(String value, int maxLength, String message) {
        String text = trimmed(value);
        if (text != null && text.length() > maxLength) {
            throw new ApiException(
                HttpStatus.UNPROCESSABLE_ENTITY, "AGENT_APPLICATION_INVALID", message);
        }
        return text;
    }

    private String trimmed(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private ApiException applicationNotFound() {
        return new ApiException(
            HttpStatus.NOT_FOUND, "AGENT_APPLICATION_NOT_FOUND", "申请不存在或不属于当前项目");
    }

    private ApiException notPending() {
        return new ApiException(
            HttpStatus.CONFLICT, "AGENT_APPLICATION_NOT_PENDING", "该申请已处理，不能重复审批");
    }

    private ApiException statusConflict(String message) {
        return new ApiException(HttpStatus.CONFLICT, "AGENT_STATUS_CONFLICT", message);
    }
}
