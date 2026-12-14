package qg.qgent.chat.tool;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import qg.qgent.chat.dto.ContextMessage;
import qg.qgent.chat.service.ChatHistoryService;
import qg.qgent.harness.tool.ToolCallback;
import qg.qgent.harness.tool.ToolOutput;
import qg.qgent.harness.tool.ToolRegistry;

class ChatHistorySearchToolTest {
    private final ChatHistoryService history = mock(ChatHistoryService.class);
    private final ChatHistorySearchTool tool = new ChatHistorySearchTool(history, 1L, 2L, 3L);

    @Test
    void returnsBoundedPlainTextExcerptsAndForwardsTruncationHint() {
        List<ContextMessage> messages = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            ContextMessage m = new ContextMessage((long) i, "TEXT", "USER", "u", "x".repeat(240));
            m.setId("10" + i);
            messages.add(m);
        }
        when(history.searchChatHistory(1L, 2L, 3L, "登录", 50))
            .thenReturn(new ChatHistoryService.SearchResult(messages, false));

        ToolOutput full = tool.searchChatHistory("登录", 50);
        assertThat(full.isOk()).isTrue();
        assertThat(full.text())
            .contains("conversation 3", "12", "messageId=100", "seq=0", "sender=USER u", "x".repeat(200) + "...")
            .doesNotContain("\"ok\"", "truncated");

        when(history.searchChatHistory(1L, 2L, 3L, "登录", 10))
            .thenReturn(new ChatHistoryService.SearchResult(messages.subList(0, 10), true));

        ToolOutput clipped = tool.searchChatHistory("登录", null);
        assertThat(clipped.isOk()).isTrue();
        assertThat(clipped.text())
            .contains("conversation 3", "10", "truncated", "limit");
    }

    @Test
    void blankQueryDoesNotQueryService() {
        ToolOutput output = tool.searchChatHistory(" ", null);
        assertThat(output.isFailed()).isTrue();
        assertThat(output.errorCode()).isEqualTo("CHAT_HISTORY_QUERY_REQUIRED");
        assertThat(output.text()).doesNotContain("\"ok\"");
        verifyNoInteractions(history);
    }

    @Test
    void everySearchQueriesFreshHistoryAndLimitsAreBounded() {
        when(history.searchChatHistory(1L, 2L, 3L, "key", 10))
            .thenReturn(new ChatHistoryService.SearchResult(List.of(), false));
        ToolOutput first = tool.searchChatHistory("key", null);
        assertThat(first.isOk()).isTrue();
        assertThat(first.text()).contains("No matching messages", "conversation 3");
        assertThat(tool.searchChatHistory("key", null).isOk()).isTrue();
        verify(history, times(2)).searchChatHistory(1L, 2L, 3L, "key", 10);
        when(history.searchChatHistory(1L, 2L, 3L, "key", 50))
            .thenReturn(new ChatHistoryService.SearchResult(List.of(), false));
        tool.searchChatHistory("key", 500);
        verify(history).searchChatHistory(1L, 2L, 3L, "key", 50);
    }

    @Test
    void readChatMessageReturnsFullUntranslatedBodyReplyToAndAttachmentWhileOmittingEmptyFields() {
        var message = new ContextMessage(7L, "FILE", "USER", "1", "需求全文", "88", "spec.md", "text/markdown", 512L);
        message.setId("5");
        message.setReplyToId("6");
        when(history.readChatMessage(1L, 2L, 3L, 5L)).thenReturn(message);

        var registry = new ToolRegistry(new ObjectMapper());
        registry.register(tool);
        assertThat(registry.callbacks()).extracting(ToolCallback::name)
            .containsExactlyInAnyOrder("search_chat_history", "read_chat_message");
        ToolCallback read = registry.callbacks().stream()
            .filter(callback -> callback.name().equals("read_chat_message"))
            .findFirst().orElseThrow();

        ToolOutput output = read.execute("{\"messageId\":\"5\"}");
        assertThat(output.isOk()).isTrue();
        assertThat(output.text())
            .contains("conversation=3", "messageId=5", "seq=7", "sender=USER 1", "replyToId=6",
                "attachmentId=88", "fileName=spec.md", "mediaType=text/markdown", "size=512", "需求全文")
            .doesNotContain("\"ok\"", "null");

        var plain = new ContextMessage(8L, "TEXT", "USER", "1", "普通消息");
        plain.setId("6");
        when(history.readChatMessage(1L, 2L, 3L, 6L)).thenReturn(plain);
        ToolOutput plainOut = read.execute("{\"messageId\":\"6\"}");
        assertThat(plainOut.isOk()).isTrue();
        assertThat(plainOut.text())
            .contains("conversation=3", "messageId=6", "普通消息")
            .doesNotContain("replyToId", "attachmentId", "null");
    }

    @Test
    void invalidMessageIdReturnsStructuredError() {
        ToolOutput output = tool.readChatMessage("not-a-number");
        assertThat(output.isFailed()).isTrue();
        assertThat(output.errorCode()).isEqualTo("MESSAGE_ID_INVALID");
        assertThat(output.text()).contains("MESSAGE_ID_INVALID").doesNotContain("\"ok\"");
    }
}
