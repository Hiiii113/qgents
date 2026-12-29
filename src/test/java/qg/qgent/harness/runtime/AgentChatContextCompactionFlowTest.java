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
import qg.qgent.skill.service.SkillService;
import qg.qgent.support.TestIds;
import qg.qgent.workspace.entity.WorkspaceEntity;
import qg.qgent.workspace.service.WorkspaceRepositoryService;
import qg.qgent.workspace.service.WorkspaceService;


class AgentChatContextCompactionFlowTest extends AgentChatTestSupport {
    @Test
    void runTaskObservesRolePruningOrderEnvironmentAndNoFabricatedIdsInEval() {
        Long actor = TestIds.next(),
                project = TestIds.next(),
                topic = TestIds.next(),
                otherAgentId = TestIds.next();

        // 1. Eval run (triggerMessageId == null) with project admin: real actor, no fabricated message ID or sequence.
        ModelClient evalModel = model();
        when(evalModel.modelName()).thenReturn("deepseek-flash");
        when(evalModel.streamAttempt(any(), any(), any())).thenReturn(reply("eval done"));
        var evalFixture = fixture(evalModel, actor, project, topic, null, childExecutor);
        when(evalFixture.access().isProjectAdmin(project, actor)).thenReturn(true);
        when(evalFixture.history().recentMessages(actor, project, topic, 30))
                .thenReturn(List.of(new ContextMessage(null, null, 1L, "TEXT", "USER", actor.toString(), "已有背景", null, null, null, null)));

        evalFixture
                .service()
                .runTask(
                        AgentChatService.TaskRun.forTask(
                                evalFixture.agentId(), project, topic, actor, false),
                        "评测任务正文");

        org.mockito.ArgumentCaptor<ModelClient.Request> evalCaptor =
                org.mockito.ArgumentCaptor.forClass(ModelClient.Request.class);
        verify(evalModel).streamAttempt(evalCaptor.capture(), any(), any());
        ModelClient.Request evalRequest = evalCaptor.getValue();
        assertThat(evalRequest.messages()).hasSize(2);
        assertThat(evalRequest.messages().get(0)).isInstanceOf(ModelMessage.SystemMessage.class);
        assertThat(evalRequest.messages().get(1)).isInstanceOf(ModelMessage.UserMessage.class);
        String evalSystem = text(evalRequest.messages().get(0));
        String evalUser = text(evalRequest.messages().get(1));
        assertThat(evalSystem)
                .contains(
                        "<identity>",
                        "<rules>",
                        "<collaboration>",
                        "<workspace>",
                        "<memory>",
                        "<skills>",
                        "published-skill",
                        "current requester is a project admin",
                        "负责代码评审",
                        "你只评审 Pull Request");
        assertThat(evalUser)
                .contains(
                        "<project_memory>",
                        "<agent_memory>",
                        "<session>",
                        "<topic_memory>",
                        "<recent_messages>",
                        "<environment>",
                        "Model: deepseek-flash",
                        "<current_task>",
                        "Source: Topic task",
                        "Sender: USER " + actor,
                        "评测任务正文")
                .doesNotContain("published-skill", "Message ID:", "Sequence:");

        // 2. Agent-triggered Topic mention when initiating actor is admin: real AGENT sender, no admin privilege.
        ModelClient agentTriggeredModel = model();
        when(agentTriggeredModel.modelName()).thenReturn("deepseek-flash");
        when(agentTriggeredModel.streamAttempt(any(), any(), any())).thenReturn(reply("acked"));
        Long triggerMessageId = TestIds.next();
        var agentFixture =
                fixture(agentTriggeredModel, actor, project, topic, triggerMessageId, childExecutor);
        when(agentFixture.access().isProjectAdmin(project, actor)).thenReturn(true);

        agentFixture
                .service()
                .runTask(
                        new AgentChatService.TaskRun(
                                agentFixture.agentId(),
                                project,
                                topic,
                                actor,
                                triggerMessageId,
                                false,
                                true,
                                otherAgentId,
                                9L),
                        "请接手联调");

        org.mockito.ArgumentCaptor<ModelClient.Request> agentCaptor =
                org.mockito.ArgumentCaptor.forClass(ModelClient.Request.class);
        verify(agentTriggeredModel).streamAttempt(agentCaptor.capture(), any(), any());
        String agentSystem = text(agentCaptor.getValue().messages().get(0));
        String agentUser = text(agentCaptor.getValue().messages().get(1));
        assertThat(agentSystem).doesNotContain("current requester is a project admin");
        assertThat(agentCaptor.getValue().tools())
                .extracting(ModelClient.ToolDefinition::name)
                .doesNotContain("approve_agent_application", "reject_agent_application");
        assertThat(agentUser)
                .contains(
                        "Source: Topic mention",
                        "Sender: AGENT " + otherAgentId,
                        "Message ID: " + triggerMessageId,
                        "Sequence: 9",
                        "请接手联调");

        // 3. Direct message via runTask: no Topic memory, real DM metadata.
        ModelClient dmModel = model();
        when(dmModel.modelName()).thenReturn("deepseek-flash");
        when(dmModel.streamAttempt(any(), any(), any())).thenReturn(reply("dm done"));
        Long dmConversationId = TestIds.next(), dmMessageId = TestIds.next();
        var dmFixture = fixture(dmModel, actor, project, dmConversationId, dmMessageId, childExecutor);

        dmFixture
                .service()
                .runTask(
                        new AgentChatService.TaskRun(
                                dmFixture.agentId(),
                                project,
                                dmConversationId,
                                actor,
                                dmMessageId,
                                true,
                                false,
                                actor,
                                3L),
                        "私聊任务");

        org.mockito.ArgumentCaptor<ModelClient.Request> dmCaptor =
                org.mockito.ArgumentCaptor.forClass(ModelClient.Request.class);
        verify(dmModel).streamAttempt(dmCaptor.capture(), any(), any());
        assertThat(text(dmCaptor.getValue().messages().get(0)))
                .contains("Direct chats have no Topic memory")
                .doesNotContain("<collaboration>");
        assertThat(text(dmCaptor.getValue().messages().get(1)))
                .contains(
                        "Source: Direct message",
                        "Sender: USER " + actor,
                        "Message ID: " + dmMessageId,
                        "Sequence: 3",
                        "Model: deepseek-flash",
                        "私聊任务")
                .doesNotContain("<topic_memory>");
        verify(dmFixture.groupMemory(), never()).read(any(), any());
    }

    @Test
    void savingSkillInDirectChatRefreshesOnlyTheNextRunsCatalog() {
        Long actor = TestIds.next(), project = TestIds.next(), topic = TestIds.next(), skillId = TestIds.next();
        ModelClient model = model();
        var fixture = fixture(model, actor, project, topic, null, childExecutor);
        var catalog = new AtomicReference<List<ContextSkill>>(List.of());
        when(fixture.skills().publishedCatalog(actor, project)).thenAnswer(invocation -> catalog.get());
        when(fixture.skills().saveSkill(actor, project, "review")).thenAnswer(invocation -> {
            catalog.set(List.of(new ContextSkill(skillId, "Patch Review", "Review a patch")));
            return new SkillService.SavedSkill(skillId, "review", "Patch Review", true);
        });

        var requests = new CopyOnWriteArrayList<ModelClient.Request>();
        when(model.streamAttempt(any(), any(), any())).thenAnswer(invocation -> {
            requests.add(invocation.getArgument(0));
            return requests.size() == 1 ? toolCall("save_skill", "{\"directory\":\"review\"}") : reply("Done.");
        });
        var task = AgentChatService.TaskRun.forTask(fixture.agentId(), project, topic, actor, true);
        assertThat(fixture.service().runTask(task, "Register the Skill").status()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(fixture.service().runTask(task, "Use the Skill").status()).isEqualTo(RunStatus.SUCCEEDED);

        assertThat(requests).hasSize(3);
        assertThat(requests.getFirst().tools()).extracting(ModelClient.ToolDefinition::name)
            .contains("activate_skill", "save_skill", "read_file");
        String original = text(requests.getFirst().messages().getFirst());
        assertThat(original).doesNotContain("<skills>");
        assertThat(text(requests.get(1).messages().getFirst())).isEqualTo(original);
        assertThat(text(requests.getLast().messages().getFirst())).contains("<skills>", "Patch Review");
    }

    @Test
    void foldsEarlierSkillResultAt80PercentAndReReadingSkillReturnsUpdatedBody() {
        Long actor = TestIds.next(),
                project = TestIds.next(),
                topic = TestIds.next(),
                skillId = TestIds.next();
        String skillV1 = "# Release Guide v1\n" + "step-detail-".repeat(60);
        String skillV2 = "# Release Guide v2\nUpdated rollback verification steps.";
        AtomicReference<String> currentSkillBody = new AtomicReference<>(skillV1);

        ModelClient model = model();
        when(model.contextWindow()).thenReturn(10_000L);
        List<ModelClient.Request> requests = new CopyOnWriteArrayList<>();
        AtomicInteger calls = new AtomicInteger();
        when(model.streamAttempt(any(), any(), any()))
                .thenAnswer(
                        invocation -> {
                            requests.add(invocation.getArgument(0));
                            int n = calls.incrementAndGet();
                            if (n == 1) {
                                return new ModelClient.Reply(
                                            new ModelMessage.AssistantMessage(
                                                    "",
                                                    List.of(
                                                            new ModelMessage.ToolCall(
                                                                    "call-skill-1",
                                                                    "activate_skill",
                                                                    "{\"skillId\":\"" + skillId + "\"}")),
                                                    null),
                                            "tool_calls",
                                            new ModelClient.Usage(1_500, 30, 0, 0));
                            }
                            if (n <= 7) {
                                long prompt = n == 7 ? 8_500L : 2_000L;
                                if (n == 7) {
                                    currentSkillBody.set(skillV2);
                                }
                                return new ModelClient.Reply(
                                            new ModelMessage.AssistantMessage(
                                                    "",
                                                    List.of(
                                                            new ModelMessage.ToolCall(
                                                                    "call-mem-" + n,
                                                                    "read_memory",
                                                                    "{\"scope\":\"project\"}")),
                                                    null),
                                            "tool_calls",
                                            new ModelClient.Usage(prompt, 20, 0, 0));
                            }
                            if (n == 8) {
                                // Skill result from round 1 has been folded; re-call activate_skill.
                                return new ModelClient.Reply(
                                            new ModelMessage.AssistantMessage(
                                                    "",
                                                    List.of(
                                                            new ModelMessage.ToolCall(
                                                                    "call-skill-2",
                                                                    "activate_skill",
                                                                    "{\"skillId\":\"" + skillId + "\"}")),
                                                    null),
                                            "tool_calls",
                                            new ModelClient.Usage(6_000, 20, 0, 0));
                            }
                            return reply("Followed updated release guide v2");
                        });

        var fixture = fixture(model, actor, project, topic, TestIds.next(), childExecutor);
        when(fixture.skills().activateSkill(actor, project, skillId))
                .thenAnswer(invocation -> new SkillService.ActivatedSkill("release-guide", currentSkillBody.get(), List.of()));

        AgentChatService.Outcome outcome =
                fixture.service()
                        .runTask(
                                AgentChatService.TaskRun.forTask(
                                        fixture.agentId(), project, topic, actor, false),
                                "Execute release checklist");

        assertThat(outcome.status()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(requests).hasSize(9);
        // Round 8 request: round 1's activate_skill response was folded like any other tool output,
        // while keeping its toolCallId paired with round 1's assistant tool call.
        List<ModelMessage> round8 = requests.get(7).messages();
        ModelMessage.AssistantMessage round1Assistant = (ModelMessage.AssistantMessage) round8.get(2);
        assertThat(round1Assistant.toolCalls())
                .extracting(ModelMessage.ToolCall::id)
                .containsExactly("call-skill-1");
        ModelMessage.ToolResponse foldedSkill =
                round8.stream()
                        .filter(ModelMessage.ToolResponseMessage.class::isInstance)
                        .map(ModelMessage.ToolResponseMessage.class::cast)
                        .flatMap(msg -> msg.responses().stream())
                        .filter(resp -> "call-skill-1".equals(resp.id()))
                        .findFirst()
                        .orElseThrow();
        assertThat(foldedSkill.responseData())
                .doesNotContain("Release Guide v1")
                .contains("folded");
        // Round 9 request: re-calling activate_skill returned the latest updated v2 body.
        ModelMessage.ToolResponseMessage latestResponses =
                (ModelMessage.ToolResponseMessage) requests.get(8).messages().getLast();
        assertThat(latestResponses.responses().getFirst().id()).isEqualTo("call-skill-2");
        assertThat(latestResponses.responses().getFirst().responseData()).endsWith("\nSKILL.md:\n" + skillV2);
    }

    @Test
    void compactionStaysInMemoryWithoutWritingMemoryFilesAndRecordsSummaryUsage() {
        Long actor = TestIds.next(), project = TestIds.next(), topic = TestIds.next();
        ModelClient model = model();
        when(model.contextWindow()).thenReturn(10_000L);
        List<ModelClient.Request> requests = new CopyOnWriteArrayList<>();
        AtomicInteger mainCalls = new AtomicInteger();
        when(model.streamAttempt(any(), any(), any()))
                .thenAnswer(
                        invocation -> {
                            ModelClient.Request req = invocation.getArgument(0);
                            requests.add(req);
                            if (req.tools().isEmpty()) {
                                return new ModelClient.Reply(
                                            new ModelMessage.AssistantMessage(
                                                    "## Goal\nFinish audit\n## Constraints\nNo schema changes\n## Progress\nChecked memory\n## Key Decisions\nIn-memory summary only\n## Remaining Work\nReply\n## Critical Context\nDone",
                                                    List.of(),
                                                    null),
                                            "stop",
                                            new ModelClient.Usage(350, 75, 40, 0));
                            }
                            int n = mainCalls.incrementAndGet();
                            if (n <= 7) {
                                long prompt = n == 7 ? 9_500L : 2_000L;
                                return new ModelClient.Reply(
                                            new ModelMessage.AssistantMessage(
                                                    "",
                                                    List.of(
                                                            new ModelMessage.ToolCall(
                                                                    "call-mem-" + n,
                                                                    "read_memory",
                                                                    "{\"scope\":\"project\"}")),
                                                    null),
                                            "tool_calls",
                                            new ModelClient.Usage(prompt, 20, 10, 0));
                            }
                            return new ModelClient.Reply(
                                        new ModelMessage.AssistantMessage("Audit complete", List.of(), null),
                                        "stop",
                                        new ModelClient.Usage(1_100, 30, 100, 0));
                        });

        var fixture = fixture(model, actor, project, topic, TestIds.next(), childExecutor);

        AgentChatService.Outcome outcome =
                fixture.service()
                        .runTask(
                                AgentChatService.TaskRun.forTask(
                                        fixture.agentId(), project, topic, actor, false),
                                "Run full audit");

        assertThat(outcome.status()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(outcome.text()).isEqualTo("Audit complete");
        assertThat(outcome.rounds()).isEqualTo(8);
        assertThat(requests).hasSize(9);
        // Usage on Outcome and persisted root run includes the summary call (350 prompt, 75 completion, 40 cached).
        long expectedPrompt = 2_000L * 6 + 9_500L + 350L + 1_100L;
        long expectedCompletion = 20L * 7 + 75L + 30L;
        long expectedCached = 10L * 7 + 40L + 100L;
        assertThat(outcome.metrics().promptTokens()).isEqualTo(expectedPrompt);
        assertThat(outcome.metrics().completionTokens()).isEqualTo(expectedCompletion);
        assertThat(outcome.metrics().cachedTokens()).isEqualTo(expectedCached);
        assertThat(fixture.root().getPromptTokens()).isEqualTo(expectedPrompt);

        // Post-compaction main request preserves verbatim briefing system & initial user task, plus compacted summary.
        ModelClient.Request firstReq = requests.get(0);
        ModelClient.Request summaryReq = requests.get(7);
        ModelClient.Request postCompactionReq = requests.get(8);
        assertThat(summaryReq.tools()).isEmpty();
        assertThat(text(postCompactionReq.messages().get(0)))
                .isEqualTo(text(firstReq.messages().get(0)));
        assertThat(text(postCompactionReq.messages().get(1)))
                .isEqualTo(text(firstReq.messages().get(1)));
        assertThat(text(postCompactionReq.messages().get(2))).contains("In-memory summary only");

        // Summary is strictly in-memory for the current run: NEVER written to project/topic/agent memory.
        verify(fixture.projectMemories(), never()).update(any(), any(), any());
        verify(fixture.projectMemories(), never()).edit(any(), any(), any(), any());
        verify(fixture.agentMemories(), never()).save(any(), any(), any());
        verify(fixture.agentMemories(), never()).edit(any(), any(), any(), any());
    }

    @Test
    void contextLengthOverflowRecoversOnceOrDeliversClearFailureReason() {
        Long actor = TestIds.next(), project = TestIds.next(), topic = TestIds.next();
        ModelClient failingModel = model();
        when(failingModel.streamAttempt(any(), any(), any()))
                .thenThrow(ModelFailureException.contextLengthExceeded(
                                    new IllegalStateException("maximum context length")));
        var failingFixture =
                fixture(failingModel, actor, project, topic, TestIds.next(), childExecutor);

        failingFixture
                .service()
                .replyToMention(failingFixture.event(), failingFixture.agentId(), "超长初始任务");

        verify(failingFixture.messages())
                .sendAsAgent(
                        eq(failingFixture.agentId()),
                        eq(topic),
                        argThat(
                                req -> {
                                    String msg = String.valueOf(req.content().get("text"));
                                    return msg.contains("上下文") && msg.contains("上限");
                                }));
        assertThat(failingFixture.root().getStatus()).isEqualTo(RunStatus.FAILED);
        assertThat(failingFixture.root().getFailureCode()).isEqualTo(FailureCode.AGENT_FAILURE);
        verify(failingModel, times(1)).streamAttempt(any(), any(), any());
    }
}
