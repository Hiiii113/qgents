package qg.qgent.chat.tool;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import qg.qgent.chat.dto.ContextMessage;
import qg.qgent.chat.service.ChatHistoryService;
import qg.qgent.chat.service.CrossGroupAccessService;
import qg.qgent.harness.tool.ToolRegistry;

class ChatHistorySearchToolTest {
    private final ChatHistoryService history = mock(ChatHistoryService.class);
    private final CrossGroupAccessService access = mock(CrossGroupAccessService.class);
    private final ChatHistorySearchTool tool = new ChatHistorySearchTool(history, access, 1L, 2L, 3L, 4L);

    @Test
    void returnsTheRequestedNumberOfBoundedDigestsAndForwardsServiceTruncation() {
        List<ContextMessage> messages = new ArrayList<>();
        for (int i = 0; i < 12; i++) messages.add(new ContextMessage((long) i, "TEXT", "USER", "u", "x".repeat(240)));
        when(history.searchChatHistory(1L, 2L, 3L, "登录", 50))
            .thenReturn(new ChatHistoryService.SearchResult(messages, false));
        var result = tool.searchChatHistory("登录", null, 50);
        assertThat(result).containsEntry("ok", true).doesNotContainKey("truncated");
        assertThat((List<?>) result.get("messages")).hasSize(12);
        assertThat((String) ((Map<?, ?>) ((List<?>) result.get("messages")).getFirst()).get("text")).hasSize(203).endsWith("...");
        verifyNoInteractions(access);
        when(history.searchChatHistory(1L, 2L, 3L, "登录", 10))
            .thenReturn(new ChatHistoryService.SearchResult(messages.subList(0, 10), true));
        var clipped = tool.searchChatHistory("登录", null, null);
        assertThat((List<?>) clipped.get("messages")).hasSize(10);
        assertThat(clipped).containsEntry("truncated", true);
    }

    @Test
    void blankQueryDoesNotQueryService() {
        assertThat(tool.searchChatHistory(" ", null, null)).containsEntry("errorCode", "CHAT_HISTORY_QUERY_REQUIRED");
        verifyNoInteractions(history, access);
    }

    @Test
    void everySearchQueriesFreshHistoryAndLimitsAreBounded() {
        when(history.searchChatHistory(1L, 2L, 3L, "key", 10))
            .thenReturn(new ChatHistoryService.SearchResult(List.of(), false));
        assertThat(tool.searchChatHistory("key", null, null)).containsEntry("ok", true);
        assertThat(tool.searchChatHistory("key", null, null)).containsEntry("ok", true);
        verify(history, times(2)).searchChatHistory(1L, 2L, 3L, "key", 10);
        when(history.searchChatHistory(1L, 2L, 3L, "key", 50))
            .thenReturn(new ChatHistoryService.SearchResult(List.of(), false));
        tool.searchChatHistory("key", null, 500);
        verify(history).searchChatHistory(1L, 2L, 3L, "key", 50);
    }

    @Test
    void serializedMessageContainsFullBodyAndReplyRelationship() throws Exception {
        var message = new ContextMessage(7L, "TEXT", "USER", "1", "需求全文");
        message.setId("5");
        message.setReplyToId("6");
        when(history.readChatMessage(1L, 2L, 3L, 5L)).thenReturn(message);
        var json = new ObjectMapper();
        var registry = new ToolRegistry(json);
        registry.register(tool);
        assertThat(registry.callbacks()).extracting(callback -> callback.name()).containsExactlyInAnyOrder("list_groups", "search_chat_history", "read_chat_message");
        String output = registry.callbacks().stream().filter(callback -> callback.name().equals("read_chat_message")).findFirst().orElseThrow().call("{\"messageId\":\"5\"}");
        var result = json.readTree(output);
        assertThat(result.at("/ok").asBoolean()).isTrue();
        assertThat(result.at("/message/id").asText()).isEqualTo("5");
        assertThat(result.at("/message/replyToId").asText()).isEqualTo("6");
        assertThat(result.at("/message/text").asText()).isEqualTo("需求全文");
    }
}
