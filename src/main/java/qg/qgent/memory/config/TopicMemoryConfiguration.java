package qg.qgent.memory.config;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.jvm.ExecutorServiceMetrics;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import qg.qgent.common.config.MdcTaskDecorator;

/**
 * Topic 记忆提炼线程池与配置；提炼串行执行且不使用聊天回复线程池。
 */
@Configuration
@EnableConfigurationProperties({
    TopicMemoryProperties.class,
    ProjectMemoryDiscoveryProperties.class
})
public class TopicMemoryConfiguration {
    private static final int QUEUE_CAPACITY = 200;

    @Bean(name = "topicMemoryExecutor")
    public ThreadPoolTaskExecutor topicMemoryExecutor(
        TopicMemoryProperties properties, MeterRegistry registry) {
        properties.validate();
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(1);
        executor.setMaxPoolSize(1);
        executor.setQueueCapacity(QUEUE_CAPACITY);
        executor.setThreadNamePrefix("topic-memory-");
        executor.setTaskDecorator(new MdcTaskDecorator());
        executor.initialize();
        ExecutorServiceMetrics.monitor(registry, executor.getThreadPoolExecutor(), "topic-memory");
        return executor;
    }
}
