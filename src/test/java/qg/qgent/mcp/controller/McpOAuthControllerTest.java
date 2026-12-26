package qg.qgent.mcp.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import qg.qgent.mcp.service.McpOAuthFlow;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class McpOAuthControllerTest {
    @Test
    @SuppressWarnings("unchecked")
    void callbackRedirectsToProjectMcpWithEncodedCodeInFragment() throws Exception {
        String state = "s".repeat(43);
        String storedAttempt = """
            {"projectId":42,"serverId":11,"actor":5,"revision":1,"verifier":"verifier",
             "redirectUri":"https://api.example.test/api/v1/integrations/mcp/callback"}
            """;
        var redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        when(values.get("mcp:oauth:" + state)).thenReturn(storedAttempt);
        var flow = new McpOAuthFlow(null, null, null, null, redis, new ObjectMapper(),
            "https://api.example.test", "https://web.example.test");
        var mvc = MockMvcBuilders.standaloneSetup(new McpOAuthController(flow)).build();

        mvc.perform(get("/api/v1/integrations/mcp/callback")
                .param("state", state).param("code", "a+b/c"))
            .andExpect(status().isSeeOther())
            .andExpect(header().string("Location",
                "https://web.example.test/projects/42/mcp#mcpState=" + state + "&mcpCode=a%2Bb%2Fc"));
    }
}
