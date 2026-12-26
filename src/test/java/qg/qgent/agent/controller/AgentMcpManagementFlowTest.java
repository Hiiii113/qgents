package qg.qgent.agent.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.method.annotation.AuthenticationPrincipalArgumentResolver;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import qg.qgent.agent.mapper.AgentMapper;
import qg.qgent.agent.service.AgentApplicationService;
import qg.qgent.agent.service.AgentService;
import qg.qgent.chat.mapper.MessageMapper;
import qg.qgent.common.web.GlobalExceptionHandler;
import qg.qgent.common.web.RequestIdFilter;
import qg.qgent.mcp.controller.ProjectMcpController;
import qg.qgent.mcp.mapper.McpMapper;
import qg.qgent.mcp.service.*;
import qg.qgent.project.mapper.ProjectMapper;
import qg.qgent.project.mapper.ProjectMemberMapper;
import qg.qgent.project.service.ProjectAccessService;
import qg.qgent.support.IsolatedMysql;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.mockito.Mockito.mock;
import static org.hamcrest.Matchers.is;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class AgentMcpManagementFlowTest {
    private static final String AGENTS = "/api/v1/projects/1/agents";
    private static final String MCP = "/api/v1/projects/1/mcp";
    private final ObjectMapper json = new ObjectMapper();
    private IsolatedMysql db;
    private MockMvc mvc;
    private String serverId;

    @BeforeEach
    void setUp() throws Exception {
        db = new IsolatedMysql();
        try (var connection = db.openConnection(); var statement = connection.createStatement()) {
            statement.execute("""
                INSERT INTO users(id,email,display_name,password_hash) VALUES
                    (1,'admin@example.test','Admin','unused'),(2,'member@example.test','Member','unused');
                INSERT INTO projects(id,created_by,name) VALUES (1,1,'Project'),(2,1,'Other');
                INSERT INTO project_members(project_id,user_id,role) VALUES
                    (1,1,'PROJECT_ADMIN'),(1,2,'PROJECT_MEMBER'),(2,1,'PROJECT_ADMIN');
                INSERT INTO agents(id,project_id,name,default_agent,status) VALUES
                    (1,1,'Z default',1,'ACTIVE'),(2,1,'B active',0,'ACTIVE'),
                    (3,1,'A disabled',0,'DISABLED'),(4,1,'Pending',0,'PENDING'),
                    (5,1,'Rejected',0,'REJECTED'),(6,2,'Other',0,'ACTIVE');
                """);
        }
        var session = db.transactionalSession(AgentMapper.class, ProjectMapper.class,
            ProjectMemberMapper.class, MessageMapper.class, McpMapper.class);
        var projects = session.getMapper(ProjectMapper.class);
        var agents = session.getMapper(AgentMapper.class);
        var access = new ProjectAccessService(projects, session.getMapper(ProjectMemberMapper.class));
        var applications = transactional(new AgentApplicationService(agents, access, projects,
            session.getMapper(MessageMapper.class), 10));
        var connections = transactional(new McpConnections(session.getMapper(McpMapper.class), access,
            new AgentService(agents), mock(McpCredentials.class), new McpCatalogCache(Duration.ofMinutes(3), 256)));
        mvc = MockMvcBuilders.standaloneSetup(new AgentController(applications),
                new ProjectMcpController(connections, mock(McpOAuthFlow.class), mock(McpOperations.class)))
            .setControllerAdvice(new GlobalExceptionHandler())
            .setCustomArgumentResolvers(new AuthenticationPrincipalArgumentResolver())
            .addFilters(new RequestIdFilter())
            .build();
        authenticate(1L);
        var created = mvc.perform(post(MCP).contentType(MediaType.APPLICATION_JSON).content("""
                {"name":"Docs","url":"https://docs.example.test/mcp","authMode":"BEARER"}
                """))
            .andExpect(status().isCreated()).andReturn();
        serverId = json.readTree(created.getResponse().getContentAsString()).at("/data/id").asText();
    }

    @AfterEach
    void tearDown() throws Exception {
        SecurityContextHolder.clearContext();
        if (db != null) db.close();
    }

    @ParameterizedTest
    @CsvSource({"1, omitted", "1, false", "1, true", "2, omitted", "2, false", "2, true"})
    void listsOnlyTheStatesVisibleToTheCaller(long actor, String includeDisabled) throws Exception {
        authenticate(actor);
        var request = get(AGENTS);
        if (!includeDisabled.equals("omitted")) request.param("includeDisabled", includeDisabled);
        boolean all = actor == 1 && includeDisabled.equals("true");
        mvc.perform(request).andExpect(status().isOk())
            .andExpect(jsonPath("$.data[*].id").value(is(all ? List.of("1", "3", "2") : List.of("1", "2"))))
            .andExpect(jsonPath("$.data[*].status").value(is(all
                ? List.of("ACTIVE", "DISABLED", "ACTIVE") : List.of("ACTIVE", "ACTIVE"))));
    }

    @Test
    void retainsAndRemovesDisabledAssignmentsAndEnablesTheAgentAgain() throws Exception {
        mvc.perform(assign(2L)).andExpect(status().isNoContent());
        mvc.perform(post(AGENTS + "/2/disable")).andExpect(status().isOk())
            .andExpect(jsonPath("$.data.status").value("DISABLED"));
        assigned("2");
        mvc.perform(get(AGENTS).param("includeDisabled", "true")).andExpect(status().isOk())
            .andExpect(jsonPath("$.data[*].id").value(is(List.of("1", "3", "2"))))
            .andExpect(jsonPath("$.data[*].status").value(is(List.of("ACTIVE", "DISABLED", "DISABLED"))));
        mvc.perform(assign(2L, 1L, 2L, 1L)).andExpect(status().isNoContent());
        assigned("1", "2");
        mvc.perform(assign(1L)).andExpect(status().isNoContent());
        assigned("1");
        mvc.perform(assign(1L, 2L)).andExpect(status().isUnprocessableEntity());
        assigned("1");
        mvc.perform(post(AGENTS + "/2/enable")).andExpect(status().isOk())
            .andExpect(jsonPath("$.data.status").value("ACTIVE"));
        mvc.perform(assign(1L, 2L)).andExpect(status().isNoContent());
        assigned("1", "2");
        mvc.perform(assign()).andExpect(status().isNoContent());
        assigned();
        mvc.perform(get(AGENTS)).andExpect(status().isOk())
            .andExpect(jsonPath("$.data[*].id").value(is(List.of("1", "2"))));
    }

    @ParameterizedTest
    @ValueSource(longs = {3, 4, 5, 6, 999})
    void rejectsNewUnavailableAgentsWithoutChangingAssignments(long unavailable) throws Exception {
        mvc.perform(assign(2L)).andExpect(status().isNoContent());
        mvc.perform(assign(1L, unavailable)).andExpect(status().isUnprocessableEntity())
            .andExpect(jsonPath("$.error.code").value("AGENT_NOT_ACTIVE"));
        assigned("2");
    }

    @Test
    void enforcesProjectAndAdminBoundariesAndStateTransitions() throws Exception {
        authenticate(2L);
        mvc.perform(post(AGENTS + "/2/disable")).andExpect(status().isForbidden())
            .andExpect(jsonPath("$.error.code").value("PROJECT_ADMIN_REQUIRED"));
        mvc.perform(post(AGENTS + "/3/enable")).andExpect(status().isForbidden())
            .andExpect(jsonPath("$.error.code").value("PROJECT_ADMIN_REQUIRED"));
        mvc.perform(assign(2L)).andExpect(status().isForbidden());
        mvc.perform(get("/api/v1/projects/2/agents").param("includeDisabled", "true"))
            .andExpect(status().isNotFound());
        authenticate(1L);
        mvc.perform(post(AGENTS + "/1/disable")).andExpect(status().isConflict())
            .andExpect(jsonPath("$.error.code").value("DEFAULT_AGENT_REQUIRED"));
        mvc.perform(post(AGENTS + "/2/enable")).andExpect(status().isConflict())
            .andExpect(jsonPath("$.error.code").value("AGENT_STATUS_CONFLICT"));
        mvc.perform(post(AGENTS + "/3/disable")).andExpect(status().isConflict())
            .andExpect(jsonPath("$.error.code").value("AGENT_STATUS_CONFLICT"));
        mvc.perform(post(AGENTS + "/6/disable")).andExpect(status().isNotFound())
            .andExpect(jsonPath("$.error.code").value("AGENT_NOT_FOUND"));
        mvc.perform(get(AGENTS)).andExpect(status().isOk())
            .andExpect(jsonPath("$.data[*].id").value(is(List.of("1", "2"))));
        assigned();
    }

    private MockHttpServletRequestBuilder assign(Long... ids) throws Exception {
        return put(MCP + "/" + serverId + "/agents").contentType(MediaType.APPLICATION_JSON)
            .content(json.writeValueAsString(Map.of("agentIds", List.of(ids))));
    }

    private void assigned(String... ids) throws Exception {
        mvc.perform(get(MCP)).andExpect(status().isOk())
            .andExpect(jsonPath("$.data[0].agentIds").value(is(List.of(ids))));
    }

    private void authenticate(long actor) {
        SecurityContextHolder.getContext().setAuthentication(
            UsernamePasswordAuthenticationToken.authenticated(actor, null, List.of()));
    }

    @SuppressWarnings("unchecked")
    private <T> T transactional(T target) {
        var proxy = new ProxyFactory(target);
        proxy.addAdvice(new TransactionInterceptor(db.transactions().getTransactionManager(),
            new AnnotationTransactionAttributeSource()));
        return (T) proxy.getProxy();
    }
}
