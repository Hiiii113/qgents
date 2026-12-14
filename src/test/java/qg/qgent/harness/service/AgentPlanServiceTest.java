package qg.qgent.harness.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;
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
import qg.qgent.support.TestIds;

class AgentPlanServiceTest {
    private final AgentPlanMapper planMapper = mock(AgentPlanMapper.class);
    private final AgentMapper agentMapper = mock(AgentMapper.class);
    private final TopicService topics = mock(TopicService.class);
    private final DirectConversationMapper directConversations = mock(DirectConversationMapper.class);
    private final RealtimeHub realtime = mock(RealtimeHub.class);
    private final ObjectMapper json = new ObjectMapper();
    private final AgentPlanService service =
        new AgentPlanService(planMapper, agentMapper, topics, directConversations, realtime, json);

    private final Map<String, AgentPlanEntity> store = new ConcurrentHashMap<>();
    private final Map<Long, AgentEntity> agents = new ConcurrentHashMap<>();

    @BeforeEach
    void setUp() {
        doAnswer(invocation -> {
            Long projectId = invocation.getArgument(0);
            Long topicId = invocation.getArgument(1);
            Long agentId = invocation.getArgument(2);
            String stepsJson = invocation.getArgument(3);
            LocalDateTime updatedAt = invocation.getArgument(4);
            String key = topicId + ":" + agentId;
            store.compute(key, (ignored, existing) -> {
                AgentPlanEntity entity = existing == null ? new AgentPlanEntity() : existing;
                if (existing == null) {
                    entity.setId(TestIds.next());
                    entity.setProjectId(projectId);
                    entity.setTopicId(topicId);
                    entity.setAgentId(agentId);
                    entity.setRevision(1L);
                } else {
                    entity.setRevision(existing.getRevision() + 1);
                }
                entity.setStepsJson(stepsJson);
                entity.setUpdatedAt(updatedAt);
                return entity;
            });
            return null;
        }).when(planMapper).upsert(any(), any(), any(), any(), any());

        when(planMapper.selectByTopicAndAgent(any(), any()))
            .thenAnswer(inv -> store.get(inv.getArgument(0) + ":" + inv.getArgument(1)));

        when(planMapper.selectByProjectAndTopic(any(), any()))
            .thenAnswer(inv -> {
                Long projectId = inv.getArgument(0);
                Long topicId = inv.getArgument(1);
                return store.values().stream()
                    .filter(e -> projectId.equals(e.getProjectId()) && topicId.equals(e.getTopicId()))
                    .sorted(Comparator.comparing(AgentPlanEntity::getUpdatedAt).reversed())
                    .toList();
            });

        when(agentMapper.selectById(any())).thenAnswer(inv -> agents.get(inv.getArgument(0)));
        when(agentMapper.selectBatchIds(any())).thenAnswer(inv -> {
            Iterable<Long> ids = inv.getArgument(0);
            java.util.List<AgentEntity> found = new java.util.ArrayList<>();
            for (Long id : ids) {
                AgentEntity entity = agents.get(id);
                if (entity != null) found.add(entity);
            }
            return found;
        });
    }

    @Test
    void replacesPlanBroadcastsEventAndIsolatesAcrossAgentsAndConversations() {
        Long projectId = TestIds.next();
        Long topicId = TestIds.next();
        Long directId = TestIds.next();
        Long memberA = TestIds.next();
        Long agentA = registerAgent(projectId, "后端 Agent");
        Long agentB = registerAgent(projectId, "前端 Agent");
        TopicEntity topic = topicEntity(topicId, projectId, TopicEntity.KIND_TOPIC);
        TopicEntity direct = topicEntity(directId, projectId, TopicEntity.KIND_DIRECT);
        when(topics.requireTopicMember(projectId, topicId, memberA)).thenReturn(topic);
        when(topics.requireTopicMember(projectId, directId, memberA)).thenReturn(direct);
        when(topics.memberUserIds(topicId)).thenReturn(Set.of(memberA));
        when(topics.memberUserIds(directId)).thenReturn(Set.of(memberA));
        when(directConversations.countAgentPeer(directId, agentA)).thenReturn(1);

        AgentPlanResponse first = service.replacePlan(
            projectId,
            topicId,
            agentA,
            List.of(
                new PlanStep("设计表结构", PlanStepStatus.COMPLETED),
                new PlanStep("实现接口", PlanStepStatus.IN_PROGRESS),
                new PlanStep("补充测试", PlanStepStatus.PENDING)));
        service.replacePlan(
            projectId,
            topicId,
            agentB,
            List.of(new PlanStep("绘制右侧面板", PlanStepStatus.IN_PROGRESS)));
        service.replacePlan(
            projectId,
            directId,
            agentA,
            List.of(new PlanStep("私聊专项排查", PlanStepStatus.PENDING)));

        assertThat(first.revision()).isEqualTo(1L);
        assertThat(first.completedCount()).isEqualTo(1);
        assertThat(first.totalCount()).isEqualTo(3);
        assertThat(first.agentName()).isEqualTo("后端 Agent");

        // 同 Topic 两个 Agent 独立维护，同一 Agent 在私聊中隔离。
        assertThat(service.listPlans(memberA, projectId, topicId))
            .extracting(AgentPlanResponse::agentId)
            .containsExactlyInAnyOrder(agentA.toString(), agentB.toString());
        assertThat(service.getPlan(memberA, projectId, directId, agentA).steps())
            .containsExactly(new PlanStep("私聊专项排查", PlanStepStatus.PENDING));

        // 覆盖后无法回看旧版。
        AgentPlanResponse replaced = service.replacePlan(
            projectId,
            topicId,
            agentA,
            List.of(new PlanStep("全新清单", PlanStepStatus.COMPLETED)));
        assertThat(replaced.revision()).isEqualTo(2L);
        assertThat(service.getPlan(memberA, projectId, topicId, agentA).steps())
            .containsExactly(new PlanStep("全新清单", PlanStepStatus.COMPLETED));

        // 清空后列表不再包含该空计划，单查返回空清单与递增版本号。
        AgentPlanResponse cleared = service.replacePlan(projectId, topicId, agentA, List.of());
        assertThat(cleared.revision()).isEqualTo(3L);
        assertThat(cleared.steps()).isEmpty();
        assertThat(service.listPlans(memberA, projectId, topicId))
            .extracting(AgentPlanResponse::agentId)
            .containsExactly(agentB.toString());
        assertThat(service.getPlan(memberA, projectId, topicId, agentA).steps()).isEmpty();

        ArgumentCaptor<RealtimeFrame> sent = ArgumentCaptor.forClass(RealtimeFrame.class);
        verify(realtime, atLeastOnce()).broadcastToUsers(eq(Set.of(memberA)), sent.capture());
        List<RealtimeFrame> planFrames = sent.getAllValues().stream()
            .filter(f -> "agent-plan.updated".equals(f.type()))
            .toList();
        assertThat(planFrames).hasSize(5);
        assertThat(planFrames.getLast().resourceId()).isEqualTo(agentA.toString());
        assertThat(planFrames.getLast().payload())
            .containsEntry("revision", 3L)
            .containsEntry("totalCount", 0);
    }

    @Test
    void rejectsMultipleInProgressStepsOrBlankContentWithoutSaving() {
        Long projectId = TestIds.next(), topicId = TestIds.next(), agentId = registerAgent(projectId, "后端 Agent");

        assertThatThrownBy(() -> service.replacePlan(
            projectId,
            topicId,
            agentId,
            List.of(
                new PlanStep("步骤一", PlanStepStatus.IN_PROGRESS),
                new PlanStep("步骤二", PlanStepStatus.IN_PROGRESS))))
            .isInstanceOf(ApiException.class)
            .extracting("code")
            .isEqualTo("PLAN_MULTIPLE_IN_PROGRESS");

        assertThatThrownBy(() -> service.replacePlan(
            projectId,
            topicId,
            agentId,
            List.of(new PlanStep("   ", PlanStepStatus.PENDING))))
            .isInstanceOf(ApiException.class)
            .extracting("code")
            .isEqualTo("INVALID_PLAN");

        verify(planMapper, never()).upsert(any(), any(), any(), any(), any());
        verify(realtime, never()).broadcastToUsers(any(), any());
    }

    @Test
    void enforcesMemberVisibilityAndConversationAgentMembershipForReads() {
        Long projectId = TestIds.next();
        Long topicId = TestIds.next();
        Long directId = TestIds.next();
        Long member = TestIds.next();
        Long outsider = TestIds.next();
        Long peerAgent = registerAgent(projectId, "私聊 Agent");
        Long otherAgent = registerAgent(projectId, "其他 Agent");

        when(topics.requireTopicMember(projectId, topicId, member))
            .thenReturn(topicEntity(topicId, projectId, TopicEntity.KIND_TOPIC));
        when(topics.requireTopicMember(projectId, directId, member))
            .thenReturn(topicEntity(directId, projectId, TopicEntity.KIND_DIRECT));
        doThrow(new ApiException(HttpStatus.NOT_FOUND, "TOPIC_NOT_FOUND", "无权访问"))
            .when(topics).requireTopicMember(projectId, topicId, outsider);
        when(directConversations.countAgentPeer(directId, peerAgent)).thenReturn(1);
        when(directConversations.countAgentPeer(directId, otherAgent)).thenReturn(0);
        doThrow(new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "AGENT_NOT_IN_TOPIC", "未加入"))
            .when(topics).requireTopicAgent(topicId, otherAgent);

        // 未创建计划时返回空清单。
        AgentPlanResponse empty = service.getPlan(member, projectId, topicId, peerAgent);
        assertThat(empty.steps()).isEmpty();
        assertThat(empty.revision()).isZero();
        assertThat(empty.updatedAt()).isNull();

        // 非成员无法读取。
        assertThatThrownBy(() -> service.listPlans(outsider, projectId, topicId))
            .isInstanceOf(ApiException.class)
            .extracting("code").isEqualTo("TOPIC_NOT_FOUND");

        // 私聊仅允许读取对端 Agent 的计划。
        assertThat(service.getPlan(member, projectId, directId, peerAgent).steps()).isEmpty();
        assertThatThrownBy(() -> service.getPlan(member, projectId, directId, otherAgent))
            .isInstanceOf(ApiException.class)
            .extracting("code").isEqualTo("AGENT_NOT_IN_CONVERSATION");

        // Topic 内其他 Agent 查询只能查当前 Topic 成员。
        assertThatThrownBy(() -> service.readTopicAgentPlan(projectId, topicId, otherAgent))
            .isInstanceOf(ApiException.class)
            .extracting("code").isEqualTo("AGENT_NOT_IN_TOPIC");
    }

    @Test
    void replacePlanPropagatesFailureWhenBroadcastAudienceLookupFails() {
        Long projectId = TestIds.next();
        Long topicId = TestIds.next();
        Long agentId = registerAgent(projectId, "后端 Agent");
        when(topics.memberUserIds(topicId)).thenThrow(new IllegalStateException("topic lookup failed"));

        assertThatThrownBy(() -> service.replacePlan(
            projectId,
            topicId,
            agentId,
            List.of(new PlanStep("修复广播异常", PlanStepStatus.IN_PROGRESS))))
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("topic lookup failed");
    }

    private Long registerAgent(Long projectId, String name) {
        Long id = TestIds.next();
        AgentEntity entity = new AgentEntity();
        entity.setId(id);
        entity.setProjectId(projectId);
        entity.setName(name);
        entity.setStatus(AgentEntity.STATUS_ACTIVE);
        agents.put(id, entity);
        return id;
    }

    private static TopicEntity topicEntity(Long id, Long projectId, String kind) {
        TopicEntity entity = new TopicEntity();
        entity.setId(id);
        entity.setProjectId(projectId);
        entity.setKind(kind);
        return entity;
    }
}
