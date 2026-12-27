package qg.qgent.harness.runtime;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpStatus;
import qg.qgent.agent.entity.AgentEntity;
import qg.qgent.agent.mapper.AgentMapper;
import qg.qgent.agent.service.AgentApplicationService;
import qg.qgent.agent.service.AgentService;
import qg.qgent.attachment.service.AttachmentKind;
import qg.qgent.attachment.service.AttachmentService;
import qg.qgent.attachment.service.AttachmentService.AttachmentImage;
import qg.qgent.attachment.service.AttachmentService.AttachmentPreviewMetadata;
import qg.qgent.attachment.service.AttachmentService.AttachmentTextChunk;
import qg.qgent.attachment.tool.ReadAttachmentTool;
import qg.qgent.chat.dto.ContextMessage;
import qg.qgent.chat.dto.TopicMemberResponse;
import qg.qgent.chat.entity.TopicEntity;
import qg.qgent.chat.mapper.DirectConversationMapper;
import qg.qgent.chat.service.ChatHistoryService;
import qg.qgent.chat.service.MessageService;
import qg.qgent.chat.service.TopicService;
import qg.qgent.common.web.ApiException;
import qg.qgent.github.service.GitHubRepositoryService;
import qg.qgent.github.tool.GitHubCapability;
import qg.qgent.harness.briefing.BriefingService;
import qg.qgent.harness.dto.AgentRunSnapshot;
import qg.qgent.harness.dto.ExecutionStep;
import qg.qgent.harness.dto.ExecutionStepStatus;
import qg.qgent.harness.entity.AgentPlanEntity;
import qg.qgent.harness.entity.AgentRunEntity;
import qg.qgent.harness.entity.AgentRunToolEntity;
import qg.qgent.harness.entity.RunStatus;
import qg.qgent.harness.mapper.AgentPlanMapper;
import qg.qgent.harness.mapper.AgentRunMapper;
import qg.qgent.harness.mapper.AgentRunToolMapper;
import qg.qgent.harness.metrics.HarnessMetrics;
import qg.qgent.harness.model.AiModelProperties;
import qg.qgent.harness.model.ModelClient;
import qg.qgent.harness.model.ModelMessage;
import qg.qgent.harness.service.AgentPlanService;
import qg.qgent.harness.service.AgentRunService;
import qg.qgent.harness.tool.ToolCallback;
import qg.qgent.harness.tool.ToolOutput;
import qg.qgent.mcp.tool.McpToolCallbacks;
import qg.qgent.memory.service.AgentMemoryService;
import qg.qgent.memory.service.MemoryDocument;
import qg.qgent.memory.service.ProjectMemoryService;
import qg.qgent.memory.service.TopicMemoryMetaStore;
import qg.qgent.memory.service.TopicMemoryService;
import qg.qgent.project.mapper.ProjectMapper;
import qg.qgent.project.service.ProjectAccessService;
import qg.qgent.project.storage.ProjectDirectoryService;
import qg.qgent.realtime.service.EventService;
import qg.qgent.realtime.service.RealtimeHub;
import qg.qgent.sandbox.service.SandboxCommands;
import qg.qgent.sandbox.service.SandboxFiles;
import qg.qgent.sandbox.service.SandboxSessionManager;
import qg.qgent.skill.service.SkillService;
import qg.qgent.support.TestIds;
import qg.qgent.workspace.entity.WorkspaceEntity;
import qg.qgent.workspace.mapper.WorkspaceMapper;
import qg.qgent.workspace.service.WorkspaceRepositoryService;
import qg.qgent.workspace.service.WorkspaceService;

/**
 * 通过 AgentChatService.runTask 端到端比对下一轮模型请求中的工具输出与内部运行记录（agent_run_tools、
 * ExecutionStepStatus、计划采用与图片暂存），覆盖纯正文、失败、无权限、分页、图片、子 Agent 截断及未迁移工具。
 */
class ToolOutputBoundaryFlowTest {
    @TempDir Path tempDir;
    private final ExecutorService childExecutor = Executors.newFixedThreadPool(2);

    @AfterEach
    void tearDown() {
        childExecutor.shutdownNow();
    }

    @Test
    void memoryPlanAndLegacyToolsSeparateModelTextFromRecordedStateAndFrontendSteps() {
        Fixture fx = new Fixture(tempDir, childExecutor, true);
        // Project memory intentionally looks like a legacy error JSON payload.
        fx.projectMemory.update(fx.actorId, fx.projectId, "{\"ok\":false,\"errorCode\":\"NOT_AN_ERROR\"}");

        List<ModelClient.Request> requests = new CopyOnWriteArrayList<>();
        AtomicInteger round = new AtomicInteger();
        when(fx.model.streamAttempt(any(), any(), any())).thenAnswer(inv -> {
            requests.add(inv.getArgument(0));
            return switch (round.incrementAndGet()) {
                case 1 -> toolCall("c-mem", "read_memory", "{\"scope\":\"project\"}");
                case 2 -> toolCall(
                    "c-plan",
                    "update_plan",
                    "{\"steps\":[{\"content\":\"核对输出边界\",\"status\":\"in_progress\"}]}");
                case 3 -> toolCall("c-read-ok", "read_file", "{\"path\":\"src/App.java\"}");
                case 4 -> toolCall("c-read-err", "read_file", "{\"path\":\"missing.java\"}");
                case 5 -> toolCall("c-mcp-ok", "mcp_probe", "{\"mode\":\"ok\"}");
                case 6 -> toolCall("c-mcp-err", "mcp_probe", "{\"mode\":\"fail\"}");
                default -> reply("全部核对完成");
            };
        });

        AgentChatService.Outcome outcome =
            fx.chatService.runTask(fx.topicTask(), "核对记忆、计划、文件工具与外部 MCP 工具");

        assertThat(outcome.status()).isEqualTo(RunStatus.SUCCEEDED);

        // Compare next-round model requests:
        String memResponse = lastToolResponse(requests.get(1));
        assertThat(memResponse).isEqualTo("{\"ok\":false,\"errorCode\":\"NOT_AN_ERROR\"}");
        String planResponse = lastToolResponse(requests.get(2));
        assertThat(planResponse).contains("Updated plan", "revision 1", "0/1 completed").doesNotContain("\"ok\"");
        String readOkResponse = lastToolResponse(requests.get(3));
        assertThat(readOkResponse).isEqualTo("class App {}\n").doesNotContain("\"ok\"");
        String readErrResponse = lastToolResponse(requests.get(4));
        assertThat(readErrResponse)
            .isEqualTo("Error [TOOL_PATH_INVALID]: File not found")
            .doesNotContain("\"ok\"");
        String mcpOkResponse = lastToolResponse(requests.get(5));
        assertThat(mcpOkResponse).isEqualTo("probe ok");
        String mcpErrResponse = lastToolResponse(requests.get(6));
        assertThat(mcpErrResponse).isEqualTo("Error [MCP_PROBE_FAIL]: probe failed");

        // Compare recorded agent_run_tools rows:
        assertThat(fx.toolRows)
            .extracting(AgentRunToolEntity::getToolCallId, AgentRunToolEntity::getState, AgentRunToolEntity::getErrorCode)
            .containsExactly(
                org.assertj.core.groups.Tuple.tuple("c-mem", "ok", null),
                org.assertj.core.groups.Tuple.tuple("c-plan", "ok", null),
                org.assertj.core.groups.Tuple.tuple("c-read-ok", "ok", null),
                org.assertj.core.groups.Tuple.tuple("c-read-err", "failed", "TOOL_PATH_INVALID"),
                org.assertj.core.groups.Tuple.tuple("c-mcp-ok", "ok", null),
                org.assertj.core.groups.Tuple.tuple("c-mcp-err", "failed", "MCP_PROBE_FAIL"));

        // Verify DB-recovered active snapshot keeps plan adoption & step statuses intact.
        AgentRunEntity root = fx.runStore.get(outcome.runId());
        root.setStatus(RunStatus.RUNNING);
        AgentRunSnapshot recovered =
            fx.streams.recentRuns(fx.projectId, fx.topicId, fx.actorId, 10, true).getFirst();
        assertThat(recovered.planAdopted()).isTrue();
        assertThat(recovered.currentPlanStep()).isEqualTo("核对输出边界");
        assertThat(recovered.steps())
            .extracting(ExecutionStep::summary, ExecutionStep::status)
            .containsExactly(
                org.assertj.core.groups.Tuple.tuple("读取项目记忆", ExecutionStepStatus.SUCCEEDED),
                org.assertj.core.groups.Tuple.tuple("更新计划", ExecutionStepStatus.SUCCEEDED),
                org.assertj.core.groups.Tuple.tuple("读取文件 App.java", ExecutionStepStatus.SUCCEEDED),
                org.assertj.core.groups.Tuple.tuple("读取文件 missing.java", ExecutionStepStatus.FAILED),
                org.assertj.core.groups.Tuple.tuple("执行工具", ExecutionStepStatus.SUCCEEDED),
                org.assertj.core.groups.Tuple.tuple("执行工具", ExecutionStepStatus.FAILED));
    }

    @Test
    void failuresAndUnauthorizedCallsReturnPlainEnglishToModelAndRecordErrorCodes() {
        Fixture fx = new Fixture(tempDir, childExecutor, false);
        doThrow(new ApiException(HttpStatus.FORBIDDEN, "PROJECT_ADMIN_REQUIRED", "需要项目 Admin 权限"))
            .when(fx.access).requireProjectAdmin(fx.projectId, fx.actorId);
        when(fx.workspaceService.require(fx.projectId, 9999L))
            .thenThrow(new IllegalArgumentException("工作区不存在"));
        when(fx.attachments.previewMetadata(fx.actorId, fx.projectId, 404L))
            .thenThrow(new ApiException(HttpStatus.NOT_FOUND, "ATTACHMENT_NOT_FOUND", "附件不存在或无权访问"));

        List<ModelClient.Request> requests = new CopyOnWriteArrayList<>();
        AtomicInteger round = new AtomicInteger();
        when(fx.model.streamAttempt(any(), any(), any())).thenAnswer(inv -> {
            requests.add(inv.getArgument(0));
            return switch (round.incrementAndGet()) {
                case 1 -> toolCall("c-unauth", "write_memory", "{\"scope\":\"project\",\"content\":\"改写\"}");
                case 2 -> toolCall(
                    "c-mention",
                    "send_topic_message",
                    "{\"text\":\"hi\",\"mentions\":[{\"type\":\"USER\",\"id\":\"999999\"}]}");
                case 3 -> toolCall("c-msgid", "read_chat_message", "{\"messageId\":\"abc\"}");
                case 4 -> toolCall("c-unknown", "no_such_tool", "{}");
                case 5 -> toolCall("c-ws", "use_workspace", "{\"workspaceId\":\"9999\"}");
                case 6 -> toolCall("c-att", "read_attachment", "{\"attachmentId\":\"404\"}");
                default -> reply("已处理失败场景");
            };
        });

        AgentChatService.Outcome topicOutcome =
            fx.chatService.runTask(fx.topicTask(), "验证失败与无权限场景");

        assertThat(topicOutcome.status()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(lastToolResponse(requests.get(1)))
            .isEqualTo("Error [PROJECT_ADMIN_REQUIRED]: Project admin permission is required")
            .doesNotContain("\"ok\"", "权限");
        assertThat(lastToolResponse(requests.get(2)))
            .startsWith("Error [MENTION_NOT_IN_TOPIC]:")
            .doesNotContain("\"ok\"");
        assertThat(lastToolResponse(requests.get(3)))
            .startsWith("Error [MESSAGE_ID_INVALID]:")
            .doesNotContain("\"ok\"");
        assertThat(lastToolResponse(requests.get(4)))
            .isEqualTo("Error [TOOL_NOT_FOUND]: Unknown tool: no_such_tool");
        assertThat(lastToolResponse(requests.get(5)))
            .isEqualTo("Error [WORKSPACE_NOT_FOUND]: Workspace does not exist")
            .doesNotContain("工作区");
        assertThat(lastToolResponse(requests.get(6)))
            .isEqualTo("Error [ATTACHMENT_NOT_FOUND]: Attachment does not exist or is not accessible")
            .doesNotContain("附件");

        assertThat(fx.toolRows)
            .extracting(AgentRunToolEntity::getToolCallId, AgentRunToolEntity::getState, AgentRunToolEntity::getErrorCode)
            .containsExactly(
                org.assertj.core.groups.Tuple.tuple("c-unauth", "failed", "PROJECT_ADMIN_REQUIRED"),
                org.assertj.core.groups.Tuple.tuple("c-mention", "failed", "MENTION_NOT_IN_TOPIC"),
                org.assertj.core.groups.Tuple.tuple("c-msgid", "failed", "MESSAGE_ID_INVALID"),
                org.assertj.core.groups.Tuple.tuple("c-unknown", "failed", "TOOL_NOT_FOUND"),
                org.assertj.core.groups.Tuple.tuple("c-ws", "failed", "WORKSPACE_NOT_FOUND"),
                org.assertj.core.groups.Tuple.tuple("c-att", "failed", "ATTACHMENT_NOT_FOUND"));

        // Direct chat rejects topic memory read and records MEMORY_TOPIC_REQUIRED.
        fx.toolRows.clear();
        requests.clear();
        round.set(0);
        doAnswer(inv -> {
            requests.add(inv.getArgument(0));
            return round.incrementAndGet() == 1
                ? toolCall("c-dm-topic", "read_memory", "{\"scope\":\"topic\"}")
                : reply("私聊无 Topic 记忆");
        }).when(fx.model).streamAttempt(any(), any(), any());

        fx.chatService.runTask(fx.directTask(), "尝试在私聊读 Topic 记忆");

        assertThat(lastToolResponse(requests.get(1)))
            .isEqualTo("Error [MEMORY_TOPIC_REQUIRED]: Direct chats have no Topic memory");
        assertThat(fx.toolRows)
            .extracting(AgentRunToolEntity::getToolCallId, AgentRunToolEntity::getState, AgentRunToolEntity::getErrorCode)
            .containsExactly(
                org.assertj.core.groups.Tuple.tuple("c-dm-topic", "failed", "MEMORY_TOPIC_REQUIRED"));
    }

    @Test
    void paginationAndImageAttachmentsProvideExecutableOffsetsAndStageImageInNextRequest() {
        Fixture fx = new Fixture(tempDir, childExecutor, true);

        ContextMessage match = new ContextMessage("501", "500", 12L, "TEXT", "USER", fx.actorId.toString(), "登录接口报错详情", "901", "log.txt", null, null);
        when(fx.history.searchChatHistory(
                        fx.actorId, fx.projectId, fx.topicId, "登录", null, null, 10))
            .thenReturn(new ChatHistoryService.SearchResult(List.of(match), true));
        when(fx.history.readChatMessage(fx.actorId, fx.projectId, fx.topicId, 501L))
            .thenReturn(match);

        when(fx.attachments.previewMetadata(fx.actorId, fx.projectId, 901L))
            .thenReturn(new AttachmentPreviewMetadata(AttachmentKind.TEXT, 10L));
        when(fx.attachments.readTextChunk(fx.actorId, fx.projectId, 901L, 0L, ReadAttachmentTool.TEXT_CHUNK_BYTES))
            .thenReturn(new AttachmentTextChunk("log.txt", "text/plain", 10L, 0L, "part1", 5L));
        when(fx.attachments.readTextChunk(fx.actorId, fx.projectId, 901L, 5L, ReadAttachmentTool.TEXT_CHUNK_BYTES))
            .thenReturn(new AttachmentTextChunk("log.txt", "text/plain", 10L, 5L, "part2", null));

        byte[] pngBytes = "fake-png-bytes".getBytes(StandardCharsets.UTF_8);
        when(fx.attachments.previewMetadata(fx.actorId, fx.projectId, 902L))
            .thenReturn(new AttachmentPreviewMetadata(AttachmentKind.IMAGE, (long) pngBytes.length));
        when(fx.attachments.readImage(fx.actorId, fx.projectId, 902L))
            .thenReturn(new AttachmentImage("shot.png", "image/png", pngBytes));

        List<ModelClient.Request> requests = new CopyOnWriteArrayList<>();
        AtomicInteger round = new AtomicInteger();
        when(fx.model.streamAttempt(any(), any(), any())).thenAnswer(inv -> {
            requests.add(inv.getArgument(0));
            return switch (round.incrementAndGet()) {
                case 1 -> toolCall("c-search", "search_chat_history", "{\"query\":\"登录\"}");
                case 2 -> toolCall("c-msg", "read_chat_message", "{\"messageId\":\"501\"}");
                case 3 -> toolCall("c-att1", "read_attachment", "{\"attachmentId\":\"901\"}");
                case 4 -> toolCall("c-att2", "read_attachment", "{\"attachmentId\":\"901\",\"offset\":5}");
                case 5 -> toolCall("c-img", "read_attachment", "{\"attachmentId\":\"902\"}");
                default -> reply("已查看分页文本与截图");
            };
        });

        AgentChatService.Outcome outcome =
            fx.chatService.runTask(fx.topicTask(), "查一下登录日志和截图");

        assertThat(outcome.status()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(lastToolResponse(requests.get(1)))
            .contains("conversation " + fx.topicId, "messageId=501", "truncated", "登录接口报错详情")
            .doesNotContain("\"ok\"");
        assertThat(lastToolResponse(requests.get(2)))
            .contains("messageId=501", "replyToId=500", "attachmentId=901", "登录接口报错详情")
            .doesNotContain("\"ok\"");
        assertThat(lastToolResponse(requests.get(3)))
            .contains("Attachment 901", "offset=5", "truncated", "part1")
            .doesNotContain("\"ok\"");
        assertThat(lastToolResponse(requests.get(4)))
            .contains("Attachment 901", "offset 5..end", "part2")
            .doesNotContain("truncated", "null");

        // Round 6 request must contain both the concise image tool response (no base64) AND the staged image UserMessage!
        String expectedBase64 = Base64.getEncoder().encodeToString(pngBytes);
        ModelClient.Request roundAfterImage = requests.get(5);
        List<ModelMessage> messages = roundAfterImage.messages();
        ModelMessage.ToolResponseMessage imgToolResp =
            (ModelMessage.ToolResponseMessage) messages.get(messages.size() - 2);
        assertThat(imgToolResp.responses().getFirst().responseData())
            .contains("902", "shot.png", "image/png")
            .doesNotContain(expectedBase64, "\"ok\"");
        ModelMessage.UserMessage stagedImageMsg = (ModelMessage.UserMessage) messages.getLast();
        assertThat(stagedImageMsg.images()).hasSize(1);
        assertThat(stagedImageMsg.images().getFirst().toString())
            .isEqualTo("data:image/png;base64," + expectedBase64);

        assertThat(fx.toolRows)
            .extracting(AgentRunToolEntity::getToolCallId, AgentRunToolEntity::getState, AgentRunToolEntity::getErrorCode)
            .containsExactly(
                org.assertj.core.groups.Tuple.tuple("c-search", "ok", null),
                org.assertj.core.groups.Tuple.tuple("c-msg", "ok", null),
                org.assertj.core.groups.Tuple.tuple("c-att1", "ok", null),
                org.assertj.core.groups.Tuple.tuple("c-att2", "ok", null),
                org.assertj.core.groups.Tuple.tuple("c-img", "ok", null));
    }

    @Test
    void subagentTruncatedResultIsBoundedInNextModelRequestWhileChildRunRetainsFullText() {
        Fixture fx = new Fixture(tempDir, childExecutor, true);
        String longChildResult = "详情片段-".repeat(1000); // 5000 chars > 4000 limit
        AtomicReference<Long> childRunId = new AtomicReference<>();
        List<ModelClient.Request> rootRequests = new CopyOnWriteArrayList<>();
        AtomicInteger rootRound = new AtomicInteger();

        when(fx.model.streamAttempt(any(), any(), any())).thenAnswer(inv -> {
            ModelClient.Request req = inv.getArgument(0);
            boolean isChild = ((ModelMessage.SystemMessage) req.messages().getFirst()).text().contains("temporary subagent");
            if (isChild) {
                return reply(longChildResult);
            }
            rootRequests.add(req);
            return switch (rootRound.incrementAndGet()) {
                case 1 -> toolCall("c-start", "start_subagent", "{\"instruction\":\"深入分析长日志\"}");
                case 2 -> toolCall(
                    "c-wait",
                    "wait_subagent",
                    "{\"runId\":\"" + childRunId.get() + "\",\"waitSeconds\":5}");
                default -> reply("已汇总子 Agent 结果");
            };
        });
        fx.onChildCreated.set(childRunId::set);

        AgentChatService.Outcome outcome =
            fx.chatService.runTask(fx.topicTask(), "派子 Agent 分析长日志");

        assertThat(outcome.status()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(childRunId.get()).isNotNull();
        assertThat(lastToolResponse(rootRequests.get(1)))
            .isEqualTo("Started subagent (runId=" + childRunId.get() + ").");
        String waitResponse = lastToolResponse(rootRequests.get(2));
        assertThat(waitResponse)
            .contains("Subagent " + childRunId.get(), "status=SUCCEEDED", "详情片段-", "...[truncated; full result saved in subagent run record]")
            .doesNotContain("\"ok\"");
        assertThat(waitResponse.length()).isLessThan(longChildResult.length());

        // Child run entity retains the untruncated full result.
        assertThat(fx.runStore.get(childRunId.get()).getResult()).isEqualTo(longChildResult);

        assertThat(fx.toolRows)
            .extracting(AgentRunToolEntity::getToolCallId, AgentRunToolEntity::getState, AgentRunToolEntity::getErrorCode)
            .containsExactly(
                org.assertj.core.groups.Tuple.tuple("c-start", "ok", null),
                org.assertj.core.groups.Tuple.tuple("c-wait", "ok", null));
    }

    private static String lastToolResponse(ModelClient.Request request) {
        ModelMessage last = request.messages().getLast();
        assertThat(last).isInstanceOf(ModelMessage.ToolResponseMessage.class);
        return ((ModelMessage.ToolResponseMessage) last).responses().getFirst().responseData();
    }

    private static ModelClient.Reply reply(String text) {
        return new ModelClient.Reply(
            new ModelMessage.AssistantMessage(text, List.of(), null),
            "stop",
            ModelClient.Usage.ZERO);
    }

    private static ModelClient.Reply toolCall(String id, String name, String argsJson) {
        return new ModelClient.Reply(
            new ModelMessage.AssistantMessage(
                "", List.of(new ModelMessage.ToolCall(id, name, argsJson)), null),
            "tool_calls",
            ModelClient.Usage.ZERO);
    }

    private static final class Fixture {
        final Long projectId = TestIds.next();
        final Long topicId = TestIds.next();
        final Long directId = TestIds.next();
        final Long actorId = TestIds.next();
        final Long agentId = TestIds.next();
        final Long defaultWorkspaceId = TestIds.next();

        final ModelClient model = mock(ModelClient.class, CALLS_REAL_METHODS);
        final ProjectAccessService access = mock(ProjectAccessService.class);
        final TopicService topics = mock(TopicService.class);
        final ChatHistoryService history = mock(ChatHistoryService.class);
        final AttachmentService attachments = mock(AttachmentService.class);
        final WorkspaceService workspaceService = mock(WorkspaceService.class);
        final ProjectMemoryService projectMemory;
        final AgentStreamService streams;
        final AgentChatService chatService;

        final Map<Long, AgentRunEntity> runStore = new ConcurrentHashMap<>();
        final List<AgentRunToolEntity> toolRows = new CopyOnWriteArrayList<>();
        final AtomicReference<java.util.function.Consumer<Long>> onChildCreated = new AtomicReference<>();

        Fixture(Path root, ExecutorService childExecutor, boolean isAdmin) {
            ObjectMapper json = new ObjectMapper();
            when(model.modelName()).thenReturn("test-model");
            when(access.isProjectAdmin(projectId, actorId)).thenReturn(isAdmin);

            TopicEntity topic = new TopicEntity();
            topic.setId(topicId);
            topic.setProjectId(projectId);
            topic.setName("联调 Topic");
            topic.setKind(TopicEntity.KIND_TOPIC);
            TopicEntity direct = new TopicEntity();
            direct.setId(directId);
            direct.setProjectId(projectId);
            direct.setName("私聊");
            direct.setKind(TopicEntity.KIND_DIRECT);
            when(topics.requireTopic(projectId, topicId, actorId)).thenReturn(topic);
            when(topics.requireTopicMember(projectId, topicId, actorId)).thenReturn(topic);
            when(topics.requireTopicMember(projectId, directId, actorId)).thenReturn(direct);
            when(topics.memberUserIds(topicId)).thenReturn(Set.of(actorId));
            when(topics.memberUserIds(directId)).thenReturn(Set.of(actorId));
            when(topics.members(actorId, projectId, topicId))
                .thenReturn(List.of(
                    new TopicMemberResponse(actorId.toString(), "成员", null, null, "USER", null),
                    new TopicMemberResponse(agentId.toString(), "主 Agent", null, null, "AGENT", "研发")));

            AgentEntity agent = new AgentEntity();
            agent.setId(agentId);
            agent.setProjectId(projectId);
            agent.setName("主 Agent");
            agent.setStatus(AgentEntity.STATUS_ACTIVE);
            AgentMapper agentMapper = mock(AgentMapper.class);
            when(agentMapper.selectById(agentId)).thenReturn(agent);
            when(agentMapper.selectBatchIds(any())).thenReturn(List.of(agent));
            AgentService agentService = mock(AgentService.class);
            when(agentService.requireActiveProjectAgent(projectId, agentId)).thenReturn(agent);

            // Real memory services on @TempDir
            ProjectDirectoryService directories = new ProjectDirectoryService(root.toString(), root.toString());
            MemoryDocument document = new MemoryDocument(4000);
            this.projectMemory =
                new ProjectMemoryService(access, mock(ProjectMapper.class), directories, mock(EventService.class), document);
            TopicMemoryService topicMemory =
                new TopicMemoryService(access, topics, directories, document, new TopicMemoryMetaStore());
            AgentMemoryService agentMemory =
                new AgentMemoryService(mock(ProjectMapper.class), directories, document);

            // Real plan service with in-memory mapper
            Map<String, AgentPlanEntity> planStore = new ConcurrentHashMap<>();
            AgentPlanMapper planMapper = mock(AgentPlanMapper.class);
            doAnswer(inv -> {
                Long p = inv.getArgument(0), t = inv.getArgument(1), a = inv.getArgument(2);
                String stepsJson = inv.getArgument(3);
                LocalDateTime now = inv.getArgument(4);
                planStore.compute(t + ":" + a, (k, existing) -> {
                    AgentPlanEntity e = existing == null ? new AgentPlanEntity() : existing;
                    if (existing == null) {
                        e.setId(TestIds.next());
                        e.setProjectId(p);
                        e.setTopicId(t);
                        e.setAgentId(a);
                        e.setRevision(1L);
                    } else {
                        e.setRevision(e.getRevision() + 1);
                    }
                    e.setStepsJson(stepsJson);
                    e.setUpdatedAt(now);
                    return e;
                });
                return null;
            }).when(planMapper).upsert(any(), any(), any(), any(), any());
            when(planMapper.selectByTopicAndAgent(any(), any()))
                .thenAnswer(inv -> planStore.get(inv.getArgument(0) + ":" + inv.getArgument(1)));
            AgentPlanService planService =
                new AgentPlanService(
                    planMapper, agentMapper, topics, mock(DirectConversationMapper.class), mock(RealtimeHub.class), json);

            // Real AgentStreamService capturing all agent_run_tools rows
            AgentRunMapper runMapper = mock(AgentRunMapper.class);
            when(runMapper.selectRecentRoots(any(), any(), anyBoolean(), anyInt()))
                .thenAnswer(inv -> {
                    Long p = inv.getArgument(0), t = inv.getArgument(1);
                    boolean activeOnly = inv.getArgument(2);
                    return runStore.values().stream()
                        .filter(r -> p.equals(r.getProjectId()) && t.equals(r.getTopicId()) && r.getParentRunId() == null)
                        .filter(r -> !activeOnly || r.getStatus() == RunStatus.RUNNING || r.getStatus() == RunStatus.CANCELLING)
                        .sorted(Comparator.comparing(AgentRunEntity::getCreatedAt).reversed())
                        .toList();
                });
            when(runMapper.selectChildrenByParentIds(any())).thenAnswer(inv -> {
                List<Long> parentIds = inv.getArgument(0);
                return runStore.values().stream()
                    .filter(r -> r.getParentRunId() != null && parentIds.contains(r.getParentRunId()))
                    .toList();
            });
            AgentRunToolMapper toolMapper = mock(AgentRunToolMapper.class);
            when(toolMapper.insert(any(AgentRunToolEntity.class))).thenAnswer(inv -> {
                AgentRunToolEntity row = inv.getArgument(0);
                row.setId((long) toolRows.size() + 1);
                toolRows.add(row);
                return 1;
            });
            doAnswer(inv -> {
                Long runId = inv.getArgument(0);
                String callId = inv.getArgument(1);
                for (AgentRunToolEntity row : toolRows) {
                    if (row.getRunId().equals(runId)
                        && row.getToolCallId().equals(callId)
                        && AgentRunToolEntity.STATE_RUNNING.equals(row.getState())) {
                        row.setState(inv.getArgument(2));
                        row.setErrorCode(inv.getArgument(3));
                        row.setOutput(inv.getArgument(4));
                        row.setFinishedAt(inv.getArgument(5));
                    }
                }
                return null;
            }).when(toolMapper).finish(any(), any(), any(), any(), any(), any());
            when(toolMapper.byRunIds(any())).thenAnswer(inv -> {
                List<Long> ids = inv.getArgument(0);
                return toolRows.stream().filter(r -> ids.contains(r.getRunId())).toList();
            });

            WorkspaceEntity defaultWs = new WorkspaceEntity();
            defaultWs.setId(defaultWorkspaceId);
            defaultWs.setProjectId(projectId);
            defaultWs.setTopicId(topicId);
            WorkspaceMapper workspaceMapper = mock(WorkspaceMapper.class);
            when(workspaceMapper.selectById(defaultWorkspaceId)).thenReturn(defaultWs);
            when(workspaceMapper.selectBatchIds(any())).thenReturn(List.of(defaultWs));
            when(workspaceService.findByTopic(eq(projectId), anyLong()))
                .thenReturn(java.util.Optional.of(defaultWs));
            when(workspaceService.ensureForTopic(eq(projectId), anyLong())).thenReturn(defaultWs);
            when(workspaceService.require(projectId, defaultWorkspaceId)).thenReturn(defaultWs);

            this.streams =
                new AgentStreamService(
                    runMapper, toolMapper, topics, mock(RealtimeHub.class), agentMapper, workspaceMapper, access, planService);

            AgentRunService runService = mock(AgentRunService.class);
            when(runService.startRoot(any(), any(), any(), any(), any(), any(), any())).thenAnswer(inv -> {
                AgentRunEntity run = new AgentRunEntity();
                run.setId(TestIds.next());
                run.setAgentId(inv.getArgument(0));
                run.setProjectId(inv.getArgument(1));
                run.setTopicId(inv.getArgument(2));
                run.setTriggerMessageId(inv.getArgument(3));
                run.setCreatedBy(inv.getArgument(4));
                run.setInstruction(inv.getArgument(5));
                run.setStatus(RunStatus.RUNNING);
                run.setRounds(0);
                run.setCreatedAt(LocalDateTime.now(ZoneOffset.UTC));
                runStore.put(run.getId(), run);
                return run;
            });
            when(runService.startChild(any(), any(), any())).thenAnswer(inv -> {
                AgentRunEntity parent = inv.getArgument(0);
                AgentRunEntity child = new AgentRunEntity();
                child.setId(TestIds.next());
                child.setProjectId(parent.getProjectId());
                child.setTopicId(parent.getTopicId());
                child.setAgentId(parent.getAgentId());
                child.setParentRunId(parent.getId());
                child.setWorkspaceId(inv.getArgument(2));
                child.setCreatedBy(parent.getCreatedBy());
                child.setStatus(RunStatus.RUNNING);
                child.setCreatedAt(LocalDateTime.now(ZoneOffset.UTC));
                runStore.put(child.getId(), child);
                if (onChildCreated.get() != null) {
                    onChildCreated.get().accept(child.getId());
                }
                return child;
            });
            doAnswer(inv -> {
                AgentRunEntity child = inv.getArgument(0);
                child.setStatus(inv.getArgument(1));
                child.setResult(inv.getArgument(2));
                child.setRounds(inv.getArgument(3));
                return null;
            }).when(runService).finish(any(), any(), any(), anyInt());
            doAnswer(inv -> {
                AgentRunEntity run = inv.getArgument(0);
                run.setStatus(inv.getArgument(1));
                run.setResult(inv.getArgument(2));
                run.setRounds(inv.getArgument(3));
                run.setFinishedAt(LocalDateTime.now(ZoneOffset.UTC));
                runStore.put(run.getId(), run);
                return null;
            }).when(runService).finishRoot(any(), any(), any(), anyInt());

            when(model.contextWindow()).thenReturn(AiModelProperties.DEFAULT_CONTEXT_WINDOW);
            when(history.recentMessages(any(), any(), any(), anyInt())).thenReturn(List.of());
            SkillService skills = mock(SkillService.class);
            when(skills.publishedCatalog(any(), any())).thenReturn(List.of());

            WorkspaceRepositoryService repoService = mock(WorkspaceRepositoryService.class);
            BriefingService briefing =
                new BriefingService(
                    topics,
                    history,
                    skills,
                    projectMemory,
                    topicMemory,
                    agentMemory,
                    planService,
                    workspaceService,
                    repoService,
                    java.time.Clock.systemUTC());

            // Migrated plain-text ToolOutput coding tool (CodingTools -> SandboxFiles)
            SandboxFiles files = mock(SandboxFiles.class);
            when(files.readFile(eq(defaultWorkspaceId), eq("src/App.java"), anyInt(), anyInt(), anyInt()))
                .thenReturn(ToolOutput.ok("class App {}\n"));
            when(files.readFile(eq(defaultWorkspaceId), eq("missing.java"), anyInt(), anyInt(), anyInt()))
                .thenReturn(ToolOutput.error("TOOL_PATH_INVALID", "File not found"));

            McpToolCallbacks mcp = mock(McpToolCallbacks.class);
            ToolCallback mcpProbe =
                ToolCallback.of(
                    "mcp_probe",
                    "MCP probe",
                    JsonNodeFactory.instance.objectNode(),
                    false,
                    args ->
                        args.contains("fail")
                            ? ToolOutput.error("MCP_PROBE_FAIL", "probe failed")
                            : ToolOutput.ok("probe ok"));
            when(mcp.forRun(any(), any(), any())).thenReturn(List.of(mcpProbe));

            this.chatService =
                qg.qgent.harness.runtime.AgentChatFixtures.create(
                    new GitHubCapability(mock(SandboxCommands.class), mock(GitHubRepositoryService.class)),
                    mock(SandboxCommands.class),
                    workspaceService,
                    repoService,
                    new AgentLoop(model, HarnessMetrics.noop(), 10, 4, Duration.ofSeconds(15)),
                    json,
                    briefing,
                    skills,
                    history,
                    mock(MessageService.class),
                    runService,
                    streams,
                    mock(SandboxSessionManager.class),
                    files,
                    attachments,
                    projectMemory,
                    topicMemory,
                    agentMemory,
                    agentService,
                    mock(AgentApplicationService.class),
                    access,
                    mcp,
                    childExecutor,
                    4,
                    HarnessMetrics.noop(),
                    planService);
        }

        AgentChatService.TaskRun topicTask() {
            return AgentChatService.TaskRun.forTask(agentId, projectId, topicId, actorId, false);
        }

        AgentChatService.TaskRun directTask() {
            return AgentChatService.TaskRun.forTask(agentId, projectId, directId, actorId, true);
        }
    }
}
