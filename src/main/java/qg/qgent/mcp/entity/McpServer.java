package qg.qgent.mcp.entity;

public record McpServer(Long id, Long projectId, String name, String endpoint, AuthMode authMode,
                        boolean enabled, String oauthClient) {
    public enum AuthMode { BEARER, OAUTH }

}
