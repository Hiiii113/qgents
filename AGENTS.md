# 工作规则

- 最小改动：只解决当前问题，不写推测性功能；只改必须改的地方，自己产生的问题自己清理，不顺手扩大范围。
- 不确定就说出来：列出具体会怎么出错、概率多大、要多写多少代码，等我同意再动手。
- 成功标准先定清楚，验证通过前持续迭代。

## 代码

- 外部数据（用户输入、外部 API、网络）在入口校验一次；往里传已知类型的值，内部不再防御性检查。
- 信任内部代码和框架保证；失败就抛出来，不宽泛 catch，不靠静默默认值。
- 主函数只写正常流程，校验和细节放进下一层小函数。
- 抽函数的前提：会复用、包住了确实复杂的逻辑，或它代表一个能起名字的概念。
- 注释只写不明显的约束和反直觉的行为。
- 按仓库现有流程走，不引入仓库没在用的工具。
- Mapper 层统一使用 MyBatis-Plus `@Mapper`（优先继承 `BaseMapper<T>`），不混用 `JdbcClient` 或手写 `RowMapper`。
- 简单单表查改直接用 MP 内置方法，条件查询禁止使用非 Lambda 写法（必须使用 `Wrappers.lambdaQuery()` / `Wrappers.lambdaUpdate()`，禁止手写字段名字符串的 `QueryWrapper` / `UpdateWrapper`）。
- 复杂 SQL 或需要精细控制的语句（JOIN、聚合、动态 SQL、`FOR UPDATE`、`ON DUPLICATE KEY`、原子条件更新等）统一写入 `src/main/resources/mapper/<MapperName>.xml`，Mapper 接口不写 `@Select/@Update/@Insert/@Delete` 注解 SQL 和冗余 `@Results/@Result`。

## 测试

- 走 TDD：从模块公共入口（HTTP / Service / Tool）测整体可观测行为，不为内部类写测试；用真实实现，少 mock，不把业务逻辑抄进测试。
- 不写反射扫注解的 `*RouteTest`、只做 `assertNotNull(bean)` 的手动 Spring 装配测试、以及给 Fake 测试替身写的单测。
- 不在测试中手工 `TableInfoHelper.initTableInfo` 或 mock JDBC（`DataSource`/`Connection`/`PreparedStatement`）；`verify()` 只用于外部副作用边界，不锁死内部调用步骤。
- 测核心业务逻辑、关键边界条件、历史 Bug 和高风险行为；不为简单代码写测试。
- 测试失败就修实现：不删用例、不削弱断言、不跳过、不改正确的业务行为来过关。
- 已失效或重复的用例可以删，先确认没有丢掉独立的行为验证。

## 项目

- 前端仓库在 `../qgents-frontend`。
- 项目在 MVP 阶段：不兼容旧实现，不做多余的安全拦截；遇到违背这些规则的旧代码可以直接指出并重构精简。
- 已经确认要做但是没讨论清楚的事项记入 `docs/pending.md`（本地文件，不随仓库发布），有序列表列出，实施后同步更新。
- 提交信息用 `<type>(<scope>): <简述>`，type 取 `feat`/`fix`/`refactor`/`docs`/`test`/`chore`，scope 可省；一次提交只做一件事，可以拆成多次，正文写清为什么。

## 领域

- `GLOSSARY.md` 是领域用词的唯一来源；写代码、issue 和提示词时照它的说法，概念不在里面先问，不自造同义词。
- 改动与 `docs/adr/` 的决策冲突时先指出冲突，不静默覆盖。

## 模块地图

`src/main/java/qg/qgent/` 下按业务分包，每包自带 `controller / service / mapper / entity / dto`，缺哪层说明这层不需要。

- `agent/` 自定义 Agent 的申请与审批，`tool/AgentApplicationTools` 是审批工具。
- `harness/` 自研工具循环与运行生命周期：`runtime/` 是主循环与并行工具回调，`briefing/` 管上下文组装、注入顺序与字符预算。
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

## 工作流程

- 仅在用户的需求非常小时，才在默认工作区修改并 commit 提交至 develop 分支。
- 重构、新功能或涉及多个 commit 的改动使用独立 worktree，完成后提交 PR 并清理本地 worktree。
- 仅当当前会话的环境变量 `HC_TERMINAL_ID` 非空时使用 `herdr-core`。其他环境直接使用当前终端，不加载该 Skill，也不调用 `hc`。
- 建议使用 subagent，使用 pi 命令即可，不需要指定模型名称与思考强度；subagent 本身也可以按需继续派出 subagent。
- 本地有 gh，并且已配置好授权。
- 未经用户明确同意，禁止使用 DeepSeek 官方 API Key（`api.deepseek.com`）发起真实模型调用或运行评测。

## Agent skills

- Issue 与 spec 存为 GitHub issue（`Hiiii113/qgents`），统一用 `gh` 操作 → `docs/agents/issue-tracker.md`
