package qg.qgent.memory.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import qg.qgent.chat.entity.TopicEntity;
import qg.qgent.chat.entity.MessageEntity;
import qg.qgent.chat.mapper.TopicMapper;
import qg.qgent.chat.mapper.MessageMapper;
import qg.qgent.chat.mapper.view.TopicLatestSequenceRow;
import qg.qgent.chat.service.TopicService;
import qg.qgent.chat.service.MessageService;
import qg.qgent.harness.model.ModelClient;
import qg.qgent.memory.config.TopicMemoryProperties;
import qg.qgent.project.service.ProjectAccessService;
import qg.qgent.project.storage.ProjectDirectoryService;
import qg.qgent.support.TestIds;

/** Topic 记忆提炼：三档触发、水位推进、乐观锁冲突、失败退避与翻页扫描。 */
class TopicMemoryExtractionServiceTest {

    private static final int MIN_MESSAGES = 3;
    private static final int IDLE_MINUTES = 15;
    private static final int STALE_MIN_MESSAGES = 2;
    private static final int STALE_IDLE_MINUTES = 240;
    private static final int FORCE_MESSAGES = 8;
    private static final int MAX_ATTEMPTS = 2;
    private static final int RETRY_DELAY_MINUTES = 5;
    private static final int MAX_MESSAGES_PER_RUN = 200;
    private static final int SCAN_PAGE_SIZE = 20;
    private static final Long AGENT_ID = 4242L;

    @TempDir Path root;

    private final TopicMapper groups = mock(TopicMapper.class);
    private final MessageMapper chatMessages = mock(MessageMapper.class);
    private final MessageService chat = mock(MessageService.class);
    private final ModelClient model = mock(ModelClient.class);
    private final Executor executor = Runnable::run;
    private final MemoryDocument document = new MemoryDocument(12000);
    private final Map<Long, Long> latestSequences = new HashMap<>();
    private final TopicMemoryMetaStore metaStore = spy(new TopicMemoryMetaStore());
    private TopicMemoryService memories;
    private TopicMemoryExtractionService service;

    @BeforeEach
    void setUp() {
        memories =
                new TopicMemoryService(
                        mock(ProjectAccessService.class),
                        mock(TopicService.class),
                        new ProjectDirectoryService(root.toString(), root.toString()),
                        document,
                        metaStore);
        when(chatMessages.selectLatestSequencesByTopicIds(anyList()))
                .thenAnswer(
                        invocation -> {
                            List<Long> topicIds = invocation.getArgument(0);
                            return topicIds.stream()
                                    .filter(id -> latestSequences.getOrDefault(id, 0L) > 0)
                                    .map(id -> latestSequence(id, latestSequences.get(id)))
                                    .toList();
                        });
        when(chat.agentInstruction(any()))
                .thenAnswer(invocation -> ((MessageEntity) invocation.getArgument(0)).getContent());
        service =
                new TopicMemoryExtractionService(
                        groups,
                        chatMessages,
                        chat,
                        memories,
                        model,
                        executor,
                        properties(),
                        document);
    }

    @Test
    void unreadableWorkerMetadataDoesNotPreventRetry() throws Exception {
        Long project = TestIds.next(), topic = TestIds.next();
        givenTopic(project, topic, minutesAgo(20), List.of(message(topic, 1, 7L, "结论")));
        Path path = corruptMetadata(project, topic);
        when(model.complete(any(), any())).thenReturn("# Topic 记忆");

        service.extract(project, topic);
        verify(model, times(0)).complete(any(), any());
        java.nio.file.Files.delete(path);
        service.extract(project, topic);

        assertThat(memories.meta(project, topic).lastProcessedSequence()).isEqualTo(1);
    }

    @Test
    void coldScanBacksOffMalformedMetadataAndStillExtractsTheFollowingTopic() throws Exception {
        Long project = TestIds.next(), corrupt = TestIds.next(), healthy = TestIds.next();
        givenTopic(project, healthy, minutesAgo(20), List.of(
            message(healthy, 1, 7L, "一"), message(healthy, 2, 7L, "二"), message(healthy, 3, 7L, "三")));
        var corruptTopic = new TopicEntity();
        corruptTopic.setId(corrupt);
        corruptTopic.setProjectId(project);
        when(groups.selectTopicsForMemoryScan(null, SCAN_PAGE_SIZE)).thenAnswer(invocation -> {
            var healthyTopic = new TopicEntity();
            healthyTopic.setId(healthy);
            healthyTopic.setProjectId(project);
            healthyTopic.setLastMessageAt(minutesAgo(20));
            return List.of(corruptTopic, healthyTopic);
        });
        latestSequences.put(corrupt, 3L);
        Path path = corruptMetadata(project, corrupt);
        when(model.complete(any(), any())).thenReturn("# Topic 记忆");

        service.scan();
        service.scan();

        verify(metaStore, times(1)).read(path.getParent());
        assertThat(memories.meta(project, healthy).lastProcessedSequence()).isEqualTo(3);
        verify(model, times(1)).complete(any(), any());
    }

    private Path corruptMetadata(Long project, Long topic) throws java.io.IOException {
        Path directory = root.resolve(project.toString()).resolve("topics").resolve(topic.toString());
        java.nio.file.Files.createDirectories(directory);
        return java.nio.file.Files.writeString(directory.resolve("memory-meta.json"), "{");
    }

    @Test
    void extractsWhenRegularThresholdAndIdleTimeAreMet() {
        Long projectId = TestIds.next();
        Long topicId = TestIds.next();
        List<MessageEntity> messages =
                List.of(
                        message(topicId, 1, 7L, "先做邮箱登录"),
                        message(topicId, 2, 7L, "同意"),
                        message(topicId, 3, null, "结论：邮箱登录"));
        givenTopic(projectId, topicId, minutesAgo(20), messages);
        when(model.complete(any(), any())).thenReturn("# Topic 记忆\n- [2026-08-18] 结论：邮箱登录");

        service.scan();

        assertThat(memories.read(projectId, topicId).content())
                .isEqualTo("# Topic 记忆\n- [2026-08-18] 结论：邮箱登录");
        TopicMemoryMeta meta = memories.meta(projectId, topicId);
        assertThat(meta.lastProcessedSequence()).isEqualTo(3);
        assertThat(meta.revision()).isEqualTo(1);
        ArgumentCaptor<String> prompt = ArgumentCaptor.forClass(String.class);
        verify(model).complete(any(), prompt.capture());
        // 群里有多个 Agent：发言按发送者 ID 标注，不能一律当成默认 Agent。
        assertThat(prompt.getValue())
                .contains("先做邮箱登录", "用户 7：同意", "Agent " + AGENT_ID + "：结论：邮箱登录")
                .doesNotContain("Qgent");
    }

    @Test
    void waitsForIdleTimeBeforeExtracting() {
        Long projectId = TestIds.next();
        Long topicId = TestIds.next();
        givenTopic(
                projectId,
                topicId,
                minutesAgo(1),
                List.of(
                        message(topicId, 1, 7L, "a"),
                        message(topicId, 2, 7L, "b"),
                        message(topicId, 3, 7L, "c")));

        service.scan();

        verifyNoInteractions(model);
        assertThat(memories.meta(projectId, topicId).lastProcessedSequence()).isZero();
    }

    @Test
    void waitsForMoreMessagesWhileTheDiscussionIsStillRecent() {
        Long projectId = TestIds.next();
        Long topicId = TestIds.next();
        // 达到长闲置下限的消息数，但静默时间远不到 4 小时：等常规门槛
        givenTopic(
                projectId,
                topicId,
                minutesAgo(30),
                List.of(message(topicId, 1, 7L, "a"), message(topicId, 2, 7L, "b")));

        service.scan();

        verifyNoInteractions(model);
    }

    @Test
    void longIdleFallbackExtractsFewNewMessagesAfterHoursOfSilence() {
        Long projectId = TestIds.next();
        Long topicId = TestIds.next();
        givenTopic(
                projectId,
                topicId,
                minutesAgo(STALE_IDLE_MINUTES + 60),
                List.of(message(topicId, 1, 7L, "a"), message(topicId, 2, 7L, "b")));
        when(model.complete(any(), any())).thenReturn("# 长闲置提炼");

        service.scan();

        verify(model).complete(any(), any());
        assertThat(memories.read(projectId, topicId).content()).isEqualTo("# 长闲置提炼");
        assertThat(memories.meta(projectId, topicId).lastProcessedSequence()).isEqualTo(2);
    }

    @Test
    void activeUpperBoundExtractsWithoutWaitingForIdleTime() {
        Long projectId = TestIds.next();
        Long topicId = TestIds.next();
        List<MessageEntity> messages = new ArrayList<>();
        for (long sequence = 1; sequence <= FORCE_MESSAGES; sequence++) {
            messages.add(message(topicId, sequence, 7L, "消息 " + sequence));
        }
        // 群里刚刚还在说话，按常规规则还没到静默时间；活跃上限直接触发。
        givenTopic(projectId, topicId, minutesAgo(0), messages);
        when(model.complete(any(), any())).thenReturn("# 活跃上限提炼");

        service.scan();

        verify(model).complete(any(), any());
        assertThat(memories.meta(projectId, topicId).lastProcessedSequence())
                .isEqualTo(FORCE_MESSAGES);
    }

    @Test
    void groupsWithoutNewMessagesAreSkipped() {
        Long projectId = TestIds.next();
        Long topicId = TestIds.next();
        memories.writeByAgent(projectId, topicId, "# 已提炼");
        memories.writeIfRevisionMatches(projectId, topicId, 1, "# 已提炼", 5);
        givenTopic(
                projectId,
                topicId,
                minutesAgo(60),
                List.of(message(topicId, 5, 7L, "已经提炼过")));

        service.scan();

        verifyNoInteractions(model);
    }

    @Test
    void scansLatestSequencesOncePerPageAndSkipsDiskForKnownUnchangedTopics() throws Exception {
        Long projectId = TestIds.next();
        Long firstTopic = TestIds.next();
        Long secondTopic = TestIds.next();
        memories.writeIfRevisionMatches(projectId, firstTopic, 0, "# 第一份记忆", 2);
        memories.writeIfRevisionMatches(projectId, secondTopic, 0, "# 第二份记忆", 4);
        latestSequences.put(firstTopic, 2L);
        latestSequences.put(secondTopic, 4L);
        when(groups.selectTopicsForMemoryScan(any(), anyInt()))
                .thenReturn(
                        List.of(
                                group(projectId, firstTopic, minutesAgo(60)),
                                group(projectId, secondTopic, minutesAgo(50))));

        service.scan();

        // 改写元数据文件为无效内容：第二轮若仍逐 Topic 读盘，会在解析时失败。
        Files.writeString(metaFile(projectId, firstTopic), "not-json", StandardCharsets.UTF_8);
        Files.writeString(metaFile(projectId, secondTopic), "not-json", StandardCharsets.UTF_8);

        service.scan();

        verify(chatMessages, times(2))
                .selectLatestSequencesByTopicIds(List.of(firstTopic, secondTopic));
        verifyNoInteractions(model);
    }

    @Test
    void reclaimsVanishedTopicsAndReloadsMetadataWhenTheyAppearAgain() {
        Long projectId = TestIds.next();
        Long keptTopic = TestIds.next();
        Long vanishedTopic = TestIds.next();
        memories.writeIfRevisionMatches(projectId, keptTopic, 0, "# 保留", 2);
        memories.writeIfRevisionMatches(projectId, vanishedTopic, 0, "# 已删除", 2);
        latestSequences.put(keptTopic, 2L);
        latestSequences.put(vanishedTopic, 2L);
        TopicEntity kept = group(projectId, keptTopic, minutesAgo(60));
        TopicEntity vanished = group(projectId, vanishedTopic, minutesAgo(60));
        when(groups.selectTopicsForMemoryScan(any(), anyInt()))
                .thenReturn(List.of(kept, vanished))
                .thenReturn(List.of(kept))
                .thenReturn(List.of(kept, vanished));
        clearInvocations(metaStore);

        service.scan();
        verify(metaStore, times(2)).read(any(Path.class));

        service.scan();
        verify(metaStore, times(2)).read(any(Path.class));

        service.scan();
        verify(metaStore, times(3)).read(any(Path.class));
        verifyNoInteractions(model);
    }

    @Test
    void topicWithoutMessagesDoesNotCreateProjectDirectoryOrReadMetadata() {
        Long projectId = TestIds.next();
        Long topicId = TestIds.next();
        when(groups.selectTopicsForMemoryScan(any(), anyInt()))
                .thenReturn(List.of(group(projectId, topicId, null)));

        service.scan();

        verify(chatMessages).selectLatestSequencesByTopicIds(List.of(topicId));
        assertThat(root.resolve(projectId.toString())).doesNotExist();
        verifyNoInteractions(model);
    }

    @Test
    void waitingTopicIsExtractedWhenIdleThresholdIsReachedLater() {
        Long projectId = TestIds.next();
        Long topicId = TestIds.next();
        givenTopic(projectId, topicId, minutesAgo(1), threeMessages(topicId));
        when(groups.selectTopicsForMemoryScan(any(), anyInt()))
                .thenReturn(List.of(group(projectId, topicId, minutesAgo(1))))
                .thenReturn(List.of(group(projectId, topicId, minutesAgo(20))));

        service.scan();
        verifyNoInteractions(model);
        assertThat(root.resolve(projectId.toString())).doesNotExist();

        when(model.complete(any(), any())).thenReturn("# Topic 记忆");
        service.scan();

        verify(model).complete(any(), any());
        assertThat(memories.meta(projectId, topicId).lastProcessedSequence()).isEqualTo(3);
    }

    @Test
    void rejectedSubmissionDoesNotMarkTopicAsProcessed() {
        Long projectId = TestIds.next();
        Long topicId = TestIds.next();
        givenTopic(projectId, topicId, minutesAgo(20), threeMessages(topicId));
        when(model.complete(any(), any())).thenReturn("# Topic 记忆");
        AtomicInteger submissions = new AtomicInteger();
        Executor retrying =
                task -> {
                    if (submissions.getAndIncrement() == 0) {
                        throw new RejectedExecutionException("队列已满");
                    }
                    task.run();
                };
        TopicMemoryExtractionService retryingService =
                new TopicMemoryExtractionService(
                        groups,
                        chatMessages,
                        chat,
                        memories,
                        model,
                        retrying,
                        properties(),
                        document);

        retryingService.scan();

        assertThat(memories.meta(projectId, topicId).lastProcessedSequence()).isZero();

        retryingService.scan();

        verify(model).complete(any(), any());
        assertThat(memories.meta(projectId, topicId).lastProcessedSequence()).isEqualTo(3);
    }

    @Test
    void discardsResultWhenAgentEditedMemoryDuringExtraction() {
        Long projectId = TestIds.next();
        Long topicId = TestIds.next();
        memories.writeByAgent(projectId, topicId, "## Topic 内决策与规范\n- 旧结论");
        givenTopic(
                projectId,
                topicId,
                minutesAgo(20),
                List.of(
                        message(topicId, 1, 7L, "a"),
                        message(topicId, 2, 7L, "b"),
                        message(topicId, 3, 7L, "c")));
        // 提炼调用模型期间，Agent 直接改了Topic 记忆：旧提炼结果不能覆盖它。
        when(model.complete(any(), any()))
                .thenAnswer(
                        invocation -> {
                            memories.edit(
                                    projectId,
                                    topicId,
                                    "## Topic 内决策与规范\n- 旧结论",
                                    "## Topic 内决策与规范\n- [2026-08-18] 新结论");
                            return "# 模型整理结果";
                        });

        service.scan();

        assertThat(memories.read(projectId, topicId).content())
                .isEqualTo("## Topic 内决策与规范\n- [2026-08-18] 新结论");
        assertThat(memories.meta(projectId, topicId).lastProcessedSequence()).isZero();
    }

    @Test
    void nextRunOnlySendsMessagesAboveTheSavedWatermark() {
        Long projectId = TestIds.next();
        Long topicId = TestIds.next();
        memories.writeIfRevisionMatches(projectId, topicId, 0, "# 已提炼到第 3 条", 3);
        List<MessageEntity> newMessages =
                List.of(
                        message(topicId, 4, 7L, "a"),
                        message(topicId, 5, 7L, "b"),
                        message(topicId, 6, 7L, "c"));
        givenTopic(projectId, topicId, minutesAgo(20), newMessages);
        when(model.complete(any(), any())).thenReturn("# 已提炼到第 6 条");

        service.scan();

        ArgumentCaptor<String> prompt = ArgumentCaptor.forClass(String.class);
        verify(model).complete(any(), prompt.capture());
        assertThat(prompt.getValue()).contains("已提炼到第 3 条", "用户 7：a", "用户 7：c");
        verify(chatMessages)
                .selectAfterSequence(eq(topicId), eq(3L), eq(MAX_MESSAGES_PER_RUN));
        assertThat(memories.meta(projectId, topicId).lastProcessedSequence()).isEqualTo(6);
    }

    @Test
    void failureKeepsPreviousMemoryAndWatermark() {
        Long projectId = TestIds.next();
        Long topicId = TestIds.next();
        memories.writeByAgent(projectId, topicId, "# 旧Topic 记忆");
        givenTopic(
                projectId,
                topicId,
                minutesAgo(20),
                List.of(
                        message(topicId, 1, 7L, "a"),
                        message(topicId, 2, 7L, "b"),
                        message(topicId, 3, 7L, "c")));
        when(model.complete(any(), any())).thenThrow(new IllegalStateException("模型调用超时"));

        service.scan();

        assertThat(memories.read(projectId, topicId).content()).isEqualTo("# 旧Topic 记忆");
        assertThat(memories.meta(projectId, topicId).lastProcessedSequence()).isZero();
    }

    @Test
    void waitsForRetryDelayAfterFailure() {
        Long projectId = TestIds.next();
        Long topicId = TestIds.next();
        givenTopic(
                projectId,
                topicId,
                minutesAgo(20),
                List.of(
                        message(topicId, 1, 7L, "a"),
                        message(topicId, 2, 7L, "b"),
                        message(topicId, 3, 7L, "c")));
        when(model.complete(any(), any())).thenThrow(new IllegalStateException("模型调用超时"));

        service.scan();
        service.scan();

        // 失败后 5 分钟内不重试，避免连续失败刷爆模型调用。
        verify(model, times(1)).complete(any(), any());
    }

    @Test
    void givesUpAfterMaxAttemptsUntilNewMessagesArrive() {
        Long projectId = TestIds.next();
        Long topicId = TestIds.next();
        // 重试间隔设为 0，只验证连续失败上限；新消息到来后重新允许提炼。
        TopicMemoryProperties noDelay = properties();
        noDelay.setRetryDelayMinutes(0);
        TopicMemoryExtractionService eager =
                new TopicMemoryExtractionService(
                        groups, chatMessages, chat, memories, model, executor, noDelay, document);
        givenTopic(
                projectId,
                topicId,
                minutesAgo(20),
                List.of(
                        message(topicId, 1, 7L, "a"),
                        message(topicId, 2, 7L, "b"),
                        message(topicId, 3, 7L, "c")));
        when(model.complete(any(), any())).thenThrow(new IllegalStateException("模型调用超时"));

        eager.scan();
        eager.scan();
        eager.scan();

        verify(model, times(MAX_ATTEMPTS)).complete(any(), any());

        latestSequences.put(topicId, 4L);
        when(chatMessages.selectAfterSequence(eq(topicId), anyLong(), anyInt()))
                .thenReturn(
                        List.of(
                                message(topicId, 1, 7L, "a"),
                                message(topicId, 2, 7L, "b"),
                                message(topicId, 3, 7L, "c"),
                                message(topicId, 4, 7L, "d")));
        // 之前的行为是抛异常，只能用 doReturn 覆盖，避免在打桩时再次抛错。
        doReturn("# 恢复后的Topic 记忆").when(model).complete(any(), any());

        eager.scan();

        assertThat(memories.read(projectId, topicId).content()).isEqualTo("# 恢复后的Topic 记忆");
    }

    @Test
    void rendersSystemMessagesWithoutUserPlaceholder() {
        Long projectId = TestIds.next();
        Long topicId = TestIds.next();
        MessageEntity system = message(topicId, 1, null, "群已创建");
        system.setSenderType("SYSTEM");
        givenTopic(
                projectId,
                topicId,
                minutesAgo(20),
                List.of(system, message(topicId, 2, 7L, "b"), message(topicId, 3, 7L, "c")));
        when(model.complete(any(), any())).thenReturn("# Topic 记忆");

        service.scan();

        ArgumentCaptor<String> prompt = ArgumentCaptor.forClass(String.class);
        verify(model).complete(any(), prompt.capture());
        assertThat(prompt.getValue()).contains("系统：群已创建").doesNotContain("用户 null");
    }

    @Test
    void promptRequiresFixedSectionsAndCompression() {
        Long projectId = TestIds.next();
        Long topicId = TestIds.next();
        givenTopic(
                projectId,
                topicId,
                minutesAgo(20),
                List.of(
                        message(topicId, 1, 7L, "a"),
                        message(topicId, 2, 7L, "b"),
                        message(topicId, 3, 7L, "c")));
        when(model.complete(any(), any())).thenReturn("# Topic 记忆");

        service.scan();

        ArgumentCaptor<String> system = ArgumentCaptor.forClass(String.class);
        verify(model).complete(system.capture(), any());
        assertThat(system.getValue())
                .contains("## Topic 内决策与规范", "## 成员要求与偏好", "## 当前进行中", "[YYYY-MM-DD]")
                .contains("整理与压缩", "删除", "没有内容的分区不要输出标题", "NONE");
    }

    @Test
    void writesEmptyMemoryAndAdvancesWatermarkWhenModelReturnsNone() {
        Long projectId = TestIds.next();
        Long topicId = TestIds.next();
        givenTopic(
                projectId,
                topicId,
                minutesAgo(20),
                List.of(
                        message(topicId, 1, 7L, "你好"),
                        message(topicId, 2, 7L, "在吗"),
                        message(topicId, 3, 7L, "没事了")));
        when(model.complete(any(), any())).thenReturn("NONE");

        service.scan();

        assertThat(memories.read(projectId, topicId).content()).isEmpty();
        assertThat(memories.meta(projectId, topicId).lastProcessedSequence()).isEqualTo(3);
    }

    @Test
    void stripsModelCodeFenceBeforeWritingMemory() {
        Long projectId = TestIds.next();
        Long topicId = TestIds.next();
        givenTopic(
                projectId,
                topicId,
                minutesAgo(20),
                List.of(
                        message(topicId, 1, 7L, "a"),
                        message(topicId, 2, 7L, "b"),
                        message(topicId, 3, 7L, "c")));
        when(model.complete(any(), any())).thenReturn("```markdown\n# Topic 记忆\n```");

        service.scan();

        assertThat(memories.read(projectId, topicId).content()).isEqualTo("# Topic 记忆");
    }

    @Test
    void blankModelReplyFailsWithoutAdvancingProgress() {
        Long projectId = TestIds.next();
        Long topicId = TestIds.next();
        givenTopic(
                projectId,
                topicId,
                minutesAgo(20),
                List.of(
                        message(topicId, 1, 7L, "a"),
                        message(topicId, 2, 7L, "b"),
                        message(topicId, 3, 7L, "c")));
        when(model.complete(any(), any())).thenReturn("   ");

        service.scan();

        assertThat(memories.meta(projectId, topicId).lastProcessedSequence()).isZero();
        assertThat(memories.read(projectId, topicId).content()).isEmpty();
    }

    @Test
    void scanContinuesWhenExtractionQueueIsFull() {
        Long projectId = TestIds.next();
        Long topicId = TestIds.next();
        Long otherTopic = TestIds.next();
        givenTopic(projectId, topicId, minutesAgo(20), threeMessages(topicId));
        givenTopic(projectId, otherTopic, minutesAgo(19), threeMessages(otherTopic));
        when(groups.selectTopicsForMemoryScan(any(), anyInt()))
                .thenReturn(
                        List.of(
                                group(projectId, topicId, minutesAgo(20)),
                                group(projectId, otherTopic, minutesAgo(19))));
        Executor rejecting =
                task -> {
                    throw new RejectedExecutionException("队列已满");
                };
        TopicMemoryExtractionService fullQueue =
                new TopicMemoryExtractionService(
                        groups, chatMessages, chat, memories, model, rejecting, properties(), document);

        assertThatCode(fullQueue::scan).doesNotThrowAnyException();
        // 队列拒绝时没有开始提炼，组状态保持可重试。
        verifyNoInteractions(model);
    }

    @Test
    void findsWorkBeyondTheFirstPageOfAlreadyProcessedTopics() {
        Long projectId = TestIds.next();
        // 一整页已提炼完的安静群排在前面；只读一页的实现永远看不到后面的群
        List<TopicEntity> quiet = new ArrayList<>();
        for (long topicId = 1; topicId <= SCAN_PAGE_SIZE; topicId++) {
            TopicEntity group = group(projectId, topicId, minutesAgo(30));
            quiet.add(group);
            latestSequences.put(topicId, 2L);
            memories.writeIfRevisionMatches(projectId, topicId, 0, "# 已提炼", 2);
        }
        Long activeTopicId = 100L;
        TopicEntity active = group(projectId, activeTopicId, minutesAgo(20));
        latestSequences.put(activeTopicId, 3L);
        when(chatMessages.selectAfterSequence(eq(activeTopicId), eq(0L), anyInt()))
                .thenReturn(threeMessages(activeTopicId));
        when(groups.selectTopicsForMemoryScan(any(), anyInt())).thenReturn(quiet).thenReturn(List.of(active));
        when(model.complete(any(), any())).thenReturn("# Topic 记忆");

        service.scan();

        // 第一页没有活可干的群，仍要按游标继续翻页，才能提炼后面的群
        verify(groups, times(2)).selectTopicsForMemoryScan(any(), anyInt());
        verify(model).complete(any(), any());
        assertThat(memories.meta(projectId, activeTopicId).lastProcessedSequence()).isEqualTo(3);
    }

    private void givenTopic(
            Long projectId,
            Long topicId,
            LocalDateTime lastMessageAt,
            List<MessageEntity> messages) {
        long latest = messages.stream()
                .mapToLong(MessageEntity::getSequenceNo)
                .max()
                .orElse(0);
        when(groups.selectTopicsForMemoryScan(any(), anyInt()))
                .thenReturn(List.of(group(projectId, topicId, lastMessageAt)));
        latestSequences.put(topicId, latest);
        when(chatMessages.selectAfterSequence(eq(topicId), anyLong(), anyInt()))
                .thenReturn(messages);
    }

    private TopicLatestSequenceRow latestSequence(Long topicId, long sequence) {
        TopicLatestSequenceRow row = new TopicLatestSequenceRow();
        row.setTopicId(topicId);
        row.setLatestSequence(sequence);
        return row;
    }

    private Path metaFile(Long projectId, Long topicId) {
        return root.resolve(projectId.toString())
                .resolve("topics")
                .resolve(topicId.toString())
                .resolve("memory-meta.json");
    }

    private TopicMemoryProperties properties() {
        TopicMemoryProperties properties = new TopicMemoryProperties();
        properties.setMinMessages(MIN_MESSAGES);
        properties.setIdleMinutes(IDLE_MINUTES);
        properties.setStaleMinMessages(STALE_MIN_MESSAGES);
        properties.setStaleIdleMinutes(STALE_IDLE_MINUTES);
        properties.setForceMessages(FORCE_MESSAGES);
        properties.setMaxAttempts(MAX_ATTEMPTS);
        properties.setRetryDelayMinutes(RETRY_DELAY_MINUTES);
        properties.setMaxMessagesPerRun(MAX_MESSAGES_PER_RUN);
        properties.setScanPageSize(SCAN_PAGE_SIZE);
        return properties;
    }

    private TopicEntity group(Long projectId, Long topicId, LocalDateTime lastMessageAt) {
        TopicEntity group = new TopicEntity();
        group.setId(topicId);
        group.setProjectId(projectId);
        group.setKind(TopicEntity.KIND_TOPIC);
        group.setLastMessageAt(lastMessageAt);
        return group;
    }

    private List<MessageEntity> threeMessages(Long topicId) {
        return List.of(
                message(topicId, 1, 7L, "a"),
                message(topicId, 2, 7L, "b"),
                message(topicId, 3, 7L, "c"));
    }

    private LocalDateTime minutesAgo(int minutes) {
        return LocalDateTime.now(ZoneOffset.UTC).minusMinutes(minutes);
    }

    private MessageEntity message(Long topicId, long sequence, Long authorUserId, String text) {
        MessageEntity message = new MessageEntity();
        message.setTopicId(topicId);
        message.setSequenceNo(sequence);
        message.setAuthorUserId(authorUserId);
        message.setSenderType(authorUserId == null ? "AGENT" : "USER");
        message.setSenderAgentId(authorUserId == null ? AGENT_ID : null);
        message.setMessageType("TEXT");
        message.setContent(text);
        return message;
    }
}
