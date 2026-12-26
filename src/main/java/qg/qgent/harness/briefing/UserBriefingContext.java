package qg.qgent.harness.briefing;

import qg.qgent.chat.dto.ContextMessage;
import qg.qgent.chat.dto.TopicMemberResponse;
import qg.qgent.chat.entity.TopicEntity;
import qg.qgent.chat.service.ChatHistoryService;
import qg.qgent.chat.service.TopicService;
import qg.qgent.harness.briefing.BriefingService.Scope;
import qg.qgent.harness.briefing.BriefingService.UserBriefingRequest;
import qg.qgent.harness.dto.AgentPlanResponse;
import qg.qgent.harness.dto.PlanStep;
import qg.qgent.harness.service.AgentPlanService;
import qg.qgent.memory.service.AgentMemoryService;
import qg.qgent.memory.service.ProjectMemoryService;
import qg.qgent.memory.service.TopicMemoryService;
import qg.qgent.workspace.entity.WorkspaceEntity;
import qg.qgent.workspace.service.WorkspaceRepositoryService;
import qg.qgent.workspace.service.WorkspaceService;

import java.time.Clock;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static qg.qgent.harness.briefing.BriefingSections.appendSection;
import static qg.qgent.harness.briefing.BriefingSections.stripTrailingNewlines;

final class UserBriefingContext {
    private static final int RECENT_MESSAGES = 30;

    private final TopicService topics;
    private final ChatHistoryService history;
    private final ProjectMemoryService projectMemory;
    private final TopicMemoryService topicMemory;
    private final AgentMemoryService agentMemories;
    private final AgentPlanService plans;
    private final WorkspaceService workspaces;
    private final WorkspaceRepositoryService repositories;
    private final Clock clock;

    UserBriefingContext(
        TopicService topics,
        ChatHistoryService history,
        ProjectMemoryService projectMemory,
        TopicMemoryService topicMemory,
        AgentMemoryService agentMemories,
        AgentPlanService plans,
        WorkspaceService workspaces,
        WorkspaceRepositoryService repositories,
        Clock clock) {
        this.topics = topics;
        this.history = history;
        this.projectMemory = projectMemory;
        this.topicMemory = topicMemory;
        this.agentMemories = agentMemories;
        this.plans = plans;
        this.workspaces = workspaces;
        this.repositories = repositories;
        this.clock = clock;
    }

    String render(UserBriefingRequest request) {
        StringBuilder briefing = new StringBuilder();
        appendMemorySection(
            briefing,
            "project_memory",
            projectMemory.get(request.actor(), request.projectId()).content());
        appendMemorySection(
            briefing, "agent_memory", agentMemories.view(request.projectId(), request.agentId()));
        if (request.scope() == Scope.ROOT) {
            appendSection(
                briefing,
                "session",
                request.direct()
                    ? buildDirectSession(request.conversationId())
                    : buildTopicSession(
                        request.actor(), request.projectId(), request.conversationId()));
        }
        if (!request.direct()) {
            appendMemorySection(
                briefing,
                "topic_memory",
                topicMemory.read(request.projectId(), request.conversationId()).content());
        }
        if (request.scope() == Scope.ROOT) {
            String plan =
                buildCurrentPlan(request.projectId(), request.conversationId(), request.agentId());
            if (!plan.isEmpty()) {
                appendSection(briefing, "plan", plan);
            }
            String recent =
                buildRecentMessages(
                    request.actor(),
                    request.projectId(),
                    request.conversationId(),
                    request.triggerMessageId());
            if (!recent.isEmpty()) {
                appendSection(briefing, "recent_messages", recent);
            }
        }
        appendEnvironment(
            briefing,
            request.projectId(),
            request.conversationId(),
            request.modelName(),
            request.selectedWorkspaceId());
        return briefing.toString();
    }

    private String buildTopicSession(Long actor, Long projectId, Long topicId) {
        TopicEntity topic = topics.requireTopic(projectId, topicId, actor);
        StringBuilder session = new StringBuilder();
        session.append("Type: Topic\n")
            .append("Topic: ")
            .append(topic.getName())
            .append(" (ID ")
            .append(topicId)
            .append(')');
        List<TopicMemberResponse> members = topics.members(actor, projectId, topicId);
        if (members != null && !members.isEmpty()) {
            session.append("\nMembers:");
            for (TopicMemberResponse member : members) {
                session.append("\n- ")
                    .append(member.memberType())
                    .append(' ')
                    .append(member.id())
                    .append(": ")
                    .append(member.displayName());
                if ("AGENT".equals(member.memberType())
                    && member.description() != null
                    && !member.description().isBlank()) {
                    session.append(" (Role: ").append(member.description().trim()).append(')');
                }
            }
        }
        return session.toString();
    }

    private String buildDirectSession(Long conversationId) {
        return "Type: Direct chat\nConversation ID: " + conversationId;
    }

    private String buildCurrentPlan(Long projectId, Long conversationId, Long agentId) {
        AgentPlanResponse current = plans.currentPlan(projectId, conversationId, agentId);
        if (current == null || current.steps().isEmpty()) {
            return "";
        }
        StringBuilder out = new StringBuilder();
        List<PlanStep> steps = current.steps();
        for (int i = 0; i < steps.size(); i++) {
            if (i > 0) out.append('\n');
            PlanStep step = steps.get(i);
            out.append(i + 1)
                .append(". [")
                .append(step.status().name())
                .append("] ")
                .append(step.content());
        }
        return out.toString();
    }

    private String buildRecentMessages(
        Long actor, Long projectId, Long conversationId, Long triggerMessageId) {
        List<ContextMessage> messages =
            history.recentMessages(actor, projectId, conversationId, RECENT_MESSAGES);
        if (messages == null || messages.isEmpty()) {
            return "";
        }
        StringBuilder out = new StringBuilder();
        for (ContextMessage message : messages) {
            if (isTriggerMessage(message, triggerMessageId)) continue;
            if (!out.isEmpty()) out.append('\n');
            out.append(messageLine(message));
        }
        return out.toString();
    }

    private boolean isTriggerMessage(ContextMessage message, Long triggerMessageId) {
        return triggerMessageId != null
            && message.id() != null
            && message.id().equals(triggerMessageId.toString());
    }

    private String messageLine(ContextMessage message) {
        String sender =
            message.senderId() == null
                ? message.senderType()
                : message.senderType() + " " + message.senderId();
        StringBuilder line =
            new StringBuilder()
                .append('[')
                .append(message.sequence())
                .append("] ")
                .append(sender)
                .append(": ");
        String text = message.text();
        if (text != null && !text.isEmpty()) {
            line.append(text);
        }
        if (message.attachmentId() != null) {
            if (text != null && !text.isEmpty()) {
                line.append(' ');
            }
            line.append(attachmentLine(message));
        }
        return line.toString();
    }

    /**
     * Clients only guarantee attachmentId; omit absent metadata fields rather than rendering null.
     */
    private String attachmentLine(ContextMessage message) {
        List<String> parts = new ArrayList<>();
        if (message.fileName() != null) parts.add(message.fileName());
        parts.add("attachment ID " + message.attachmentId());
        if (message.mediaType() != null) parts.add(message.mediaType());
        if (message.size() != null) parts.add(message.size() + " bytes");
        return "["
            + ("IMAGE".equals(message.type()) ? "image" : "file")
            + " "
            + String.join(", ", parts)
            + "]";
    }

    private void appendEnvironment(
        StringBuilder briefing,
        Long projectId,
        Long conversationId,
        String modelName,
        Long selectedWorkspaceId) {
        StringBuilder env = new StringBuilder();
        env.append("Date: ").append(LocalDate.now(clock));
        if (modelName != null && !modelName.isBlank()) {
            env.append("\nModel: ").append(modelName.trim());
        }
        env.append("\nOS: Linux (Docker sandbox)");
        env.append("\nSandbox working directory: /workspace");
        appendWorkspaceEnvironment(env, projectId, conversationId, selectedWorkspaceId);
        appendSection(briefing, "environment", env.toString());
    }

    private void appendWorkspaceEnvironment(
        StringBuilder env, Long projectId, Long conversationId, Long selectedWorkspaceId) {
        boolean selected = selectedWorkspaceId != null;
        WorkspaceEntity workspace =
            selected
                ? workspaces.find(projectId, selectedWorkspaceId).orElse(null)
                : workspaces.findByTopic(projectId, conversationId).orElse(null);
        if (selected) {
            if (workspace != null && conversationId != null && conversationId.equals(workspace.getTopicId())) {
                env.append("\nWorkspace: ").append(workspace.getId()).append(" (conversation, selected)");
            } else {
                long id = workspace != null ? workspace.getId() : selectedWorkspaceId;
                env.append("\nWorkspace: ").append(id).append(" (selected)");
            }
        } else if (workspace != null) {
            env.append("\nWorkspace: ")
                .append(workspace.getId())
                .append(" (conversation)");
        } else {
            env.append("\nWorkspace: none (not created yet)");
            env.append("\nPrepared repositories: none");
            return;
        }
        List<WorkspaceRepositoryService.RepositoryView> prepared =
            workspace == null
                ? List.of()
                : repositories.list(projectId, workspace).stream()
                    .filter(repo -> "READY".equals(repo.state()))
                    .toList();
        if (prepared.isEmpty()) {
            env.append("\nPrepared repositories: none");
            return;
        }
        env.append("\nPrepared repositories:");
        for (WorkspaceRepositoryService.RepositoryView repo : prepared) {
            env.append("\n- ").append(repo.formatPrepared());
        }
    }

    private static void appendMemorySection(StringBuilder out, String tag, String content) {
        if (content == null || content.isBlank()) {
            return;
        }
        appendSection(out, tag, stripTrailingNewlines(content));
    }
}
