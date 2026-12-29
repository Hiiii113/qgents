package qg.qgent.skill.service;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * Skill 上传导入的大小与条目数上限配置。
 */
@Getter
@Setter
@Component
@ConfigurationProperties(prefix = "app.skill.import")
public class SkillImportProperties {
    private int maxZipBytes = 6 * 1024 * 1024;
    private int maxExpandedBytes = 5 * 1024 * 1024;
    private int maxFileBytes = 1024 * 1024;
    private int maxFiles = 100;
    private int maxEntries = 500;
}
