package qg.qgent.common.config;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.Map;
import org.junit.jupiter.api.Test;
import qg.qgent.realtime.websocket.RealtimeFrame;

/** 全局 ObjectMapper 时间序列化：Instant 与 LocalDateTime 均输出 UTC ISO-8601 字符串。 */
class JacksonTimeConfigurationTest {

    private final ObjectMapper mapper = createMapper();

    private static ObjectMapper createMapper() {
        JacksonTimeConfiguration config = new JacksonTimeConfiguration();
        return config.objectMapper(config.utcLocalDateTimeModule());
    }

    @Test
    void realtimeFrameSentAtSerializesAsIso8601UtcString() throws Exception {
        Instant sentAt = Instant.parse("2026-08-18T15:26:31.990054Z");
        RealtimeFrame frame =
                new RealtimeFrame(
                        "message.created",
                        "project",
                        "1",
                        "2",
                        null,
                        "3",
                        Map.of("sequence", 1L),
                        sentAt);

        JsonNode tree = mapper.readTree(mapper.writeValueAsString(frame));

        assertThat(tree.get("sentAt").isTextual()).isTrue();
        assertThat(tree.get("sentAt").asText()).isEqualTo("2026-08-18T15:26:31.990054Z");
    }

    @Test
    void localDateTimeAndWholeSecondInstantSerializeAsIso8601UtcStrings() throws Exception {
        record Sample(LocalDateTime createdAt, Instant emittedAt) {}

        Sample sample =
                new Sample(
                        LocalDateTime.of(2026, 8, 18, 15, 26, 31, 990_054_000),
                        Instant.parse("2026-08-18T15:26:31Z"));

        JsonNode tree = mapper.readTree(mapper.writeValueAsString(sample));

        assertThat(tree.get("createdAt").isTextual()).isTrue();
        assertThat(tree.get("createdAt").asText()).isEqualTo("2026-08-18T15:26:31.990054Z");
        assertThat(tree.get("emittedAt").isTextual()).isTrue();
        assertThat(tree.get("emittedAt").asText()).isEqualTo("2026-08-18T15:26:31Z");
    }
}
