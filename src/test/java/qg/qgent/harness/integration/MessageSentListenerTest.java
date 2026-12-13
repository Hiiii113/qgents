package qg.qgent.harness.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import qg.qgent.chat.dto.Mention;
import qg.qgent.chat.entity.MessageEntity;
import qg.qgent.chat.event.MessageSentEvent;
import qg.qgent.chat.mapper.MessageMapper;
import qg.qgent.chat.service.TopicService;
import qg.qgent.chat.service.MessageService;
import qg.qgent.harness.runtime.AgentChatService;
import qg.qgent.support.TestIds;

class MessageSentListenerTest {
    private final MessageMapper messages = mock(MessageMapper.class);
    private final AgentChatService agents = mock(AgentChatService.class);
    private final MessageService messageService = mock(MessageService.class);
    private final TopicService groupService = mock(TopicService.class);
    private final MessageSentListener listener =
            new MessageSentListener(messages, agents, messageService, groupService, Runnable::run);

    @Test
    void ordinaryMessagesDoNotStartAgents() {
        listener.onMessageSent(event(List.of()));
        verifyNoInteractions(agents, messages);
    }

    @Test
    void userMentionsDoNotStartAgents() {
        Mention mention = new Mention();
        mention.setType("USER");
        mention.setId(TestIds.next());
        listener.onMessageSent(event(List.of(mention)));
        verifyNoInteractions(agents);
    }

    @Test
    void eachMentionedTopicAgentRunsOnceForDuplicateMentions() {
        Long firstAgent = TestIds.next(), secondAgent = TestIds.next();
        Mention first = mention(firstAgent);
        MessageSentEvent event = event(List.of(first, first, mention(secondAgent)));
        MessageEntity message = new MessageEntity();
        message.setContent("{\"text\":\"你好\"}");
        when(messages.selectById(event.messageId())).thenReturn(message);
        when(messageService.agentInstruction(message)).thenReturn("你好");
        when(groupService.groupAgentIds(event.topicId()))
                .thenReturn(List.of(firstAgent, secondAgent));

        when(agents.admitMention(any(), anyLong(), anyString()))
                .thenReturn(() -> {});

        listener.onMessageSent(event);

        verify(agents).admitMention(event, firstAgent, "你好");
        verify(agents).admitMention(event, secondAgent, "你好");
        verifyNoMoreInteractions(agents);
    }

    @Test
    void oneFailingAgentDoesNotSkipTheRemainingMentions() {
        Long failingAgent = TestIds.next(), otherAgent = TestIds.next();
        MessageSentEvent event = event(List.of(mention(failingAgent), mention(otherAgent)));
        MessageEntity message = new MessageEntity();
        message.setContent("{\"text\":\"你好\"}");
        when(messages.selectById(event.messageId())).thenReturn(message);
        when(messageService.agentInstruction(message)).thenReturn("你好");
        when(groupService.groupAgentIds(event.topicId()))
                .thenReturn(List.of(failingAgent, otherAgent));
        when(agents.admitMention(event, failingAgent, "你好"))
                .thenThrow(new IllegalStateException("沙箱不可用"));
        when(agents.admitMention(event, otherAgent, "你好"))
                .thenReturn(() -> {});

        listener.onMessageSent(event);

        // 一个 Agent 起不来不能连坐其余被提及的 Agent。
        verify(agents).admitMention(event, otherAgent, "你好");
    }

    @Test
    void agentOutsideTheTopicDoesNotRun() {
        Long groupAgent = TestIds.next(), foreignAgent = TestIds.next();
        MessageSentEvent event = event(List.of(mention(foreignAgent)));
        MessageEntity message = new MessageEntity();
        message.setContent("{\"text\":\"你好\"}");
        when(messages.selectById(event.messageId())).thenReturn(message);
        when(groupService.groupAgentIds(event.topicId())).thenReturn(List.of(groupAgent));

        listener.onMessageSent(event);

        verifyNoInteractions(agents);
    }

    @Test
    void forwardsPersistedSequenceNoToAgentDispatch() {
        Long agentId = TestIds.next();
        MessageSentEvent event = event(List.of(mention(agentId)));
        MessageEntity message = new MessageEntity();
        message.setSequenceNo(42L);
        message.setContent("{\"text\":\"补充要求\"}");
        when(messages.selectById(event.messageId())).thenReturn(message);
        when(messageService.agentInstruction(message)).thenReturn("补充要求");
        when(groupService.groupAgentIds(event.topicId())).thenReturn(List.of(agentId));

        when(agents.admitMention(any(), eq(agentId), eq("补充要求")))
                .thenReturn(() -> {});

        listener.onMessageSent(event);

        verify(agents)
                .admitMention(
                        new MessageSentEvent(
                                event.actor(),
                                event.projectId(),
                                event.topicId(),
                                event.messageId(),
                                42L,
                                event.mentions()),
                        agentId,
                        "补充要求");
    }

    @Test
    void interleavingAfterCommitCallbacksStillAdmitInTransactionSequenceOrder() throws Exception {
        Long projectId = TestIds.next(), topicId = TestIds.next(), agentId = TestIds.next();
        Long msg1Id = TestIds.next(), msg2Id = TestIds.next();
        MessageSentEvent seq1 =
                new MessageSentEvent(TestIds.next(), projectId, topicId, msg1Id, 1L, List.of(mention(agentId)));
        MessageSentEvent seq2 =
                new MessageSentEvent(TestIds.next(), projectId, topicId, msg2Id, 2L, List.of(mention(agentId)));

        MessageEntity m1 = new MessageEntity();
        m1.setId(msg1Id);
        m1.setSequenceNo(1L);
        m1.setContent("{\"text\":\"第一步\"}");
        MessageEntity m2 = new MessageEntity();
        m2.setId(msg2Id);
        m2.setSequenceNo(2L);
        m2.setContent("{\"text\":\"第二步\"}");
        when(messages.selectById(msg1Id)).thenReturn(m1);
        when(messages.selectById(msg2Id)).thenReturn(m2);
        when(messageService.agentInstruction(m1)).thenReturn("第一步");
        when(messageService.agentInstruction(m2)).thenReturn("第二步");
        when(groupService.groupAgentIds(topicId)).thenReturn(List.of(agentId));

        CopyOnWriteArrayList<Long> admittedSequences = new CopyOnWriteArrayList<>();
        when(agents.admitMention(any(), eq(agentId), anyString()))
                .thenAnswer(invocation -> {
                    MessageSentEvent ev = invocation.getArgument(0);
                    admittedSequences.add(ev.sequenceNo());
                    return (Runnable) () -> {};
                });

        CountDownLatch tx1Published = new CountDownLatch(1);
        CountDownLatch tx2Completed = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            Future<?> tx1 =
                    pool.submit(
                            () -> {
                                TransactionSynchronizationManager.initSynchronization();
                                try {
                                    listener.onMessageSent(seq1);
                                    List<TransactionSynchronization> syncs =
                                            new ArrayList<>(
                                                    TransactionSynchronizationManager.getSynchronizations());
                                    tx1Published.countDown();
                                    // 模拟事务 1 提交后、afterCompletion 回调前被调度器暂停，事务 2 先完成回调
                                    assertThat(tx2Completed.await(5, TimeUnit.SECONDS)).isTrue();
                                    assertThat(admittedSequences).isEmpty();
                                    syncs.forEach(
                                            s -> s.afterCompletion(TransactionSynchronization.STATUS_COMMITTED));
                                } catch (InterruptedException e) {
                                    Thread.currentThread().interrupt();
                                    throw new AssertionError(e);
                                } finally {
                                    TransactionSynchronizationManager.clearSynchronization();
                                }
                            });

            assertThat(tx1Published.await(5, TimeUnit.SECONDS)).isTrue();

            Future<?> tx2 =
                    pool.submit(
                            () -> {
                                TransactionSynchronizationManager.initSynchronization();
                                try {
                                    listener.onMessageSent(seq2);
                                    List<TransactionSynchronization> syncs =
                                            new ArrayList<>(
                                                    TransactionSynchronizationManager.getSynchronizations());
                                    syncs.forEach(
                                            s -> s.afterCompletion(TransactionSynchronization.STATUS_COMMITTED));
                                    tx2Completed.countDown();
                                } finally {
                                    TransactionSynchronizationManager.clearSynchronization();
                                }
                            });

            tx2.get(5, TimeUnit.SECONDS);
            tx1.get(5, TimeUnit.SECONDS);
        }

        assertThat(admittedSequences).containsExactly(1L, 2L);
    }

    @Test
    void rolledBackEarlierTransactionDoesNotBlockLaterCommittedMention() {
        Long projectId = TestIds.next(), topicId = TestIds.next(), agentId = TestIds.next();
        Long msg1Id = TestIds.next(), msg2Id = TestIds.next();
        MessageSentEvent seq1 =
                new MessageSentEvent(TestIds.next(), projectId, topicId, msg1Id, 1L, List.of(mention(agentId)));
        MessageSentEvent seq2 =
                new MessageSentEvent(TestIds.next(), projectId, topicId, msg2Id, 2L, List.of(mention(agentId)));

        MessageEntity m2 = new MessageEntity();
        m2.setId(msg2Id);
        m2.setSequenceNo(2L);
        m2.setContent("{\"text\":\"第二步\"}");
        when(messages.selectById(msg2Id)).thenReturn(m2);
        when(messageService.agentInstruction(m2)).thenReturn("第二步");
        when(groupService.groupAgentIds(topicId)).thenReturn(List.of(agentId));

        CopyOnWriteArrayList<Long> admittedSequences = new CopyOnWriteArrayList<>();
        when(agents.admitMention(any(), eq(agentId), anyString()))
                .thenAnswer(invocation -> {
                    MessageSentEvent ev = invocation.getArgument(0);
                    admittedSequences.add(ev.sequenceNo());
                    return (Runnable) () -> {};
                });

        TransactionSynchronizationManager.initSynchronization();
        List<TransactionSynchronization> tx1Syncs;
        try {
            listener.onMessageSent(seq1);
            tx1Syncs = new ArrayList<>(TransactionSynchronizationManager.getSynchronizations());
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }

        TransactionSynchronizationManager.initSynchronization();
        try {
            listener.onMessageSent(seq2);
            List<TransactionSynchronization> tx2Syncs =
                    new ArrayList<>(TransactionSynchronizationManager.getSynchronizations());
            tx2Syncs.forEach(s -> s.afterCompletion(TransactionSynchronization.STATUS_COMMITTED));
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
        assertThat(admittedSequences).isEmpty();

        tx1Syncs.forEach(s -> s.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK));
        assertThat(admittedSequences).containsExactly(2L);
    }

    private Mention mention(Long agentId) {
        Mention mention = new Mention();
        mention.setType("AGENT");
        mention.setId(agentId);
        return mention;
    }

    private MessageSentEvent event(List<Mention> mentions) {
        return new MessageSentEvent(
                TestIds.next(), TestIds.next(), TestIds.next(), TestIds.next(), mentions);
    }
}
