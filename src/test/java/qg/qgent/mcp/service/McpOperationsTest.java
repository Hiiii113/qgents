package qg.qgent.mcp.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.modelcontextprotocol.spec.McpSchema;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import qg.qgent.agent.service.AgentService;
import qg.qgent.common.web.ApiException;
import qg.qgent.mcp.entity.McpCredential;
import qg.qgent.mcp.entity.McpServer;
import qg.qgent.mcp.entity.McpServer.AuthMode;
import qg.qgent.mcp.mapper.McpMapper;
import qg.qgent.mcp.service.McpOperations.RunActor;
import qg.qgent.mcp.tool.McpToolCallbacks;
import qg.qgent.project.service.ProjectAccessService;

import java.net.URI;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class McpOperationsTest {
    private static final Long PROJECT = 12L;
    private static final Long AGENT = 34L;
    private static final Long SERVICE = 56L;
    private static final Long ALICE = 100L;
    private static final Long BOB = 101L;
    private static final URI ENDPOINT = URI.create("https://docs.example.com/mcp");
    private final McpMapper mapper = mock(McpMapper.class);
    private final ProjectAccessService access = mock(ProjectAccessService.class);
    private final AgentService agents = mock(AgentService.class);
    private final McpRemote remote = mock(McpRemote.class);
    private final McpTokenCipher cipher = new McpTokenCipher(Base64.getEncoder().encodeToString(new byte[32]));
    private final McpCredentials credentials = new McpCredentials(mapper, cipher, mock(McpOAuthClient.class), new ObjectMapper());
    private final McpConnections connections = new McpConnections(mapper, access, agents, credentials);
    private final McpOperations operations = new McpOperations(connections, credentials, remote);

    @Test
    void revocationAfterDiscoveryPreventsRemoteCall() {
        setServer(true);
        setCredential(1L, "alice-token");
        RunActor alice = new RunActor(PROJECT, AGENT, ALICE);
        var version = operations.discover(alice, SERVICE).version();
        when(mapper.assignedCredential(SERVICE, AGENT)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> operations.call(alice, SERVICE, version, "docs.read", Map.of()))
            .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("MCP_NOT_ASSIGNED"));
        verify(remote).list(ENDPOINT, "alice-token");
        verifyNoMoreInteractions(remote);
    }

    @Test
    void disabledAgentCannotUseAnAssignedMcpConnection() {
        when(agents.requireActiveProjectAgent(PROJECT, AGENT))
                .thenThrow(
                        new ApiException(
                                HttpStatus.UNPROCESSABLE_ENTITY,
                                "AGENT_NOT_ACTIVE",
                                "Agent 未启用或不属于本项目"));

        assertThatThrownBy(() -> operations.discover(new RunActor(PROJECT, AGENT, ALICE), SERVICE))
                .isInstanceOfSatisfying(
                        ApiException.class,
                        e -> assertThat(e.code()).isEqualTo("AGENT_NOT_ACTIVE"));
        verifyNoInteractions(remote);
    }

    @Test
    void sharedTokenIsUsableThroughAssignedAgentButEditableOnlyByAdmin() {
        setServer(true);
        setCredential(3L, "shared-token");
        doThrow(new ApiException(HttpStatus.FORBIDDEN, "PROJECT_ADMIN_REQUIRED", "需要项目 Admin 权限"))
            .when(access).requireProjectAdmin(PROJECT, BOB);
        RunActor bob = new RunActor(PROJECT, AGENT, BOB);
        var version = operations.discover(bob, SERVICE).version();
        operations.call(bob, SERVICE, version, "docs.search", Map.of());
        assertThatThrownBy(() -> connections.saveBearer(PROJECT, BOB, SERVICE, "replaced"))
            .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.status())
                .isEqualTo(HttpStatus.FORBIDDEN));
        verify(remote).call(ENDPOINT, "shared-token", "docs.search", Map.of());
    }

    @Test
    void assignedSharedConnectionIsAvailableToBothMembersAndUnassignedAgentIsDenied() {
        setServer(true);
        setCredential(3L, "shared-token");
        var alice = new RunActor(PROJECT, AGENT, ALICE);
        var bob = new RunActor(PROJECT, AGENT, BOB);
        assertThat(operations.discover(alice, SERVICE).tools()).hasSize(1);
        assertThat(operations.discover(bob, SERVICE).tools()).hasSize(1);
        assertThatThrownBy(() -> operations.discover(new RunActor(PROJECT, 99L, BOB), SERVICE))
            .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("MCP_NOT_ASSIGNED"));
    }

    @Test
    void callbacksShareAssignedConnectionAcrossMembersAndPassThroughContent() {
        var server = new McpServer(SERVICE, PROJECT, "Docs", ENDPOINT.toString(), AuthMode.BEARER, true, null);
        when(mapper.server(PROJECT, SERVICE, false)).thenReturn(Optional.of(server));
        when(mapper.assignedServers(PROJECT, AGENT)).thenReturn(List.of(server));
        when(mapper.assignedServers(PROJECT, 99L)).thenReturn(List.of());
        setCredential(3L, "shared-token");
        when(remote.call(ENDPOINT, "shared-token", "docs.read", Map.of("id", "42")))
            .thenReturn(McpSchema.CallToolResult.builder()
                .content(List.of(new McpSchema.TextContent("Doc #42 raw body")))
                .isError(false)
                .build());

        var callbacks = new McpToolCallbacks(operations, new ObjectMapper());
        var aliceTools = callbacks.forRun(PROJECT, AGENT, ALICE);
        var bobTools = callbacks.forRun(PROJECT, AGENT, BOB);
        var unassignedTools = callbacks.forRun(PROJECT, 99L, BOB);

        assertThat(aliceTools).hasSize(1);
        assertThat(bobTools).hasSize(1);
        assertThat(unassignedTools).isEmpty();
        var aliceOut = aliceTools.getFirst().execute("{\"id\":\"42\"}");
        var bobOut = bobTools.getFirst().execute("{\"id\":\"42\"}");
        assertThat(aliceOut.isOk()).isTrue();
        assertThat(aliceOut.text()).isEqualTo("Doc #42 raw body");
        assertThat(bobOut.isOk()).isTrue();
        assertThat(bobOut.text()).isEqualTo("Doc #42 raw body");
    }

    private void setServer(boolean enabled) {
        var server = new McpServer(SERVICE, PROJECT, "Docs", ENDPOINT.toString(), AuthMode.BEARER, enabled, null);
        when(mapper.server(PROJECT, SERVICE, false)).thenReturn(Optional.of(server));
        when(mapper.server(PROJECT, SERVICE, true)).thenReturn(Optional.of(server));
    }

    private void setCredential(long id, String token) {
        var credential = new McpCredential(id, cipher.encrypt(token, id), null, null, false, 1);
        when(mapper.assignedCredential(SERVICE, AGENT)).thenReturn(Optional.of(credential));
        when(remote.list(ENDPOINT, token)).thenReturn(List.of(McpSchema.Tool.builder("docs.read", Map.of("type", "object")).build()));
    }
}
