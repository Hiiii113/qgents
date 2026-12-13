package qg.qgent.memory.config;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

class TopicMemoryPropertiesTest {
    @Test
    void defaultConfigurationIsValid() {
        assertDoesNotThrow(new TopicMemoryProperties()::validate);
    }

    @Test
    void invalidThresholdFailsFast() {
        TopicMemoryProperties properties = new TopicMemoryProperties();
        properties.setMaxAttempts(0);
        assertThrows(IllegalArgumentException.class, properties::validate);
    }

    @Test
    void longIdleFallbackMayNotExceedTheRegularThreshold() {
        TopicMemoryProperties properties = new TopicMemoryProperties();
        properties.setStaleMinMessages(properties.getMinMessages() + 1);
        assertThrows(IllegalArgumentException.class, properties::validate);
    }

    @Test
    void longIdleFallbackMustWaitAtLeastTheRegularIdleTime() {
        TopicMemoryProperties properties = new TopicMemoryProperties();
        properties.setStaleIdleMinutes(properties.getIdleMinutes() - 1);
        assertThrows(IllegalArgumentException.class, properties::validate);
    }

    @Test
    void forceThresholdMayNotBeLowerThanTheRegularThreshold() {
        TopicMemoryProperties properties = new TopicMemoryProperties();
        properties.setForceMessages(properties.getMinMessages() - 1);
        assertThrows(IllegalArgumentException.class, properties::validate);
    }
}
