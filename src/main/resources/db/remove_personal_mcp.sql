-- 对使用旧 MCP 表结构的数据库执行一次；先停止应用。
-- 删除个人选项会级联删除其凭证和 Agent 分配，绝不转换为共享凭证。
DELETE FROM mcp_servers WHERE scope = 'PERSONAL';
DELETE FROM mcp_credentials WHERE owner_user_id IS NOT NULL;

ALTER TABLE mcp_credentials
    DROP FOREIGN KEY fk_mcp_credential_user,
    ADD UNIQUE KEY uk_mcp_credential_server (server_id),
    DROP INDEX uk_mcp_credential_owner,
    DROP COLUMN owner_slot,
    DROP COLUMN owner_user_id;

ALTER TABLE mcp_servers DROP CHECK chk_mcp_scope, DROP COLUMN scope;
