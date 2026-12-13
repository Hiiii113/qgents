package qg.qgent.harness.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import qg.qgent.agent.entity.AgentEntity;
import qg.qgent.agent.mapper.AgentMapper;
import qg.qgent.chat.entity.TopicEntity;
import qg.qgent.chat.mapper.DirectConversationMapper;
import qg.qgent.chat.service.TopicService;
import qg.qgent.common.web.ApiException;
import qg.qgent.harness.dto.AgentPlanResponse;
import qg.qgent.harness.dto.PlanStep;
import qg.qgent.harness.dto.PlanStepStatus;
import qg.qgent.harness.entity.AgentPlanEntity;
import qg.qgent.harness.mapper.AgentPlanMapper;
import qg.qgent.realtime.service.RealtimeHub;
import qg.qgent.realtime.websocket.RealtimeFrame;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 会话内 Agent 计划管理：每个 (topicId, agentId) 唯一持久化当前有序清单，
 * 仅由所属 Agent 替换或清空，成员只读，变更实时推送且不产生聊天消息或未读通知。
 */
@Service
@RequiredArgsConstructor
public class AgentPlanService {
    private static final Logger log = LoggerFactory.getLogger(AgentPlanService.class);
    private static final TypeReference<List<PlanStep>> STEP_LIST = new TypeReference<>() {};

    private final AgentPlanMapper plans;
    private final AgentMapper agents;
    private final TopicService topics;
    private final DirectConversationMapper directConversations;
    private final RealtimeHub realtime;
    private final ObjectMapper json;

    /**
     * 完整替换指定 Agent 在指定会话的当前计划；空清单表示擦除。
     */
    @Transactional
    public AgentPlanResponse replacePlan(
        Long projectId, Long topicId, Long agentId, List<PlanStep> rawSteps) {
        List<PlanStep> normalized = validateSteps(rawSteps);
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        plans.upsert(projectId, topicId, agentId, writeSteps(normalized), now);
        AgentPlanEntity persisted = plans.selectByTopicAndAgent(topicId, agentId);
        long revision = persisted == null || persisted.getRevision() == null ? 1L : persisted.getRevision();
        LocalDateTime updatedAt = persisted == null || persisted.getUpdatedAt() == null ? now : persisted.getUpdatedAt();
        AgentEntity agent = agents.selectById(agentId);
        AgentPlanResponse response = toResponse(projectId, topicId, agentId, agent, normalized, revision, updatedAt);
        broadcast(response);
        return response;
    }

    /**
     * 内部读取指定 Agent 在当前会话的计划（供上下文注入与运行快照使用）；不存在时返回空清单。
     */
    public AgentPlanResponse currentPlan(Long projectId, Long topicId, Long agentId) {
        AgentPlanEntity row = plans.selectByTopicAndAgent(topicId, agentId);
        AgentEntity agent = agents.selectById(agentId);
        if (row == null) {
            return toResponse(projectId, topicId, agentId, agent, List.of(), 0L, null);
        }
        return toResponse(
            projectId,
            topicId,
            agentId,
            agent,
            readSteps(row.getStepsJson()),
            row.getRevision() == null ? 0L : row.getRevision(),
            row.getUpdatedAt());
    }

    /**
     * 成员只读：列出当前会话（Topic 或私聊）内所有非空 Agent 计划。
     */
    public List<AgentPlanResponse> listPlans(Long actor, Long projectId, Long topicId) {
        topics.requireTopicMember(projectId, topicId, actor);
        List<AgentPlanEntity> rows = plans.selectByProjectAndTopic(projectId, topicId);
        if (rows == null || rows.isEmpty()) {
            return List.of();
        }
        List<Long> agentIds = rows.stream().map(AgentPlanEntity::getAgentId).distinct().toList();
        Map<Long, AgentEntity> agentsById =
            agents.selectBatchIds(agentIds).stream()
                .collect(Collectors.toMap(AgentEntity::getId, Function.identity()));
        List<AgentPlanResponse> result = new ArrayList<>();
        for (AgentPlanEntity row : rows) {
            List<PlanStep> steps = readSteps(row.getStepsJson());
            if (steps.isEmpty()) {
                continue;
            }
            result.add(
                toResponse(
                    projectId,
                    topicId,
                    row.getAgentId(),
                    agentsById.get(row.getAgentId()),
                    steps,
                    row.getRevision() == null ? 0L : row.getRevision(),
                    row.getUpdatedAt()));
        }
        return result;
    }

    /**
     * 成员只读：读取会话内指定 Agent 的当前计划（无计划或已清空时返回空清单）。
     */
    public AgentPlanResponse getPlan(Long actor, Long projectId, Long topicId, Long agentId) {
        TopicEntity conversation = topics.requireTopicMember(projectId, topicId, actor);
        if (conversation.isDirect()) {
            if (directConversations.countAgentPeer(topicId, agentId) == 0) {
                throw new ApiException(
                    HttpStatus.NOT_FOUND, "AGENT_NOT_IN_CONVERSATION", "Agent 不属于当前私聊会话");
            }
        } else {
            topics.requireTopicAgent(topicId, agentId);
        }
        return currentPlan(projectId, topicId, agentId);
    }

    /**
     * Agent 工具按需读取当前 Topic 内另一名成员 Agent 的计划（遵守 ADR-0003，不跨会话）。
     */
    public AgentPlanResponse readTopicAgentPlan(Long projectId, Long topicId, Long targetAgentId) {
        topics.requireTopicAgent(topicId, targetAgentId);
        return currentPlan(projectId, topicId, targetAgentId);
    }

    private List<PlanStep> validateSteps(List<PlanStep> rawSteps) {
        if (rawSteps == null) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "INVALID_PLAN", "计划步骤列表不能为空");
        }
        List<PlanStep> normalized = new ArrayList<>(rawSteps.size());
        int inProgressCount = 0;
        for (PlanStep step : rawSteps) {
            if (step == null || step.content() == null || step.content().isBlank() || step.status() == null) {
                throw new ApiException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "INVALID_PLAN", "每条计划步骤都必须包含非空内容与有效状态");
            }
            if (step.status() == PlanStepStatus.IN_PROGRESS) {
                inProgressCount++;
                if (inProgressCount > 1) {
                    throw new ApiException(
                        HttpStatus.UNPROCESSABLE_ENTITY,
                        "PLAN_MULTIPLE_IN_PROGRESS",
                        "计划中最多只能有一步处于执行中");
                }
            }
            normalized.add(new PlanStep(step.content().trim(), step.status()));
        }
        return List.copyOf(normalized);
    }

    private AgentPlanResponse toResponse(
        Long projectId,
        Long topicId,
        Long agentId,
        AgentEntity agent,
        List<PlanStep> steps,
        long revision,
        LocalDateTime updatedAt) {
        int completed = (int) steps.stream().filter(s -> s.status() == PlanStepStatus.COMPLETED).count();
        String agentName = agent != null && agent.getName() != null && !agent.getName().isBlank()
            ? agent.getName()
            : "Agent " + agentId;
        String avatarUrl = agent == null ? null : agent.getAvatarUrl();
        return new AgentPlanResponse(
            projectId.toString(),
            topicId.toString(),
            agentId.toString(),
            agentName,
            avatarUrl,
            steps,
            completed,
            steps.size(),
            revision,
            updatedAt == null ? null : updatedAt.toInstant(ZoneOffset.UTC).toString());
    }

    private void broadcast(AgentPlanResponse response) {
        Set<Long> audience;
        try {
            Set<Long> memberIds = topics.memberUserIds(Long.valueOf(response.topicId()));
            audience = memberIds == null ? Set.of() : Set.copyOf(memberIds);
        } catch (RuntimeException failure) {
            log.warn("agent plan fan-out members unavailable, topicId={}: {}", response.topicId(), failure.getMessage());
            return;
        }
        if (audience.isEmpty()) {
            return;
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("projectId", response.projectId());
        payload.put("topicId", response.topicId());
        payload.put("agentId", response.agentId());
        payload.put("agentName", response.agentName());
        payload.put("agentAvatarUrl", response.agentAvatarUrl());
        payload.put(
            "steps",
            response.steps().stream()
                .map(s -> Map.of("content", s.content(), "status", s.status().name()))
                .toList());
        payload.put("completedCount", response.completedCount());
        payload.put("totalCount", response.totalCount());
        payload.put("revision", response.revision());
        payload.put("updatedAt", response.updatedAt());
        realtime.broadcastToUsers(
            audience,
            RealtimeFrame.of(
                "agent-plan.updated",
                "project",
                response.projectId(),
                response.topicId(),
                null,
                null,
                response.agentId(),
                payload));
    }

    private String writeSteps(List<PlanStep> steps) {
        try {
            return json.writeValueAsString(steps);
        } catch (Exception e) {
            throw new IllegalStateException("计划步骤序列化失败", e);
        }
    }

    private List<PlanStep> readSteps(String stepsJson) {
        if (stepsJson == null || stepsJson.isBlank()) {
            return List.of();
        }
        try {
            List<PlanStep> parsed = json.readValue(stepsJson, STEP_LIST);
            return parsed == null ? List.of() : List.copyOf(parsed);
        } catch (Exception e) {
            throw new IllegalStateException("计划步骤解析失败", e);
        }
    }
}
