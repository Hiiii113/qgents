# 测试与本地环境指南

运行 MySQL 集成测试、Docker 沙箱测试、独立评测或使用 git worktree 前先看这里。

## Maven 常用命令（Windows PowerShell 5.1）

- **快速单测（默认跳过需环境变量的 MySQL / Spring 集成测试）**：
  ```powershell
  mvn test
  ```
- **定向单测**（PowerShell 中含逗号的 `-Dtest` 参数需整体加引号）：
  ```powershell
  mvn "-Dtest=BriefingServiceTest,AgentLoopTest" test
  ```

## MySQL 隔离测试

- MySQL 测试通过 `IsolatedMysql` 按 `src/main/resources/db/qgents_schema.sql` 与 `eval_schema.sql` 自动创建临时库并在结束后清理，默认连接 `127.0.0.1:13306`（用户 `root`）。
- 隔离测试只加载最新建表脚本，不会自动执行历史升级脚本；如需验证已有库升级，先在独立旧结构测试库上按 README「数据库升级」执行 `src/main/resources/db/migrate_workspaces_to_conversation.sql`，并同步核对默认工作区目录重命名及 `git worktree repair` 后 `git worktree list --porcelain` 无 `prunable`。
- 触发环境变量：
  - 业务 Mapper / Service 集成测试：`QGENTS_TEST_MYSQL_PASSWORD`（可选 `QGENTS_TEST_MYSQL_HOST` / `QGENTS_TEST_MYSQL_PORT` / `QGENTS_TEST_MYSQL_USER`）
  - 评测隔离测试 `EvalIsolatedMysqlTest`：`EVAL_TEST_MYSQL_PASSWORD`（回退 `MYSQL_ROOT_PASSWORD`）
- CI（`.github/workflows/ci.yml`）强制校验运行的 9 个 MySQL 套件：`MessageTypeMysqlIntegrationTest`、`ChatHistorySearchMysqlIntegrationTest`、`MessageLatestSequenceMysqlIntegrationTest`、`EvalIsolatedMysqlTest`、`AgentToolLogMysqlIntegrationTest`、`AgentPlanMapperTest`、`AgentRunMapperTest`、`AgentRunServiceTest`、`TeamDisbandMysqlIntegrationTest`。

## 全量 Spring 集成测试

- `FixedAccountAuthIntegrationTest` 需设置 `QGENTS_INTEGRATION_TESTS=true`，并确保本地 MySQL、Redis 及 `.env` 均已就绪。

## Docker 沙箱测试

- 依赖本机 Docker 引擎与镜像 `qgents/sandbox-dev-tools:0.2.0`（内置 `rg`、`git`、JDK 21、Node、Maven、Python；容器用户 `developer`，工作目录 `/workspace`）。后端进程与容器使用相同 UID/GID（生产均为 `10001:10001`），工作区文件属主不由沙箱运行时调整。
- 容器 `/tmp` 挂载为 `512m` tmpfs（`rw,noexec,nosuid`），会覆盖镜像层原有 `/tmp` 内容；临时日志随容器销毁自动清除。
- `DockerSandboxCommandIntegrationTest` 在无 Docker 环境时自动跳过，本地验证沙箱命令与日志检索时应确认其实际执行通过。

## 独立评测（ADR-0004）

- 入口为 `./eval.ps1` / `EvalMain`，必须配置独立评测库（如 `qgents_eval`）与独立 `PROJECT_DATA_ROOT`，`EvalDatabaseGuard` 会拒绝日常库 `qgents`；报告输出在 `data/evals/`，不向聊天投递。
- 默认用可控模型或用户指定的本地 profile 验证；未经用户明确同意，不使用 DeepSeek 官方 API Key（`api.deepseek.com`）发起真实模型调用。

## Git Worktree 注意事项

- 根目录 `.env` 未纳入版本控制，新建 `git worktree` 不会自动带入 `.env`。
