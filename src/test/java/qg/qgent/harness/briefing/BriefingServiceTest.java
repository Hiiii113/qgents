package qg.qgent.harness.briefing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import qg.qgent.agent.entity.AgentEntity;
import qg.qgent.chat.dto.ContextMessage;
import qg.qgent.chat.dto.TopicMemberResponse;
import qg.qgent.chat.entity.TopicEntity;
import qg.qgent.chat.service.ChatHistoryService;
import qg.qgent.chat.service.TopicService;
import qg.qgent.harness.briefing.BriefingService.Scope;
import qg.qgent.harness.briefing.BriefingService.TaskSource;
import qg.qgent.harness.briefing.BriefingService.UserBriefingRequest;
import qg.qgent.harness.dto.AgentPlanResponse;
import qg.qgent.harness.dto.PlanStep;
import qg.qgent.harness.dto.PlanStepStatus;
import qg.qgent.harness.service.AgentPlanService;
import qg.qgent.memory.dto.ProjectMemoryResponse;
import qg.qgent.memory.dto.TopicMemoryResponse;
import qg.qgent.memory.service.AgentMemoryService;
import qg.qgent.memory.service.ProjectMemoryService;
import qg.qgent.memory.service.TopicMemoryService;
import qg.qgent.skill.dto.ContextSkill;
import qg.qgent.skill.service.SkillService;
import qg.qgent.support.TestIds;
import qg.qgent.workspace.entity.WorkspaceEntity;
import qg.qgent.workspace.service.WorkspaceRepositoryService;
import qg.qgent.workspace.service.WorkspaceRepositoryService.RepositoryView;
import qg.qgent.workspace.service.WorkspaceService;

/** Tests concise English system prompts, skill catalog placement, and partitioned user briefing. */
class BriefingServiceTest {

    private static final Clock FIXED_CLOCK =
            Clock.fixed(Instant.parse("2026-12-14T15:30:00Z"), ZoneOffset.UTC);

    private final TopicService groups = mock(TopicService.class);
    private final ChatHistoryService history = mock(ChatHistoryService.class);
    private final SkillService skills = mock(SkillService.class);
    private final ProjectMemoryService projectMemories = mock(ProjectMemoryService.class);
    private final TopicMemoryService groupMemories = mock(TopicMemoryService.class);
    private final AgentMemoryService agentMemories = mock(AgentMemoryService.class);
    private final AgentPlanService plans = qg.qgent.support.TestPlans.empty();
    private final WorkspaceService workspaces = mock(WorkspaceService.class);
    private final WorkspaceRepositoryService repositories = mock(WorkspaceRepositoryService.class);
    private final BriefingService service =
            new BriefingService(
                    groups,
                    history,
                    skills,
                    projectMemories,
                    groupMemories,
                    agentMemories,
                    plans,
                    workspaces,
                    repositories,
                    FIXED_CLOCK);

    @Test
    void systemPromptUsesConciseEnglishTagsAndKeepsCustomAgentPromptUntranslated() {
        AgentEntity agent = new AgentEntity();
        agent.setName("评审助手");
        agent.setDescription("负责代码评审");
        agent.setSystemPrompt("你只评审 Pull Request");

        String rootPrompt = service.systemPrompt(agent, null, null, Scope.ROOT, false, false);
        String childPrompt = service.systemPrompt(agent, null, null, Scope.CHILD, false, false);

        assertThat(rootPrompt)
                .contains("<identity>", "</identity>", "<rules>", "<collaboration>", "<workspace>", "<memory>")
                .contains("评审助手", "负责代码评审", "你只评审 Pull Request")
                .contains("user's language", "minimal", "verify", "same turn")
                .contains("<@USER:ID>", "<@AGENT:ID>")
                .contains("conversation's workspace", "commit, push, or create a PR")
                .contains("keep their existing worktree HEAD", "remote default branch", "github_git")
                .contains("send_topic_message", "start with update_plan", "cross-repository",
                        "independent read-only checks", "start_subagent")
                .doesNotContain("send_direct_message", "github_request", "WORKSPACE_WRITE_LEASE_HELD");

        assertThat(childPrompt)
                .contains("<identity>", "<rules>", "<workspace>", "<memory>")
                .contains("temporary subagent", "评审助手")
                .doesNotContain(
                        "<collaboration>",
                        "负责代码评审",
                        "你只评审 Pull Request",
                        "update_plan",
                        "start_subagent",
                        "send_topic_message",
                        "send_direct_message");
    }

    @Test
    void systemPromptPrunesSectionsByDirectChatAndProjectAdminStatus() {
        AgentEntity agent = new AgentEntity();
        agent.setName("后端 Agent");

        String topicAdmin = service.systemPrompt(agent, null, null, Scope.ROOT, false, true);
        String topicMember = service.systemPrompt(agent, null, null, Scope.ROOT, false, false);
        String directAdmin = service.systemPrompt(agent, null, null, Scope.ROOT, true, true);
        String childInTopic = service.systemPrompt(agent, null, null, Scope.CHILD, false, true);

        assertThat(topicAdmin)
                .contains("<collaboration>", "project admin", "Topic memory")
                .contains("explicit approval from a project admin");
        assertThat(topicMember)
                .contains("<collaboration>", "Topic memory", "explicit approval from a project admin")
                .doesNotContain("current requester is a project admin");
        assertThat(directAdmin)
                .contains("direct chat", "send_direct_message", "Direct chats have no Topic memory")
                .doesNotContain("<collaboration>", "send_topic_message", "read_agent_plan");
        assertThat(childInTopic)
                .contains("Project memory is read-only for subagents", "Topic memory")
                .doesNotContain(
                        "<collaboration>",
                        "current requester is a project admin",
                        "explicit approval from a project admin");
    }

    @Test
    void systemPromptListsVisibleSkillsSortedByIdAndOmitsSkillsTagWhenEmpty() {
        Long actor = TestIds.next(), projectId = TestIds.next();
        AgentEntity agent = new AgentEntity();
        agent.setName("后端 Agent");
        when(skills.publishedCatalog(actor, projectId))
                .thenReturn(
                        List.of(
                                new ContextSkill(20L, "后发布的 Skill", "后发布规范"),
                                new ContextSkill(10L, "先发布的 Skill", "先发布规范")));

        String withSkills =
                service.systemPrompt(agent, actor, projectId, Scope.ROOT, false, false);

        assertThat(withSkills)
                .contains("<skills>", "</skills>", "activate_skill")
                .contains("10", "先发布的 Skill", "先发布规范")
                .contains("20", "后发布的 Skill", "后发布规范");
        assertThat(withSkills.indexOf("先发布的 Skill"))
                .isLessThan(withSkills.indexOf("后发布的 Skill"));

        when(skills.publishedCatalog(actor, projectId)).thenReturn(List.of());
        String withoutSkills =
                service.systemPrompt(agent, actor, projectId, Scope.ROOT, false, false);
        assertThat(withoutSkills).doesNotContain("<skills>").contains("/qgents/skills/", "save_skill");
        assertThat(service.systemPrompt(agent, actor, projectId, Scope.ROOT, true, false))
                .contains("/qgents/skills/", "save_skill");
        assertThat(service.systemPrompt(agent, actor, projectId, Scope.CHILD, false, false))
                .contains("/qgents/skills/", "save_skill");
    }

    @Test
    void rootUserMessagePartitionsAllEightSectionsInSpecOrderWithoutSkills() {
        Long actor = TestIds.next(),
                projectId = TestIds.next(),
                topicId = TestIds.next(),
                agentId = TestIds.next(),
                userId = TestIds.next(),
                frontendAgentId = TestIds.next(),
                triggerMessageId = TestIds.next();
        givenContext(actor, projectId, topicId, agentId);
        when(groups.members(actor, projectId, topicId))
                .thenReturn(
                        List.of(
                                new TopicMemberResponse(
                                        userId.toString(), "产品经理", null, null, "USER", null),
                                new TopicMemberResponse(
                                        agentId.toString(), "后端 Agent", null, null, "AGENT", "负责登录接口"),
                                new TopicMemberResponse(
                                        frontendAgentId.toString(), "前端 Agent", null, null, "AGENT", "负责登录页")));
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
        ContextMessage msg1 = new ContextMessage("101", null, 1L, "TEXT", "USER", "7", "先做邮箱登录", null, null, null, null);
        ContextMessage msg2 =
                new ContextMessage(
                        "102", null, 2L, "IMAGE", "USER", "8", "", "9", "photo.png", "image/png", 2048L);
        ContextMessage msg3 =
                new ContextMessage("103", null, 3L, "FILE", "AGENT", "9", "", "11", null, null, null);
        ContextMessage trigger = new ContextMessage(triggerMessageId.toString(), null, 4L, "TEXT", "USER", "7", "检查登录", null, null, null, null);
        when(history.recentMessages(actor, projectId, topicId, 30))
                .thenReturn(List.of(msg1, msg2, msg3, trigger));
        when(skills.publishedCatalog(actor, projectId))
                .thenReturn(List.of(new ContextSkill(5L, "登录", "登录规范")));

        String userMessage =
                service.userMessage(
                        new UserBriefingRequest(
                                actor,
                                projectId,
                                topicId,
                                agentId,
                                Scope.ROOT,
                                false,
                                triggerMessageId,
                                "deepseek-chat",
                                null,
                                TaskSource.topicMention(false, 7L, triggerMessageId, 4L),
                                "检查登录"));

        assertThat(userMessage)
                .contains("# 项目记忆", "# 分工", "登录改造", "# Topic 记忆")
                .contains("USER " + userId + ": 产品经理")
                .contains("AGENT " + agentId + ": 后端 Agent (Role: 负责登录接口)")
                .contains("1. [COMPLETED] 确认接口契约", "2. [IN_PROGRESS] 实现计划服务", "3. [PENDING] 补充测试")
                .contains("[1] USER 7: 先做邮箱登录")
                .contains("[2] USER 8: [image photo.png, attachment ID 9, image/png, 2048 bytes]")
                .contains("[3] AGENT 9: [file attachment ID 11]")
                .contains("Date: 2026-12-14", "Model: deepseek-chat")
                .contains(
                        "Source: Topic mention",
                        "Sender: USER 7",
                        "Message ID: " + triggerMessageId,
                        "Sequence: 4",
                        "检查登录")
                .doesNotContain("[4] USER 7: 检查登录", "登录规范", "attachmentId");

        assertSectionOrder(
                userMessage,
                "<project_memory>",
                "<agent_memory>",
                "<session>",
                "<topic_memory>",
                "<plan>",
                "<recent_messages>",
                "<environment>",
                "<current_task>");
    }

    @Test
    void directContextOmitsTopicMemoryAndNeverQueriesTopicMemoryService() {
        Long actor = TestIds.next(),
                projectId = TestIds.next(),
                conversationId = TestIds.next(),
                agentId = TestIds.next(),
                triggerMessageId = TestIds.next();
        givenContext(actor, projectId, conversationId, agentId);
        when(history.recentMessages(actor, projectId, conversationId, 30))
                .thenReturn(List.of(new ContextMessage(null, null, 1L, "TEXT", "USER", "7", "上一条私聊", null, null, null, null)));

        String userMessage =
                service.userMessage(
                        new UserBriefingRequest(
                                actor,
                                projectId,
                                conversationId,
                                agentId,
                                Scope.ROOT,
                                true,
                                triggerMessageId,
                                "deepseek-chat",
                                null,
                                TaskSource.directMessage(actor, triggerMessageId, 2L),
                                "私聊问题"));

        assertThat(userMessage)
                .contains("<session>", "Direct chat", "Conversation ID: " + conversationId)
                .contains("# 项目记忆", "# 分工", "上一条私聊", "Source: Direct message", "私聊问题")
                .doesNotContain("<topic_memory>", "# Topic 记忆", "登录改造");
        verify(groupMemories, never()).read(any(), any());
    }

    @Test
    void childContextKeepsMemoriesAndEnvironmentWithoutSessionPlanOrRecentMessages() {
        Long actor = TestIds.next(),
                projectId = TestIds.next(),
                topicId = TestIds.next(),
                agentId = TestIds.next();
        givenContext(actor, projectId, topicId, agentId);
        when(plans.currentPlan(projectId, topicId, agentId))
                .thenReturn(
                        new AgentPlanResponse(
                                projectId.toString(),
                                topicId.toString(),
                                agentId.toString(),
                                "后端 Agent",
                                null,
                                List.of(new PlanStep("主任务步骤", PlanStepStatus.IN_PROGRESS)),
                                0,
                                1,
                                1L,
                                "2026-12-13T12:00:00Z"));
        when(history.recentMessages(actor, projectId, topicId, 30))
                .thenReturn(List.of(new ContextMessage(null, null, 1L, "TEXT", "USER", "7", "父群历史消息", null, null, null, null)));

        String childMessage =
                service.userMessage(
                        new UserBriefingRequest(
                                actor,
                                projectId,
                                topicId,
                                agentId,
                                Scope.CHILD,
                                false,
                                null,
                                "deepseek-chat",
                                null,
                                TaskSource.subagent(agentId),
                                "独立分析接口"));

        assertThat(childMessage)
                .contains(
                        "<project_memory>",
                        "# 项目记忆",
                        "<agent_memory>",
                        "# 分工",
                        "<topic_memory>",
                        "# Topic 记忆",
                        "<environment>",
                        "Date: 2026-12-14",
                        "Model: deepseek-chat",
                        "<current_task>",
                        "Source: Subagent delegation",
                        "Delegated by: AGENT " + agentId,
                        "独立分析接口")
                .doesNotContain(
                        "<session>",
                        "<plan>",
                        "<recent_messages>",
                        "登录改造",
                        "主任务步骤",
                        "父群历史消息",
                        "Message ID:",
                        "Sequence:");
    }

    @Test
    void evalTaskWithNullTriggerMessageIdNeverFabricatesMessageIdOrSequence() {
        Long actor = TestIds.next(),
                projectId = TestIds.next(),
                topicId = TestIds.next(),
                agentId = TestIds.next();
        givenContext(actor, projectId, topicId, agentId);
        when(history.recentMessages(actor, projectId, topicId, 30)).thenReturn(List.of());

        String evalMessage =
                service.userMessage(
                        new UserBriefingRequest(
                                actor,
                                projectId,
                                topicId,
                                agentId,
                                Scope.ROOT,
                                false,
                                null,
                                "deepseek-chat",
                                null,
                                TaskSource.task(false, false, actor),
                                "修复校验逻辑"));

        assertThat(evalMessage)
                .contains("Source: Topic task", "Sender: USER " + actor, "修复校验逻辑")
                .doesNotContain("Message ID:", "Sequence:", "<plan>", "<recent_messages>");
    }

    @Test
    void omitsBlankMemorySectionsCleanly() {
        Long actor = TestIds.next(),
                projectId = TestIds.next(),
                topicId = TestIds.next(),
                agentId = TestIds.next();
        TopicEntity group = new TopicEntity();
        group.setId(topicId);
        group.setProjectId(projectId);
        group.setName("空白项目");
        when(groups.requireTopic(projectId, topicId, actor)).thenReturn(group);
        when(projectMemories.get(actor, projectId))
                .thenReturn(new ProjectMemoryResponse(projectId.toString(), "   ", LocalDateTime.now()));
        when(groupMemories.read(projectId, topicId))
                .thenReturn(new TopicMemoryResponse(projectId.toString(), topicId.toString(), "", null));
        when(agentMemories.view(projectId, agentId)).thenReturn("");
        when(history.recentMessages(actor, projectId, topicId, 30)).thenReturn(List.of());

        String message =
                service.userMessage(
                        new UserBriefingRequest(
                                actor,
                                projectId,
                                topicId,
                                agentId,
                                Scope.ROOT,
                                false,
                                null,
                                null,
                                null,
                                TaskSource.task(false, false, actor),
                                "简单问题"));

        assertThat(message)
                .contains("<session>", "<environment>", "Date: 2026-12-14", "<current_task>")
                .doesNotContain(
                        "<project_memory>",
                        "<agent_memory>",
                        "<topic_memory>",
                        "<plan>",
                        "<recent_messages>",
                        "Model:");
    }

    @Test
    void environmentSnapshotReportsUncreatedConversationWorkspaceWithoutCreatingIt() {
        Long actor = TestIds.next(),
                projectId = TestIds.next(),
                topicId = TestIds.next(),
                agentId = TestIds.next();
        givenContext(actor, projectId, topicId, agentId);
        when(history.recentMessages(actor, projectId, topicId, 30)).thenReturn(List.of());
        when(workspaces.findByTopic(projectId, topicId)).thenReturn(Optional.empty());

        String message =
                service.userMessage(
                        new UserBriefingRequest(
                                actor,
                                projectId,
                                topicId,
                                agentId,
                                Scope.ROOT,
                                false,
                                null,
                                "deepseek-chat",
                                null,
                                TaskSource.task(false, false, actor),
                                "什么是 HTTP 幂等性？"));

        assertThat(message)
                .contains(
                        "<environment>",
                        "OS: Linux (Docker sandbox)",
                        "Sandbox working directory: /workspace",
                        "Workspace: none (not created yet)",
                        "Prepared repositories: none");
        verify(workspaces, never()).ensureForTopic(any(), any());
        verify(workspaces, never()).create(any());
    }

    @Test
    void environmentSnapshotDistinguishesConversationAndSelectedMultiRepoWorkspaces() {
        Long actor = TestIds.next(),
                projectId = TestIds.next(),
                topicId = TestIds.next(),
                agentId = TestIds.next();
        givenContext(actor, projectId, topicId, agentId);
        when(history.recentMessages(actor, projectId, topicId, 30)).thenReturn(List.of());

        WorkspaceEntity conversationWs = workspace(11L, projectId, topicId);
        when(workspaces.findByTopic(projectId, topicId)).thenReturn(Optional.of(conversationWs));
        when(repositories.list(projectId, conversationWs))
                .thenReturn(
                        List.of(
                                new RepositoryView(
                                        "42",
                                        "owner/backend",
                                        "42",
                                        "qgents/ws-11-repo-42",
                                        "abcdef1234567890abcdef1234567890abcdef12",
                                        "READY",
                                        true,
                                        true),
                                new RepositoryView(
                                        "43",
                                        "owner/frontend",
                                        "43",
                                        null,
                                        "9876543210fedcba9876543210fedcba98765432",
                                        "READY",
                                        true,
                                        true),
                                new RepositoryView(
                                        "44",
                                        "owner/gone",
                                        "44",
                                        null,
                                        null,
                                        "MISSING",
                                        true,
                                        true)));

        String rootMessage =
                service.userMessage(
                        new UserBriefingRequest(
                                actor,
                                projectId,
                                topicId,
                                agentId,
                                Scope.ROOT,
                                false,
                                null,
                                "deepseek-chat",
                                null,
                                TaskSource.task(false, false, actor),
                                "检查两个仓库"));

        assertThat(rootMessage)
                .contains(
                        "OS: Linux (Docker sandbox)",
                        "Sandbox working directory: /workspace",
                        "Workspace: 11 (conversation)",
                        "repo=owner/backend, path=42, branch=qgents/ws-11-repo-42, head=abcdef1",
                        "repo=owner/frontend, path=43, branch=(detached), head=9876543")
                .doesNotContain("abcdef1234567890", "owner/gone");

        WorkspaceEntity selectedWs = workspace(21L, projectId, null);
        when(workspaces.find(projectId, 21L)).thenReturn(Optional.of(selectedWs));
        when(repositories.list(projectId, selectedWs)).thenReturn(List.of());

        String childMessage =
                service.userMessage(
                        new UserBriefingRequest(
                                actor,
                                projectId,
                                topicId,
                                agentId,
                                Scope.CHILD,
                                false,
                                null,
                                "deepseek-chat",
                                21L,
                                TaskSource.subagent(agentId),
                                "在隔离工作区继续"));

        assertThat(childMessage)
                .contains(
                        "Workspace: 21 (selected)",
                        "Prepared repositories: none")
                .doesNotContain("conversation, selected");
    }

    private WorkspaceEntity workspace(Long id, Long projectId, Long topicId) {
        WorkspaceEntity ws = new WorkspaceEntity();
        ws.setId(id);
        ws.setProjectId(projectId);
        ws.setTopicId(topicId);
        return ws;
    }

    private void assertSectionOrder(String text, String... markers) {
        int previous = -1;
        for (String marker : markers) {
            int index = text.indexOf(marker);
            assertThat(index).as("section %s should exist", marker).isGreaterThan(previous);
            previous = index;
        }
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
