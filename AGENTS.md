# 工作规则

- 最小改动：只解决当前问题，不写推测性功能；只改必须改的地方，自己产生的问题自己清理，不顺手扩大范围。
- 不确定就说出来：列出具体会怎么出错、概率多大、要多写多少代码，等我同意再动手。

## 导航指针

- 代码、Mapper、模型边界与测试规范 → [CODING_STANDARDS.md](CODING_STANDARDS.md)
- 领域用词唯一来源（概念不在里面先问，不自造同义词） → [GLOSSARY.md](GLOSSARY.md)
- 架构决策（改动冲突时先指出，不静默覆盖） → [docs/adr/](docs/adr/)
- 运行 MySQL 集成测试、Docker 沙箱测试、独立评测或建 worktree 前 → [docs/agents/testing-and-env.md](docs/agents/testing-and-env.md)
- 操作 GitHub Issue 与 Spec（`Hiiii113/qgents`，统一用 `gh`） → [docs/agents/issue-tracker.md](docs/agents/issue-tracker.md)

## 项目与工作流程

- 前端仓库在 `../qgents-frontend`；项目在 MVP 阶段，不兼容旧实现；已确认要做但未讨论清楚的事项记入本地 `docs/pending.md`（有序列表，实施后同步更新）。
- 仅在需求非常小时直接在默认工作区修改并提交至 `develop`；重构、新功能或涉及多个 commit 的改动使用独立 worktree，完成后提交 PR 并清理本地 worktree。
- 提交信息用 `<type>(<scope>): <简述>`，type 取 `feat`/`fix`/`refactor`/`docs`/`test`/`chore`，scope 可省；一次提交只做一件事，正文写清为什么。
- 真实模型调用与评测默认使用可控模型或用户指定配置；未经用户明确同意，不使用 DeepSeek 官方 API Key（`api.deepseek.com`）发起调用。

## 模块地图

`src/main/java/qg/qgent/` 下按业务分包，每包自带 `controller / service / mapper / entity / dto`，缺哪层说明这层不需要。

- `agent/` 自定义 Agent 的申请与审批，`tool/AgentApplicationTools` 是审批工具。
- `harness/` 自研工具循环与运行生命周期：`runtime/` 是主循环、并行工具回调与 Token 预算压缩，`briefing/` 管提示词与上下文组装。
- `memory/` 三种记忆：项目 `memory.md`、Topic `topics/<topicId>/memory.md`、Agent 私有 `agent-memory/<agentId>/memory.md`，统一由 `MemoryDocument` 表示；`ProjectMemoryDiscoveryService` 是后台发现。
- `sandbox/` Docker 沙箱生命周期、文件系统与命令执行，`tool/CodingTools` 是给模型的编码工具。
- `workspace/` 项目仓库的 worktree、写租约与操作锁。
- `chat/` Topic、私聊、提及、已读与当前会话检索。Agent 的读取边界见 [ADR-0003](docs/adr/0003-agent-reads-are-confined-to-current-conversation.md)。
- `project/ team/ user/ auth/` 组织与人，`ProjectAccess` 是项目内的权限判定。
- `skill/` 项目 Skill；`attachment/` 附件与对象存储；`github/` GitHub App、仓库导入与 PR/Issue 读取。
- `mcp/` MCP 服务配置、凭证与按发起人的连接授权。
- `realtime/` WebSocket 事件出口；`notification/` 站内通知与 FCM 推送。
- `eval/` 评测用例、运行器与报告，入口 `EvalMain`。评测隔离与结果存储见 [ADR-0004](docs/adr/0004-eval-runs-outside-chat.md)。
- `common/` 跨包基础设施（`web/ApiException`、数据库连接监控、存储）。

业务表和评测结果表分别在 `src/main/resources/db/qgents_schema.sql` 和 `src/main/resources/db/eval_schema.sql`，配置入口只有 `src/main/resources/application.yaml`。测试镜像同一套包名，放在 `src/test/java/qg/qgent/<包>/`。
