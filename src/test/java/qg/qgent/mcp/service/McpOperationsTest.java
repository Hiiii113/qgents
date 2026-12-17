package qg.qgent.mcp.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.benmanes.caffeine.cache.Ticker;
import io.modelcontextprotocol.spec.McpSchema;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import qg.qgent.agent.service.AgentService;
import qg.qgent.common.web.ApiException;
import qg.qgent.mcp.entity.McpCredential;
import qg.qgent.mcp.entity.McpServer;
import qg.qgent.mcp.entity.McpServer.AuthMode;
import qg.qgent.mcp.mapper.McpMapper;
import qg.qgent.mcp.service.McpOperations.Catalog;
import qg.qgent.mcp.service.McpOperations.RunActor;
import qg.qgent.mcp.tool.McpToolCallbacks;
import qg.qgent.project.service.ProjectAccessService;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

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
    private final McpCatalogCache catalogCache =
        new McpCatalogCache(Duration.ofMinutes(3), 256, Ticker.systemTicker());
    private final McpConnections connections =
        new McpConnections(mapper, access, agents, credentials, catalogCache);
    private final McpOperations operations =
        new McpOperations(connections, credentials, remote, catalogCache);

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
        when(remote.call(ENDPOINT, "shared-token", "docs.search", Map.of()))
            .thenReturn(
                McpSchema.CallToolResult.builder()
                    .content(List.of(new McpSchema.TextContent("found")))
                    .isError(false)
                    .build());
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
    void repeatedDiscoveryUsesCatalogCacheButStillEnforcesAuthorization() {
        setServer(true);
        setCredential(3L, "shared-token");
        RunActor alice = new RunActor(PROJECT, AGENT, ALICE);

        assertThat(operations.discover(alice, SERVICE).tools()).hasSize(1);
        assertThat(operations.discover(alice, SERVICE).tools()).hasSize(1);
        verify(remote, times(1)).list(ENDPOINT, "shared-token");

        when(mapper.assignedCredential(SERVICE, AGENT)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> operations.discover(alice, SERVICE))
            .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("MCP_NOT_ASSIGNED"));
        verify(remote, times(1)).list(ENDPOINT, "shared-token");
    }

    @Test
    void cachedCatalogStillRejectsExpiredCredentialWithoutRefreshToken() {
        setServer(true);
        setCredential(3L, "shared-token");
        McpCredential valid =
            new McpCredential(
                3L,
                cipher.encrypt("shared-token", 3L),
                null,
                Instant.now().plusSeconds(600),
                false,
                1);
        McpCredential expired =
            new McpCredential(
                3L,
                valid.accessToken(),
                null,
                Instant.now().minusSeconds(1),
                false,
                1);
        when(mapper.assignedCredential(SERVICE, AGENT))
            .thenReturn(Optional.of(valid), Optional.of(expired));
        when(mapper.lockCredential(3L)).thenReturn(Optional.of(expired));
        RunActor alice = new RunActor(PROJECT, AGENT, ALICE);

        assertThat(operations.discover(alice, SERVICE).tools()).hasSize(1);
        assertThatThrownBy(() -> operations.discover(alice, SERVICE))
            .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("MCP_REAUTH_REQUIRED"));
        verify(remote, times(1)).list(ENDPOINT, "shared-token");
    }

    @Test
    void failedDiscoveryIsNotCached() {
        setServer(true);
        setCredential(3L, "shared-token");
        when(remote.list(ENDPOINT, "shared-token"))
            .thenThrow(new ApiException(HttpStatus.BAD_GATEWAY, "MCP_REMOTE_ERROR", "MCP 服务请求失败"))
            .thenReturn(List.of(tool("docs.read")));
        RunActor alice = new RunActor(PROJECT, AGENT, ALICE);

        assertThatThrownBy(() -> operations.discover(alice, SERVICE))
            .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("MCP_REMOTE_ERROR"));
        assertThat(operations.discover(alice, SERVICE).tools()).hasSize(1);
        verify(remote, times(2)).list(ENDPOINT, "shared-token");
    }

    @Test
    void catalogExpiresAfterConfiguredTtl() {
        MutableTicker ticker = new MutableTicker();
        McpCatalogCache cache = new McpCatalogCache(Duration.ofMinutes(3), 16, ticker);
        McpOperations isolated = new McpOperations(connections, credentials, remote, cache);
        setServer(true);
        setCredential(3L, "shared-token");
        RunActor alice = new RunActor(PROJECT, AGENT, ALICE);

        assertThat(isolated.discover(alice, SERVICE).tools()).hasSize(1);
        ticker.advance(Duration.ofMinutes(2).plusSeconds(59));
        assertThat(isolated.discover(alice, SERVICE).tools()).hasSize(1);
        verify(remote, times(1)).list(ENDPOINT, "shared-token");

        ticker.advance(Duration.ofSeconds(1));
        assertThat(isolated.discover(alice, SERVICE).tools()).hasSize(1);
        verify(remote, times(2)).list(ENDPOINT, "shared-token");
    }

    @Test
    void refreshRequiresAdminBypassesCacheAndBackfillsLatestCatalog() {
        setServer(true);
        setCredential(3L, "shared-token");
        doThrow(new ApiException(HttpStatus.FORBIDDEN, "PROJECT_ADMIN_REQUIRED", "需要项目 Admin 权限"))
            .when(access).requireProjectAdmin(PROJECT, BOB);
        RunActor alice = new RunActor(PROJECT, AGENT, ALICE);
        assertThat(operations.discover(alice, SERVICE).tools())
            .extracting(McpSchema.Tool::name)
            .containsExactly("docs.read");

        assertThatThrownBy(() -> operations.refresh(PROJECT, BOB, SERVICE))
            .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("PROJECT_ADMIN_REQUIRED"));
        verify(remote, times(1)).list(ENDPOINT, "shared-token");

        when(remote.list(ENDPOINT, "shared-token")).thenReturn(List.of(tool("docs.write")));
        assertThat(operations.refresh(PROJECT, ALICE, SERVICE)).containsExactly("docs.write");
        assertThat(operations.discover(alice, SERVICE).tools())
            .extracting(McpSchema.Tool::name)
            .containsExactly("docs.write");
        verify(remote, times(2)).list(ENDPOINT, "shared-token");
    }

    @Test
    void connectionConfigurationAndCredentialMutationsInvalidateCachedCatalog() {
        setServer(true);
        setCredential(3L, "shared-token");
        RunActor alice = new RunActor(PROJECT, AGENT, ALICE);
        McpCredential credential = mapper.assignedCredential(SERVICE, AGENT).orElseThrow();
        when(mapper.credential(SERVICE, true)).thenReturn(Optional.of(credential));
        when(mapper.ensureCredential(SERVICE)).thenReturn(credential);
        assertThat(operations.discover(alice, SERVICE).tools()).hasSize(1);

        connections.update(PROJECT, ALICE, SERVICE, "Renamed", true);
        assertThat(operations.discover(alice, SERVICE).tools()).hasSize(1);

        connections.saveBearer(PROJECT, ALICE, SERVICE, "replacement-token");
        assertThat(operations.discover(alice, SERVICE).tools()).hasSize(1);

        connections.completeOAuth(
            PROJECT, ALICE, SERVICE, credential.revision(),
            new McpOAuthClient.Tokens("oauth-token", null, null));
        assertThat(operations.discover(alice, SERVICE).tools()).hasSize(1);

        connections.disconnect(PROJECT, ALICE, SERVICE);
        assertThat(operations.discover(alice, SERVICE).tools()).hasSize(1);

        connections.delete(PROJECT, ALICE, SERVICE);
        assertThat(operations.discover(alice, SERVICE).tools()).hasSize(1);

        verify(remote, times(6)).list(ENDPOINT, "shared-token");
    }

    @Test
    void invalidationDuringDiscoveryPreventsOldCatalogFromBackfilling() throws Exception {
        setServer(true);
        setCredential(3L, "shared-token");
        RunActor alice = new RunActor(PROJECT, AGENT, ALICE);
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger listCalls = new AtomicInteger();
        when(remote.list(ENDPOINT, "shared-token"))
            .thenAnswer(
                ignored -> {
                    if (listCalls.incrementAndGet() == 1) {
                        started.countDown();
                        assertThat(release.await(3, TimeUnit.SECONDS)).isTrue();
                        return List.of(tool("docs.old"));
                    }
                    return List.of(tool("docs.new"));
                });

        try (ExecutorService executor = Executors.newSingleThreadExecutor()) {
            Future<Catalog> inFlight = executor.submit(() -> operations.discover(alice, SERVICE));
            assertThat(started.await(3, TimeUnit.SECONDS)).isTrue();
            long epochBefore = operations.catalogEpoch();

            connections.update(PROJECT, ALICE, SERVICE, "Renamed", true);
            release.countDown();

            assertThat(inFlight.get(5, TimeUnit.SECONDS).tools())
                .extracting(McpSchema.Tool::name)
                .containsExactly("docs.old");
            assertThat(operations.catalogEpoch()).isGreaterThan(epochBefore);
            assertThat(operations.discover(alice, SERVICE).tools())
                .extracting(McpSchema.Tool::name)
                .containsExactly("docs.new");
        }
        verify(remote, times(2)).list(ENDPOINT, "shared-token");
    }

    @Test
    void missingToolJsonRpcErrorInvalidatesCatalogForNextDiscovery() {
        setServer(true);
        setCredential(3L, "shared-token");
        RunActor alice = new RunActor(PROJECT, AGENT, ALICE);
        var version = operations.discover(alice, SERVICE).version();
        when(remote.call(ENDPOINT, "shared-token", "docs.gone", Map.of()))
            .thenThrow(new McpRemote.ToolNotFoundException());

        assertThatThrownBy(() -> operations.call(alice, SERVICE, version, "docs.gone", Map.of()))
            .isInstanceOfSatisfying(
                ApiException.class,
                error -> {
                    assertThat(error.code()).isEqualTo("MCP_REMOTE_ERROR");
                    assertThat(error.getMessage()).isEqualTo("MCP 服务请求失败");
                });

        operations.discover(alice, SERVICE);
        verify(remote, times(2)).list(ENDPOINT, "shared-token");
    }

    @Test
    void explicitMissingToolResultInvalidatesCatalogAndPreservesRawContent() {
        setServer(true);
        setCredential(3L, "shared-token");
        RunActor alice = new RunActor(PROJECT, AGENT, ALICE);
        var version = operations.discover(alice, SERVICE).version();
        when(remote.call(ENDPOINT, "shared-token", "docs.gone", Map.of()))
            .thenReturn(
                McpSchema.CallToolResult.builder()
                    .content(List.of(new McpSchema.TextContent("Tool 'docs.gone' was not found")))
                    .isError(true)
                    .build());

        var result = operations.call(alice, SERVICE, version, "docs.gone", Map.of());

        assertThat(result.isError()).isTrue();
        assertThat(((McpSchema.TextContent) result.content().getFirst()).text())
            .isEqualTo("Tool 'docs.gone' was not found");
        operations.discover(alice, SERVICE);
        verify(remote, times(2)).list(ENDPOINT, "shared-token");
    }

    @Test
    void ordinaryToolResultErrorDoesNotInvalidateCatalog() {
        setServer(true);
        setCredential(3L, "shared-token");
        RunActor alice = new RunActor(PROJECT, AGENT, ALICE);
        var version = operations.discover(alice, SERVICE).version();
        when(remote.call(ENDPOINT, "shared-token", "docs.read", Map.of()))
            .thenReturn(
                McpSchema.CallToolResult.builder()
                    .content(
                        List.of(
                            new McpSchema.TextContent(
                                "Tool docs.read failed: document not found")))
                    .isError(true)
                    .build());

        operations.call(alice, SERVICE, version, "docs.read", Map.of());
        operations.discover(alice, SERVICE);

        verify(remote, times(1)).list(ENDPOINT, "shared-token");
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
        var credential = credential(id, token);
        when(mapper.assignedCredential(SERVICE, AGENT)).thenReturn(Optional.of(credential));
        when(mapper.credential(SERVICE, false)).thenReturn(Optional.of(credential));
        when(remote.list(ENDPOINT, token)).thenReturn(List.of(McpSchema.Tool.builder("docs.read", Map.of("type", "object")).build()));
    }

    private McpCredential credential(long id, String token) {
        return new McpCredential(id, cipher.encrypt(token, id), null, null, false, 1);
    }

    private McpSchema.Tool tool(String name) {
        return McpSchema.Tool.builder(name, Map.of("type", "object")).build();
    }

    private static final class MutableTicker implements Ticker {
        private final AtomicLong nanos = new AtomicLong();

        @Override
        public long read() {
            return nanos.get();
        }

        void advance(Duration duration) {
            nanos.addAndGet(duration.toNanos());
        }
    }
}
