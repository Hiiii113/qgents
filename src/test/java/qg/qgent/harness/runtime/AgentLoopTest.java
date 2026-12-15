package qg.qgent.harness.runtime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;
import qg.qgent.harness.entity.FailureCode;
import qg.qgent.harness.model.ModelClient;
import qg.qgent.harness.model.ModelFailureException;
import qg.qgent.harness.model.ModelMessage;
import qg.qgent.harness.tool.ParallelTool;
import qg.qgent.harness.tool.Tool;
import qg.qgent.harness.tool.ToolCallback;
import qg.qgent.harness.tool.ToolOutput;
import qg.qgent.harness.tool.ToolParam;
import qg.qgent.harness.tool.ToolRegistry;
import qg.qgent.support.TestIds;
import reactor.core.publisher.Mono;

class AgentLoopTest {
    private final ModelClient model = mock(ModelClient.class);

    @org.junit.jupiter.api.BeforeEach
    void stubDefaultContextWindow() {
        when(model.contextWindow())
                .thenReturn(qg.qgent.harness.model.AiModelProperties.DEFAULT_CONTEXT_WINDOW);
    }

    private AgentLoop loop(int rounds) {
        return loop(rounds, Duration.ofMinutes(5));
    }

    private AgentLoop loop(int rounds, Duration timeout) {
        return new AgentLoop(model, new ObjectMapper(), rounds, 4, timeout);
    }

    @Test
    void textReplyFinishesWithoutExecutingTools() {
        AgentLoop loop = loop(3);
        when(model.stream(any(), any())).thenReturn(reply("你好"));
        Counter tools = new Counter();
        AgentLoop.Result result =
                loop.run(
                        TestIds.next(),
                        "通用 Agent",
                        List.of(new ModelMessage.UserMessage("你好")),
                        () -> callbacks(tools),
                        () -> false);
        assertThat(result.success()).isTrue();
        assertThat(result.text()).isEqualTo("你好");
        assertThat(tools.calls).isZero();
        verify(model, times(1)).stream(any(), any());
    }

    @Test
    void executesToolThenPassesResultBackToModel() {
        AgentLoop loop = loop(3);
        when(model.stream(any(), any())).thenReturn(toolCall("count"), reply("完成"));
        Counter tools = new Counter();
        AgentLoop.Result result =
                loop.run(
                        TestIds.next(),
                        "通用 Agent",
                        List.of(new ModelMessage.UserMessage("执行")),
                        () -> callbacks(tools),
                        () -> false);
        assertThat(result.success()).isTrue();
        assertThat(tools.calls).isEqualTo(1);
        ArgumentCaptor<ModelClient.Request> requests =
                ArgumentCaptor.forClass(ModelClient.Request.class);
        verify(model, times(2)).stream(requests.capture(), any());
        assertThat(requests.getAllValues().get(1).messages())
                .anySatisfy(message -> {
                    if (message instanceof ModelMessage.ToolResponseMessage response) {
                        assertThat(response.responses().getFirst().id()).isEqualTo("call-1");
                        assertThat(response.responses().getFirst().responseData()).contains("1");
                    } else {
                        throw new AssertionError("需要工具结果消息");
                    }
                });
        assertThat(requests.getAllValues().get(1).messages().getLast())
                .isInstanceOf(ModelMessage.ToolResponseMessage.class);
        assertThat(requests.getAllValues().getFirst().tools())
                .extracting(ModelClient.ToolDefinition::name)
                .containsExactly("count");
    }

    @Test
    void continuingChildConversationKeepsEarlierToolResults() {
        AgentLoop loop = loop(4);
        when(model.stream(any(), any()))
                .thenReturn(toolCall("count"), reply("第一轮完成"), reply("补充后完成"));
        Counter tools = new Counter();
        AgentLoop.Conversation conversation =
                loop.conversation("临时子 Agent", List.of(new ModelMessage.UserMessage("检查代码")));

        assertThat(
                        loop.run(
                                        TestIds.next(),
                                        conversation,
                                        () -> callbacks(tools),
                                        () -> false)
                                .success())
                .isTrue();
        conversation.addUserMessage("再说明刚才工具返回的数字");
        AgentLoop.Result resumed =
                loop.run(
                        TestIds.next(),
                        conversation,
                        () -> callbacks(tools),
                        () -> false);

        assertThat(resumed.success()).isTrue();
        assertThat(resumed.text()).isEqualTo("补充后完成");
        ArgumentCaptor<ModelClient.Request> requests =
                ArgumentCaptor.forClass(ModelClient.Request.class);
        verify(model, times(3)).stream(requests.capture(), any());
        assertThat(requests.getAllValues().getLast().messages())
                .anySatisfy(
                        message -> assertThat(text(message)).contains("再说明刚才工具返回的数字"))
                .anySatisfy(message -> {
                    if (message instanceof ModelMessage.ToolResponseMessage response) {
                        assertThat(response.responses().getFirst().responseData()).contains("1");
                    } else {
                        throw new AssertionError("续接应保留此前工具结果");
                    }
                });
    }

    @Test
    void foldsOlderLargeToolResultsAt80PercentWhileProtectingRecentSixRoundsAndToolCallPairing() {
        when(model.contextWindow()).thenReturn(10_000L);
        AgentLoop loop = loop(12);
        String largePayload = "result-block-".repeat(80); // 1040 chars > foldable threshold
        String smallPayload = "short-ok";
        AtomicInteger call = new AtomicInteger();
        when(model.stream(any(), any()))
                .thenAnswer(
                        invocation -> {
                            int n = call.incrementAndGet();
                            if (n == 1) {
                                return Mono.just(
                                        new ModelClient.Reply(
                                                new ModelMessage.AssistantMessage(
                                                        "",
                                                        List.of(
                                                                new ModelMessage.ToolCall(
                                                                        "call-1-big", "big", "{}"),
                                                                new ModelMessage.ToolCall(
                                                                        "call-1-small", "small", "{}")),
                                                        "think-round-1"),
                                                "tool_calls",
                                                new ModelClient.Usage(1_000, 40, 0, 10)));
                            }
                            if (n <= 7) {
                                long prompt = n == 7 ? 7_950L : 1_000L + n * 300L;
                                return Mono.just(
                                        new ModelClient.Reply(
                                                new ModelMessage.AssistantMessage(
                                                        "",
                                                        List.of(
                                                                new ModelMessage.ToolCall(
                                                                        "call-" + n, "big", "{}")),
                                                        null),
                                                "tool_calls",
                                                new ModelClient.Usage(prompt, 30, 0, 0)));
                            }
                            return reply("done");
                        });
        AgentLoop.Conversation conversation =
                loop.conversation("Agent", List.of(new ModelMessage.UserMessage("Initial task")));

        AgentLoop.Result result =
                loop.run(
                        TestIds.next(),
                        conversation,
                        () -> callbacks(new BigAndSmallTools(largePayload, smallPayload)),
                        () -> false);

        assertThat(result.success()).isTrue();
        ArgumentCaptor<ModelClient.Request> requests =
                ArgumentCaptor.forClass(ModelClient.Request.class);
        verify(model, times(8)).stream(requests.capture(), any());
        // Round 7 has only 6 prior rounds: nothing folded yet.
        assertThat(response(requests.getAllValues().get(6).messages(), "call-1-big").responseData())
                .contains(largePayload);
        // Round 8 reaches >= 80% (7950 + new assistant/tool output >= 8000): round 1 large output folds,
        // while initial task, reasoningContent, small tool output, toolCallId pairing, and recent 6 rounds (2..7) stay intact.
        List<ModelMessage> round8 = requests.getAllValues().get(7).messages();
        assertThat(text(round8.get(1))).isEqualTo("Initial task");
        ModelMessage.AssistantMessage firstAssistant = (ModelMessage.AssistantMessage) round8.get(2);
        assertThat(firstAssistant.toolCalls())
                .extracting(ModelMessage.ToolCall::id)
                .containsExactly("call-1-big", "call-1-small");
        assertThat(firstAssistant.reasoningContent()).isEqualTo("think-round-1");
        assertThat(response(round8, "call-1-big").responseData())
                .doesNotContain("result-block-")
                .contains("folded")
                .doesNotContainPattern("[\\u4e00-\\u9fff]");
        assertThat(response(round8, "call-1-small").responseData()).isEqualTo(smallPayload);
        for (int protectedRound = 2; protectedRound <= 7; protectedRound++) {
            assertThat(response(round8, "call-" + protectedRound).responseData())
                    .as("round %d must stay protected inside recent 6 rounds", protectedRound)
                    .contains(largePayload);
        }
    }

    @Test
    void doesNotFoldWhenOccupancyStaysJustBelow80Percent() {
        when(model.contextWindow()).thenReturn(10_000L);
        AgentLoop loop = loop(12);
        String largePayload = "x".repeat(600);
        AtomicInteger call = new AtomicInteger();
        when(model.stream(any(), any()))
                .thenAnswer(
                        invocation -> {
                            int n = call.incrementAndGet();
                            if (n == 1) {
                                return Mono.just(
                                        new ModelClient.Reply(
                                                new ModelMessage.AssistantMessage(
                                                        "",
                                                        List.of(new ModelMessage.ToolCall("call-1", "big", "{}")),
                                                        null),
                                                "tool_calls",
                                                new ModelClient.Usage(1_000, 10, 0, 0)));
                            }
                            if (n <= 7) {
                                // Round 7: 7900 prompt + ~20 assistant + ~10 small tool response < 8000 (80%).
                                long prompt = n == 7 ? 7_900L : 2_000L;
                                return Mono.just(
                                        new ModelClient.Reply(
                                                new ModelMessage.AssistantMessage(
                                                        "",
                                                        List.of(new ModelMessage.ToolCall("call-" + n, "small", "{}")),
                                                        null),
                                                "tool_calls",
                                                new ModelClient.Usage(prompt, 20, 0, 0)));
                            }
                            return reply("done");
                        });
        AgentLoop.Conversation conversation =
                loop.conversation("Agent", List.of(new ModelMessage.UserMessage("Initial task")));

        AgentLoop.Result result =
                loop.run(
                        TestIds.next(),
                        conversation,
                        () -> callbacks(new BigAndSmallTools(largePayload, "ok")),
                        () -> false);

        assertThat(result.success()).isTrue();
        ArgumentCaptor<ModelClient.Request> requests =
                ArgumentCaptor.forClass(ModelClient.Request.class);
        verify(model, times(8)).stream(requests.capture(), any());
        assertThat(response(requests.getAllValues().get(7).messages(), "call-1").responseData())
                .isEqualTo(largePayload);
    }

    @Test
    void anchorsOnReportedPromptTokensWithoutDoubleCountingEarlierLargeHistory() {
        when(model.contextWindow()).thenReturn(10_000L);
        AgentLoop loop = loop(12);
        String hugePayload = "a".repeat(12_000); // ~3000 estimated tokens each
        AtomicInteger call = new AtomicInteger();
        when(model.stream(any(), any()))
                .thenAnswer(
                        invocation -> {
                            int n = call.incrementAndGet();
                            if (n <= 6) {
                                return Mono.just(
                                        new ModelClient.Reply(
                                                new ModelMessage.AssistantMessage(
                                                        "",
                                                        List.of(new ModelMessage.ToolCall("call-" + n, "big", "{}")),
                                                        null),
                                                "tool_calls",
                                                new ModelClient.Usage(4_000, 20, 0, 0)));
                            }
                            if (n == 7) {
                                // Reported promptTokens is 5000 even though prior 6 huge payloads sum to >18000 heuristic tokens.
                                return Mono.just(
                                        new ModelClient.Reply(
                                                new ModelMessage.AssistantMessage(
                                                        "",
                                                        List.of(new ModelMessage.ToolCall("call-7", "small", "{}")),
                                                        null),
                                                "tool_calls",
                                                new ModelClient.Usage(5_000, 20, 0, 0)));
                            }
                            if (n == 8) {
                                // Now add a genuinely large new tool result (~3000 tokens) on top of 5200 promptTokens -> >= 8000.
                                return Mono.just(
                                        new ModelClient.Reply(
                                                new ModelMessage.AssistantMessage(
                                                        "",
                                                        List.of(new ModelMessage.ToolCall("call-8", "big", "{}")),
                                                        null),
                                                "tool_calls",
                                                new ModelClient.Usage(5_200, 20, 0, 0)));
                            }
                            return reply("done");
                        });

        AgentLoop.Result result =
                loop.run(
                        TestIds.next(),
                        "Agent",
                        List.of(new ModelMessage.UserMessage("Task")),
                        () -> callbacks(new BigAndSmallTools(hugePayload, "ok")),
                        () -> false);

        assertThat(result.success()).isTrue();
        ArgumentCaptor<ModelClient.Request> requests =
                ArgumentCaptor.forClass(ModelClient.Request.class);
        verify(model, times(9)).stream(requests.capture(), any());
        // Round 8 stayed anchored on 5000 + small delta (~5030 < 8000): no double counting, no fold!
        assertThat(response(requests.getAllValues().get(7).messages(), "call-1").responseData())
                .isEqualTo(hugePayload);
        // Round 9 added ~3000 tokens from round 8's new tool result (5200 + 3000 >= 8000): folds rounds 1..2.
        List<ModelMessage> round9 = requests.getAllValues().get(8).messages();
        assertThat(response(round9, "call-1").responseData()).contains("folded");
        assertThat(response(round9, "call-2").responseData()).contains("folded");
        assertThat(response(round9, "call-3").responseData()).isEqualTo(hugePayload);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "tool_definitions",
                "tool_arguments",
                "reasoning_content",
                "staged_image",
                "appended_update"
            })
    void accountsForToolDefinitionsArgumentsReasoningContentStagedImagesAndUpdates(
            String inputKind) {
        when(model.contextWindow()).thenReturn(10_000L);
        AgentLoop loop = loop(12);
        String largePayload = "z".repeat(800);
        String extraText = "k".repeat(3_200); // ~800 tokens -> pushes 7500 over 8000
        AgentLoop.Conversation conversation =
                loop.conversation("Agent", List.of(new ModelMessage.UserMessage("Task")));
        BigAndSmallTools baseTools = new BigAndSmallTools(largePayload, "ok");
        ImageTools imageTools = new ImageTools(conversation, () -> {});
        LargeSchemaTools largeSchemaTools = new LargeSchemaTools();
        AtomicInteger call = new AtomicInteger();
        when(model.stream(any(), any()))
                .thenAnswer(
                        invocation -> {
                            int n = call.incrementAndGet();
                            if (n == 1) {
                                return Mono.just(
                                        new ModelClient.Reply(
                                                new ModelMessage.AssistantMessage(
                                                        "",
                                                        List.of(new ModelMessage.ToolCall("call-1", "big", "{}")),
                                                        null),
                                                "tool_calls",
                                                new ModelClient.Usage(1_000, 10, 0, 0)));
                            }
                            if (n <= 6) {
                                return Mono.just(
                                        new ModelClient.Reply(
                                                new ModelMessage.AssistantMessage(
                                                        "",
                                                        List.of(new ModelMessage.ToolCall("call-" + n, "small", "{}")),
                                                        null),
                                                "tool_calls",
                                                new ModelClient.Usage(2_000, 10, 0, 0)));
                            }
                            if (n == 7) {
                                // Reported promptTokens is 7500 (75% < 80%), completionTokens=0 so the specific
                                // delta input being tested must be what pushes round 8 over 80% (8000).
                                return switch (inputKind) {
                                    case "tool_arguments" -> Mono.just(
                                            new ModelClient.Reply(
                                                    new ModelMessage.AssistantMessage(
                                                            "",
                                                            List.of(
                                                                    new ModelMessage.ToolCall(
                                                                            "call-7",
                                                                            "echo_small",
                                                                            "{\"input\":\"" + extraText + "\"}")),
                                                            null),
                                                    "tool_calls",
                                                    new ModelClient.Usage(7_500, 0, 0, 0)));
                                    case "reasoning_content" -> Mono.just(
                                            new ModelClient.Reply(
                                                    new ModelMessage.AssistantMessage(
                                                            "",
                                                            List.of(new ModelMessage.ToolCall("call-7", "small", "{}")),
                                                            extraText),
                                                    "tool_calls",
                                                    new ModelClient.Usage(7_500, 0, 0, 0)));
                                    case "staged_image" -> Mono.just(
                                            new ModelClient.Reply(
                                                    new ModelMessage.AssistantMessage(
                                                            "",
                                                            List.of(
                                                                    new ModelMessage.ToolCall(
                                                                            "call-7",
                                                                            "show_image",
                                                                            "{\"attachmentId\":\"7\"}")),
                                                            null),
                                                    "tool_calls",
                                                    new ModelClient.Usage(7_500, 0, 0, 0)));
                                    default -> Mono.just(
                                            new ModelClient.Reply(
                                                    new ModelMessage.AssistantMessage(
                                                            "",
                                                            List.of(new ModelMessage.ToolCall("call-7", "small", "{}")),
                                                            null),
                                                    "tool_calls",
                                                    new ModelClient.Usage(7_500, 0, 0, 0)));
                                };
                            }
                            return reply("done");
                        });

        AgentLoop.UpdateSource updates =
                new AgentLoop.UpdateSource() {
                    private boolean delivered;

                    public List<ModelMessage> drain() {
                        if ("appended_update".equals(inputKind) && !delivered && call.get() == 7) {
                            delivered = true;
                            return List.of(new ModelMessage.UserMessage("Appended mention: " + extraText));
                        }
                        return List.of();
                    }

                    public List<ModelMessage> awaitNext() {
                        return List.of();
                    }
                };

        AgentLoop.Result result =
                loop.run(
                        TestIds.next(),
                        conversation,
                        () -> {
                            if ("tool_definitions".equals(inputKind) && call.get() >= 7) {
                                return callbacks(baseTools, imageTools, largeSchemaTools);
                            }
                            return callbacks(baseTools, imageTools);
                        },
                        () -> false,
                        updates);

        assertThat(result.success()).isTrue();
        ArgumentCaptor<ModelClient.Request> requests =
                ArgumentCaptor.forClass(ModelClient.Request.class);
        verify(model, times(8)).stream(requests.capture(), any());
        assertThat(response(requests.getAllValues().get(7).messages(), "call-1").responseData())
                .as("inputKind=%s should push occupancy >= 80%% and trigger folding", inputKind)
                .contains("folded");
    }

    @Test
    void postFoldReevaluatedOccupancyDropsInsteadOfStayingPinnedToStalePromptTokens() {
        when(model.contextWindow()).thenReturn(10_000L);
        AgentLoop loop = loop(16);
        String hugePayload = "p".repeat(16_000); // ~4000 estimated tokens
        AtomicInteger call = new AtomicInteger();
        when(model.stream(any(), any()))
                .thenAnswer(
                        invocation -> {
                            int n = call.incrementAndGet();
                            if (n == 1 || n == 2) {
                                return Mono.just(
                                        new ModelClient.Reply(
                                                new ModelMessage.AssistantMessage(
                                                        "",
                                                        List.of(new ModelMessage.ToolCall("call-" + n, "big", "{}")),
                                                        null),
                                                "tool_calls",
                                                new ModelClient.Usage(2_000, 20, 0, 0)));
                            }
                            if (n <= 7) {
                                long prompt = n == 7 ? 8_200L : 4_000L;
                                return Mono.just(
                                        new ModelClient.Reply(
                                                new ModelMessage.AssistantMessage(
                                                        "",
                                                        List.of(new ModelMessage.ToolCall("call-" + n, "small", "{}")),
                                                        null),
                                                "tool_calls",
                                                new ModelClient.Usage(prompt, 20, 0, 0)));
                            }
                            if (n <= 11) {
                                // No fresh promptTokens reported after round 8's fold; small deltas only.
                                return Mono.just(
                                        new ModelClient.Reply(
                                                new ModelMessage.AssistantMessage(
                                                        "",
                                                        List.of(new ModelMessage.ToolCall("call-" + n, "small", "{}")),
                                                        null),
                                                "tool_calls",
                                                ModelClient.Usage.ZERO));
                            }
                            if (n == 12) {
                                // Round 12 adds a new large payload (~4000 tokens), pushing occupancy back >= 80%.
                                return Mono.just(
                                        new ModelClient.Reply(
                                                new ModelMessage.AssistantMessage(
                                                        "",
                                                        List.of(new ModelMessage.ToolCall("call-12", "big", "{}")),
                                                        null),
                                                "tool_calls",
                                                ModelClient.Usage.ZERO));
                            }
                            return reply("done");
                        });

        AgentLoop.Result result =
                loop.run(
                        TestIds.next(),
                        "Agent",
                        List.of(new ModelMessage.UserMessage("Task")),
                        () -> callbacks(new BigAndSmallTools(hugePayload, "ok")),
                        () -> false);

        assertThat(result.success()).isTrue();
        ArgumentCaptor<ModelClient.Request> requests =
                ArgumentCaptor.forClass(ModelClient.Request.class);
        verify(model, times(13)).stream(requests.capture(), any());
        // Round 8 folded call-1 (~4000 tokens freed -> occupancy dropped well below 80%).
        assertThat(response(requests.getAllValues().get(7).messages(), "call-1").responseData())
                .contains("folded");
        // Round 12 (4 rounds after round 8): call-2 is outside recent 6 rounds, but re-evaluated occupancy
        // dropped below 80% after round 8's fold so round 12 must NOT spuriously fold call-2.
        assertThat(response(requests.getAllValues().get(11).messages(), "call-2").responseData())
                .isEqualTo(hugePayload);
        // After round 12 adds another ~4000-token payload, round 13 exceeds 80% again and folds call-2.
        assertThat(response(requests.getAllValues().get(12).messages(), "call-2").responseData())
                .contains("folded");
    }

    @Test
    void enforcesFourRoundIntervalAfterActualFoldAndAllowsExactBoundaryAtRound24AfterRound20() {
        when(model.contextWindow()).thenReturn(10_000L);
        AgentLoop loop = loop(30);
        String largePayload = "m".repeat(800);
        AtomicInteger call = new AtomicInteger();
        when(model.stream(any(), any()))
                .thenAnswer(
                        invocation -> {
                            int n = call.incrementAndGet();
                            if (n <= 23) {
                                // Stay below 80% until round 19's reply pushes round 20 to >= 80%.
                                long prompt = n < 19 ? 4_000L : 8_500L;
                                return Mono.just(
                                        new ModelClient.Reply(
                                                new ModelMessage.AssistantMessage(
                                                        "",
                                                        List.of(new ModelMessage.ToolCall("call-" + n, "big", "{}")),
                                                        null),
                                                "tool_calls",
                                                new ModelClient.Usage(prompt, 20, 0, 0)));
                            }
                            return reply("done");
                        });

        AgentLoop.Result result =
                loop.run(
                        TestIds.next(),
                        "Agent",
                        List.of(new ModelMessage.UserMessage("Long task")),
                        () -> callbacks(new BigAndSmallTools(largePayload, "ok")),
                        () -> false);

        assertThat(result.success()).isTrue();
        ArgumentCaptor<ModelClient.Request> requests =
                ArgumentCaptor.forClass(ModelClient.Request.class);
        verify(model, times(24)).stream(requests.capture(), any());
        // Round 19: still below 80%, nothing folded.
        assertThat(response(requests.getAllValues().get(18).messages(), "call-1").responseData())
                .isEqualTo(largePayload);
        // Round 20: first fold! Rounds 1..13 folded; recent 6 rounds (14..19) preserved.
        List<ModelMessage> round20 = requests.getAllValues().get(19).messages();
        assertThat(response(round20, "call-13").responseData()).contains("folded");
        assertThat(response(round20, "call-14").responseData()).isEqualTo(largePayload);
        // Rounds 21, 22, 23: within 4-round cooldown despite >= 80% occupancy -> prefix stays identical.
        for (int roundIdx : List.of(20, 21, 22)) {
            List<ModelMessage> later = requests.getAllValues().get(roundIdx).messages();
            assertThat(later.subList(0, round20.size())).containsExactlyElementsOf(round20);
            assertThat(response(later, "call-14").responseData()).isEqualTo(largePayload);
        }
        // Round 24 (24 - 20 == 4): cooldown elapsed -> rounds 14..17 fold, recent 6 rounds (18..23) preserved.
        List<ModelMessage> round24 = requests.getAllValues().get(23).messages();
        for (int foldedRound = 14; foldedRound <= 17; foldedRound++) {
            assertThat(response(round24, "call-" + foldedRound).responseData()).contains("folded");
        }
        for (int protectedRound = 18; protectedRound <= 23; protectedRound++) {
            assertThat(response(round24, "call-" + protectedRound).responseData())
                    .isEqualTo(largePayload);
        }
    }

    @Test
    void unchangedFoldAttemptDoesNotStartOrResetFourRoundInterval() {
        when(model.contextWindow()).thenReturn(10_000L);
        AgentLoop loop = loop(16);
        String largePayload = "f".repeat(800);
        AtomicInteger call = new AtomicInteger();
        when(model.stream(any(), any()))
                .thenAnswer(
                        invocation -> {
                            int n = call.incrementAndGet();
                            if (n <= 12) {
                                // Only rounds 1 and 6 produce large outputs; every round is >= 80%.
                                String toolName = (n == 1 || n == 6) ? "big" : "small";
                                return Mono.just(
                                        new ModelClient.Reply(
                                                new ModelMessage.AssistantMessage(
                                                        "",
                                                        List.of(new ModelMessage.ToolCall("call-" + n, toolName, "{}")),
                                                        null),
                                                "tool_calls",
                                                new ModelClient.Usage(8_500, 20, 0, 0)));
                            }
                            return reply("done");
                        });

        AgentLoop.Result result =
                loop.run(
                        TestIds.next(),
                        "Agent",
                        List.of(new ModelMessage.UserMessage("Task")),
                        () -> callbacks(new BigAndSmallTools(largePayload, "ok")),
                        () -> false);

        assertThat(result.success()).isTrue();
        ArgumentCaptor<ModelClient.Request> requests =
                ArgumentCaptor.forClass(ModelClient.Request.class);
        verify(model, times(13)).stream(requests.capture(), any());
        // Rounds 2..7 were >= 80% with nothing foldable (all within recent 6 rounds). That did NOT start
        // an interval, so round 8 folds call-1 immediately as soon as it ages out.
        assertThat(response(requests.getAllValues().get(6).messages(), "call-1").responseData())
                .isEqualTo(largePayload);
        assertThat(response(requests.getAllValues().get(7).messages(), "call-1").responseData())
                .contains("folded");
        // Round 12 (12 - 8 == 4): interval elapsed, but calls 2..5 are all small (unchanged history).
        // Because round 12 changed nothing, it did NOT reset the interval to 12, so round 13 immediately
        // folds call-6 as soon as call-6 ages out of the recent 6 rounds (7..12).
        assertThat(response(requests.getAllValues().get(11).messages(), "call-6").responseData())
                .isEqualTo(largePayload);
        assertThat(response(requests.getAllValues().get(12).messages(), "call-6").responseData())
                .contains("folded");
    }

    @Test
    void doesNotCompactWhenPostFoldOccupancyDropsBelow90Percent() {
        when(model.contextWindow()).thenReturn(10_000L);
        AgentLoop loop = loop(12);
        String hugePayload = "f".repeat(8_000); // ~2000 tokens
        AtomicInteger call = new AtomicInteger();
        when(model.stream(any(), any()))
                .thenAnswer(
                        invocation -> {
                            int n = call.incrementAndGet();
                            if (n == 1) {
                                return Mono.just(
                                        new ModelClient.Reply(
                                                new ModelMessage.AssistantMessage(
                                                        "",
                                                        List.of(new ModelMessage.ToolCall("call-1", "big", "{}")),
                                                        null),
                                                "tool_calls",
                                                new ModelClient.Usage(2_000, 20, 0, 0)));
                            }
                            if (n <= 7) {
                                // Round 7 reaches 9200 (>= 90%), but folding call-1 frees ~2000 tokens -> ~7200 (< 90%).
                                long prompt = n == 7 ? 9_200L : 4_000L;
                                return Mono.just(
                                        new ModelClient.Reply(
                                                new ModelMessage.AssistantMessage(
                                                        "",
                                                        List.of(new ModelMessage.ToolCall("call-" + n, "small", "{}")),
                                                        null),
                                                "tool_calls",
                                                new ModelClient.Usage(prompt, 20, 0, 0)));
                            }
                            return reply("done");
                        });

        AgentLoop.Result result =
                loop.run(
                        TestIds.next(),
                        "System Prompt",
                        List.of(new ModelMessage.UserMessage("Initial task")),
                        () -> callbacks(new BigAndSmallTools(hugePayload, "ok")),
                        () -> false);

        assertThat(result.success()).isTrue();
        assertThat(result.rounds()).isEqualTo(8);
        // Only 8 main calls, zero extra summarization calls.
        ArgumentCaptor<ModelClient.Request> requests =
                ArgumentCaptor.forClass(ModelClient.Request.class);
        verify(model, times(8)).stream(requests.capture(), any());
        assertThat(response(requests.getAllValues().get(7).messages(), "call-1").responseData())
                .contains("folded");
    }

    @Test
    void compactsImmediatelyWhenPostFoldOccupancyStillAtLeast90Percent() {
        when(model.contextWindow()).thenReturn(10_000L);
        AgentLoop loop = loop(12);
        String largePayload = "r".repeat(600); // ~150 tokens: folding frees only ~135 tokens
        String summaryBody =
                """
                ## Goal
                Ship the refactor cleanly.
                ## Constraints
                Keep public API unchanged.
                ## Progress
                Inspected src/App.java and ran unit tests.
                ## Key Decisions
                Use token-based compaction.
                ## Remaining Work
                Finish final verification.
                ## Critical Context
                src/App.java line 42 verified.
                """;
        RecordingSink sink = new RecordingSink();
        AtomicInteger call = new AtomicInteger();
        when(model.stream(any(), any()))
                .thenAnswer(
                        invocation -> {
                            ModelClient.Request req = invocation.getArgument(0);
                            Consumer<String> delta = invocation.getArgument(1);
                            if (req.tools().isEmpty()) {
                                // Summary call: emit delta to verify it does NOT leak to RunStreamSink.
                                delta.accept(summaryBody);
                                return Mono.just(
                                        new ModelClient.Reply(
                                                new ModelMessage.AssistantMessage(summaryBody, List.of(), null),
                                                "stop",
                                                new ModelClient.Usage(300, 90, 50, 0)));
                            }
                            int n = call.incrementAndGet();
                            if (n <= 7) {
                                // Round 7 prompt = 9400: even after folding call-1 (~135 tokens), occupancy stays >= 9000!
                                long prompt = n == 7 ? 9_400L : 2_000L;
                                return Mono.just(
                                        new ModelClient.Reply(
                                                new ModelMessage.AssistantMessage(
                                                        n == 1 ? "Checking src/App.java" : "",
                                                        List.of(
                                                                new ModelMessage.ToolCall(
                                                                        "call-" + n,
                                                                        n == 1 ? "big" : "small",
                                                                        "{}")),
                                                        null),
                                                "tool_calls",
                                                new ModelClient.Usage(prompt, 20, 10, 0)));
                            }
                            delta.accept("final answer");
                            return Mono.just(
                                    new ModelClient.Reply(
                                            new ModelMessage.AssistantMessage("final answer", List.of(), null),
                                            "stop",
                                            new ModelClient.Usage(1_200, 40, 200, 0)));
                        });

        AgentLoop.Result result =
                loop.run(
                        TestIds.next(),
                        loop.conversation(
                                "Main System Prompt Verbatim",
                                List.of(new ModelMessage.UserMessage("Initial Background & Task Verbatim"))),
                        () -> callbacks(new BigAndSmallTools(largePayload, "ok")),
                        () -> false,
                        AgentLoop.UpdateSource.NONE,
                        sink);

        assertThat(result.success()).isTrue();
        assertThat(result.text()).isEqualTo("final answer");
        assertThat(result.rounds()).isEqualTo(8);
        assertThat(sink.rounds).isEqualTo(8);
        assertThat(sink.deltas).containsExactly("final answer");
        // Usage must include the summary call (300 prompt, 90 completion, 50 cached).
        assertThat(result.metrics().promptTokens()).isEqualTo(2_000L * 6 + 9_400L + 300L + 1_200L);
        assertThat(result.metrics().completionTokens()).isEqualTo(20L * 7 + 90L + 40L);
        assertThat(result.metrics().cachedTokens()).isEqualTo(10L * 7 + 50L + 200L);

        ArgumentCaptor<ModelClient.Request> requests =
                ArgumentCaptor.forClass(ModelClient.Request.class);
        // 7 main rounds + 1 summary call + 1 post-compaction round 8 main call = 9 total calls.
        verify(model, times(9)).stream(requests.capture(), any());

        // Inspect summary request (index 7): independent English prompt, 6 required sections, empty tools.
        ModelClient.Request summaryReq = requests.getAllValues().get(7);
        assertThat(summaryReq.tools()).isEmpty();
        String summarySystem = text(summaryReq.messages().get(0));
        String summaryUser = text(summaryReq.messages().get(1));
        assertThat(summarySystem)
                .doesNotContain("Main System Prompt Verbatim")
                .doesNotContainPattern("[\\u4e00-\\u9fff]")
                .contains("Goal", "Constraints", "Progress", "Key Decisions", "Remaining Work", "Critical Context");
        assertThat(summaryUser)
                .contains("Initial Background & Task Verbatim")
                .contains("Checking src/App.java")
                .doesNotContain("call-2");

        // Inspect round 8 main request (index 8): verbatim system + verbatim initial task + compacted summary + recent 6 rounds (2..7) with paired IDs.
        List<ModelMessage> round8 = requests.getAllValues().get(8).messages();
        assertThat(text(round8.get(0))).isEqualTo("Main System Prompt Verbatim");
        assertThat(text(round8.get(1))).isEqualTo("Initial Background & Task Verbatim");
        assertThat(round8.get(2)).isInstanceOf(ModelMessage.UserMessage.class);
        assertThat(text(round8.get(2))).contains("Ship the refactor cleanly.", "src/App.java line 42 verified.");
        // Round 1 was compacted away; rounds 2..7 remain verbatim with paired toolCalls & toolResponses.
        assertThat(round8)
                .filteredOn(ModelMessage.AssistantMessage.class::isInstance)
                .map(ModelMessage.AssistantMessage.class::cast)
                .hasSize(6)
                .flatExtracting(ModelMessage.AssistantMessage::toolCalls)
                .extracting(ModelMessage.ToolCall::id)
                .containsExactly("call-2", "call-3", "call-4", "call-5", "call-6", "call-7");
        for (int protectedRound = 2; protectedRound <= 7; protectedRound++) {
            String expectedId = "call-" + protectedRound;
            assertThat(response(round8, expectedId).responseData()).isEqualTo("ok");
        }
    }

    @Test
    void compactsImmediatelyInsideFourRoundFoldCooldownIntervalWhenOccupancyReaches90Percent() {
        when(model.contextWindow()).thenReturn(10_000L);
        AgentLoop loop = loop(14);
        String largePayload = "c".repeat(800);
        AtomicInteger mainCall = new AtomicInteger();
        AtomicInteger summaryCalls = new AtomicInteger();
        when(model.stream(any(), any()))
                .thenAnswer(
                        invocation -> {
                            ModelClient.Request req = invocation.getArgument(0);
                            if (req.tools().isEmpty()) {
                                summaryCalls.incrementAndGet();
                                return reply("## Goal\nContinue inside cooldown.");
                            }
                            int n = mainCall.incrementAndGet();
                            if (n <= 7) {
                                // Round 7 -> round 8 triggers fold at 85% (starts 4-round fold cooldown: rounds 9, 10, 11 blocked from folding).
                                long prompt = n == 7 ? 8_500L : 2_000L;
                                return Mono.just(
                                        new ModelClient.Reply(
                                                new ModelMessage.AssistantMessage(
                                                        "",
                                                        List.of(new ModelMessage.ToolCall("call-" + n, "big", "{}")),
                                                        null),
                                                "tool_calls",
                                                new ModelClient.Usage(prompt, 20, 0, 0)));
                            }
                            if (n == 8) {
                                // Round 8 finishes -> round 9 is INSIDE the 4-round fold cooldown (9 - 8 = 1 < 4),
                                // yet occupancy hits 93% (9300 >= 9000): must compact immediately without waiting for round 12!
                                return Mono.just(
                                        new ModelClient.Reply(
                                                new ModelMessage.AssistantMessage(
                                                        "",
                                                        List.of(new ModelMessage.ToolCall("call-8", "big", "{}")),
                                                        null),
                                                "tool_calls",
                                                new ModelClient.Usage(9_300L, 20, 0, 0)));
                            }
                            return reply("done after cooldown compaction");
                        });

        AgentLoop.Result result =
                loop.run(
                        TestIds.next(),
                        "System",
                        List.of(new ModelMessage.UserMessage("Task")),
                        () -> callbacks(new BigAndSmallTools(largePayload, "ok")),
                        () -> false);

        assertThat(result.success()).isTrue();
        assertThat(result.text()).isEqualTo("done after cooldown compaction");
        assertThat(result.rounds()).isEqualTo(9);
        assertThat(summaryCalls.get()).isEqualTo(1);
        ArgumentCaptor<ModelClient.Request> requests =
                ArgumentCaptor.forClass(ModelClient.Request.class);
        // 8 main calls + 1 summary call + 1 round-9 main call = 10 calls.
        verify(model, times(10)).stream(requests.capture(), any());
        // Round 8 folded call-1 (did not compact).
        assertThat(response(requests.getAllValues().get(7).messages(), "call-1").responseData())
                .contains("folded");
        // Round 9 compacted rounds 1..2 despite being inside the 4-round fold cooldown, preserving recent 6 rounds (3..8).
        List<ModelMessage> round9 = requests.getAllValues().get(9).messages();
        assertThat(text(round9.get(2))).contains("Continue inside cooldown.");
        assertThat(round9).filteredOn(ModelMessage.AssistantMessage.class::isInstance).hasSize(6);
        assertThat(response(round9, "call-3").responseData()).isEqualTo(largePayload);
        assertThat(response(round9, "call-8").responseData()).isEqualTo(largePayload);
    }

    @Test
    void doesNotCallSummarizerAt90PercentWhenNoCompactableHistoryExistsOutsideRecentSixRounds() {
        when(model.contextWindow()).thenReturn(10_000L);
        AgentLoop loop = loop(10);
        AtomicInteger call = new AtomicInteger();
        when(model.stream(any(), any()))
                .thenAnswer(
                        invocation -> {
                            ModelClient.Request req = invocation.getArgument(0);
                            assertThat(req.tools()).as("summarizer must not be called").isNotEmpty();
                            int n = call.incrementAndGet();
                            if (n <= 6) {
                                return Mono.just(
                                        new ModelClient.Reply(
                                                new ModelMessage.AssistantMessage(
                                                        "",
                                                        List.of(new ModelMessage.ToolCall("call-" + n, "small", "{}")),
                                                        null),
                                                "tool_calls",
                                                new ModelClient.Usage(9_500L, 20, 0, 0)));
                            }
                            return reply("done within 6 rounds");
                        });

        AgentLoop.Result result =
                loop.run(
                        TestIds.next(),
                        "System",
                        List.of(new ModelMessage.UserMessage("Task")),
                        () -> callbacks(new BigAndSmallTools("x", "ok")),
                        () -> false);

        assertThat(result.success()).isTrue();
        assertThat(result.text()).isEqualTo("done within 6 rounds");
        verify(model, times(7)).stream(any(), any());
    }

    @Test
    void repeatedCompactionMergesPreviousSummaryWithNewlyAgedHistoryWithoutStackingSummaries() {
        when(model.contextWindow()).thenReturn(10_000L);
        AgentLoop loop = loop(14);
        AtomicInteger mainCall = new AtomicInteger();
        AtomicInteger summaryCall = new AtomicInteger();
        when(model.stream(any(), any()))
                .thenAnswer(
                        invocation -> {
                            ModelClient.Request req = invocation.getArgument(0);
                            if (req.tools().isEmpty()) {
                                int s = summaryCall.incrementAndGet();
                                return reply(
                                        s == 1
                                                ? "## Goal\nFirst summary goal\n## Progress\nStep 1 done."
                                                : "## Goal\nMerged goal\n## Progress\nSteps 1 and 2 done + appended requirement.");
                            }
                            int n = mainCall.incrementAndGet();
                            if (n <= 8) {
                                // Round 7 -> round 8 compacts round 1; round 8 -> round 9 compacts summary1 + round 2 + appended mention!
                                long prompt = (n == 7 || n == 8) ? 9_500L : 2_000L;
                                return Mono.just(
                                        new ModelClient.Reply(
                                                new ModelMessage.AssistantMessage(
                                                        "Assistant note round " + n,
                                                        List.of(new ModelMessage.ToolCall("call-" + n, "small", "{}")),
                                                        null),
                                                "tool_calls",
                                                new ModelClient.Usage(prompt, 20, 0, 0)));
                            }
                            return reply("finished after two compactions");
                        });
        AgentLoop.UpdateSource updates =
                new AgentLoop.UpdateSource() {
                    private boolean sent;

                    public List<ModelMessage> drain() {
                        // Deliver an appended requirement right before round 3 (so it sits between round 2 and round 3).
                        if (!sent && mainCall.get() == 2) {
                            sent = true;
                            return List.of(
                                    new ModelMessage.UserMessage(
                                            "Appended mention: preserve backwards-compatible CLI flags."));
                        }
                        return List.of();
                    }

                    public List<ModelMessage> awaitNext() {
                        return List.of();
                    }
                };

        AgentLoop.Result result =
                loop.run(
                        TestIds.next(),
                        loop.conversation("Sys", List.of(new ModelMessage.UserMessage("Initial Task"))),
                        () -> callbacks(new BigAndSmallTools("x", "ok")),
                        () -> false,
                        updates);

        assertThat(result.success()).isTrue();
        assertThat(result.text()).isEqualTo("finished after two compactions");
        assertThat(summaryCall.get()).isEqualTo(2);

        ArgumentCaptor<ModelClient.Request> requests =
                ArgumentCaptor.forClass(ModelClient.Request.class);
        // 7 main + summary1 + round8 main + summary2 + round9 main = 11 calls.
        verify(model, times(11)).stream(requests.capture(), any());

        // Second summary request (index 9) must include previous summary AND newly aged round 2 + appended mention.
        ModelClient.Request secondSummaryReq = requests.getAllValues().get(9);
        assertThat(secondSummaryReq.tools()).isEmpty();
        String secondSummaryInput = text(secondSummaryReq.messages().get(1));
        assertThat(secondSummaryInput)
                .contains("<previous_summary>")
                .contains("First summary goal")
                .contains("<newly_aged_history>")
                .contains("Assistant note round 2")
                .contains("preserve backwards-compatible CLI flags.");

        // Round 9 main request (index 10) must have exactly ONE compacted summary (never stacked) + recent 6 rounds (3..8).
        List<ModelMessage> round9 = requests.getAllValues().get(10).messages();
        assertThat(text(round9.get(0))).isEqualTo("Sys");
        assertThat(text(round9.get(1))).isEqualTo("Initial Task");
        assertThat(round9)
                .filteredOn(m -> text(m).contains("<compacted_history>"))
                .hasSize(1);
        assertThat(text(round9.get(2)))
                .contains("Merged goal")
                .doesNotContain("First summary goal");
        assertThat(round9)
                .filteredOn(ModelMessage.AssistantMessage.class::isInstance)
                .map(ModelMessage.AssistantMessage.class::cast)
                .flatExtracting(ModelMessage.AssistantMessage::toolCalls)
                .extracting(ModelMessage.ToolCall::id)
                .containsExactly("call-3", "call-4", "call-5", "call-6", "call-7", "call-8");
    }

    @Test
    void cancellationDuringCompactionStopsRunCleanlyAndPreservesAccumulatedUsage() {
        when(model.contextWindow()).thenReturn(10_000L);
        AgentLoop loop = loop(12);
        AtomicBoolean cancelled = new AtomicBoolean();
        AtomicInteger mainCall = new AtomicInteger();
        when(model.stream(any(), any()))
                .thenAnswer(
                        invocation -> {
                            ModelClient.Request req = invocation.getArgument(0);
                            if (req.tools().isEmpty()) {
                                cancelled.set(true);
                                return Mono.just(
                                        new ModelClient.Reply(
                                                new ModelMessage.AssistantMessage("partial summary", List.of(), null),
                                                "stop",
                                                new ModelClient.Usage(250, 30, 0, 0)));
                            }
                            int n = mainCall.incrementAndGet();
                            long prompt = n == 7 ? 9_500L : 2_000L;
                            return Mono.just(
                                    new ModelClient.Reply(
                                            new ModelMessage.AssistantMessage(
                                                    "",
                                                    List.of(new ModelMessage.ToolCall("call-" + n, "small", "{}")),
                                                    null),
                                            "tool_calls",
                                            new ModelClient.Usage(prompt, 10, 0, 0)));
                        });

        AgentLoop.Result result =
                loop.run(
                        TestIds.next(),
                        "Sys",
                        List.of(new ModelMessage.UserMessage("Task")),
                        () -> callbacks(new BigAndSmallTools("x", "ok")),
                        cancelled::get);

        assertThat(result.success()).isFalse();
        assertThat(result.text()).contains("取消");
        assertThat(result.failureCode()).isNull();
        assertThat(result.metrics().promptTokens()).isEqualTo(2_000L * 6 + 9_500L + 250L);
        assertThat(result.metrics().completionTokens()).isEqualTo(10L * 7 + 30L);
        // Stopped during round 8 compaction before round 8 main model call.
        verify(model, times(8)).stream(any(), any());
    }

    @Test
    void subagentCompletionAfterCompactionContinuesAndUsesCompactedContext() {
        when(model.contextWindow()).thenReturn(10_000L);
        AgentLoop loop = loop(14);
        AtomicInteger mainCall = new AtomicInteger();
        AtomicBoolean subagentDelivered = new AtomicBoolean();
        when(model.stream(any(), any()))
                .thenAnswer(
                        invocation -> {
                            ModelClient.Request req = invocation.getArgument(0);
                            if (req.tools().isEmpty()) {
                                return reply("## Goal\nWait for subagent and combine results.");
                            }
                            int n = mainCall.incrementAndGet();
                            if (n <= 7) {
                                long prompt = n == 7 ? 9_500L : 2_000L;
                                return Mono.just(
                                        new ModelClient.Reply(
                                                new ModelMessage.AssistantMessage(
                                                        "",
                                                        List.of(new ModelMessage.ToolCall("call-" + n, "small", "{}")),
                                                        null),
                                                "tool_calls",
                                                new ModelClient.Usage(prompt, 10, 0, 0)));
                            }
                            if (n == 8) {
                                return reply("Waiting on child agent...");
                            }
                            return reply("Combined final answer with subagent result.");
                        });
        AgentLoop.UpdateSource updates =
                new AgentLoop.UpdateSource() {
                    public List<ModelMessage> drain() {
                        return List.of();
                    }

                    public List<ModelMessage> awaitNext() {
                        if (mainCall.get() == 8 && subagentDelivered.compareAndSet(false, true)) {
                            return List.of(
                                    new ModelMessage.UserMessage(
                                            "<subagent_update>Child finished: found fix in Foo.java</subagent_update>"));
                        }
                        return List.of();
                    }
                };

        AgentLoop.Result result =
                loop.run(
                        TestIds.next(),
                        loop.conversation("Sys", List.of(new ModelMessage.UserMessage("Task"))),
                        () -> callbacks(new BigAndSmallTools("x", "ok")),
                        () -> false,
                        updates);

        assertThat(result.success()).isTrue();
        assertThat(result.text()).isEqualTo("Combined final answer with subagent result.");
        assertThat(result.rounds()).isEqualTo(9);
        ArgumentCaptor<ModelClient.Request> requests =
                ArgumentCaptor.forClass(ModelClient.Request.class);
        verify(model, times(10)).stream(requests.capture(), any());
        List<ModelMessage> round9 = requests.getAllValues().get(9).messages();
        assertThat(round9)
                .anySatisfy(m -> assertThat(text(m)).contains("Wait for subagent and combine results."))
                .anySatisfy(m -> assertThat(text(m)).contains("Child finished: found fix in Foo.java"));
    }

    @Test
    void contextLengthExceededCompactsAndRetriesOnceThenSucceeds() {
        when(model.contextWindow()).thenReturn(100_000L);
        AgentLoop loop = loop(12);
        RecordingSink sink = new RecordingSink();
        AtomicInteger mainCall = new AtomicInteger();
        AtomicInteger summaryCalls = new AtomicInteger();
        when(model.stream(any(), any()))
                .thenAnswer(
                        invocation -> {
                            ModelClient.Request req = invocation.getArgument(0);
                            if (req.tools().isEmpty()) {
                                summaryCalls.incrementAndGet();
                                return Mono.just(
                                        new ModelClient.Reply(
                                                new ModelMessage.AssistantMessage(
                                                        "## Goal\nRecovered from overflow.", List.of(), null),
                                                "stop",
                                                new ModelClient.Usage(400, 80, 0, 0)));
                            }
                            int n = mainCall.incrementAndGet();
                            if (n <= 7) {
                                // Stay well below 80% so no proactive fold/compaction happens.
                                return Mono.just(
                                        new ModelClient.Reply(
                                                new ModelMessage.AssistantMessage(
                                                        "Step " + n,
                                                        List.of(new ModelMessage.ToolCall("call-" + n, "small", "{}")),
                                                        null),
                                                "tool_calls",
                                                new ModelClient.Usage(2_000, 10, 0, 0)));
                            }
                            if (n == 8) {
                                return Mono.error(
                                        ModelFailureException.contextLengthExceeded(
                                                new IllegalStateException("maximum context length")));
                            }
                            return Mono.just(
                                    new ModelClient.Reply(
                                            new ModelMessage.AssistantMessage(
                                                    "Recovered answer", List.of(), null),
                                            "stop",
                                            new ModelClient.Usage(1_500, 50, 0, 0)));
                        });

        AgentLoop.Result result =
                loop.run(
                        TestIds.next(),
                        loop.conversation("Sys", List.of(new ModelMessage.UserMessage("Initial task"))),
                        () -> callbacks(new BigAndSmallTools("x", "ok")),
                        () -> false,
                        AgentLoop.UpdateSource.NONE,
                        sink);

        assertThat(result.success()).isTrue();
        assertThat(result.text()).isEqualTo("Recovered answer");
        assertThat(result.rounds()).isEqualTo(8);
        assertThat(sink.rounds).isEqualTo(8);
        assertThat(summaryCalls.get()).isEqualTo(1);
        assertThat(result.metrics().promptTokens()).isEqualTo(2_000L * 7 + 400L + 1_500L);
        assertThat(result.metrics().completionTokens()).isEqualTo(10L * 7 + 80L + 50L);

        ArgumentCaptor<ModelClient.Request> requests =
                ArgumentCaptor.forClass(ModelClient.Request.class);
        // 7 rounds + overflowing round 8 + 1 summary + 1 retried round 8 = 10 calls.
        verify(model, times(10)).stream(requests.capture(), any());
        List<ModelMessage> retried = requests.getAllValues().get(9).messages();
        assertThat(text(retried.get(0))).isEqualTo("Sys");
        assertThat(text(retried.get(1))).isEqualTo("Initial task");
        assertThat(text(retried.get(2))).contains("Recovered from overflow.");
        assertThat(retried)
                .filteredOn(ModelMessage.AssistantMessage.class::isInstance)
                .map(ModelMessage.AssistantMessage.class::cast)
                .flatExtracting(ModelMessage.AssistantMessage::toolCalls)
                .extracting(ModelMessage.ToolCall::id)
                .containsExactly("call-2", "call-3", "call-4", "call-5", "call-6", "call-7");
    }

    @Test
    void contextLengthExceededFailsCleanlyWhenNoCompactableHistoryExists() {
        AgentLoop loop = loop(5);
        when(model.stream(any(), any()))
                .thenReturn(
                        Mono.error(
                                ModelFailureException.contextLengthExceeded(
                                        new IllegalStateException("maximum context length"))));

        AgentLoop.Result result =
                loop.run(
                        TestIds.next(),
                        "Sys",
                        List.of(new ModelMessage.UserMessage("Oversized first prompt")),
                        () -> callbacks(new BigAndSmallTools("x", "ok")),
                        () -> false);

        assertThat(result.success()).isFalse();
        assertThat(result.failureCode()).isEqualTo(FailureCode.AGENT_FAILURE);
        assertThat(result.text()).contains("上下文", "上限");
        assertThat(result.rounds()).isEqualTo(1);
        verify(model, times(1)).stream(any(), any());
    }

    @Test
    void contextLengthExceededRetriesOnlyOnceAndFailsCleanlyWhenRetryAlsoOverflows() {
        when(model.contextWindow()).thenReturn(100_000L);
        AgentLoop loop = loop(12);
        AtomicInteger mainCall = new AtomicInteger();
        AtomicInteger summaryCalls = new AtomicInteger();
        when(model.stream(any(), any()))
                .thenAnswer(
                        invocation -> {
                            ModelClient.Request req = invocation.getArgument(0);
                            if (req.tools().isEmpty()) {
                                summaryCalls.incrementAndGet();
                                return Mono.just(
                                        new ModelClient.Reply(
                                                new ModelMessage.AssistantMessage(
                                                        "## Goal\nStill too big.", List.of(), null),
                                                "stop",
                                                new ModelClient.Usage(300, 60, 0, 0)));
                            }
                            int n = mainCall.incrementAndGet();
                            if (n <= 7) {
                                return Mono.just(
                                        new ModelClient.Reply(
                                                new ModelMessage.AssistantMessage(
                                                        "",
                                                        List.of(new ModelMessage.ToolCall("call-" + n, "small", "{}")),
                                                        null),
                                                "tool_calls",
                                                new ModelClient.Usage(2_000, 10, 0, 0)));
                            }
                            return Mono.error(
                                    ModelFailureException.contextLengthExceeded(
                                            new IllegalStateException("still too long")));
                        });

        AgentLoop.Result result =
                loop.run(
                        TestIds.next(),
                        "Sys",
                        List.of(new ModelMessage.UserMessage("Task")),
                        () -> callbacks(new BigAndSmallTools("x", "ok")),
                        () -> false);

        assertThat(result.success()).isFalse();
        assertThat(result.failureCode()).isEqualTo(FailureCode.AGENT_FAILURE);
        assertThat(result.text()).contains("上下文", "重试");
        assertThat(result.rounds()).isEqualTo(8);
        assertThat(summaryCalls.get()).isEqualTo(1);
        assertThat(result.metrics().promptTokens()).isEqualTo(2_000L * 7 + 300L);
        // 7 rounds + initial overflow + 1 summary + 1 retried overflow = 10 calls (no infinite loop!).
        verify(model, times(10)).stream(any(), any());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void contextLengthExceededFailsCleanlyWhenCompactionItselfFails(boolean truncated) {
        when(model.contextWindow()).thenReturn(100_000L);
        AgentLoop loop = loop(12);
        AtomicInteger mainCall = new AtomicInteger();
        when(model.stream(any(), any()))
                .thenAnswer(
                        invocation -> {
                            ModelClient.Request req = invocation.getArgument(0);
                            if (req.tools().isEmpty()) {
                                if (truncated) {
                                    return Mono.just(
                                            new ModelClient.Reply(
                                                    new ModelMessage.AssistantMessage("partial summary", List.of(), null),
                                                    "length"));
                                }
                                return reply("   ");
                            }
                            int n = mainCall.incrementAndGet();
                            if (n <= 7) {
                                return Mono.just(
                                        new ModelClient.Reply(
                                                new ModelMessage.AssistantMessage(
                                                        "",
                                                        List.of(new ModelMessage.ToolCall("call-" + n, "small", "{}")),
                                                        null),
                                                "tool_calls",
                                                new ModelClient.Usage(2_000, 10, 0, 0)));
                            }
                            return Mono.error(
                                    ModelFailureException.contextLengthExceeded(
                                            new IllegalStateException("maximum context length")));
                        });

        AgentLoop.Result result =
                loop.run(
                        TestIds.next(),
                        "Sys",
                        List.of(new ModelMessage.UserMessage("Task")),
                        () -> callbacks(new BigAndSmallTools("x", "ok")),
                        () -> false);

        assertThat(result.success()).isFalse();
        assertThat(result.failureCode()).isEqualTo(FailureCode.AGENT_FAILURE);
        assertThat(result.text()).contains("摘要");
        assertThat(result.rounds()).isEqualTo(8);
        // 7 rounds + overflow + 1 failed summary = 9 calls, no retry!
        verify(model, times(9)).stream(any(), any());
    }

    @Test
    void normalNonContextLengthErrorDoesNotTriggerCompaction() {
        when(model.contextWindow()).thenReturn(100_000L);
        AgentLoop loop = loop(12);
        AtomicInteger call = new AtomicInteger();
        when(model.stream(any(), any()))
                .thenAnswer(
                        invocation -> {
                            ModelClient.Request req = invocation.getArgument(0);
                            assertThat(req.tools())
                                    .as("normal error must never trigger compaction")
                                    .isNotEmpty();
                            int n = call.incrementAndGet();
                            if (n <= 7) {
                                return Mono.just(
                                        new ModelClient.Reply(
                                                new ModelMessage.AssistantMessage(
                                                        "",
                                                        List.of(new ModelMessage.ToolCall("call-" + n, "small", "{}")),
                                                        null),
                                                "tool_calls",
                                                new ModelClient.Usage(2_000, 10, 0, 0)));
                            }
                            return Mono.error(new IllegalStateException("HTTP 400 invalid argument"));
                        });

        Throwable thrown =
                catchThrowable(
                        () ->
                                loop.run(
                                        TestIds.next(),
                                        "Sys",
                                        List.of(new ModelMessage.UserMessage("Task")),
                                        () -> callbacks(new BigAndSmallTools("x", "ok")),
                                        () -> false));

        assertThat(thrown).isInstanceOf(LoopFailure.class).hasMessage("HTTP 400 invalid argument");
        assertThat(((LoopFailure) thrown).snapshot().metrics().promptTokens()).isEqualTo(14_000L);
        verify(model, times(8)).stream(any(), any());
    }

    @Test
    void completionNoticeDrainedAtFinalBoundaryIsSentBackToModel() {
        AgentLoop loop = loop(4);
        when(model.stream(any(), any())).thenReturn(reply("仍有工作"), reply("已汇总"));
        AtomicInteger drains = new AtomicInteger();
        AgentLoop.UpdateSource updates =
                new AgentLoop.UpdateSource() {
                    public List<ModelMessage> drain() {
                        return drains.getAndIncrement() == 1
                                ? List.of(new ModelMessage.UserMessage("子 Agent 已完成"))
                                : List.of();
                    }

                    public List<ModelMessage> awaitNext() {
                        return List.of();
                    }
                };
        AgentLoop.Conversation conversation =
                loop.conversation("Qgent", List.of(new ModelMessage.UserMessage("工作")));

        AgentLoop.Result result =
                loop.run(TestIds.next(), conversation, List::of, () -> false, updates);

        assertThat(result.text()).isEqualTo("已汇总");
        ArgumentCaptor<ModelClient.Request> requests =
                ArgumentCaptor.forClass(ModelClient.Request.class);
        verify(model, times(2)).stream(requests.capture(), any());
        assertThat(requests.getAllValues().getLast().messages())
                .anySatisfy(message -> assertThat(text(message)).contains("子 Agent 已完成"));
    }

    @Test
    void repeatedToolCallsStopAtConfiguredLimit() {
        AgentLoop loop = loop(2);
        when(model.stream(any(), any())).thenReturn(toolCall("count"));
        Counter tools = new Counter();
        AgentLoop.Result result =
                loop.run(
                        TestIds.next(),
                        "通用 Agent",
                        List.of(new ModelMessage.UserMessage("执行")),
                        () -> callbacks(tools),
                        () -> false);
        assertThat(result.success()).isFalse();
        assertThat(result.text()).contains("最大调用轮次");
        assertThat(tools.calls).isEqualTo(2);
        verify(model, times(2)).stream(any(), any());
    }

    @Test
    void defaultMaxRoundsContinuesPast30RoundsToCompletion() {
        AgentLoop loop = new AgentLoop(model, new ObjectMapper(), 4, Duration.ofMinutes(5));
        AtomicInteger calls = new AtomicInteger();
        when(model.stream(any(), any()))
                .thenAnswer(
                        invocation -> {
                            int n = calls.incrementAndGet();
                            return n <= 35 ? toolCall("count") : reply("完成");
                        });
        Counter tools = new Counter();

        AgentLoop.Result result =
                loop.run(
                        TestIds.next(),
                        "Agent",
                        List.of(new ModelMessage.UserMessage("长任务")),
                        () -> callbacks(tools),
                        () -> false);

        assertThat(result.success()).isTrue();
        assertThat(result.text()).isEqualTo("完成");
        assertThat(result.rounds()).isEqualTo(36);
        assertThat(tools.calls).isEqualTo(35);
        verify(model, times(36)).stream(any(), any());
    }

    @Test
    void defaultMaxRoundsStopsAt100Rounds() {
        AgentLoop loop = new AgentLoop(model, new ObjectMapper(), 4, Duration.ofMinutes(5));
        when(model.stream(any(), any())).thenReturn(toolCall("count"));
        Counter tools = new Counter();

        AgentLoop.Result result =
                loop.run(
                        TestIds.next(),
                        "Agent",
                        List.of(new ModelMessage.UserMessage("循环")),
                        () -> callbacks(tools),
                        () -> false);

        assertThat(result.success()).isFalse();
        assertThat(result.failureCode()).isEqualTo(FailureCode.AGENT_FAILURE);
        assertThat(result.rounds()).isEqualTo(100);
        assertThat(result.text()).contains("最大调用轮次", "100");
        assertThat(tools.calls).isEqualTo(100);
        verify(model, times(100)).stream(any(), any());
    }

    @Test
    void applicationYamlDefaultsMaxRoundsTo100AndRemovesLegacyCharBudgetKnobs() throws Exception {
        StandardEnvironment defaults = loadApplicationYaml(java.util.Map.of());
        assertThat(defaults.getRequiredProperty("app.agent.max-rounds", Integer.class)).isEqualTo(100);
        assertThat(defaults.containsProperty("app.agent.context.max-memory-chars")).isTrue();
        assertThat(defaults.containsProperty("app.agent.context.soft-budget-chars")).isFalse();
        assertThat(defaults.containsProperty("app.agent.context.keep-recent-rounds")).isFalse();
        assertThat(defaults.containsProperty("app.agent.context.fold-interval-rounds")).isFalse();

        int overridden =
                loadApplicationYaml(java.util.Map.of("APP_AGENT_MAX_ROUNDS", "35"))
                        .getRequiredProperty("app.agent.max-rounds", Integer.class);
        assertThat(overridden).isEqualTo(35);

        AgentLoop loop = loop(overridden);
        when(model.stream(any(), any())).thenReturn(toolCall("count"));
        Counter tools = new Counter();

        AgentLoop.Result result =
                loop.run(
                        TestIds.next(),
                        "Agent",
                        List.of(new ModelMessage.UserMessage("循环")),
                        () -> callbacks(tools),
                        () -> false);

        assertThat(result.success()).isFalse();
        assertThat(result.rounds()).isEqualTo(35);
        assertThat(tools.calls).isEqualTo(35);
        verify(model, times(35)).stream(any(), any());
    }

    private static StandardEnvironment loadApplicationYaml(java.util.Map<String, Object> overrides)
            throws Exception {
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(new MapPropertySource("testOverrides", overrides));
        List<PropertySource<?>> yamlSources =
                new YamlPropertySourceLoader()
                        .load("application", new ClassPathResource("application.yaml"));
        for (PropertySource<?> source : yamlSources) {
            environment.getPropertySources().addLast(source);
        }
        return environment;
    }

    @Test
    void unknownToolReturnsErrorAndLetsModelRecover() {
        AgentLoop loop = loop(3);
        when(model.stream(any(), any())).thenReturn(toolCall("missing"), reply("已修正"));
        AgentLoop.Result result =
                loop.run(
                        TestIds.next(),
                        "通用 Agent",
                        List.of(new ModelMessage.UserMessage("执行")),
                        List::of,
                        () -> false);
        assertThat(result.success()).isTrue();
        ArgumentCaptor<ModelClient.Request> requests =
                ArgumentCaptor.forClass(ModelClient.Request.class);
        verify(model, times(2)).stream(requests.capture(), any());
        ModelMessage.ToolResponseMessage response =
                (ModelMessage.ToolResponseMessage) requests.getAllValues().get(1).messages().getLast();
        assertThat(response.responses().getFirst().responseData()).contains("TOOL_NOT_FOUND");
    }

    @Test
    void annotatedParallelResultsArePassedBackWithOriginalCallIds() {
        AgentLoop loop = loop(3);
        when(model.stream(any(), any()))
                .thenReturn(
                        toolCalls(
                                new ModelMessage.ToolCall("read-a", "read", "{}"),
                                new ModelMessage.ToolCall("read-b", "read", "{}")),
                        reply("完成"));
        var callbacks = callbacks(new ReadTools());
        var result =
                loop.run(
                        TestIds.next(),
                        "Agent",
                        List.of(new ModelMessage.UserMessage("读取")),
                        () -> callbacks,
                        () -> false);
        assertThat(result.success()).isTrue();
        ArgumentCaptor<ModelClient.Request> requests =
                ArgumentCaptor.forClass(ModelClient.Request.class);
        verify(model, times(2)).stream(requests.capture(), any());
        ModelMessage.ToolResponseMessage response =
                (ModelMessage.ToolResponseMessage) requests.getAllValues().get(1).messages().getLast();
        assertThat(response.responses())
                .extracting(r -> r.id())
                .containsExactly("read-a", "read-b");
        assertThat(response.responses())
                .allSatisfy(r -> assertThat(r.responseData()).contains("content"));
    }

    public static class ReadTools {
        @qg.qgent.harness.tool.ParallelTool
        @Tool(name = "read", description = "读取")
        public String read() {
            return "content";
        }
    }

    @Test
    void stagedImagesAreAppendedAfterFullToolResultsInCallOrder() {
        AgentLoop loop = loop(3);
        AgentLoop.Conversation conversation =
                loop.conversation("Agent", List.of(new ModelMessage.UserMessage("查看图片")));
        ImageTools tools = new ImageTools(conversation, () -> {});
        when(model.stream(any(), any()))
                .thenReturn(
                        toolCalls(
                                new ModelMessage.ToolCall(
                                        "call-1", "show_image", "{\"attachmentId\":\"7\"}"),
                                new ModelMessage.ToolCall(
                                        "call-2", "show_image", "{\"attachmentId\":\"8\"}")),
                        reply("已看到"));

        AgentLoop.Result result =
                loop.run(
                        TestIds.next(),
                        conversation,
                        () -> callbacks(tools),
                        () -> false);

        assertThat(result.success()).isTrue();
        ArgumentCaptor<ModelClient.Request> requests =
                ArgumentCaptor.forClass(ModelClient.Request.class);
        verify(model, times(2)).stream(requests.capture(), any());
        List<ModelMessage> instructions =
                requests.getAllValues().get(1).messages();
        assertThat(instructions.get(instructions.size() - 2))
                .isInstanceOf(ModelMessage.ToolResponseMessage.class);
        ModelMessage.UserMessage images = (ModelMessage.UserMessage) instructions.getLast();
        assertThat(images.text())
                .contains(
                        "<staged_images source=\"read_attachment\">",
                        "attachment 7 7.png",
                        "attachment 8 8.png");
        assertThat(images.images())
                .extracting(uri -> uri.toString())
                .containsExactly(dataUri("7"), dataUri("8"));
    }

    @Test
    void lastRoundDoesNotAppendStagedImagesAndClearsThem() {
        AgentLoop loop = loop(1);
        AgentLoop.Conversation conversation =
                loop.conversation("Agent", List.of(new ModelMessage.UserMessage("查看图片")));
        ImageTools tools = new ImageTools(conversation, () -> {});
        when(model.stream(any(), any()))
                .thenReturn(toolCall("show_image", "{\"attachmentId\":\"7\"}"));

        AgentLoop.Result result =
                loop.run(
                        TestIds.next(),
                        conversation,
                        () -> callbacks(tools),
                        () -> false);

        assertThat(result.success()).isFalse();
        assertThat(result.text()).contains("最大调用轮次");
        when(model.stream(any(), any())).thenReturn(reply("完成"));
        loop.run(
                TestIds.next(),
                conversation,
                () -> callbacks(tools),
                () -> false);
        ArgumentCaptor<ModelClient.Request> requests =
                ArgumentCaptor.forClass(ModelClient.Request.class);
        verify(model, times(2)).stream(requests.capture(), any());
        assertThat(requests.getAllValues().get(1).messages())
                .noneMatch(message ->
                        message instanceof ModelMessage.UserMessage user && !user.images().isEmpty());
    }

    @Test
    void cancellationAfterImageToolDropsStagedImages() {
        AgentLoop loop = loop(3);
        AgentLoop.Conversation conversation =
                loop.conversation("Agent", List.of(new ModelMessage.UserMessage("查看图片")));
        AtomicBoolean cancelled = new AtomicBoolean();
        ImageTools tools = new ImageTools(conversation, () -> cancelled.set(true));
        when(model.stream(any(), any()))
                .thenReturn(toolCall("show_image", "{\"attachmentId\":\"7\"}"));

        AgentLoop.Result result =
                loop.run(
                        TestIds.next(),
                        conversation,
                        () -> callbacks(tools),
                        cancelled::get);

        assertThat(result.success()).isFalse();
        assertThat(result.text()).contains("取消");
        verify(model, times(1)).stream(any(), any());
        cancelled.set(false);
        when(model.stream(any(), any())).thenReturn(reply("完成"));
        loop.run(
                TestIds.next(),
                conversation,
                () -> callbacks(tools),
                () -> false);
        ArgumentCaptor<ModelClient.Request> requests =
                ArgumentCaptor.forClass(ModelClient.Request.class);
        verify(model, times(2)).stream(requests.capture(), any());
        assertThat(requests.getAllValues().get(1).messages())
                .noneMatch(message ->
                        message instanceof ModelMessage.UserMessage user && !user.images().isEmpty());
    }

    @Test
    void stagedImagesDoNotLeakBetweenConversations() {
        AgentLoop loop = loop(4);
        AgentLoop.Conversation first =
                loop.conversation("Agent", List.of(new ModelMessage.UserMessage("第一张")));
        AgentLoop.Conversation second =
                loop.conversation("Agent", List.of(new ModelMessage.UserMessage("第二张")));
        ImageTools firstTools = new ImageTools(first, () -> {});
        ImageTools secondTools = new ImageTools(second, () -> {});
        when(model.stream(any(), any()))
                .thenReturn(
                        toolCall("show_image", "{\"attachmentId\":\"1\"}"), reply("一"),
                        toolCall("show_image", "{\"attachmentId\":\"2\"}"), reply("二"));

        loop.run(
                TestIds.next(),
                first,
                () -> callbacks(firstTools),
                () -> false);
        loop.run(
                TestIds.next(),
                second,
                () -> callbacks(secondTools),
                () -> false);

        ArgumentCaptor<ModelClient.Request> requests =
                ArgumentCaptor.forClass(ModelClient.Request.class);
        verify(model, times(4)).stream(requests.capture(), any());
        assertThat(
                        ((ModelMessage.UserMessage) requests.getAllValues().get(1).messages().getLast())
                                .text())
                .contains("<staged_images source=\"read_attachment\">", "attachment 1")
                .doesNotContain("attachment 2");
        assertThat(
                        ((ModelMessage.UserMessage) requests.getAllValues().get(3).messages().getLast())
                                .text())
                .contains("<staged_images source=\"read_attachment\">", "attachment 2")
                .doesNotContain("attachment 1");
    }

    public static class ImageTools {
        private final AgentLoop.Conversation conversation;
        private final Runnable afterRead;

        ImageTools(AgentLoop.Conversation conversation, Runnable afterRead) {
            this.conversation = conversation;
            this.afterRead = afterRead;
        }

        @Tool(name = "show_image", description = "显示图片")
        public String show(@ToolParam(description = "附件 ID") String attachmentId) {
            conversation.stageImage(
                    attachmentId, attachmentId + ".png", URI.create(dataUri(attachmentId)));
            afterRead.run();
            return "{\"ok\":true}";
        }
    }

    private static String dataUri(String attachmentId) {
        return "data:image/png;base64,"
                + Base64.getEncoder().encodeToString(attachmentId.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void forwardsModelTextChunksInOrderAndKeepsAggregatedAnswer() {
        AgentLoop loop = loop(3);
        when(model.stream(any(), any()))
                .thenAnswer(
                        invocation -> {
                            Consumer<String> delta = invocation.getArgument(1);
                            delta.accept("你");
                            delta.accept("好");
                            delta.accept("！");
                            return reply("你好！");
                        });
        RecordingSink sink = new RecordingSink();
        AgentLoop.Result result =
                loop.run(
                        TestIds.next(),
                        loop.conversation("Agent", List.of(new ModelMessage.UserMessage("打招呼"))),
                        List::of,
                        () -> false,
                        AgentLoop.UpdateSource.NONE,
                        sink);

        assertThat(result.success()).isTrue();
        assertThat(result.text()).isEqualTo("你好！");
        assertThat(sink.deltas).containsExactly("你", "好", "！");
        assertThat(sink.rounds).isEqualTo(1);
    }

    @Test
    void aggregatesStreamedToolCallAndReportsToolLifecycle() {
        AgentLoop loop = loop(3);
        when(model.stream(any(), any()))
                .thenReturn(
                        Mono.just(
                                new ModelClient.Reply(
                                        new ModelMessage.AssistantMessage(
                                                "先查一下",
                                                List.of(
                                                        new ModelMessage.ToolCall(
                                                                "call-9", "count", "{}")),
                                                null),
                                        "tool_calls")),
                        reply("完成"));
        Counter tools = new Counter();
        RecordingSink sink = new RecordingSink();
        AgentLoop.Result result =
                loop.run(
                        TestIds.next(),
                        loop.conversation("Agent", List.of(new ModelMessage.UserMessage("执行"))),
                        () -> callbacks(tools),
                        () -> false,
                        AgentLoop.UpdateSource.NONE,
                        sink);

        assertThat(result.success()).isTrue();
        assertThat(result.text()).isEqualTo("完成");
        assertThat(sink.events)
                .contains("tool:started:call-9:count", "tool:finished:call-9:count:done");
        assertThat(sink.rounds).isEqualTo(2);
        ArgumentCaptor<ModelClient.Request> requests =
                ArgumentCaptor.forClass(ModelClient.Request.class);
        verify(model, times(2)).stream(requests.capture(), any());
        ModelMessage.ToolResponseMessage response =
                (ModelMessage.ToolResponseMessage) requests.getAllValues().get(1).messages().getLast();
        assertThat(response.responses().getFirst().id()).isEqualTo("call-9");
    }

    @Test
    void lengthTruncatedTextReplyIsDeliveredWithAnExplicitMarker() {
        AgentLoop loop = loop(3);
        when(model.stream(any(), any()))
                .thenReturn(
                        Mono.just(
                                new ModelClient.Reply(
                                        new ModelMessage.AssistantMessage(
                                                "写到一半被截断", List.of(), null),
                                        "LENGTH")));
        RecordingSink sink = new RecordingSink();

        AgentLoop.Result result =
                loop.run(
                        TestIds.next(),
                        loop.conversation("Agent", List.of(new ModelMessage.UserMessage("长文"))),
                        List::of,
                        () -> false,
                        AgentLoop.UpdateSource.NONE,
                        sink);

        assertThat(result.success()).isTrue();
        // 部分正文照常交付，但必须显式标记截断。
        assertThat(result.text()).isEqualTo("写到一半被截断" + AgentLoop.TRUNCATED_TEXT_MARKER);
        assertThat(sink.rounds).isEqualTo(1);
        verify(model, times(1)).stream(any(), any());
    }

    @Test
    void truncationRecoveryCounterResetsAfterANormalRound() {
        AgentLoop loop = loop(6);
        when(model.stream(any(), any()))
                .thenReturn(
                        truncatedToolCall("count"),
                        toolCall("count"),
                        truncatedToolCall("count"),
                        truncatedToolCall("count"),
                        truncatedToolCall("count"));
        Counter tools = new Counter();

        AgentLoop.Result result =
                loop.run(
                        TestIds.next(),
                        "通用 Agent",
                        List.of(new ModelMessage.UserMessage("持续截断")),
                        () -> callbacks(tools),
                        () -> false);

        assertThat(result.success()).isFalse();
        assertThat(result.text()).contains("连续被截断");
        assertThat(result.failureCode()).isEqualTo(FailureCode.AGENT_FAILURE);
        assertThat(tools.calls).isEqualTo(1);
        // 中间的正常轮已经清零计数，所以第三轮连续截断才失败。
        verify(model, times(5)).stream(any(), any());
    }

    @Test
    void unexpectedFailureCarriesRoundsAndUsageForSettlement() {
        AgentLoop loop = loop(4);
        when(model.stream(any(), any()))
                .thenReturn(
                        Mono.just(
                                new ModelClient.Reply(
                                        new ModelMessage.AssistantMessage(
                                                "",
                                                List.of(
                                                        new ModelMessage.ToolCall(
                                                                "call-1", "count", "{}")),
                                                null),
                                        "tool_calls",
                                        new ModelClient.Usage(100, 20, 60, 5))))
                .thenThrow(new IllegalStateException("模型不可用"));
        Counter tools = new Counter();

        Throwable thrown =
                catchThrowable(
                        () ->
                                loop.run(
                                        TestIds.next(),
                                        "通用 Agent",
                                        List.of(new ModelMessage.UserMessage("统计")),
                                        () -> callbacks(tools),
                                        () -> false));

        assertThat(thrown)
                .isInstanceOf(LoopFailure.class)
                .hasMessage("模型不可用")
                .hasCauseInstanceOf(IllegalStateException.class);
        LoopFailure failure = (LoopFailure) thrown;
        // 出错的那一轮也算已执行轮次。
        assertThat(failure.snapshot().rounds()).isEqualTo(2);
        // 之前轮次已产生的用量不能丢。
        assertThat(failure.snapshot().metrics().promptTokens()).isEqualTo(100);
        assertThat(failure.snapshot().metrics().cachedTokens()).isEqualTo(60);
        assertThat(failure.snapshot().metrics().reasoningTokens()).isEqualTo(5);
        assertThat(failure.snapshot().metrics().toolCalls()).isEqualTo(1);
        assertThat(failure.snapshot().failureCode()).isEqualTo(FailureCode.AGENT_FAILURE);
    }

    @Test
    void unexpectedFailureDuringRoundSetupKeepsTheAttemptedRound() {
        AgentLoop loop = loop(3);

        Throwable thrown =
                catchThrowable(
                        () ->
                                loop.run(
                                        TestIds.next(),
                                        "通用 Agent",
                                        List.of(new ModelMessage.UserMessage("执行")),
                                        () -> {
                                            throw new IllegalStateException("工具装配失败");
                                        },
                                        () -> false));

        assertThat(thrown).isInstanceOf(LoopFailure.class).hasMessage("工具装配失败");
        assertThat(((LoopFailure) thrown).snapshot().rounds()).isEqualTo(1);
        assertThat(((LoopFailure) thrown).snapshot().metrics().promptTokens()).isZero();
    }

    @Test
    void truncatedToolCallIsDiscardedAndGuidedRetrySucceeds() {
        AgentLoop loop = loop(3);
        when(model.stream(any(), any()))
                .thenReturn(truncatedToolCall("count"), reply("拆小后完成"));
        Counter tools = new Counter();

        AgentLoop.Result result =
                loop.run(
                        TestIds.next(),
                        "通用 Agent",
                        List.of(new ModelMessage.UserMessage("大改动")),
                        () -> callbacks(tools),
                        () -> false);

        assertThat(result.success()).isTrue();
        assertThat(result.text()).isEqualTo("拆小后完成");
        assertThat(tools.calls).isZero();
        ArgumentCaptor<ModelClient.Request> requests =
                ArgumentCaptor.forClass(ModelClient.Request.class);
        verify(model, times(2)).stream(requests.capture(), any());
        List<ModelMessage> retry = requests.getAllValues().get(1).messages();
        assertThat(retry).noneMatch(ModelMessage.AssistantMessage.class::isInstance);
        assertThat(retry)
                .anySatisfy(
                        message ->
                                assertThat(text(message))
                                        .startsWith("<recovery_notice source=\"runtime\">\n")
                                        .endsWith("\n</recovery_notice>")
                                        .contains("max_tokens", "edit_file")
                                        .doesNotContain("file_edit")
                                        .doesNotContainPattern("[\\u4e00-\\u9fff]"));
    }

    @Test
    void twoConsecutiveTruncatedToolCallsStillRecoverOnSecondRetry() {
        AgentLoop loop = loop(5);
        when(model.stream(any(), any()))
                .thenReturn(
                        truncatedToolCall("count"),
                        truncatedToolCall("count"),
                        reply("第二次重试成功"));
        Counter tools = new Counter();

        AgentLoop.Result result =
                loop.run(
                        TestIds.next(),
                        "Agent",
                        List.of(new ModelMessage.UserMessage("大改动")),
                        () -> callbacks(tools),
                        () -> false);

        assertThat(result.success()).isTrue();
        assertThat(result.text()).isEqualTo("第二次重试成功");
        assertThat(result.rounds()).isEqualTo(3);
        assertThat(tools.calls).isZero();
        verify(model, times(3)).stream(any(), any());
    }

    @Test
    void truncationRecoveryStopsAfterConfiguredRetries() {
        AgentLoop loop = loop(5);
        when(model.stream(any(), any())).thenReturn(truncatedToolCall("count"));
        Counter tools = new Counter();

        AgentLoop.Result result =
                loop.run(
                        TestIds.next(),
                        "通用 Agent",
                        List.of(new ModelMessage.UserMessage("持续截断")),
                        () -> callbacks(tools),
                        () -> false);

        assertThat(result.success()).isFalse();
        assertThat(result.text()).contains("连续被截断");
        assertThat(result.failureCode()).isEqualTo(FailureCode.AGENT_FAILURE);
        assertThat(tools.calls).isZero();
        ArgumentCaptor<ModelClient.Request> requests =
                ArgumentCaptor.forClass(ModelClient.Request.class);
        // 第一次是原始回复，之后最多两次引导重试。
        verify(model, times(3)).stream(requests.capture(), any());
        assertThat(requests.getAllValues().get(2).messages())
                .filteredOn(
                        message ->
                                message instanceof ModelMessage.UserMessage user
                                        && user.text().contains("max_tokens"))
                .hasSize(2);
    }

    @Test
    void retriesRateLimitedModelCallOnceWhenNoTextWasEmitted() {
        AgentLoop loop = loop(3);
        when(model.stream(any(), any()))
                .thenReturn(upstreamFailure(FailureCode.UPSTREAM_RATE_LIMITED))
                .thenReturn(reply("重试成功"));
        RecordingSink sink = new RecordingSink();

        AgentLoop.Result result =
                loop.run(
                        TestIds.next(),
                        loop.conversation("Agent", List.of(new ModelMessage.UserMessage("你好"))),
                        List::of,
                        () -> false,
                        AgentLoop.UpdateSource.NONE,
                        sink);

        assertThat(result.success()).isTrue();
        assertThat(result.text()).isEqualTo("重试成功");
        assertThat(result.failureCode()).isNull();
        assertThat(result.rounds()).isEqualTo(1);
        assertThat(sink.rounds).isEqualTo(1);
        verify(model, times(2)).stream(any(), any());
    }

    @Test
    void retriesOnlyOnceAndKeepsTheSecondFailureCode() {
        AgentLoop loop = loop(3);
        when(model.stream(any(), any()))
                .thenReturn(upstreamFailure(FailureCode.UPSTREAM_RATE_LIMITED))
                .thenReturn(upstreamFailure(FailureCode.UPSTREAM_SERVER_ERROR));

        AgentLoop.Result result =
                loop.run(
                        TestIds.next(),
                        loop.conversation("Agent", List.of(new ModelMessage.UserMessage("你好"))),
                        List::of,
                        () -> false);

        assertThat(result.success()).isFalse();
        assertThat(result.text()).isEqualTo("模型服务暂时不可用，请稍后重试");
        assertThat(result.failureCode()).isEqualTo(FailureCode.UPSTREAM_SERVER_ERROR);
        verify(model, times(2)).stream(any(), any());
    }

    @Test
    void doesNotRetryUpstreamFailureAfterTextWasEmitted() {
        AgentLoop loop = loop(3);
        when(model.stream(any(), any()))
                .thenAnswer(invocation -> {
                    Consumer<String> delta = invocation.getArgument(1);
                    return Mono.<ModelClient.Reply>create(sink -> {
                        delta.accept("部分正文");
                        sink.error(
                                new ModelFailureException(
                                        FailureCode.UPSTREAM_SERVER_ERROR,
                                        new IllegalStateException("503")));
                    });
                })
                .thenReturn(reply("不应重试"));
        RecordingSink sink = new RecordingSink();

        AgentLoop.Result result =
                loop.run(
                        TestIds.next(),
                        loop.conversation("Agent", List.of(new ModelMessage.UserMessage("你好"))),
                        List::of,
                        () -> false,
                        AgentLoop.UpdateSource.NONE,
                        sink);

        assertThat(result.success()).isFalse();
        assertThat(result.failureCode()).isEqualTo(FailureCode.UPSTREAM_SERVER_ERROR);
        assertThat(sink.deltas).containsExactly("部分正文");
        verify(model, times(1)).stream(any(), any());
    }

    private static Mono<ModelClient.Reply> upstreamFailure(FailureCode code) {
        return Mono.error(new ModelFailureException(code, new IllegalStateException(code.name())));
    }

    @Test
    void cancellationDuringStreamStopsForwardingLaterChunks() {
        AgentLoop loop = loop(3);
        AtomicBoolean cancelled = new AtomicBoolean();
        when(model.stream(any(), any()))
                .thenAnswer(
                        invocation -> {
                            Consumer<String> delta = invocation.getArgument(1);
                            delta.accept("一");
                            cancelled.set(true);
                            delta.accept("二");
                            delta.accept("三");
                            return reply("一二三");
                        });
        RecordingSink sink = new RecordingSink();

        AgentLoop.Result result =
                loop.run(
                        TestIds.next(),
                        loop.conversation("Agent", List.of(new ModelMessage.UserMessage("停下"))),
                        List::of,
                        cancelled::get,
                        AgentLoop.UpdateSource.NONE,
                        sink);

        assertThat(result.success()).isFalse();
        assertThat(result.text()).contains("取消");
        assertThat(sink.deltas).containsExactly("一");
    }

    @Test
    void cancellationUnsubscribesEvenWhenModelSendsNoChunks() throws Exception {
        AgentLoop loop = loop(3);
        AtomicBoolean cancelled = new AtomicBoolean();
        CountDownLatch subscribed = new CountDownLatch(1);
        CountDownLatch upstreamCancelled = new CountDownLatch(1);
        when(model.stream(any(), any()))
                .thenReturn(Mono.<ModelClient.Reply>never()
                        .doOnRequest(ignored -> subscribed.countDown())
                        .doOnCancel(upstreamCancelled::countDown));

        try (var executor = Executors.newSingleThreadExecutor()) {
            var running = executor.submit(() -> loop.run(
                    TestIds.next(), "Agent", List.of(), List::of, cancelled::get));
            try {
                assertThat(subscribed.await(5, TimeUnit.SECONDS)).isTrue();
                cancelled.set(true);

                assertThat(upstreamCancelled.await(1, TimeUnit.SECONDS)).isTrue();
                assertThat(running.get(1, TimeUnit.SECONDS))
                        .isEqualTo(new AgentLoop.Result(false, "Agent 运行已取消", 1));
            } finally {
                running.cancel(true);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @Timeout(5)
    void modelTimeoutUnsubscribesAndDoesNotExecuteTools(boolean receivedText) {
        AgentLoop loop = loop(3, Duration.ofMillis(500));
        AtomicBoolean upstreamCancelled = new AtomicBoolean();
        when(model.stream(any(), any()))
                .thenAnswer(invocation -> {
                    Consumer<String> delta = invocation.getArgument(1);
                    return Mono.<ModelClient.Reply>create(sink -> {
                        sink.onCancel(() -> upstreamCancelled.set(true));
                        if (receivedText) delta.accept("部分正文");
                    });
                });
        Counter tools = new Counter();

        AgentLoop.Result result = loop.run(
                TestIds.next(), "Agent", List.of(),
                () -> callbacks(tools), () -> false);

        assertThat(result.success()).isFalse();
        assertThat(result.text()).isEqualTo("模型调用超时，请稍后重试");
        assertThat(result.failureCode()).isEqualTo(FailureCode.UPSTREAM_TIMEOUT);
        assertThat(result.rounds()).isEqualTo(1);
        assertThat(upstreamCancelled).isTrue();
        assertThat(tools.calls).isZero();
        // 有正文时不再重试；无正文时整轮只重试一次。
        verify(model, times(receivedText ? 1 : 2)).stream(any(), any());
    }

    @Test
    void keepsReasoningContentForTheNextRound() {
        AgentLoop loop = loop(3);
        when(model.stream(any(), any()))
                .thenReturn(
                        Mono.just(
                                new ModelClient.Reply(
                                        new ModelMessage.AssistantMessage(
                                                "",
                                                List.of(
                                                        new ModelMessage.ToolCall(
                                                                "call-1", "count", "{}")),
                                                "思考"),
                                        "tool_calls")),
                        reply("完成"));
        RecordingSink sink = new RecordingSink();

        AgentLoop.Result result =
                loop.run(
                        TestIds.next(),
                        loop.conversation(
                                "Agent", List.of(new ModelMessage.UserMessage("想想"))),
                        () -> callbacks(new Counter()),
                        () -> false,
                        AgentLoop.UpdateSource.NONE,
                        sink);

        assertThat(result.success()).isTrue();
        assertThat(sink.deltas).doesNotContain("思", "考");
        ArgumentCaptor<ModelClient.Request> requests =
                ArgumentCaptor.forClass(ModelClient.Request.class);
        verify(model, times(2)).stream(requests.capture(), any());
        ModelMessage.AssistantMessage assistant =
                requests.getAllValues().get(1).messages().stream()
                        .filter(ModelMessage.AssistantMessage.class::isInstance)
                        .map(ModelMessage.AssistantMessage.class::cast)
                        .findFirst()
                        .orElseThrow();
        assertThat(assistant.reasoningContent()).isEqualTo("思考");
        assertThat(assistant.toolCalls())
                .extracting(ModelMessage.ToolCall::id)
                .containsExactly("call-1");
    }

    private static ModelMessage.ToolResponse response(List<ModelMessage> messages, String callId) {
        return messages.stream()
                .filter(ModelMessage.ToolResponseMessage.class::isInstance)
                .map(ModelMessage.ToolResponseMessage.class::cast)
                .flatMap(message -> message.responses().stream())
                .filter(response -> response.id().equals(callId))
                .findFirst()
                .orElseThrow(() -> new AssertionError("需要工具结果 " + callId));
    }

    private Mono<ModelClient.Reply> toolCallWithReasoning(String id, String name, String reasoning) {
        return Mono.just(
                new ModelClient.Reply(
                        new ModelMessage.AssistantMessage(
                                "", List.of(new ModelMessage.ToolCall(id, name, "{}")), reasoning),
                        "tool_calls"));
    }

    private static String text(ModelMessage message) {
        return switch (message) {
            case ModelMessage.SystemMessage system -> system.text();
            case ModelMessage.UserMessage user -> user.text();
            case ModelMessage.AssistantMessage assistant -> assistant.text();
            case ModelMessage.ToolResponseMessage ignored -> "";
        };
    }

    static class RecordingSink implements RunStreamSink {
        final List<String> deltas = new ArrayList<>();
        final List<String> events = new ArrayList<>();
        int rounds;

        public void roundStarted() {
            rounds++;
            events.add("round:" + rounds);
        }

        public void delta(String text) {
            deltas.add(text);
        }

        public void toolStarted(String toolCallId, String toolName, String input) {
            events.add("tool:started:" + toolCallId + ":" + toolName);
        }

        public void toolFinished(
                String toolCallId, String toolName, String state, String errorCode, String output) {
            events.add("tool:finished:" + toolCallId + ":" + toolName + ":" + state);
        }

        public void finished() {
            events.add("finished");
        }
    }

    private Mono<ModelClient.Reply> reply(String text) {
        return Mono.just(
                new ModelClient.Reply(
                        new ModelMessage.AssistantMessage(text, List.of(), null), null));
    }

    @Test
    void cancellationWhileWaitingForModelPreventsToolExecution() {
        AgentLoop loop = loop(3);
        AtomicBoolean cancelled = new AtomicBoolean();
        when(model.stream(any(), any()))
                .thenAnswer(invocation -> {
                    cancelled.set(true);
                    return toolCall("count");
                });
        Counter tools = new Counter();
        AgentLoop.Result result =
                loop.run(
                        TestIds.next(),
                        "通用 Agent",
                        List.of(new ModelMessage.UserMessage("执行")),
                        () -> callbacks(tools),
                        cancelled::get);
        assertThat(result.success()).isFalse();
        assertThat(tools.calls).isZero();
        verify(model).stream(any(), any());
    }

    @Test
    void cancellationBetweenToolsStopsTheRemainingBatch() {
        AgentLoop loop = loop(3);
        when(model.stream(any(), any()))
                .thenReturn(
                        toolCalls(
                                new ModelMessage.ToolCall("call-1", "count", "{}"),
                                new ModelMessage.ToolCall("call-2", "count", "{}")));
        Counter tools = new Counter();
        AgentLoop.Result result =
                loop.run(
                        TestIds.next(),
                        "通用 Agent",
                        List.of(new ModelMessage.UserMessage("执行")),
                        () -> callbacks(tools),
                        () -> tools.calls > 0);
        assertThat(result.success()).isFalse();
        assertThat(tools.calls).isEqualTo(1);
        verify(model).stream(any(), any());
    }

    @Test
    void accumulatesUsageTtftAndToolMetricsAcrossRounds() {
        AgentLoop loop = loop(4);
        when(model.stream(any(), any()))
                .thenAnswer(
                        invocation ->
                                Mono.just(
                                        new ModelClient.Reply(
                                                new ModelMessage.AssistantMessage(
                                                        "",
                                                        List.of(
                                                                new ModelMessage.ToolCall(
                                                                        "call-1", "count", "{}"),
                                                                new ModelMessage.ToolCall(
                                                                        "call-2", "missing_tool", "{}")),
                                                        null),
                                                "tool_calls",
                                                new ModelClient.Usage(100, 20, 60, 5))))
                .thenAnswer(
                        invocation -> {
                            Consumer<String> delta = invocation.getArgument(1);
                            delta.accept("完成");
                            return Mono.just(
                                    new ModelClient.Reply(
                                            new ModelMessage.AssistantMessage("完成", List.of(), null),
                                            "stop",
                                            new ModelClient.Usage(140, 30, 100, 0)));
                        });
        Counter tools = new Counter();

        AgentLoop.Result result =
                loop.run(
                        TestIds.next(),
                        "通用 Agent",
                        List.of(new ModelMessage.UserMessage("统计")),
                        () -> callbacks(tools),
                        () -> false);

        assertThat(result.success()).isTrue();
        assertThat(result.metrics().promptTokens()).isEqualTo(240);
        assertThat(result.metrics().completionTokens()).isEqualTo(50);
        assertThat(result.metrics().cachedTokens()).isEqualTo(160);
        assertThat(result.metrics().reasoningTokens()).isEqualTo(5);
        assertThat(result.metrics().ttftMs()).isNotNull().isGreaterThanOrEqualTo(0L);
        assertThat(result.metrics().modelTimeMs()).isGreaterThanOrEqualTo(0L);
        assertThat(result.metrics().toolTimeMs()).isGreaterThanOrEqualTo(0L);
        assertThat(result.metrics().toolCalls()).isEqualTo(2);
        assertThat(result.metrics().failedToolCalls()).isEqualTo(1);
    }

    private Mono<ModelClient.Reply> truncatedToolCall(String name) {
        return Mono.just(
                new ModelClient.Reply(
                        new ModelMessage.AssistantMessage(
                                "",
                                List.of(new ModelMessage.ToolCall("call-1", name, "{\"arg\":")),
                                null),
                        "length"));
    }

    private Mono<ModelClient.Reply> toolCall(String name) {
        return toolCall(name, "{}");
    }

    private Mono<ModelClient.Reply> toolCall(String name, String arguments) {
        return toolCalls(new ModelMessage.ToolCall("call-1", name, arguments));
    }

    private Mono<ModelClient.Reply> toolCalls(ModelMessage.ToolCall... calls) {
        return Mono.just(
                new ModelClient.Reply(
                        new ModelMessage.AssistantMessage("", List.of(calls), null), null));
    }

    private static List<ToolCallback> callbacks(Object... tools) {
        ToolRegistry registry = new ToolRegistry(new ObjectMapper());
        registry.register(tools);
        return registry.callbacks();
    }

    public static class Counter {
        int calls;

        @Tool(name = "count", description = "计数")
        public int count() {
            return ++calls;
        }
    }

    public static class BigAndSmallTools {
        private final String largePayload;
        private final String smallPayload;

        BigAndSmallTools(String largePayload, String smallPayload) {
            this.largePayload = largePayload;
            this.smallPayload = smallPayload;
        }

        @Tool(name = "big", description = "Return a large tool output")
        public ToolOutput big() {
            return ToolOutput.ok(largePayload);
        }

        @Tool(name = "small", description = "Return a small tool output")
        public ToolOutput small() {
            return ToolOutput.ok(smallPayload);
        }

        @Tool(name = "echo_small", description = "Accept an input and return a small ok result")
        public ToolOutput echoSmall(@ToolParam(description = "Input payload") String input) {
            return ToolOutput.ok(smallPayload);
        }
    }

    public static class LargeSchemaTools {
        @Tool(
                name = "detailed_tool",
                description =
                        "Detailed tool description with extensive parameter guidance: "
                                + "documentation-segment-for-token-budget-accounting-verification "
                                + "documentation-segment-for-token-budget-accounting-verification "
                                + "documentation-segment-for-token-budget-accounting-verification "
                                + "documentation-segment-for-token-budget-accounting-verification "
                                + "documentation-segment-for-token-budget-accounting-verification "
                                + "documentation-segment-for-token-budget-accounting-verification "
                                + "documentation-segment-for-token-budget-accounting-verification "
                                + "documentation-segment-for-token-budget-accounting-verification "
                                + "documentation-segment-for-token-budget-accounting-verification "
                                + "documentation-segment-for-token-budget-accounting-verification "
                                + "documentation-segment-for-token-budget-accounting-verification "
                                + "documentation-segment-for-token-budget-accounting-verification "
                                + "documentation-segment-for-token-budget-accounting-verification "
                                + "documentation-segment-for-token-budget-accounting-verification "
                                + "documentation-segment-for-token-budget-accounting-verification "
                                + "documentation-segment-for-token-budget-accounting-verification "
                                + "documentation-segment-for-token-budget-accounting-verification "
                                + "documentation-segment-for-token-budget-accounting-verification "
                                + "documentation-segment-for-token-budget-accounting-verification "
                                + "documentation-segment-for-token-budget-accounting-verification "
                                + "documentation-segment-for-token-budget-accounting-verification "
                                + "documentation-segment-for-token-budget-accounting-verification "
                                + "documentation-segment-for-token-budget-accounting-verification "
                                + "documentation-segment-for-token-budget-accounting-verification "
                                + "documentation-segment-for-token-budget-accounting-verification "
                                + "documentation-segment-for-token-budget-accounting-verification "
                                + "documentation-segment-for-token-budget-accounting-verification "
                                + "documentation-segment-for-token-budget-accounting-verification "
                                + "documentation-segment-for-token-budget-accounting-verification "
                                + "documentation-segment-for-token-budget-accounting-verification "
                                + "documentation-segment-for-token-budget-accounting-verification "
                                + "documentation-segment-for-token-budget-accounting-verification "
                                + "documentation-segment-for-token-budget-accounting-verification "
                                + "documentation-segment-for-token-budget-accounting-verification "
                                + "documentation-segment-for-token-budget-accounting-verification "
                                + "documentation-segment-for-token-budget-accounting-verification "
                                + "documentation-segment-for-token-budget-accounting-verification "
                                + "documentation-segment-for-token-budget-accounting-verification "
                                + "documentation-segment-for-token-budget-accounting-verification "
                                + "documentation-segment-for-token-budget-accounting-verification")
        public ToolOutput detailed(
                @ToolParam(
                                description =
                                        "Extensive parameter schema description repeated for token accounting "
                                                + "parameter-guidance-segment-for-token-budget-verification "
                                                + "parameter-guidance-segment-for-token-budget-verification "
                                                + "parameter-guidance-segment-for-token-budget-verification "
                                                + "parameter-guidance-segment-for-token-budget-verification "
                                                + "parameter-guidance-segment-for-token-budget-verification "
                                                + "parameter-guidance-segment-for-token-budget-verification "
                                                + "parameter-guidance-segment-for-token-budget-verification "
                                                + "parameter-guidance-segment-for-token-budget-verification "
                                                + "parameter-guidance-segment-for-token-budget-verification "
                                                + "parameter-guidance-segment-for-token-budget-verification")
                        String spec) {
            return ToolOutput.ok("ok");
        }
    }
}
