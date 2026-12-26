package qg.qgent.mcp.mapper;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import qg.qgent.mcp.entity.McpCredential;
import qg.qgent.mcp.entity.McpServer;
import qg.qgent.mcp.entity.McpServer.AuthMode;
import qg.qgent.support.IsolatedMysql;

class McpMapperTest {

    @Test
    void persistsServersCredentialsWithUtcExpiryNullClearingAndAgentAssignments() throws Exception {
        try (var db = new IsolatedMysql(McpMapper.class)) {
            seedProjectAndAgents(db);
            McpMapper mapper = db.mapper(McpMapper.class);

            long serverId = mapper.create(1L, "Docs", "https://example.com/mcp", AuthMode.OAUTH);
            assertThat(serverId).isPositive();
            mapper.saveOAuthClient(serverId, "{\"clientId\":\"x\"}");

            McpServer server = mapper.server(1L, serverId, false).orElseThrow();
            assertThat(server)
                .isEqualTo(new McpServer(
                    serverId, 1L, "Docs", "https://example.com/mcp",
                    AuthMode.OAUTH, true, "{\"clientId\":\"x\"}"));
            assertThat(mapper.server(2L, serverId, false)).isEmpty();
            assertThat(mapper.list(1L)).containsExactly(server);

            McpCredential ensured = mapper.ensureCredential(serverId);
            Instant expiry = Instant.parse("2030-01-01T00:00:00Z");
            mapper.saveCredential(ensured.id(), "enc-access", "enc-refresh", expiry, true);
            McpCredential saved = mapper.lockCredential(ensured.id()).orElseThrow();
            assertThat(saved.accessToken()).isEqualTo("enc-access");
            assertThat(saved.refreshToken()).isEqualTo("enc-refresh");
            assertThat(saved.expiresAt()).isEqualTo(expiry);
            assertThat(saved.reauthRequired()).isFalse();
            assertThat(saved.revision()).isEqualTo(ensured.revision() + 1);

            // 绑定到 Agent 10 后只对该 Agent 可见。
            mapper.replaceAgents(ensured.id(), List.of(10L));
            assertThat(mapper.agentIds(ensured.id())).containsExactly(10L);
            assertThat(mapper.assignedServers(1L, 10L)).containsExactly(server);
            assertThat(mapper.assignedServers(1L, 11L)).isEmpty();
            assertThat(mapper.assignedCredential(serverId, 10L)).contains(saved);
            assertThat(mapper.assignedCredential(serverId, 11L)).isEmpty();

            // 标记需重新授权，再清空凭证为 NULL（验证显式 JDBC 类型绑定）。
            mapper.requireReauthorization(ensured.id());
            assertThat(mapper.lockCredential(ensured.id()).orElseThrow().reauthRequired()).isTrue();
            mapper.saveCredential(ensured.id(), null, null, null, true);
            McpCredential cleared = mapper.lockCredential(ensured.id()).orElseThrow();
            assertThat(cleared.accessToken()).isNull();
            assertThat(cleared.refreshToken()).isNull();
            assertThat(cleared.expiresAt()).isNull();
            assertThat(cleared.reauthRequired()).isFalse();

            // 替换为空列表会清空绑定，停用服务后不再出现在已分配列表。
            mapper.replaceAgents(ensured.id(), List.of());
            assertThat(mapper.agentIds(ensured.id())).isEmpty();
            mapper.update(serverId, "Docs v2", false);
            assertThat(mapper.server(1L, serverId, false).orElseThrow().enabled()).isFalse();
        }
    }

    private static void seedProjectAndAgents(IsolatedMysql db) throws Exception {
        try (var connection = db.openConnection(); var statement = connection.createStatement()) {
            statement.execute("""
                INSERT INTO users(id,email,display_name,password_hash) VALUES (1,'a@example.org','A','unused');
                INSERT INTO projects(id,created_by,name) VALUES (1,1,'P1'),(2,1,'P2');
                INSERT INTO agents(id,project_id,name,default_agent,status)
                  VALUES (10,1,'Default',1,'ACTIVE'),(11,1,'Reviewer',0,'ACTIVE');
                """);
        }
    }
}
