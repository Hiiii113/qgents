package qg.qgent.github.config;

import jakarta.annotation.PostConstruct;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.convert.DurationUnit;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.temporal.ChronoUnit;

/**
 * GitHub App 的服务端配置；个人 OAuth 不参与此授权流程。
 */
@Component
@Getter
@Setter
@ConfigurationProperties("github.app")
public class GitHubAppProperties {
    private String appId = "";
    private String slug = "";
    private String privateKeyPath = "";
    private String webhookSecret = "";

    @DurationUnit(ChronoUnit.SECONDS)
    private Duration importTimeout = Duration.ofSeconds(30);

    public boolean configured() {
        return !appId.isBlank() && !slug.isBlank() && !privateKeyPath.isBlank();
    }

    @PostConstruct
    void validateImportTimeout() {
        if (importTimeout == null || importTimeout.isZero() || importTimeout.isNegative()) {
            throw new IllegalArgumentException("github.app.import-timeout 必须大于 0");
        }
    }
}
