package qg.qgent.memory.config;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 后台从Topic 记忆发现项目记忆更新建议的周期和重试间隔。
 */
@Getter
@Setter
@ConfigurationProperties(prefix = "app.memory.discovery")
public class ProjectMemoryDiscoveryProperties {
    // 同一来源 Topic两次发现之间的最短间隔（分钟），默认一天
    private int intervalMinutes = 1440;
    // 发现失败后再次尝试的最短间隔（分钟）
    private int retryDelayMinutes = 60;
    // 连续失败次数上限；Topic 记忆重新提炼后清零
    private int maxAttempts = 3;
    // 单次扫描每页读取的 Topic数
    private int batchSize = 10;

    public void validate() {
        if (intervalMinutes < 1 || retryDelayMinutes < 1 || maxAttempts < 1 || batchSize < 1) {
            throw new IllegalArgumentException("项目记忆发现配置要求所有间隔、重试次数和批量大于 0");
        }
    }
}
