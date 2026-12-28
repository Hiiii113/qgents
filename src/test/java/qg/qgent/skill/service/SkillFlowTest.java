package qg.qgent.skill.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.ibatis.executor.statement.StatementHandler;
import org.apache.ibatis.plugin.Interceptor;
import org.apache.ibatis.plugin.Intercepts;
import org.apache.ibatis.plugin.Invocation;
import org.apache.ibatis.plugin.Signature;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.method.annotation.AuthenticationPrincipalArgumentResolver;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import qg.qgent.common.web.GlobalExceptionHandler;
import qg.qgent.common.web.RequestIdFilter;
import qg.qgent.project.mapper.ProjectMapper;
import qg.qgent.project.mapper.ProjectMemberMapper;
import qg.qgent.project.service.ProjectAccessService;
import qg.qgent.realtime.service.EventService;
import qg.qgent.skill.controller.SkillController;
import qg.qgent.skill.mapper.SkillMapper;
import qg.qgent.support.IsolatedMysql;
import qg.qgent.user.mapper.UserMapper;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.is;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class SkillFlowTest {
    private static final String ROOT = "/api/v1/projects/1/skills";
    private static final String ORIGINAL = "---\nname: example\ndescription: 测试用途\n---\n正文\n";
    private static final String REVISED = "---\nname: revised\ndescription: 修订用途\n---\n新正文\n";
    private final ObjectMapper json = new ObjectMapper();
    private final EventService events = mock(EventService.class);
    private final UserQueries userQueries = new UserQueries();
    private IsolatedMysql db;
    private MockMvc mvc;

    @BeforeEach
    void setUp() throws Exception {
        db = new IsolatedMysql();
        try (var connection = db.openConnection(); var statement = connection.createStatement()) {
            statement.execute("""
                INSERT INTO users(id,email,display_name,password_hash,avatar_url) VALUES
                    (1,'admin@example.test','Admin','unused','admin.png'),
                    (2,'member@example.test','Member','unused','member.png'),
                    (3,'other@example.test','Other','unused',NULL);
                INSERT INTO projects(id,created_by,name) VALUES (1,1,'Project'),(2,1,'Other');
                INSERT INTO project_members(project_id,user_id,role) VALUES
                    (1,1,'PROJECT_ADMIN'),(1,2,'PROJECT_MEMBER'),(1,3,'PROJECT_MEMBER');
                """);
        }
        var session = db.transactionalSession(SkillMapper.class, UserMapper.class,
            ProjectMapper.class, ProjectMemberMapper.class);
        session.getSqlSessionFactory().getConfiguration().addInterceptor(userQueries);
        var access = new ProjectAccessService(session.getMapper(ProjectMapper.class),
            session.getMapper(ProjectMemberMapper.class));
        var service = new SkillService(session.getMapper(SkillMapper.class), access,
            new SkillViews(session.getMapper(UserMapper.class)), events);
        var proxy = new ProxyFactory(service);
        proxy.addAdvice(new TransactionInterceptor(db.transactions().getTransactionManager(),
            new AnnotationTransactionAttributeSource()));
        mvc = MockMvcBuilders.standaloneSetup(new SkillController((SkillService) proxy.getProxy(), json))
            .setCustomArgumentResolvers(new AuthenticationPrincipalArgumentResolver())
            .setControllerAdvice(new GlobalExceptionHandler()).addFilters(new RequestIdFilter()).build();
        authenticate(2L);
    }

    @AfterEach
    void tearDown() throws Exception {
        SecurityContextHolder.clearContext();
        if (db != null) db.close();
    }

    @Test
    void previewPersistsNothingAndCreationPreservesDocumentAndTags() throws Exception {
        mvc.perform(multipart(ROOT + "/preview").file(file()))
            .andExpect(status().isOk()).andExpect(jsonPath("$.data.name").value("example"))
            .andExpect(jsonPath("$.data.description").value("测试用途"))
            .andExpect(jsonPath("$.data.content").value(ORIGINAL));
        mvc.perform(get(ROOT)).andExpect(status().isOk()).andExpect(jsonPath("$.data").isEmpty());
        try (var connection = db.openConnection(); var statement = connection.createStatement();
             var rows = statement.executeQuery("SELECT COUNT(*) FROM skills")) {
            rows.next();
            assertThat(rows.getInt(1)).isZero();
        }
        String id = create("PRIVATE", "ACTIVE");
        mvc.perform(get(ROOT + "/" + id)).andExpect(status().isOk())
            .andExpect(jsonPath("$.data.content").value(ORIGINAL))
            .andExpect(jsonPath("$.data.description").value("测试用途"))
            .andExpect(jsonPath("$.data.tags").value(is(List.of("java"))))
            .andExpect(jsonPath("$.data.creator.id").value("2"))
            .andExpect(jsonPath("$.data.creator.displayName").value("Member"))
            .andExpect(jsonPath("$.data.creator.avatarUrl").value("member.png"));
        verify(events).publish(eq(1L), isNull(), eq("skill.created"), eq(id), any());
        action(id, "disable").andExpect(jsonPath("$.data.status").value("DISABLED"));
        authenticate(3L);
        mvc.perform(get(ROOT + "/" + id)).andExpect(status().isNotFound());
    }

    @ParameterizedTest
    @ValueSource(strings = {"ACTIVE", "DISABLED"})
    void ownerAndAdminCanEditWithoutChangingStatus(String state) throws Exception {
        String id = create("PROJECT_SHARED", "ACTIVE");
        if (state.equals("DISABLED")) action(id, "disable");
        edit(id, Map.of("tags", List.of("edited"))).andExpect(jsonPath("$.data.name").value("example"))
            .andExpect(jsonPath("$.data.description").value("测试用途"))
            .andExpect(jsonPath("$.data.content").value(ORIGINAL))
            .andExpect(jsonPath("$.data.tags").value(is(List.of("edited"))));
        authenticate(1L);
        clearInvocations(events);
        edit(id, Map.of("content", REVISED)).andExpect(jsonPath("$.data.status").value(state));
        mvc.perform(get(ROOT + "/" + id)).andExpect(status().isOk())
            .andExpect(jsonPath("$.data.name").value("revised"))
            .andExpect(jsonPath("$.data.description").value("修订用途"))
            .andExpect(jsonPath("$.data.content").value(REVISED))
            .andExpect(jsonPath("$.data.tags").value(is(List.of("edited"))));
        verify(events).publish(eq(1L), isNull(), eq("skill.updated"), eq(id), any());
    }

    @Test
    void sharedSkillVisibilityFollowsStatusAndRepeatedTransitionsConflict() throws Exception {
        String id = create("PROJECT_SHARED", "ACTIVE");
        verify(events).publish(eq(1L), isNull(), eq("skill.created"), eq(id), any());
        authenticate(3L);
        mvc.perform(get(ROOT + "/" + id)).andExpect(status().isOk());
        mvc.perform(post(ROOT + "/" + id + "/disable")).andExpect(status().isForbidden());

        authenticate(2L);
        mvc.perform(post(ROOT + "/" + id + "/enable")).andExpect(status().isConflict())
            .andExpect(jsonPath("$.error.code").value("SKILL_STATE_CONFLICT"));
        action(id, "disable").andExpect(jsonPath("$.data.status").value("DISABLED"));
        verify(events).publish(eq(1L), isNull(), eq("skill.disabled"), eq(id), any());
        mvc.perform(post(ROOT + "/" + id + "/disable")).andExpect(status().isConflict())
            .andExpect(jsonPath("$.error.code").value("SKILL_STATE_CONFLICT"));
        mvc.perform(get(ROOT + "/" + id)).andExpect(status().isOk());

        authenticate(3L);
        mvc.perform(get(ROOT)).andExpect(status().isOk()).andExpect(jsonPath("$.data").isEmpty());
        mvc.perform(get(ROOT + "/" + id)).andExpect(status().isNotFound());

        authenticate(1L);
        mvc.perform(get(ROOT + "/" + id)).andExpect(status().isOk());
        action(id, "enable").andExpect(jsonPath("$.data.status").value("ACTIVE"))
            .andExpect(jsonPath("$.data.visibility").value("PROJECT_SHARED"));
        verify(events).publish(eq(1L), isNull(), eq("skill.enabled"), eq(id), any());
        authenticate(3L);
        mvc.perform(get(ROOT + "/" + id)).andExpect(status().isOk());
    }

    @Test
    void listsRepeatedCreatorsInOrderWithNormalizedFilters() throws Exception {
        String first = create("PROJECT_SHARED", "ACTIVE");
        String second = create("PROJECT_SHARED", "ACTIVE");
        String third = create("PROJECT_SHARED", "ACTIVE");
        action(first, "disable");
        action(third, "disable");
        authenticate(1L);
        String admin = create("PROJECT_SHARED", "ACTIVE");
        userQueries.count = 0;
        mvc.perform(get(ROOT)).andExpect(status().isOk())
            .andExpect(jsonPath("$.data[*].id").value(is(List.of(admin, third, first, second))))
            .andExpect(jsonPath("$.data[*].creator.id").value(is(List.of("1", "2", "2", "2"))));
        assertThat(userQueries.count).isEqualTo(1);
        mvc.perform(get(ROOT).param("status", " DISABLED ").param("tag", " java "))
            .andExpect(status().isOk()).andExpect(jsonPath("$.data[*].id").value(is(List.of(third, first))));
        authenticate(3L);
        mvc.perform(get(ROOT)).andExpect(status().isOk())
            .andExpect(jsonPath("$.data[*].id").value(is(List.of(admin, second))));
    }

    @Test
    void previewAndCreateRequireProjectMembership() throws Exception {
        mvc.perform(multipart("/api/v1/projects/2/skills/preview").file(file())).andExpect(status().isNotFound());
        mvc.perform(multipart("/api/v1/projects/2/skills").file(file())).andExpect(status().isNotFound());
        mvc.perform(get(ROOT)).andExpect(status().isOk()).andExpect(jsonPath("$.data").isEmpty());
    }

    private String create(String visibility, String expectedState) throws Exception {
        var result = mvc.perform(multipart(ROOT).file(file()).param("visibility", visibility).param("tags", "[\"java\"]"))
            .andExpect(status().isCreated()).andExpect(jsonPath("$.data.status").value(expectedState)).andReturn();
        JsonNode data = json.readTree(result.getResponse().getContentAsString()).path("data");
        return data.path("id").asText();
    }

    private ResultActions edit(String id, Map<String, Object> body) throws Exception {
        return mvc.perform(patch(ROOT + "/" + id).contentType(MediaType.APPLICATION_JSON)
            .content(json.writeValueAsString(body))).andExpect(status().isOk());
    }

    private ResultActions action(String id, String action) throws Exception {
        return mvc.perform(post(ROOT + "/" + id + "/" + action)).andExpect(status().isOk());
    }

    private MockMultipartFile file() {
        return new MockMultipartFile("file", "SKILL.md", "text/markdown", ORIGINAL.getBytes(StandardCharsets.UTF_8));
    }

    private void authenticate(long actor) {
        SecurityContextHolder.getContext().setAuthentication(
            UsernamePasswordAuthenticationToken.authenticated(actor, null, List.of()));
    }

    @Intercepts(@Signature(type = StatementHandler.class, method = "prepare", args = {Connection.class, Integer.class}))
    private static class UserQueries implements Interceptor {
        private int count;

        @Override
        public Object intercept(Invocation invocation) throws Throwable {
            var statement = (StatementHandler) invocation.getTarget();
            if (statement.getBoundSql().getSql().toLowerCase(Locale.ROOT).contains(" from users ")) count++;
            return invocation.proceed();
        }
    }
}
