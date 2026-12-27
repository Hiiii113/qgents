package qg.qgent.harness.runtime;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import qg.qgent.chat.event.MessageSentEvent;
import qg.qgent.harness.model.ModelMessage;

/**
 * 按 Topic 与 Agent 合并提及，在同一槽内协调运行中的追加和收尾后的下一次运行。
 */
final class MentionQueue {
    private static final Logger log = LoggerFactory.getLogger(MentionQueue.class);

    private final Map<TopicAgent, MentionSlot> mentionSlots = new ConcurrentHashMap<>();
    private final AtomicLong mentionArrivalSeq = new AtomicLong();

    record TopicAgent(Long topicId, Long agentId) {}

    private enum SlotState {
        RUNNING,
        FINISHING
    }

    record PendingMention(
        MessageSentEvent event, Long agentId, String instruction, boolean direct, long arrivalOrder) {
        private static final Comparator<PendingMention> ORDER =
            Comparator.comparing(
                    (PendingMention m) -> m.event().sequenceNo(),
                    Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparingLong(PendingMention::arrivalOrder);
    }

    private static final class MentionSlot {
        private SlotState state = SlotState.RUNNING;
        private PendingMention trigger;
        private final Set<Long> seenMessageIds = new HashSet<>();
        private final PriorityQueue<PendingMention> inRunQueue =
            new PriorityQueue<>(PendingMention.ORDER);
        private final PriorityQueue<PendingMention> nextRunQueue =
            new PriorityQueue<>(PendingMention.ORDER);

        private MentionSlot(PendingMention trigger) {
            this.trigger = trigger;
        }
    }

    Runnable admit(
        MessageSentEvent event, Long agentId, String instruction,
        BiConsumer<PendingMention, TopicAgent> reply) {
        return admit(event, agentId, instruction, false, reply);
    }

    Runnable admit(
        MessageSentEvent event, Long agentId, String instruction, boolean direct,
        BiConsumer<PendingMention, TopicAgent> reply) {
        TopicAgent key = new TopicAgent(event.topicId(), agentId);
        PendingMention incoming =
            new PendingMention(event, agentId, instruction, direct, mentionArrivalSeq.incrementAndGet());
        if (!claimOrEnqueue(key, incoming)) {
            return null;
        }
        return () -> runClaimed(key, incoming, reply);
    }

    private void runClaimed(
        TopicAgent key, PendingMention incoming, BiConsumer<PendingMention, TopicAgent> reply) {
        PendingMention current = incoming;
        RuntimeException firstFailure = null;
        try {
            while (current != null) {
                try {
                    reply.accept(current, key);
                } catch (RuntimeException exception) {
                    log.error(
                        "topic agent run failed, topicId={}, agentId={}, messageId={}",
                        current.event().topicId(),
                        current.agentId(),
                        current.event().messageId(),
                        exception);
                    if (firstFailure == null) {
                        firstFailure = exception;
                    } else {
                        firstFailure.addSuppressed(exception);
                    }
                    enterFinishing(key);
                    settleInRunQueue(key, false);
                }
                current = nextRunOrRelease(key);
            }
        } finally {
            if (current != null) {
                mentionSlots.remove(key);
            }
        }
        if (firstFailure != null) {
            throw firstFailure;
        }
    }

    private boolean claimOrEnqueue(TopicAgent key, PendingMention mention) {
        AtomicBoolean claimed = new AtomicBoolean();
        mentionSlots.compute(
            key,
            (ignored, current) -> {
                if (current == null) {
                    MentionSlot slot = new MentionSlot(mention);
                    if (mention.event().messageId() != null) {
                        slot.seenMessageIds.add(mention.event().messageId());
                    }
                    claimed.set(true);
                    return slot;
                }
                if (mention.event().messageId() != null
                    && !current.seenMessageIds.add(mention.event().messageId())) {
                    return current;
                }
                if (current.state == SlotState.RUNNING
                    && canBatch(current.trigger, mention)
                    && (current.nextRunQueue.isEmpty()
                        || PendingMention.ORDER.compare(mention, current.nextRunQueue.peek()) < 0)) {
                    current.inRunQueue.add(mention);
                } else {
                    current.nextRunQueue.add(mention);
                }
                return current;
            });
        return claimed.get();
    }

    AgentLoop.UpdateSource combinedUpdates(
        AgentLoop.UpdateSource childUpdates, TopicAgent slotKey) {
        return new AgentLoop.UpdateSource() {
            @Override
            public List<ModelMessage> drain() {
                List<ModelMessage> combined = new ArrayList<>(childUpdates.drain());
                combined.addAll(drainInRunMentions(slotKey));
                return combined;
            }

            @Override
            public List<ModelMessage> awaitNext() {
                return childUpdates.awaitNext();
            }

            @Override
            public List<ModelMessage> tryFinishOrDrain() {
                List<ModelMessage> childMessages = childUpdates.drain();
                if (!childMessages.isEmpty()) {
                    List<ModelMessage> combined = new ArrayList<>(childMessages);
                    combined.addAll(drainInRunMentions(slotKey));
                    return combined;
                }
                return tryFinishOrDrainMentions(slotKey);
            }
        };
    }

    private List<ModelMessage> drainInRunMentions(TopicAgent key) {
        List<PendingMention> drained = new ArrayList<>();
        mentionSlots.computeIfPresent(
            key,
            (ignored, slot) -> {
                drainCurrentBatch(slot, drained);
                return slot;
            });
        return formatAppendedMentions(drained);
    }

    private List<ModelMessage> tryFinishOrDrainMentions(TopicAgent key) {
        List<PendingMention> drained = new ArrayList<>();
        mentionSlots.computeIfPresent(
            key,
            (ignored, slot) -> {
                if (slot.state != SlotState.RUNNING) return slot;
                drainCurrentBatch(slot, drained);
                if (!drained.isEmpty()) return slot;
                slot.state = SlotState.FINISHING;
                return slot;
            });
        return formatAppendedMentions(drained);
    }

    void enterFinishing(TopicAgent key) {
        mentionSlots.computeIfPresent(
            key,
            (ignored, slot) -> {
                if (slot.state == SlotState.RUNNING) {
                    slot.state = SlotState.FINISHING;
                }
                return slot;
            });
    }

    /**
     * 正常结束时把收尾前尚未消费的 inRunQueue 转入 nextRunQueue，确保并发到达的提及不丢失；
     * 主动取消时直接丢弃属于本次被停止运行的待消费追加，避免停止后立刻重启。
     */
    void settleInRunQueue(TopicAgent key, boolean cancelled) {
        mentionSlots.computeIfPresent(
            key,
            (ignored, slot) -> {
                if (cancelled) {
                    slot.inRunQueue.clear();
                } else {
                    while (!slot.inRunQueue.isEmpty()) {
                        slot.nextRunQueue.add(slot.inRunQueue.poll());
                    }
                }
                return slot;
            });
    }

    private PendingMention nextRunOrRelease(TopicAgent key) {
        AtomicReference<PendingMention> next = new AtomicReference<>();
        mentionSlots.computeIfPresent(
            key,
            (ignored, slot) -> {
                if (slot.nextRunQueue.isEmpty()) {
                    return null;
                }
                PendingMention first = slot.nextRunQueue.poll();
                slot.trigger = first;
                while (!slot.nextRunQueue.isEmpty()
                    && canBatch(slot.trigger, slot.nextRunQueue.peek())) {
                    slot.inRunQueue.add(slot.nextRunQueue.poll());
                }
                slot.state = SlotState.RUNNING;
                next.set(first);
                return slot;
            });
        return next.get();
    }

    private static void drainCurrentBatch(MentionSlot slot, List<PendingMention> drained) {
        while (!slot.inRunQueue.isEmpty()
            && (slot.nextRunQueue.isEmpty()
                || PendingMention.ORDER.compare(slot.inRunQueue.peek(), slot.nextRunQueue.peek()) < 0)) {
            drained.add(slot.inRunQueue.poll());
        }
        while (!slot.inRunQueue.isEmpty()) {
            slot.nextRunQueue.add(slot.inRunQueue.poll());
        }
    }

    private static boolean canBatch(PendingMention first, PendingMention next) {
        return Objects.equals(first.event().actor(), next.event().actor())
            && Objects.equals(first.event().senderType(), next.event().senderType())
            && Objects.equals(first.event().senderId(), next.event().senderId());
    }

    private List<ModelMessage> formatAppendedMentions(List<PendingMention> mentions) {
        if (mentions.isEmpty()) return List.of();
        boolean direct = mentions.getFirst().direct();
        String tag = direct ? "appended_messages" : "appended_mentions";
        String source = direct ? "direct_message" : "topic_mention";
        String heading =
            direct
                ? "New direct messages received during this run (in send order):\n"
                : "New @ mentions received during this run (in send order):\n";
        StringBuilder text = new StringBuilder();
        text.append('<').append(tag).append(" source=\"").append(source).append("\">\n");
        text.append(heading);
        for (PendingMention mention : mentions) {
            if (mention.event().sequenceNo() != null) {
                text.append('[').append(mention.event().sequenceNo()).append("] ");
            }
            text.append(mentionSenderLabel(mention.event()));
            if (mention.event().messageId() != null) {
                text.append(" (message ID ").append(mention.event().messageId()).append(')');
            }
            text.append(": ").append(mention.instruction()).append('\n');
        }
        text.append("</").append(tag).append('>');
        return List.of(new ModelMessage.UserMessage(text.toString()));
    }

    private String mentionSenderLabel(MessageSentEvent event) {
        if (event.isAgentSender()) {
            return event.senderId() == null ? "AGENT" : "AGENT " + event.senderId();
        }
        Long userId = event.senderId() != null ? event.senderId() : event.actor();
        return userId == null ? "USER" : "USER " + userId;
    }
}
