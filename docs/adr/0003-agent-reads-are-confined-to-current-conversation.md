# Agent 只读取当前会话

本决策取代 [0001](0001-cross-group-reads-are-the-askers-responsibility.md)。Agent 在群聊或私聊中只能主动检索当前会话的消息，群记忆只能读取当前群。即使用户和 Agent 均属于另一群，也不能主动读取该群消息或记忆。

项目记忆、当前群记忆和项目范围的 Agent 私有记忆保持原有行为；私聊没有群记忆。Agent 私有记忆跨会话共享，因此此边界不保证隔离其中的信息。
