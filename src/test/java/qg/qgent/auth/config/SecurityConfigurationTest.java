package qg.qgent.auth.config;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import jakarta.servlet.Filter;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.MapPropertySource;
import org.springframework.mock.web.MockServletContext;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;
import qg.qgent.auth.security.JwtAuthenticationFilter;
import qg.qgent.auth.service.TokenService;
import qg.qgent.common.config.JacksonTimeConfiguration;
import qg.qgent.common.web.RequestIdFilter;

/** 验证公开 Actuator 只读监控端点与受保护业务端点的安全放行边界。 */
class SecurityConfigurationTest {
    private AnnotationConfigWebApplicationContext context;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        context = new AnnotationConfigWebApplicationContext();
        context.setServletContext(new MockServletContext());
        context.getEnvironment()
                .getPropertySources()
                .addFirst(
                        new MapPropertySource(
                                "test", Map.of("app.cors-allowed-origins", "http://localhost")));
        context.register(WebConfig.class);
        context.refresh();
        mvc =
                MockMvcBuilders.webAppContextSetup(context)
                        .addFilters(
                                new RequestIdFilter(),
                                context.getBean("springSecurityFilterChain", Filter.class))
                        .build();
    }

    @AfterEach
    void tearDown() {
        if (context != null) {
            context.close();
        }
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "/actuator/health",
                "/actuator/info",
                "/actuator/prometheus",
                "/actuator/metrics",
                "/actuator/metrics/jvm.memory.used"
            })
    void exposedActuatorReadEndpointsArePermittedWithoutJwt(String path) throws Exception {
        mvc.perform(get(path)).andExpect(status().isOk());
    }

    @Test
    void businessEndpointsStillRequireAuthentication() throws Exception {
        mvc.perform(get("/api/v1/projects"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("UNAUTHORIZED"));
    }

    @Test
    void githubManagementRequiresAuthenticationAndCallbackRemainsPublic() throws Exception {
        String github = "/api/v1/integrations/github";
        mvc.perform(post(github + "/installations")).andExpect(status().isUnauthorized());
        mvc.perform(get(github + "/installations")).andExpect(status().isUnauthorized());
        mvc.perform(post(github + "/installations/1/sync")).andExpect(status().isUnauthorized());
        mvc.perform(get(github + "/repositories")).andExpect(status().isUnauthorized());
        mvc.perform(get(github + "/callback")).andExpect(status().isOk());
    }

    @Configuration
    @EnableWebMvc
    @EnableWebSecurity
    @Import({
        JacksonTimeConfiguration.class,
        SecurityConfiguration.class,
        JwtAuthenticationFilter.class,
        StubEndpointsController.class
    })
    static class WebConfig {
        @Bean
        TokenService tokens() {
            return new TokenService("01234567890123456789012345678901", 15, 30, 30);
        }
    }

    @RestController
    static class StubEndpointsController {
        @GetMapping({
            "/actuator/health",
            "/actuator/info",
            "/actuator/prometheus",
            "/actuator/metrics",
            "/actuator/metrics/{name}",
            "/api/v1/projects",
            "/api/v1/integrations/github/callback"
        })
        String ok(@PathVariable(required = false) String name) {
            return "ok";
        }
    }
}
