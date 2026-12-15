# Coding Standards

审查与重构以此文件为准；领域用词见 `GLOSSARY.md`，架构决策见 `docs/adr/`。

## 设计与实现

- **MVP 不兼容旧实现**：删除已无 `src/main` 调用方的旧兼容层、回退分支和多余重载，不做多余的安全拦截。
- **边界校验一次**：外部数据（用户输入、外部 API、网络）在入口校验一次，往内部传已知类型的值；内部不再重复校验参数，也不对注入依赖或内部非空返回值做防御性判空。
- **失败显式抛出**：信任内部代码和框架保证；不宽泛 catch `RuntimeException` 吞掉程序缺陷，不靠静默默认值掩盖错误。
- **清晰分层**：主函数只保留正常流程，校验与细节下沉到下一层小函数；仅在复用、封装复杂逻辑或表达明确概念时抽函数。
- **注释克制**：只写不明显的约束与反直觉行为，不复述代码本身。
- **不引入闲置工具**：按仓库现有依赖与流程实现，不顺手引入未使用的框架或工具。

## 模型可见边界

- 面向模型的内置系统提示词、工具与参数说明、运行通知（注明来源）以及工具成功/错误返回统一使用简洁英文；共享领域服务的中文异常不得直接透传给模型。
- 用户消息、代码文件、三类记忆、Skill、自定义 Agent 提示词与第三方原文保持原语言；面向用户的 UI 文案与 REST 异常不随之翻译。

## 数据访问（MyBatis-Plus）

- Mapper 统一使用 MyBatis-Plus `@Mapper`（优先继承 `BaseMapper<T>`），不混用 `JdbcClient` 或手写 `RowMapper`。
- 简单单表查改用 MP 内置方法；条件查询必须用 `Wrappers.lambdaQuery()` / `Wrappers.lambdaUpdate()`，禁止手写字段名字符串的 `QueryWrapper` / `UpdateWrapper`。
- 复杂 SQL（JOIN、聚合、动态 SQL、`FOR UPDATE`、`ON DUPLICATE KEY`、原子条件更新等）统一写入 `src/main/resources/mapper/<MapperName>.xml`；Mapper 接口不写 `@Select/@Update/@Insert/@Delete` 注解 SQL 与 `@Results/@Result`（由 `MapperXmlConventionTest` 守卫）。

## 测试

- **公共入口 TDD**：从 HTTP / Service / Tool / `AgentChatService.runTask` 测整体可观测行为，不为内部类或私有/包级辅助方法写测试；优先使用真实实现、少 mock、不把业务逻辑抄进测试。
- **副作用边界**：`verify()` 只用于外部副作用边界（如消息投递、外部客户端），不锁死内部调用步骤。
- **禁止的测试形态**：反射扫注解的 `*RouteTest`、只做 `assertNotNull(bean)` 的手动 Spring 装配测试、给 Fake 替身写的单测、测试中手工 `TableInfoHelper.initTableInfo` 或 mock JDBC（`DataSource`/`Connection`/`PreparedStatement`）。
- **聚焦与拆分**：测核心业务、关键边界、历史 Bug 和高风险行为，不为简单样板代码写测试；新增跨工具或端到端运行测试优先建独立 `*FlowTest`，避免继续膨胀 `AgentChatServiceTest` / `AgentLoopTest`。
- **修实现不凑绿**：测试失败修实现，不删用例、不削弱断言、不跳过、不改正确业务行为；删除已失效或重复用例前先确认无独立行为验证丢失。
