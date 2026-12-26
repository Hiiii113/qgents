package qg.qgent.memory.service;

import qg.qgent.chat.service.ConversationState;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.baomidou.mybatisplus.core.conditions.AbstractWrapper;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import org.apache.ibatis.mapping.BoundSql;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.springframework.context.ApplicationEventPublisher;
import qg.qgent.agent.entity.AgentEntity;
import qg.qgent.agent.mapper.AgentMapper;
import qg.qgent.agent.service.AgentService;
import qg.qgent.attachment.service.AttachmentService;
import qg.qgent.chat.entity.TopicEntity;
import qg.qgent.chat.entity.MessageEntity;
import qg.qgent.chat.mapper.TopicMapper;
import qg.qgent.chat.mapper.DirectConversationMapper;
import qg.qgent.chat.mapper.TopicAgentMapper;
import qg.qgent.chat.mapper.TopicReadStateMapper;
import qg.qgent.chat.mapper.TopicUserMapper;
import qg.qgent.chat.mapper.MessageMapper;
import qg.qgent.chat.service.TopicService;
import qg.qgent.chat.service.MessageService;
import qg.qgent.chat.service.MessageViews;
import qg.qgent.harness.model.ModelClient;
import qg.qgent.memory.config.ProjectMemoryDiscoveryProperties;
import qg.qgent.notification.service.NotificationService;
import qg.qgent.project.mapper.ProjectMapper;
import qg.qgent.project.mapper.ProjectMemberMapper;
import qg.qgent.project.service.ProjectAccessService;
import qg.qgent.project.storage.ProjectDirectoryService;
import qg.qgent.realtime.service.EventService;
import qg.qgent.support.MapperTestSupport;
import qg.qgent.support.TestIds;
import qg.qgent.user.mapper.UserTopicPreferenceMapper;
import qg.qgent.user.mapper.UserMapper;

/**
 * 项目记忆发现：扫描项目内每个非私聊群、按 memory-meta.json 跳过未变更版本，
 * 建议统一由默认 Agent 发到项目默认 Topic并写明来源 Topic。
 */
class ProjectMemoryDiscoveryServiceTest {

    private static final int MAX_CHARS = 2000;
    private static final int INTERVAL_MINUTES = 1440;
    private static final int RETRY_DELAY_MINUTES = 60;
    private static final int MAX_ATTEMPTS = 3;
    private static final int BATCH_SIZE = 10;

    @TempDir Path root;

    private static MybatisConfiguration mapperConfiguration;

    private final TopicMapper chatTopics = mock(TopicMapper.class);
    private final MessageMapper messageMapper = mock(MessageMapper.class);
    private final AgentMapper agentMapper = mock(AgentMapper.class);
    private final TopicAgentMapper groupAgents = mock(TopicAgentMapper.class);
    private final ProjectMapper projects = mock(ProjectMapper.class);
    private final ProjectAccessService access = mock(ProjectAccessService.class);
    private final ApplicationEventPublisher eventPublisher = mock(ApplicationEventPublisher.class);
    private final ModelClient model = mock(ModelClient.class);
    private final MemoryDocument document = new MemoryDocument(MAX_CHARS);

    private TopicMemoryService groupMemories;
    private ProjectMemoryService projectMemories;
    private MessageService chat;
    private AgentService agents;
    private ProjectMemoryDiscoveryService service;

    /** 真实 Mapper 注册流程解析 TopicEntity 列名，lambda 条件不需要手工初始化 TableInfo。 */
    @BeforeAll
    static void registerMapperMetadata() {
        mapperConfiguration = MapperTestSupport.configuration(TopicMapper.class);
        new MybatisSqlSessionFactoryBuilder().build(mapperConfiguration);
    }

    @BeforeEach
    void setUp() {
        ProjectDirectoryService directories =
                new ProjectDirectoryService(root.toString(), root.toString());
        EventService events = mock(EventService.class);
        agents = new AgentService(agentMapper);
        TopicService chatTopicsService =
                new TopicService(
                        chatTopics,
                        mock(ProjectMemberMapper.class),
                        mock(TopicUserMapper.class),
                        messageMapper,
                        new ConversationState(messageMapper, mock(TopicReadStateMapper.class)),
                        mock(UserTopicPreferenceMapper.class),
                        access,
                        events,
                        groupAgents,
                        agents);
        chat =
                new MessageService(
                        messageMapper,
                        chatTopics,
                        mock(DirectConversationMapper.class),
                        mock(UserMapper.class),
                        chatTopicsService,
                        new ObjectMapper(),
                        events,
                        mock(NotificationService.class),
                        new MessageViews(
                                mock(UserMapper.class),
                                agentMapper,
                                mock(AttachmentService.class),
                                new ObjectMapper()),
                        eventPublisher);
        groupMemories =
                new TopicMemoryService(
                        access,
                        chatTopicsService,
                        directories,
                        document,
                        new TopicMemoryMetaStore());
        projectMemories = new ProjectMemoryService(access, projects, directories, events, document);
        service = scheduled(Runnable::run);
        when(messageMapper.nextSequence(any())).thenReturn(1L);
        when(messageMapper.insert(any(MessageEntity.class)))
                .thenAnswer(invocation -> {
                    invocation.getArgument(0, MessageEntity.class).setId(TestIds.next());
                    return 1;
                });
    }

    @Test
    void discoveredSuggestionIsPostedByTheDefaultAgentWithoutWritingProjectMemory() {
        Long project = TestIds.next(), group = TestIds.next(), agent = TestIds.next();
        groupMemories.writeByAgent(project, group, "- 议题：登录方式\n- 结论：先做邮箱登录");
        defaultTopicWithAgent(project, group, agent, "项目Topic");
        when(model.complete(any(), any())).thenReturn("- 新增：登录方式先用邮箱登录");

        service.discover(project, group);

        // Topic 记忆是唯一的提炼来源：模型拿到的是Topic 记忆正文和当前项目记忆，而不是原始聊天
        ArgumentCaptor<String> prompt = ArgumentCaptor.forClass(String.class);
        verify(model).complete(any(), prompt.capture());
        assertThat(prompt.getValue()).contains("先做邮箱登录", "项目Topic");
        // 建议由默认 Agent 在默认 Topic以普通文本发出：走真实发送路径，发送者是 Agent 而非用户
        MessageEntity sent = insertedMessage();
        assertThat(sent.getSenderType()).isEqualTo("AGENT");
        assertThat(sent.getSenderAgentId()).isEqualTo(agent);
        assertThat(sent.getAuthorUserId()).isNull();
        assertThat(sent.getMessageType()).isEqualTo("TEXT");
        assertThat(sent.getContent()).contains("项目管理员", "- 新增：登录方式先用邮箱登录", "项目Topic");
        // 建议本身不生效：写入要等管理员在对话里确认
        assertThat(projectMemories.read(project).content()).isEmpty();
        // 读过的版本记在 memory-meta.json，同一版本不再重复发现
        TopicMemoryMeta meta = groupMemories.meta(project, group);
        assertThat(meta.discoveredVersion())
                .isEqualTo(document.version("- 议题：登录方式\n- 结论：先做邮箱登录"));
        assertThat(meta.lastDiscoveredAt()).isNotNull();
    }

    @Test
    void suggestionFromANonDefaultTopicGoesToTheDefaultTopicWithTheSourceName() {
        Long project = TestIds.next(), source = TestIds.next(), target = TestIds.next();
        Long agent = TestIds.next();
        TopicEntity sourceTopic = group(source, project, TopicEntity.KIND_TOPIC, false, "研发讨论");
        groupMemories.writeByAgent(project, source, "- 结论：先做邮箱登录");
        when(chatTopics.selectById(source)).thenReturn(sourceTopic);
        TopicEntity targetTopic = group(target, project, TopicEntity.KIND_TOPIC, true, "项目Topic");
        when(chatTopics.selectOne(any())).thenReturn(targetTopic);
        when(chatTopics.selectByIdForUpdate(target)).thenReturn(targetTopic);
        when(agentMapper.selectDefaultAgent(project)).thenReturn(agent(agent));
        when(agentMapper.selectBatchIds(any())).thenReturn(List.of(agent(agent)));
        when(groupAgents.selectAgentIds(target)).thenReturn(List.of(agent));
        when(model.complete(any(), any())).thenReturn("- 新增：登录方式先用邮箱登录");

        service.discover(project, source);

        // 消息只进默认 Topic，来源 Topic名称出现在模型提示和消息正文里
        MessageEntity sent = insertedMessage();
        assertThat(sent.getTopicId()).isEqualTo(target);
        assertThat(sent.getSenderAgentId()).isEqualTo(agent);
        assertThat(sent.getContent()).contains("研发讨论", "- 新增：登录方式先用邮箱登录");
        ArgumentCaptor<String> systemPrompt = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> prompt = ArgumentCaptor.forClass(String.class);
        verify(model).complete(systemPrompt.capture(), prompt.capture());
        assertThat(systemPrompt.getValue()).contains("研发讨论");
        assertThat(prompt.getValue()).contains("研发讨论", "先做邮箱登录");
        // 来源 Topic自己的发现版本照常推进
        assertThat(groupMemories.meta(project, source).discoveredVersion())
                .isEqualTo(document.version("- 结论：先做邮箱登录"));
        assertThat(projectMemories.read(project).content()).isEmpty();
    }

    @Test
    void directConversationContentNeverReachesTheModelOrDefaultTopic() {
        Long project = TestIds.next(), direct = TestIds.next();
        groupMemories.writeByAgent(project, direct, "- 私下结论：调整了报价");
        when(chatTopics.selectById(direct))
                .thenReturn(group(direct, project, TopicEntity.KIND_DIRECT, false, "私聊"));

        service.discover(project, direct);

        verifyNoInteractions(model);
        verify(messageMapper, never()).insert(any(MessageEntity.class));
        assertThat(projectMemories.read(project).content()).isEmpty();
    }

    @Test
    void suggestionIsNotSentWhenTheDefaultAgentIsNotInTheTopic() {
        Long project = TestIds.next(), group = TestIds.next(), agent = TestIds.next();
        groupMemories.writeByAgent(project, group, "- 结论：先做邮箱登录");
        TopicEntity defaultTopic = group(group, project, TopicEntity.KIND_TOPIC, true, "项目Topic");
        when(chatTopics.selectById(group)).thenReturn(defaultTopic);
        when(chatTopics.selectOne(any())).thenReturn(defaultTopic);
        when(chatTopics.selectByIdForUpdate(group)).thenReturn(defaultTopic);
        when(agentMapper.selectDefaultAgent(project)).thenReturn(agent(agent));
        when(agentMapper.selectBatchIds(any())).thenReturn(List.of(agent(agent)));
        when(agentMapper.selectById(agent)).thenReturn(agent(agent));
        when(groupAgents.selectAgentIds(group)).thenReturn(List.of());
        when(model.complete(any(), any())).thenReturn("- 新增：登录方式先用邮箱登录");

        service.discover(project, group);

        verify(messageMapper, never()).insert(any(MessageEntity.class));
        // 失败不推进版本，下一轮仍会重试
        assertThat(groupMemories.meta(project, group).discoveredVersion()).isNull();
    }

    @Test
    void sameTopicMemoryVersionIsNotDiscoveredTwice() {
        Long project = TestIds.next(), group = TestIds.next();
        groupMemories.writeByAgent(project, group, "- 结论：先做邮箱登录");
        String version = document.version("- 结论：先做邮箱登录");
        groupMemories.markDiscovered(project, group, version, Instant.now());
        when(chatTopics.selectById(group))
                .thenReturn(group(group, project, TopicEntity.KIND_TOPIC, false, "研发讨论"));

        service.discover(project, group);

        verifyNoInteractions(model);
        verify(messageMapper, never()).insert(any(MessageEntity.class));
        assertThat(groupMemories.meta(project, group).discoveredVersion()).isEqualTo(version);
    }

    @Test
    void nothingToDiscoverRecordsTheVersionWithoutPosting() {
        Long project = TestIds.next(), group = TestIds.next();
        groupMemories.writeByAgent(project, group, "- 闲聊：明天吃火锅");
        when(chatTopics.selectById(group))
                .thenReturn(group(group, project, TopicEntity.KIND_TOPIC, false, "研发讨论"));
        when(model.complete(any(), any())).thenReturn("NONE.");

        service.discover(project, group);

        verify(messageMapper, never()).insert(any(MessageEntity.class));
        assertThat(groupMemories.meta(project, group).discoveredVersion())
                .isEqualTo(document.version("- 闲聊：明天吃火锅"));
    }

    @Test
    void failureIsRecordedForRetryAndTheNextAttemptRecovers() {
        Long project = TestIds.next(), group = TestIds.next(), agent = TestIds.next();
        groupMemories.writeByAgent(project, group, "- 结论：先做邮箱登录");
        defaultTopicWithAgent(project, group, agent, "项目Topic");
        when(model.complete(any(), any()))
                .thenThrow(new IllegalStateException("模型调用超时"))
                .thenReturn("- 新增：登录方式先用邮箱登录");

        service.discover(project, group);

        verify(messageMapper, never()).insert(any(MessageEntity.class));
        assertThat(projectMemories.read(project).content()).isEmpty();
        assertThat(groupMemories.meta(project, group).discoveredVersion()).isNull();

        // 重试成功：发出建议并记录已发现的Topic 记忆版本
        service.discover(project, group);

        assertThat(insertedMessage().getSenderAgentId()).isEqualTo(agent);
        assertThat(groupMemories.meta(project, group).discoveredVersion())
                .isEqualTo(document.version("- 结论：先做邮箱登录"));
    }

    @Test
    void scanSubmitsDueTopicsToTheBackgroundExecutorInsteadOfCallingTheModelInline() {
        Long project = TestIds.next(), source = TestIds.next(), target = TestIds.next();
        Long agent = TestIds.next();
        groupMemories.writeByAgent(project, source, "- 结论：先做邮箱登录");
        TopicEntity sourceTopic =
                group(source, project, TopicEntity.KIND_TOPIC, false, "研发讨论");
        when(chatTopics.selectById(source)).thenReturn(sourceTopic);
        TopicEntity targetTopic = group(target, project, TopicEntity.KIND_TOPIC, true, "项目Topic");
        when(chatTopics.selectOne(any())).thenReturn(targetTopic);
        when(chatTopics.selectByIdForUpdate(target)).thenReturn(targetTopic);
        when(agentMapper.selectDefaultAgent(project)).thenReturn(agent(agent));
        when(agentMapper.selectBatchIds(any())).thenReturn(List.of(agent(agent)));
        when(groupAgents.selectAgentIds(target)).thenReturn(List.of(agent));
        when(model.complete(any(), any())).thenReturn("- 新增：登录方式先用邮箱登录");
        when(chatTopics.selectList(any()))
                .thenAnswer(
                        invocation -> scannedPage(List.of(sourceTopic), invocation.getArgument(0)));
        List<Runnable> queued = new ArrayList<>();

        scheduled(queued::add).scan();

        verifyNoInteractions(model);
        assertThat(queued).hasSize(1);
        queued.getFirst().run();
        verify(model).complete(any(), any());
        MessageEntity sent = insertedMessage();
        assertThat(sent.getTopicId()).isEqualTo(target);
        assertThat(sent.getSenderAgentId()).isEqualTo(agent);
        assertThat(sent.getContent()).contains("研发讨论");
    }

    @Test
    void scanSkipsTopicsWhoseMemoryVersionHasNotChanged() {
        Long project = TestIds.next(), group = TestIds.next();
        groupMemories.writeByAgent(project, group, "- 结论：先做邮箱登录");
        // 已到期，但Topic 记忆内容版本与上次发现时一致：不必再读模型。
        groupMemories.markDiscovered(
                project,
                group,
                document.version("- 结论：先做邮箱登录"),
                Instant.now().minus(Duration.ofMinutes(INTERVAL_MINUTES + 1)));
        when(chatTopics.selectList(any()))
                .thenAnswer(
                        invocation ->
                                scannedPage(
                                        List.of(
                                                group(
                                                        group,
                                                        project,
                                                        TopicEntity.KIND_TOPIC,
                                                        false,
                                                        "研发讨论")),
                                        invocation.getArgument(0)));
        List<Runnable> queued = new ArrayList<>();

        scheduled(queued::add).scan();

        assertThat(queued).isEmpty();
        verifyNoInteractions(model);
    }

    @Test
    void scanSkipsTopicsWhoseDiscoveryIntervalHasNotElapsed() {
        Long project = TestIds.next(), group = TestIds.next();
        groupMemories.writeByAgent(project, group, "- 结论：先做邮箱登录");
        // Topic 记忆版本变过，但距离上次发现还不到一个周期：等下一轮再说。
        groupMemories.markDiscovered(project, group, "older-version", Instant.now());
        when(chatTopics.selectList(any()))
                .thenAnswer(
                        invocation ->
                                scannedPage(
                                        List.of(
                                                group(
                                                        group,
                                                        project,
                                                        TopicEntity.KIND_TOPIC,
                                                        false,
                                                        "研发讨论")),
                                        invocation.getArgument(0)));
        List<Runnable> queued = new ArrayList<>();

        scheduled(queued::add).scan();

        assertThat(queued).isEmpty();
    }

    @Test
    void scanResubmitsTopicsWhoseMemoryChangedAfterTheInterval() {
        Long project = TestIds.next(), group = TestIds.next();
        groupMemories.writeByAgent(project, group, "- 结论：先做邮箱登录");
        groupMemories.markDiscovered(
                project,
                group,
                "older-version",
                Instant.now().minus(Duration.ofMinutes(INTERVAL_MINUTES + 1)));
        when(chatTopics.selectList(any()))
                .thenAnswer(
                        invocation ->
                                scannedPage(
                                        List.of(
                                                group(
                                                        group,
                                                        project,
                                                        TopicEntity.KIND_TOPIC,
                                                        false,
                                                        "研发讨论")),
                                        invocation.getArgument(0)));
        List<Runnable> queued = new ArrayList<>();

        scheduled(queued::add).scan();

        assertThat(queued).hasSize(1);
    }

    @Test
    void scanFindsDueTopicsBeyondTheFirstPageOfUnchangedTopics() {
        Long project = TestIds.next();
        // 一整页版本未变的群排在前面；只读一页的实现永远看不到后面的群。
        List<TopicEntity> unchanged = new ArrayList<>();
        for (int index = 0; index < BATCH_SIZE; index++) {
            Long topicId = TestIds.next();
            String content = "- 结论：" + topicId;
            groupMemories.writeByAgent(project, topicId, content);
            groupMemories.markDiscovered(
                    project,
                    topicId,
                    document.version(content),
                    Instant.now().minus(Duration.ofMinutes(INTERVAL_MINUTES + 1)));
            unchanged.add(
                    group(
                            topicId,
                            project,
                            TopicEntity.KIND_TOPIC,
                            false,
                            "群" + topicId));
        }
        Long changedId = TestIds.next();
        groupMemories.writeByAgent(project, changedId, "- 结论：先做邮箱登录");
        groupMemories.markDiscovered(
                project,
                changedId,
                "older-version",
                Instant.now().minus(Duration.ofMinutes(INTERVAL_MINUTES + 1)));
        when(chatTopics.selectList(any()))
                .thenAnswer(invocation -> scannedPage(unchanged, invocation.getArgument(0)))
                .thenAnswer(
                        invocation ->
                                scannedPage(
                                        List.of(
                                                group(
                                                        changedId,
                                                        project,
                                                        TopicEntity.KIND_TOPIC,
                                                        false,
                                                        "群" + changedId)),
                                        invocation.getArgument(0)));
        List<Runnable> queued = new ArrayList<>();

        scheduled(queued::add).scan();

        // 第一页没有到期群，仍要按游标继续翻页，才能发现后面的群。
        assertThat(queued).hasSize(1);
    }

    @Test
    void fullQueueSkipsThisRoundWithoutFailingTheScan() {
        Long project = TestIds.next(), group = TestIds.next();
        groupMemories.writeByAgent(project, group, "- 结论：先做邮箱登录");
        when(chatTopics.selectList(any()))
                .thenAnswer(
                        invocation ->
                                scannedPage(
                                        List.of(
                                                group(
                                                        group,
                                                        project,
                                                        TopicEntity.KIND_TOPIC,
                                                        false,
                                                        "研发讨论")),
                                        invocation.getArgument(0)));
        ProjectMemoryDiscoveryService saturated =
                scheduled(
                        task -> {
                            throw new RejectedExecutionException("队列已满");
                        });

        saturated.scan();

        verifyNoInteractions(model);
    }

    /**
     * 扫描分页用真实生成的 MappedStatement 执行一次 BoundSql 解析：查询只限定Topic行，
     * 不再限定默认 Topic，避免只测到桩的返回值而漏掉查询条件。
     */
    private static List<TopicEntity> scannedPage(
            List<TopicEntity> page, Wrapper<TopicEntity> wrapper) {
        BoundSql sql =
                mapperConfiguration
                        .getMappedStatement(TopicMapper.class.getName() + ".selectList")
                        .getBoundSql(Map.of("ew", wrapper));
        assertThat(sql.getSql()).contains("topics");
        // 只看 WHERE 条件：SELECT 列里本来就有 default_topic 字段。
        String where = sql.getSql().substring(sql.getSql().indexOf("WHERE"));
        assertThat(where).contains("kind = ?").doesNotContain("default_topic");
        assertThat(((AbstractWrapper<?, ?, ?>) wrapper).getParamNameValuePairs().values())
                .contains(TopicEntity.KIND_TOPIC);
        return page;
    }

    private ProjectMemoryDiscoveryService scheduled(Executor executor) {
        return new ProjectMemoryDiscoveryService(
                chatTopics,
                groupMemories,
                projectMemories,
                chat,
                agents,
                model,
                executor,
                properties(),
                document);
    }

    private void defaultTopicWithAgent(Long project, Long group, Long agent, String groupName) {
        TopicEntity defaultTopic =
                group(group, project, TopicEntity.KIND_TOPIC, true, groupName);
        when(chatTopics.selectById(group)).thenReturn(defaultTopic);
        when(chatTopics.selectOne(any())).thenReturn(defaultTopic);
        when(chatTopics.selectByIdForUpdate(group)).thenReturn(defaultTopic);
        when(agentMapper.selectDefaultAgent(project)).thenReturn(agent(agent));
        when(agentMapper.selectBatchIds(any())).thenReturn(List.of(agent(agent)));
        when(groupAgents.selectAgentIds(group)).thenReturn(List.of(agent));
    }

    private MessageEntity insertedMessage() {
        ArgumentCaptor<MessageEntity> captor = ArgumentCaptor.captor();
        verify(messageMapper).insert(captor.capture());
        return captor.getValue();
    }

    private ProjectMemoryDiscoveryProperties properties() {
        ProjectMemoryDiscoveryProperties properties = new ProjectMemoryDiscoveryProperties();
        properties.setIntervalMinutes(INTERVAL_MINUTES);
        properties.setRetryDelayMinutes(RETRY_DELAY_MINUTES);
        properties.setMaxAttempts(MAX_ATTEMPTS);
        properties.setBatchSize(BATCH_SIZE);
        return properties;
    }

    private TopicEntity group(
            Long topicId, Long projectId, String kind, boolean defaultTopic, String name) {
        TopicEntity group = new TopicEntity();
        group.setId(topicId);
        group.setProjectId(projectId);
        group.setKind(kind);
        group.setDefaultTopic(defaultTopic);
        group.setName(name);
        return group;
    }

    private AgentEntity agent(Long agentId) {
        AgentEntity agent = new AgentEntity();
        agent.setId(agentId);
        agent.setName("Qgent");
        agent.setDefaultAgent(true);
        return agent;
    }
}
