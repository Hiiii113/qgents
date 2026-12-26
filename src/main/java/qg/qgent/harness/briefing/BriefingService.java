package qg.qgent.harness.briefing;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import qg.qgent.agent.entity.AgentEntity;
import qg.qgent.chat.dto.TopicMemberResponse;
import qg.qgent.chat.service.ChatHistoryService;
import qg.qgent.chat.service.TopicService;
import qg.qgent.harness.service.AgentPlanService;
import qg.qgent.memory.service.AgentMemoryService;
import qg.qgent.memory.service.ProjectMemoryService;
import qg.qgent.memory.service.TopicMemoryService;
import qg.qgent.skill.service.SkillService;
import qg.qgent.workspace.service.WorkspaceRepositoryService;
import qg.qgent.workspace.service.WorkspaceService;

import java.time.Clock;
import java.util.List;

import static qg.qgent.harness.briefing.BriefingSections.appendSection;

/**
 * Builds the initial system prompt and partitioned user message seen by the model at run start.
 * <p>
 * Root runs and delegated subagents share the same renderer, differentiated by {@link Scope} and
 * channel mode: the system prompt keeps concise English instructions and visible project skills,
 * while the user message orders stable memories before dynamic session context, environment, and
 * the current task.
 */
@Service
public class BriefingService {

    private final TopicService topics;
    private final SystemPrompt systemPrompt;
    private final UserBriefingContext userContext;

    @Autowired
    public BriefingService(
        TopicService topics,
        ChatHistoryService history,
        SkillService skills,
        ProjectMemoryService projectMemory,
        TopicMemoryService topicMemory,
        AgentMemoryService agentMemories,
        AgentPlanService plans,
        WorkspaceService workspaces,
        WorkspaceRepositoryService repositories,
        Clock clock) {
        this.topics = topics;
        this.systemPrompt = new SystemPrompt(skills);
        this.userContext = new UserBriefingContext(
            topics, history, projectMemory, topicMemory, agentMemories, plans, workspaces, repositories, clock);
    }

    public enum Scope {
        ROOT,
        CHILD
    }

    /**
     * Real origin metadata for the current task. Optional fields remain null when unavailable
     * (for example, eval runs without a trigger chat message) and are never fabricated.
     */
    public record TaskSource(
        Kind kind,
        String senderType,
        Long senderId,
        Long messageId,
        Long sequenceNo) {

        public enum Kind {
            TOPIC_MENTION("Topic mention"),
            DIRECT_MESSAGE("Direct message"),
            TOPIC_TASK("Topic task"),
            DIRECT_TASK("Direct task"),
            SUBAGENT("Subagent delegation");

            private final String label;

            Kind(String label) {
                this.label = label;
            }

            public String label() {
                return label;
            }
        }

        public static TaskSource topicMention(
            boolean triggeredByAgent, Long senderId, Long messageId, Long sequenceNo) {
            return new TaskSource(
                Kind.TOPIC_MENTION,
                triggeredByAgent ? "AGENT" : "USER",
                senderId,
                messageId,
                sequenceNo);
        }

        public static TaskSource directMessage(Long senderId, Long messageId, Long sequenceNo) {
            return new TaskSource(Kind.DIRECT_MESSAGE, "USER", senderId, messageId, sequenceNo);
        }

        public static TaskSource task(boolean direct, boolean triggeredByAgent, Long senderId) {
            return new TaskSource(
                direct ? Kind.DIRECT_TASK : Kind.TOPIC_TASK,
                triggeredByAgent ? "AGENT" : "USER",
                senderId,
                null,
                null);
        }

        public static TaskSource subagent(Long parentAgentId) {
            return new TaskSource(Kind.SUBAGENT, "AGENT", parentAgentId, null, null);
        }
    }

    public record UserBriefingRequest(
        Long actor,
        Long projectId,
        Long conversationId,
        Long agentId,
        Scope scope,
        boolean direct,
        Long triggerMessageId,
        String modelName,
        Long selectedWorkspaceId,
        TaskSource source,
        String instruction) {}

    /**
     * Renders the concise English system prompt partitioned by tags and pruned by scope, channel,
     * and project admin status. Visible published skills are sorted stably by ID in {@code <skills>}.
     */
    public String systemPrompt(
        AgentEntity agent,
        Long actor,
        Long projectId,
        Scope scope,
        boolean direct,
        boolean projectAdmin) {
        return systemPrompt.render(agent, actor, projectId, scope, direct, projectAdmin);
    }

    /**
     * Renders the complete initial user message: partitioned prefix-stable context followed by
     * {@code <current_task>}.
     */
    public String userMessage(UserBriefingRequest request) {
        StringBuilder message = new StringBuilder(userContext.render(request));
        appendSection(message, "current_task", buildCurrentTask(request.source(), request.instruction()));
        return message.toString();
    }

    public List<TopicMemberResponse> topicMembers(Long actor, Long projectId, Long topicId) {
        return topics.members(actor, projectId, topicId);
    }

    private String buildCurrentTask(TaskSource source, String instruction) {
        StringBuilder out = new StringBuilder();
        if (source != null) {
            if (source.kind() != null) {
                out.append("Source: ").append(source.kind().label());
            }
            if (source.kind() == TaskSource.Kind.SUBAGENT) {
                if (source.senderId() != null) {
                    appendLine(out, "Delegated by: AGENT " + source.senderId());
                }
            } else if (source.senderType() != null && !source.senderType().isBlank()) {
                String sender =
                    source.senderId() == null
                        ? source.senderType()
                        : source.senderType() + " " + source.senderId();
                appendLine(out, "Sender: " + sender);
            }
            if (source.messageId() != null) {
                appendLine(out, "Message ID: " + source.messageId());
            }
            if (source.sequenceNo() != null) {
                appendLine(out, "Sequence: " + source.sequenceNo());
            }
        }
        if (!out.isEmpty()) {
            out.append("\n\n");
        }
        if (instruction != null) {
            out.append(instruction);
        }
        return out.toString();
    }

    private static void appendLine(StringBuilder out, String line) {
        if (!out.isEmpty()) {
            out.append('\n');
        }
        out.append(line);
    }

}
