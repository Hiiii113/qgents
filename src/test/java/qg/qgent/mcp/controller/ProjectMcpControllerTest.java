package qg.qgent.mcp.controller;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.method.annotation.AuthenticationPrincipalArgumentResolver;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import qg.qgent.mcp.service.McpConnections;
import qg.qgent.mcp.service.McpOAuthFlow;
import qg.qgent.mcp.service.McpOperations;
import qg.qgent.support.TestIds;

import java.util.List;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class ProjectMcpControllerTest {
    private final Long actor = TestIds.next();
    private final Long project = TestIds.next();
    private final McpOperations operations = mock(McpOperations.class);
    private final MockMvc mvc =
        MockMvcBuilders.standaloneSetup(
                new ProjectMcpController(
                    mock(McpConnections.class), mock(McpOAuthFlow.class), operations))
            .setCustomArgumentResolvers(new AuthenticationPrincipalArgumentResolver())
            .build();

    @BeforeEach
    void authenticate() {
        SecurityContextHolder.getContext()
            .setAuthentication(
                UsernamePasswordAuthenticationToken.authenticated(actor, null, List.of()));
    }

    @AfterEach
    void clearAuthentication() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void testAndRefreshForceRemoteDiscoveryAndReturnToolNames() throws Exception {
        when(operations.refresh(project, actor, 56L)).thenReturn(List.of("docs.read"));
        when(operations.test(project, actor, 56L)).thenReturn(List.of("docs.read"));

        mvc.perform(post("/api/v1/projects/{projectId}/mcp/{id}/refresh", project, 56L))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.tools[0]").value("docs.read"));
        mvc.perform(post("/api/v1/projects/{projectId}/mcp/{id}/test", project, 56L))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.tools[0]").value("docs.read"));

        verify(operations).refresh(project, actor, 56L);
        verify(operations).test(project, actor, 56L);
    }
}
