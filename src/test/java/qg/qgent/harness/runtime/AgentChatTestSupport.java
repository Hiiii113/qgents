package qg.qgent.harness.runtime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.modelcontextprotocol.spec.McpSchema;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import qg.qgent.agent.entity.AgentEntity;
import qg.qgent.agent.service.AgentApplicationService;
import qg.qgent.agent.service.AgentService;
import qg.qgent.attachment.service.AttachmentService;
import qg.qgent.chat.dto.ContextMessage;
import qg.qgent.chat.dto.MessageSendRequest;
import qg.qgent.chat.entity.TopicEntity;
import qg.qgent.chat.event.DirectMessageSentEvent;
import qg.qgent.chat.event.MessageSentEvent;
import qg.qgent.chat.service.ChatHistoryService;
import qg.qgent.chat.service.TopicService;
import qg.qgent.chat.service.MessageService;
import qg.qgent.common.web.ApiException;
import qg.qgent.github.service.GitHubRepositoryService;
import qg.qgent.github.tool.GitHubCapability;
import qg.qgent.harness.metrics.HarnessMetrics;
import qg.qgent.harness.briefing.BriefingService;
import qg.qgent.harness.entity.AgentRunEntity;
import qg.qgent.harness.entity.FailureCode;
import qg.qgent.harness.entity.RunStatus;
import qg.qgent.harness.model.ModelClient;
import qg.qgent.harness.model.ModelFailureException;
import qg.qgent.harness.model.ModelMessage;
import qg.qgent.harness.service.AgentRunService;
import qg.qgent.mcp.entity.McpServer;
import qg.qgent.mcp.entity.McpServer.AuthMode;
import qg.qgent.mcp.service.McpOperations;
import qg.qgent.mcp.service.McpOperations.Catalog;
import qg.qgent.mcp.service.McpOperations.CredentialVersion;
import qg.qgent.mcp.service.McpOperations.RunActor;
import qg.qgent.mcp.tool.McpToolCallbacks;
import qg.qgent.memory.dto.TopicMemoryResponse;
import qg.qgent.memory.dto.ProjectMemoryResponse;
import qg.qgent.memory.service.AgentMemoryService;
import qg.qgent.memory.service.TopicMemoryService;
import qg.qgent.memory.service.ProjectMemoryService;
import qg.qgent.project.mapper.ProjectMapper;
import qg.qgent.project.service.ProjectAccessService;
import qg.qgent.sandbox.dto.SandboxExecutionContext;
import qg.qgent.sandbox.service.SandboxCommands;
import qg.qgent.sandbox.service.SandboxFiles;
import qg.qgent.sandbox.service.SandboxSessionManager;
import qg.qgent.skill.dto.ContextSkill;
import qg.qgent.skill.entity.SkillEntity;
import qg.qgent.skill.service.SkillService;
import qg.qgent.support.TestIds;
import qg.qgent.workspace.entity.WorkspaceEntity;
import qg.qgent.workspace.service.WorkspaceRepositoryService;
import qg.qgent.workspace.service.WorkspaceService;


abstract class AgentChatTestSupport {
    protected final ExecutorService childExecutor = Executors.newFixedThreadPool(2);

    protected final ExecutorService rootExecutor = Executors.newSingleThreadExecutor();

    @AfterEach
    void stopExecutors() {
        childExecutor.shutdownNow();
        rootExecutor.shutdownNow();
    }

    protected Fixture fixture(
            ModelClient model,
            Long actor,
            Long project,
            Long group,
            Long message,
            ExecutorService childExecutor) {
        return fixture(model, actor, project, group, message, childExecutor, 4);
    }

    protected Fixture fixture(
            ModelClient model,
            Long actor,
            Long project,
            Long group,
            Long message,
            ExecutorService childExecutor,
            int maxSubagents) {
        return fixture(
                model,
                actor,
                project,
                group,
                message,
                childExecutor,
                maxSubagents,
                mock(McpToolCallbacks.class));
    }

    protected Fixture fixture(
            ModelClient model,
            Long actor,
            Long project,
            Long group,
            Long message,
            ExecutorService childExecutor,
            int maxSubagents,
            McpToolCallbacks mcpCallbacks) {
        return fixture(model, actor, project, group, message, childExecutor, maxSubagents, mcpCallbacks, null);
    }

    protected Fixture fixture(
            ModelClient model,
            Long actor,
            Long project,
            Long group,
            Long message,
            ExecutorService childExecutor,
            int maxSubagents,
            McpToolCallbacks mcpCallbacks,
            AgentRunService persistentRuns) {
        AgentLoop loop = new AgentLoop(model, HarnessMetrics.noop(), 12, 4, Duration.ofMinutes(5));
        AgentRunService runs = persistentRuns == null ? mock(AgentRunService.class) : persistentRuns;
        AgentStreamService streams = mock(AgentStreamService.class);
        when(streams.sink(any())).thenReturn(RunStreamSink.NONE);
        MessageService messages = mock(MessageService.class);
        WorkspaceService workspaces = mock(WorkspaceService.class);
        SandboxFiles codeAccess = mock(SandboxFiles.class);
        SandboxSessionManager sessions = mock(SandboxSessionManager.class);
        SkillService skills = mock(SkillService.class);
        ChatHistoryService history = mock(ChatHistoryService.class);
        AttachmentService attachments = mock(AttachmentService.class);
        TopicService groups = mock(TopicService.class);
        Long agentId = TestIds.next();
        when(skills.publishedCatalog(actor, project))
                .thenReturn(
                        List.of(new ContextSkill(TestIds.next(), "published-skill", "适用于测试任务")));
        TopicEntity groupEntity = new TopicEntity();
        groupEntity.setId(group);
        groupEntity.setProjectId(project);
        groupEntity.setName("root-only 群名");
        when(groups.requireTopic(project, group, actor)).thenReturn(groupEntity);
        when(history.recentMessages(actor, project, group, 30)).thenReturn(List.of());
        AgentRunEntity root = new AgentRunEntity();
        root.setId(TestIds.next());
        root.setProjectId(project);
        root.setAgentId(agentId);
        root.setTopicId(group);
        root.setTriggerMessageId(message);
        root.setCreatedBy(actor);
        root.setStatus(RunStatus.RUNNING);
        root.setRounds(0);
        root.setPromptTokens(0L);
        root.setCachedTokens(0L);
        if (persistentRuns == null) {
            when(runs.startRoot(any(), any(), any(), any(), any(), any(), any())).thenReturn(root);
            when(runs.startChild(any(), any(), any()))
                    .thenAnswer(
                            invocation -> run(invocation.getArgument(0), invocation.getArgument(1)));
            when(runs.requestChildCancellation(any(), any())).thenReturn(true);
            org.mockito.Mockito.doAnswer(
                            invocation -> {
                                AgentRunEntity run = invocation.getArgument(0);
                                run.setStatus(invocation.getArgument(1, RunStatus.class));
                                run.setResult(invocation.getArgument(2));
                                return null;
                            })
                    .when(runs)
                    .finish(
                            any(AgentRunEntity.class),
                            any(RunStatus.class),
                            any(String.class),
                            org.mockito.ArgumentMatchers.anyInt());
            org.mockito.Mockito.doAnswer(
                            invocation -> {
                                AgentRunEntity run = invocation.getArgument(0);
                                run.setStatus(invocation.getArgument(1, RunStatus.class));
                                run.setResult(invocation.getArgument(2));
                                int rounds = invocation.getArgument(3);
                                run.setRounds((run.getRounds() == null ? 0 : run.getRounds()) + rounds);
                                return null;
                            })
                    .when(runs)
                    .finishRoot(
                            any(AgentRunEntity.class),
                            any(RunStatus.class),
                            any(String.class),
                            org.mockito.ArgumentMatchers.anyInt());
        }
        var projects = mock(ProjectMapper.class);
        var github =
                new GitHubCapability(
                        mock(SandboxCommands.class), mock(GitHubRepositoryService.class));
        var memories = mock(ProjectMemoryService.class);
        when(memories.get(any(), any()))
                .thenReturn(
                        new ProjectMemoryResponse("1", "# 项目约定", java.time.LocalDateTime.now()));
        var groupMemory = mock(TopicMemoryService.class);
        when(groupMemory.read(any(), any()))
                .thenReturn(new TopicMemoryResponse("1", "2", "# 群约定", null));
        Long replyMessageId = TestIds.next();
        when(messages.sendAsAgent(anyLong(), anyLong(), any()))
                .thenAnswer(invocation ->
                        new qg.qgent.chat.dto.MessageResponse(
                                replyMessageId.toString(), group.toString(), null,
                                null, null, null, null, null, null, null, null, null));
        var agentMemories = mock(AgentMemoryService.class);
        when(agentMemories.view(any(), any())).thenReturn("# 你的分工");
        var plans = qg.qgent.support.TestPlans.empty();
        var workspaceRepos = mock(WorkspaceRepositoryService.class);
        BriefingService briefing =
                new BriefingService(
                        groups,
                        history,
                        skills,
                        memories,
                        groupMemory,
                        agentMemories,
                        plans,
                        workspaces,
                        workspaceRepos,
                        java.time.Clock.systemUTC());
        AgentEntity agent = new AgentEntity();
        agent.setId(agentId);
        agent.setProjectId(project);
        agent.setName("评审助手");
        agent.setDescription("负责代码评审");
        agent.setSystemPrompt("你只评审 Pull Request");
        agent.setStatus(AgentEntity.STATUS_ACTIVE);
        AgentService agents = mock(AgentService.class);
        when(agents.requireActiveProjectAgent(project, agentId)).thenReturn(agent);
        var agentApplications = mock(AgentApplicationService.class);
        var access = mock(ProjectAccessService.class);
        var service =
                qg.qgent.harness.runtime.AgentChatFixtures.create(
                        github,
                        mock(SandboxCommands.class),
                        workspaces,
                        workspaceRepos,
                        loop,
                        new ObjectMapper(),
                        briefing,
                        skills,
                        history,
                        messages,
                        runs,
                        streams,
                        sessions,
                        codeAccess,
                        attachments,
                        memories,
                        groupMemory,
                        agentMemories,
                        agents,
                        agentApplications,
                        access,
                        mcpCallbacks,
                        childExecutor,
                        maxSubagents,
                        qg.qgent.harness.metrics.HarnessMetrics.noop(),
                        plans);
        MessageSentEvent event = new MessageSentEvent(actor, project, group, message, List.of());
        return new Fixture(
                service,
                event,
                agentId,
                messages,
                runs,
                root,
                workspaces,
                codeAccess,
                sessions,
                attachments,
                replyMessageId,
                groups,
                history,
                memories,
                groupMemory,
                agentMemories,
                agents,
                agentApplications,
                access,
                skills);
    }

    protected AgentRunEntity run(AgentRunEntity parent, String instruction) {
        AgentRunEntity child = new AgentRunEntity();
        child.setId(TestIds.next());
        child.setProjectId(parent.getProjectId());
        child.setTopicId(parent.getTopicId());
        child.setTriggerMessageId(parent.getTriggerMessageId());
        child.setParentRunId(parent.getId());
        child.setCreatedBy(parent.getCreatedBy());
        child.setInstruction(instruction);
        child.setStatus(RunStatus.RUNNING);
        child.setRounds(0);
        return child;
    }

    protected ModelClient model() {
        ModelClient model = mock(ModelClient.class, CALLS_REAL_METHODS);
        when(model.contextWindow()).thenReturn(qg.qgent.harness.model.AiModelProperties.DEFAULT_CONTEXT_WINDOW);
        when(model.retryPolicy())
                .thenReturn(
                        new qg.qgent.harness.model.ModelStream.RetryPolicy(
                                5, Duration.ofMillis(10), Duration.ofMillis(40)));
        return model;
    }

    protected boolean childPrompt(ModelClient.Request request) {
        return text(request.messages().getFirst()).contains("temporary subagent");
    }

    protected ModelClient.Reply reply(String content) {
        return new ModelClient.Reply(
                    new ModelMessage.AssistantMessage(content, List.of(), null), null);
    }

    protected ModelClient.Reply toolCall(String name, String arguments) {
        return toolCalls(new ModelMessage.ToolCall("call-1", name, arguments));
    }

    protected ModelClient.Reply toolCalls(ModelMessage.ToolCall... calls) {
        return new ModelClient.Reply(
                    new ModelMessage.AssistantMessage("", List.of(calls), null), null);
    }

    protected McpSchema.Tool mcpTool(String name) {
        return McpSchema.Tool.builder(name, Map.of("type", "object"))
                .annotations(McpSchema.ToolAnnotations.builder().readOnlyHint(true).build())
                .build();
    }

    protected static String text(ModelMessage message) {
        return switch (message) {
            case ModelMessage.SystemMessage system -> system.text();
            case ModelMessage.UserMessage user -> user.text();
            case ModelMessage.AssistantMessage assistant -> assistant.text();
            case ModelMessage.ToolResponseMessage ignored -> "";
        };
    }

    protected WorkspaceEntity workspace(Long projectId, Long topicId) {
        WorkspaceEntity workspace = new WorkspaceEntity();
        workspace.setId(TestIds.next());
        workspace.setProjectId(projectId);
        workspace.setTopicId(topicId);
        return workspace;
    }

    protected record CodeLocation(Long workspaceId, String path) {}

    protected record WorkspaceRun(
            Fixture fixture, WorkspaceEntity workspace, AtomicInteger childCalls) {}

    protected void await(CountDownLatch latch) {
        try {
            if (!latch.await(5, TimeUnit.SECONDS))
                throw new AssertionError("latch was not released");
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new AssertionError(exception);
        }
    }

    protected void awaitUninterruptibly(CountDownLatch latch) {
        boolean interrupted = false;
        while (true) {
            try {
                if (!latch.await(5, TimeUnit.SECONDS))
                    throw new AssertionError("latch was not released");
                break;
            } catch (InterruptedException exception) {
                interrupted = true;
            } finally {
                if (interrupted) Thread.interrupted();
            }
        }
        if (interrupted) Thread.currentThread().interrupt();
    }

    protected record Fixture(
            AgentChatService service,
            MessageSentEvent event,
            Long agentId,
            MessageService messages,
            AgentRunService runs,
            AgentRunEntity root,
            WorkspaceService workspaces,
            SandboxFiles codeAccess,
            SandboxSessionManager sessions,
            AttachmentService attachments,
            Long replyMessageId,
            TopicService groups,
            ChatHistoryService history,
            ProjectMemoryService projectMemories,
            TopicMemoryService groupMemory,
            AgentMemoryService agentMemories,
            AgentService agents,
            AgentApplicationService agentApplications,
            ProjectAccessService access,
            SkillService skills) {}
}
