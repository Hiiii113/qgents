# MCP 连接由项目管理员共享和分配

取代 [ADR 0002](0002-personal-mcp-connections-belong-to-members.md)。

项目管理员配置项目共享 MCP 连接及凭证，并分配给项目 Agent。项目成员发起同一 Agent 的运行时使用相同的已分配连接；未分配的连接不可用。移除个人 MCP 选项和个人 MCP 连接。

此决策使 Agent 的能力不再随提及者变化，便于项目成员和 Agent 在同一话题中协作。既有个人连接和凭证删除，不自动转换为项目共享凭证。
