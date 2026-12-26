package qg.qgent.support;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.Filter;
import java.util.Map;
import java.util.function.Supplier;
import org.springframework.context.annotation.AnnotatedBeanDefinitionReader;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.MapPropertySource;
import org.springframework.mock.web.MockServletContext;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.web.context.support.GenericWebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;
import qg.qgent.auth.config.SecurityConfiguration;
import qg.qgent.auth.security.JwtAuthenticationFilter;
import qg.qgent.auth.service.TokenService;
import qg.qgent.common.web.GlobalExceptionHandler;
import qg.qgent.common.web.RequestIdFilter;

/** Real MVC, authentication and annotation-driven transactions for isolated HTTP flows. */
public final class HttpFlowFixture implements AutoCloseable {
    private final GenericWebApplicationContext context = new GenericWebApplicationContext();
    public final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
    public final TokenService tokens = new TokenService("http-flow-test-secret-32-bytes-long", 15, 30, 30);

    public HttpFlowFixture(IsolatedMysql db) {
        context.setServletContext(new MockServletContext());
        context.getEnvironment().getPropertySources().addFirst(
            new MapPropertySource("http-flow", Map.of("app.cors-allowed-origins", "http://localhost")));
        new AnnotatedBeanDefinitionReader(context).register(WebConfig.class);
        bean(ObjectMapper.class, () -> json);
        bean(TokenService.class, () -> tokens);
        bean(JwtAuthenticationFilter.class, () -> new JwtAuthenticationFilter(tokens, json));
        bean(PlatformTransactionManager.class, () -> db.transactions().getTransactionManager());
    }

    public <T> void bean(Class<T> type, Supplier<T> factory) {
        context.registerBean(type, factory);
    }

    public <T> T get(Class<T> type) {
        return context.getBean(type);
    }

    public void publishEvent(Object event) {
        context.publishEvent(event);
    }

    public MockMvc start() {
        context.refresh();
        return MockMvcBuilders.webAppContextSetup(context)
            .addFilters(new RequestIdFilter(), context.getBean("springSecurityFilterChain", Filter.class))
            .build();
    }

    @Override
    public void close() {
        context.close();
    }

    @Configuration
    @EnableWebMvc
    @EnableWebSecurity
    @EnableTransactionManagement(proxyTargetClass = true)
    @Import({SecurityConfiguration.class, GlobalExceptionHandler.class})
    static class WebConfig {}
}
