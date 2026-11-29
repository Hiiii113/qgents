package qg.qgent.sandbox.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.bind.PropertySourcesPlaceholdersResolver;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;

/** 容器运行用户：application.yaml 的默认值，以及启动时的 uid:gid 校验。 */
class SandboxPropertiesTest {
    private final ApplicationContextRunner context =
            new ApplicationContextRunner().withUserConfiguration(PropertiesConfiguration.class);

    @Test
    void applicationYamlBindsNonRootContainerUserByDefault() throws IOException {
        SandboxProperties properties = yamlDefaults();

        assertThat(properties.getContainerUser()).isEqualTo("10001:10001");
        assertThat(properties.containerUid()).isEqualTo(10001);
        assertThat(properties.containerGid()).isEqualTo(10001);
        assertThat(properties.runsAsRoot()).isFalse();
    }

    @Test
    void applicationYamlBindsPersistentCachesAndGitIdentityByDefault() throws IOException {
        SandboxProperties properties = yamlDefaults();

        assertThat(properties.isPersistentCaches()).isTrue();
        assertThat(properties.hasGitIdentity()).isTrue();
        assertThat(properties.getGitIdentityName()).isEqualTo("Qgents Agent");
        assertThat(properties.getGitIdentityEmail()).isEqualTo("agent@qgents.local");
    }

    @Test
    void environmentCanDisablePersistentCaches() {
        context.withPropertyValues("sandbox.persistent-caches=false")
                .run(application -> {
                    SandboxProperties properties =
                            application.getBean(SandboxProperties.class);
                    assertThat(properties.isPersistentCaches()).isFalse();
                });
    }

    @Test
    void gitIdentityCanBeDisabledTogether() {
        context.withPropertyValues(
                        "sandbox.git-identity-name=", "sandbox.git-identity-email=")
                .run(application -> {
                    SandboxProperties properties =
                            application.getBean(SandboxProperties.class);
                    assertThat(properties.hasGitIdentity()).isFalse();
                });
    }

    @Test
    void gitIdentityRequiresNameAndEmailTogether() {
        context.withPropertyValues("sandbox.git-identity-email=")
                .run(application -> {
                    assertThat(application).hasFailed();
                    assertThat(application.getStartupFailure())
                            .rootCause()
                            .hasMessageContaining("sandbox.git-identity");
                });
    }

    @Test
    void gitIdentityRejectsControlCharacters() {
        context.withPropertyValues("sandbox.git-identity-name=Agent\tInjected")
                .run(application -> {
                    assertThat(application).hasFailed();
                    assertThat(application.getStartupFailure())
                            .rootCause()
                            .hasMessageContaining("sandbox.git-identity-name")
                            .hasMessageContaining("控制字符");
                });
    }

    @Test
    void environmentVariableOverridesContainerUser() throws IOException {
        List<PropertySource<?>> sources = new ArrayList<>(yamlSources());
        sources.add(0, new MapPropertySource("env", Map.of("SANDBOX_CONTAINER_USER", "0:0")));

        SandboxProperties properties = bind(sources);

        assertThat(properties.getContainerUser()).isEqualTo("0:0");
        assertThat(properties.runsAsRoot()).isTrue();
    }

    @Test
    void rootContainerUserIsAllowed() {
        context.withPropertyValues("sandbox.container-user=0:0")
                .run(application -> {
                    SandboxProperties properties =
                            application.getBean(SandboxProperties.class);
                    assertThat(properties.getContainerUser()).isEqualTo("0:0");
                    assertThat(properties.runsAsRoot()).isTrue();
                });
    }

    @Test
    void containerUserAcceptsCustomUidAndGid() {
        context.withPropertyValues("sandbox.container-user=2000:3000")
                .run(application -> {
                    SandboxProperties properties =
                            application.getBean(SandboxProperties.class);
                    assertThat(properties.containerUid()).isEqualTo(2000);
                    assertThat(properties.containerGid()).isEqualTo(3000);
                });
    }

    @Test
    void containerUserAcceptsTenDigitUidAndMaxIntId() {
        context.withPropertyValues("sandbox.container-user=1000000000:2147483647")
                .run(application -> {
                    SandboxProperties properties =
                            application.getBean(SandboxProperties.class);
                    assertThat(properties.containerUid()).isEqualTo(1000000000);
                    assertThat(properties.containerGid()).isEqualTo(Integer.MAX_VALUE);
                });
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "",
                "10001",
                "10001:",
                ":10001",
                "-1:10001",
                "10001:-1",
                "10001:abc",
                "１０００１:10001",
                "١٠٠٠١:١٠٠٠١",
                "10001:2147483648",
                "12345678901:1"
            })
    void rejectsContainerUserThatIsNotANonNegativeUidGidPair(String containerUser) {
        context.withPropertyValues("sandbox.container-user=" + containerUser)
                .run(application -> {
                    assertThat(application).hasFailed();
                    assertThat(application.getStartupFailure())
                            .rootCause()
                            .hasMessageContaining("sandbox.container-user");
                });
    }

    private SandboxProperties yamlDefaults() throws IOException {
        return bind(yamlSources());
    }

    private SandboxProperties bind(List<PropertySource<?>> sources) {
        return new Binder(
                        ConfigurationPropertySources.from(sources),
                        new PropertySourcesPlaceholdersResolver(sources))
                .bind("sandbox", Bindable.of(SandboxProperties.class))
                .get();
    }

    private List<PropertySource<?>> yamlSources() throws IOException {
        return new YamlPropertySourceLoader()
                .load("application", new ClassPathResource("application.yaml"));
    }

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(SandboxProperties.class)
    static class PropertiesConfiguration {}
}
