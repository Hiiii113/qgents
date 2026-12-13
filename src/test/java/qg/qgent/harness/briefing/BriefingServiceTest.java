package qg.qgent.harness.briefing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

import java.time.LocalDateTime;
import java.util.List;
import org.junit.jupiter.api.Test;
import qg.qgent.agent.entity.AgentEntity;
import qg.qgent.chat.dto.ContextMessage;
import qg.qgent.chat.entity.TopicEntity;
import qg.qgent.chat.service.ChatHistoryService;
import qg.qgent.chat.service.TopicService;
import qg.qgent.harness.briefing.BriefingService.Scope;
import qg.qgent.harness.dto.AgentPlanResponse;
import qg.qgent.harness.dto.PlanStep;
import qg.qgent.harness.dto.PlanStepStatus;
import qg.qgent.harness.service.AgentPlanService;
import qg.qgent.memory.dto.TopicMemoryResponse;
import qg.qgent.memory.dto.ProjectMemoryResponse;
import qg.qgent.memory.service.AgentMemoryService;
import qg.qgent.memory.service.TopicMemoryService;
import qg.qgent.memory.service.ProjectMemoryService;
import qg.qgent.skill.dto.ContextSkill;
import qg.qgent.skill.service.SkillService;
import qg.qgent.support.TestIds;

/** 主运行与子 Agent 看到同一套标签正文，区别只在群信息与近期消息。 */
class BriefingServiceTest {

    private final TopicService groups = mock(TopicService.class);
    private final ChatHistoryService history = mock(ChatHistoryService.class);
    private final SkillService skills = mock(SkillService.class);
    private final ProjectMemoryService projectMemories = mock(ProjectMemoryService.class);
    private final TopicMemoryService groupMemories = mock(TopicMemoryService.class);
    private final AgentMemoryService agentMemories = mock(AgentMemoryService.class);
    private final AgentPlanService plans = qg.qgent.support.TestPlans.empty();
    private final BriefingService service =
            new BriefingService(
                    groups, history, skills, projectMemories, groupMemories, agentMemories, plans);

    @Test
    void rootBriefingRendersTopicMessagesMemoriesAndSkillCatalogAsLabelledText() {
        Long actor = TestIds.next(),
                projectId = TestIds.next(),
                topicId = TestIds.next(),
                agentId = TestIds.next(),
                skillId = TestIds.next();
        givenContext(actor, projectId, topicId, agentId);
        when(history.recentMessages(actor, projectId, topicId, 30))
                .thenReturn(
                        List.of(
                                new ContextMessage(1L, "TEXT", "USER", "7", "先做邮箱登录"),
                                new ContextMessage(
                                        2L,
                                        "IMAGE",
                                        "USER",
                                        "8",
                                        "",
                                        "9",
                                        "photo.png",
                                        "image/png",
                                        2048L),
                                new ContextMessage(
                                        3L, "FILE", "AGENT", "9", "", "11", null, null, null)));
        when(skills.publishedCatalog(actor, projectId))
                .thenReturn(List.of(new ContextSkill(skillId, "登录", "登录规范")));

        String briefing = service.context(actor, projectId, topicId, agentId, Scope.ROOT);

        assertThat(briefing)
                .isEqualTo(
                        """
                        当前项目记忆（memory.md 全文）：
                        # 项目记忆
                        当前 Agent 私有记忆：
                        # 分工
                        当前项目可激活的 Skill 目录（包含 ID、名称和用途描述；需要时调用 activate_skill 读取正文）：
                        - 登录（ID %d）：登录规范
                        当前 Topic：登录改造（Topic ID %d）
                        当前Topic 记忆（由后台从Topic 消息提炼，是快照）：
                        # Topic 记忆
                        近期Topic 消息：
                        [1] USER 7：先做邮箱登录
                        [2] USER 8：[图片 photo.png，附件 ID 9，类型 image/png，2048 字节]
                        [3] AGENT 9：[文件 附件 ID 11]
                        """
                                .formatted(skillId, topicId));
    }

    @Test
    void childBriefingKeepsMemoriesAndSkillsWithoutTopicNameOrRecentMessages() {
        Long actor = TestIds.next(),
                projectId = TestIds.next(),
                topicId = TestIds.next(),
                agentId = TestIds.next(),
                skillId = TestIds.next();
        givenContext(actor, projectId, topicId, agentId);
        when(skills.publishedCatalog(actor, projectId))
                .thenReturn(List.of(new ContextSkill(skillId, "登录", "登录规范")));

        String briefing = service.context(actor, projectId, topicId, agentId, Scope.CHILD);

        assertThat(briefing)
                .doesNotContain("登录改造", "近期Topic 消息", "附件 ID")
                .contains("# 项目记忆", "# Topic 记忆", "# 分工", "- 登录（ID " + skillId + "）：登录规范");
    }

    @Test
    void rootBriefingIncludesTopicMembersAndAgentResponsibilities() {
        Long actor = TestIds.next(),
                projectId = TestIds.next(),
                topicId = TestIds.next(),
                agentId = TestIds.next(),
                userId = TestIds.next(),
                frontendAgentId = TestIds.next();
        givenContext(actor, projectId, topicId, agentId);
        when(groups.members(actor, projectId, topicId))
                .thenReturn(
                        List.of(
                                new qg.qgent.chat.dto.TopicMemberResponse(
                                        userId.toString(), "产品经理", null, null, "USER", null),
                                new qg.qgent.chat.dto.TopicMemberResponse(
                                        agentId.toString(), "后端 Agent", null, null, "AGENT", "负责登录接口与数据库"),
                                new qg.qgent.chat.dto.TopicMemberResponse(
                                        frontendAgentId.toString(), "前端 Agent", null, null, "AGENT", "负责登录页面与联调")));

        String rootBriefing = service.context(actor, projectId, topicId, agentId, Scope.ROOT);
        String childBriefing = service.context(actor, projectId, topicId, agentId, Scope.CHILD);

        assertThat(rootBriefing)
                .contains("当前 Topic 成员：")
                .contains("USER " + userId + "：产品经理")
                .contains("AGENT " + agentId + "：后端 Agent（职责：负责登录接口与数据库）")
                .contains("AGENT " + frontendAgentId + "：前端 Agent（职责：负责登录页面与联调）");
        assertThat(childBriefing).doesNotContain("当前 Topic 成员：");
    }

    @Test
    void systemPromptCarriesTheAgentsOwnIdentityOnlyInTheRootScope() {
        AgentEntity agent = new AgentEntity();
        agent.setName("评审助手");
        agent.setDescription("负责代码评审");
        agent.setSystemPrompt("你只评审 Pull Request");

        assertThat(service.systemPrompt(agent, Scope.ROOT))
                .startsWith("你是 评审助手，项目Topic中的助手。你的职责：负责代码评审")
                .contains("你只评审 Pull Request")
                .contains("当回复不含工具调用且没有待处理的子 Agent 时，本轮 loop 结束");
        assertThat(service.systemPrompt(agent, Scope.CHILD))
                .startsWith("你是 评审助手 委派的一名临时子 Agent。")
                .doesNotContain("负责代码评审", "你只评审 Pull Request");
    }

    @Test
    void systemPromptKeepsToolLoopRuleWithoutObsoleteMidRoundCommentaryGuidance() {
        AgentEntity agent = new AgentEntity();
        agent.setName("评审助手");

        for (Scope scope : Scope.values()) {
            for (boolean direct : List.of(false, true)) {
                assertThat(service.systemPrompt(agent, scope, direct))
                        .as("scope=%s, direct=%s", scope, direct)
                        .contains("当回复不含工具调用且没有待处理的子 Agent 时，本轮 loop 结束")
                        .doesNotContain(
                                "同一轮回复可以同时包含明文进度汇报和工具调用",
                                "可以先输出 1~2 句简短明文进度汇报");
            }
        }
    }

    @Test
    void directContextRendersTheConversationWithoutTopicMemory() {
        Long actor = TestIds.next(),
                projectId = TestIds.next(),
                conversationId = TestIds.next(),
                agentId = TestIds.next(),
                skillId = TestIds.next();
        givenContext(actor, projectId, conversationId, agentId);
        when(skills.publishedCatalog(actor, projectId))
                .thenReturn(List.of(new ContextSkill(skillId, "登录", "登录规范")));

        String briefing =
                service.context(actor, projectId, conversationId, agentId, Scope.ROOT, true);

        assertThat(briefing)
                .contains("当前私聊", "# 项目记忆", "# 分工", "近期私聊消息")
                .doesNotContain("当前 Topic", "当前Topic 记忆", "# Topic 记忆");
        verify(groupMemories, never()).read(any(), any());
    }

    @Test
    void directSystemPromptTellsTheAgentPrivateChatContentOnlyGoesToItsOwnMemoryOnRequest() {
        AgentEntity agent = new AgentEntity();
        agent.setName("评审助手");

        String prompt = service.systemPrompt(agent, Scope.ROOT, true);

        assertThat(prompt)
                .startsWith("你是 评审助手，项目里的助手。")
                .contains("这是一对一私聊", "用户明确要求时才写入你的私有记忆", "不要在这里更新项目记忆或Topic 记忆");
        assertThat(service.systemPrompt(agent, Scope.ROOT))
                .startsWith("你是 评审助手，项目Topic中的助手。")
                .doesNotContain("这是一对一私聊");
    }

    @Test
    void stableBackgroundStaysAheadOfDynamicSessionContent() {
        Long actor = TestIds.next(),
                projectId = TestIds.next(),
                topicId = TestIds.next(),
                agentId = TestIds.next(),
                skillId = TestIds.next();
        givenContext(actor, projectId, topicId, agentId);
        when(skills.publishedCatalog(actor, projectId))
                .thenReturn(List.of(new ContextSkill(skillId, "登录", "登录规范")));
        when(history.recentMessages(actor, projectId, topicId, 30))
                .thenReturn(List.of(new ContextMessage(1L, "TEXT", "USER", "7", "先做邮箱登录")));

        String briefing = service.context(actor, projectId, topicId, agentId, Scope.ROOT);

        assertThat(briefing.indexOf("当前项目记忆"))
                .isLessThan(briefing.indexOf("当前 Agent 私有记忆"));
        assertThat(briefing.indexOf("当前 Agent 私有记忆"))
                .isLessThan(briefing.indexOf("当前项目可激活的 Skill 目录"));
        assertThat(briefing.indexOf("当前项目可激活的 Skill 目录"))
                .isLessThan(briefing.indexOf("当前 Topic："));
        assertThat(briefing.indexOf("当前 Topic：")).isLessThan(briefing.indexOf("当前Topic 记忆"));
        assertThat(briefing.indexOf("当前Topic 记忆")).isLessThan(briefing.indexOf("近期Topic 消息"));
    }

    @Test
    void skillCatalogRendersInIdOrderEvenWhenTheSourceOrderChanges() {
        Long actor = TestIds.next(),
                projectId = TestIds.next(),
                topicId = TestIds.next(),
                agentId = TestIds.next();
        givenContext(actor, projectId, topicId, agentId);
        Long earlierId = 10L, laterId = 20L;
        when(skills.publishedCatalog(actor, projectId))
                .thenReturn(
                        List.of(
                                new ContextSkill(laterId, "后发布的 Skill", "后"),
                                new ContextSkill(earlierId, "先发布的 Skill", "先")));

        String briefing = service.context(actor, projectId, topicId, agentId, Scope.ROOT);

        assertThat(briefing.indexOf("先发布的 Skill"))
                .isLessThan(briefing.indexOf("后发布的 Skill"));
    }

    @Test
    void recentMessagesSkipTheTriggerMessageThatCarriesTheSameInstruction() {
        Long actor = TestIds.next(),
                projectId = TestIds.next(),
                topicId = TestIds.next(),
                agentId = TestIds.next(),
                triggerMessageId = TestIds.next();
        givenContext(actor, projectId, topicId, agentId);
        ContextMessage earlier = new ContextMessage(1L, "TEXT", "USER", "8", "先看历史");
        earlier.setId(Long.toString(TestIds.next()));
        ContextMessage trigger = new ContextMessage(2L, "TEXT", "USER", "7", "检查登录");
        trigger.setId(triggerMessageId.toString());
        when(skills.publishedCatalog(actor, projectId)).thenReturn(List.of());
        when(history.recentMessages(actor, projectId, topicId, 30))
                .thenReturn(List.of(earlier, trigger));

        String briefing =
                service.context(
                        actor,
                        projectId,
                        topicId,
                        agentId,
                        Scope.ROOT,
                        false,
                        triggerMessageId);

        assertThat(briefing).contains("先看历史").doesNotContain("检查登录");
    }

    @Test
    void systemPromptOnlyInjectsRulesForMountedCapabilities() {
        AgentEntity agent = new AgentEntity();
        agent.setName("评审助手");

        assertThat(service.systemPrompt(agent, Scope.ROOT, false, true))
                .contains(
                        "list_pending_agent_applications",
                        "approve_agent_application",
                        "项目记忆更新前");
        assertThat(service.systemPrompt(agent, Scope.ROOT, false, false))
                .doesNotContain("list_pending_agent_applications", "approve_agent_application")
                .contains("submit_agent_application", "项目记忆更新前");
        assertThat(service.systemPrompt(agent, Scope.CHILD))
                .doesNotContain(
                        "list_pending_agent_applications",
                        "submit_agent_application",
                        "项目记忆更新前")
                .contains("edit_memory(scope=topic)", "search_chat_history");
        assertThat(service.systemPrompt(agent, Scope.ROOT, true, true))
                .doesNotContain("项目记忆更新前", "当前Topic 记忆由后台")
                .contains("这是一对一私聊", "这里没有Topic 记忆");
    }

    @Test
    void systemPromptEncouragesIndependentCallsInTheSameRound() {
        AgentEntity agent = new AgentEntity();
        agent.setName("评审助手");

        assertThat(service.systemPrompt(agent, Scope.ROOT))
                .contains("同一轮可以提交多个互不依赖的调用", "服务端按顺序执行写操作")
                .doesNotContain("存在依赖的操作按顺序分轮执行");
    }

    @Test
    void rootContextIncludesCurrentPlanWhenPresentWhileChildDoesNot() {
        Long actor = TestIds.next(),
                projectId = TestIds.next(),
                topicId = TestIds.next(),
                agentId = TestIds.next();
        givenContext(actor, projectId, topicId, agentId);
        when(skills.publishedCatalog(actor, projectId)).thenReturn(List.of());
        when(history.recentMessages(actor, projectId, topicId, 30)).thenReturn(List.of());
        when(plans.currentPlan(projectId, topicId, agentId))
                .thenReturn(
                        new AgentPlanResponse(
                                projectId.toString(),
                                topicId.toString(),
                                agentId.toString(),
                                "后端 Agent",
                                null,
                                List.of(
                                        new PlanStep("确认接口契约", PlanStepStatus.COMPLETED),
                                        new PlanStep("实现计划服务", PlanStepStatus.IN_PROGRESS),
                                        new PlanStep("补充测试", PlanStepStatus.PENDING)),
                                1,
                                3,
                                2L,
                                "2026-12-13T12:00:00Z"));

        String rootBriefing = service.context(actor, projectId, topicId, agentId, Scope.ROOT);
        String childBriefing = service.context(actor, projectId, topicId, agentId, Scope.CHILD);

        assertThat(rootBriefing)
                .contains(
                        "当前计划（你在本会话维护的工作清单，按进展用 update_plan 更新或清空）：",
                        "1. [已完成] 确认接口契约",
                        "2. [执行中] 实现计划服务",
                        "3. [待执行] 补充测试");
        assertThat(rootBriefing.indexOf("当前Topic 记忆"))
                .isLessThan(rootBriefing.indexOf("当前计划"));
        assertThat(rootBriefing.indexOf("当前计划"))
                .isLessThan(rootBriefing.indexOf("近期Topic 消息"));
        assertThat(childBriefing).doesNotContain("当前计划");
    }

    @Test
    void systemPromptGuidesSmallAndLargeTasksWithOverviewAndPlanRules() {
        AgentEntity agent = new AgentEntity();
        agent.setName("后端 Agent");

        String topicPrompt = service.systemPrompt(agent, Scope.ROOT, false, false);
        String directPrompt = service.systemPrompt(agent, Scope.ROOT, true, false);
        String childPrompt = service.systemPrompt(agent, Scope.CHILD, false, false);

        assertThat(topicPrompt)
                .contains("简单问答和小任务直接处理", "send_topic_message", "默认不传 mentions", "update_plan", "read_agent_plan")
                .doesNotContain("send_direct_message");
        assertThat(directPrompt)
                .contains("简单问答和小任务直接处理", "send_direct_message", "update_plan")
                .doesNotContain("send_topic_message", "read_agent_plan");
        assertThat(childPrompt)
                .doesNotContain("update_plan", "send_topic_message", "send_direct_message");
    }

    private void givenContext(Long actor, Long projectId, Long topicId, Long agentId) {
        TopicEntity group = new TopicEntity();
        group.setId(topicId);
        group.setProjectId(projectId);
        group.setName("登录改造");
        when(groups.requireTopic(projectId, topicId, actor)).thenReturn(group);
        when(projectMemories.get(actor, projectId))
                .thenReturn(
                        new ProjectMemoryResponse(
                                projectId.toString(), "# 项目记忆", LocalDateTime.now()));
        when(groupMemories.read(projectId, topicId))
                .thenReturn(
                        new TopicMemoryResponse(
                                projectId.toString(), topicId.toString(), "# Topic 记忆", null));
        when(agentMemories.view(projectId, agentId)).thenReturn("# 分工");
    }
}
