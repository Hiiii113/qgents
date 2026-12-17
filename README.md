<div align="center">

# Qgents

**在项目 Topic 里 @ 一个 Agent，它在 Docker 沙箱里把活干完，把分支推回 GitHub。**

把任务讨论、Agent 执行、项目记忆和代码交付放在同一个工作台里。

[![CI](https://github.com/Hiiii113/qgents/actions/workflows/ci.yml/badge.svg?branch=develop)](https://github.com/Hiiii113/qgents/actions/workflows/ci.yml)
[![License](https://img.shields.io/badge/license-MIT-blue.svg)](LICENSE)
[![Java](https://img.shields.io/badge/Java-21-orange.svg)](https://openjdk.org/projects/jdk/21/)
[![Spring Boot](https://img.shields.io/badge/Spring%20Boot-4.1-6DB33F.svg)](https://spring.io/projects/spring-boot)
[![MySQL](https://img.shields.io/badge/MySQL-8.4-4479A1.svg)](https://www.mysql.com/)
[![React](https://img.shields.io/badge/React-19-149ECA.svg)](https://react.dev/)

[项目简介](#为什么是-qgents) · [快速开始](#快速开始) · [使用流程](#从一条消息到可审查分支) · [功能](#功能) · [架构](#架构与技术栈) · [部署](#部署)

</div>

<p align="center">
  <img src="assets/topic-demo.png" width="960" alt="Qgents 工作台：成员在 Topic 中提及 Qgent，Agent 在会话中以 Markdown 回复方案">
</p>

<p align="center">
  <sub>本地启动前端后截取的工作台画面。截图使用前端 Mock 演示数据，未连接真实后端或调用模型。</sub>
</p>

## 为什么是 Qgents

不少 AI 编码工具停留在一次性的对话框里：人把上下文复制进去，再把回答复制出来。Qgents 把 Agent 当成项目成员，让任务从讨论自然过渡到代码交付。

在 Qgents 中，成员在 Topic 里 **@ 自己项目内的 Agent**，Agent 就可以读取当前会话允许的资料、在隔离沙箱中检查代码、修改文件、运行命令和测试，再把改动留在 Git 分支上交给团队审查。普通聊天不会调用模型，也不会意外消耗 Token。

几个目标从第一天就写进了系统设计：

| 你关心的问题 | Qgents 的处理 |
| --- | --- |
| 讨论和实现在哪里发生？ | 团队 → 项目 → Topic。在 Topic 里 @ Agent，运行与讨论保留在同一处。 |
| Agent 凭什么知道项目规矩？ | 项目共享记忆、Topic 记忆、Agent 私有记忆与项目 Skill 统一装配到项目上下文。 |
| 怎么避免模型直接弄乱代码？ | 用户命令在独立 Docker 沙箱中执行，代码改动进入 Workspace 和 Git 分支。 |
| 怎么看到 Agent 正在做什么？ | 流式回复、工具状态、运行进度与取消入口通过 WebSocket 推送。 |
| 能不能接自己的工具和仓库？ | 可选 GitHub App、项目级 MCP 连接、附件与 OSS。 |

Qgents 目前处于 **MVP 阶段**，适合本地体验、技术探索和继续迭代。它还不是一个配置一次即可放心交给任意生产团队无人值守的平台。

## 快速开始

你可以只启动前端查看界面，也可以把后端、数据库、Redis 和前端整套跑起来。

### 前置条件

| 路径 | 需要安装 | 说明 |
| --- | --- | --- |
| 只看界面（Mock） | Node.js `^20.19` 或 `>=22.12` | 前端使用 Vite 8；不需要 Java、MySQL、Redis 或 Docker。 |
| 真实本地开发 | JDK 21、Maven 3.9+、Docker（含 Compose v2） | 另需用于生成 RSA 密钥的 `openssl`，以及前端所需的 Node.js。 |

### 方案一：只启动前端，先看界面

这个方案使用前端自带的 MSW Mock 数据，适合先了解产品界面。

```sh
git clone https://github.com/Hiiii113/qgents-frontend.git
cd qgents-frontend
cp .env.example .env
```

先把 `.env` 中的 `VITE_USE_MOCK` 设为 `true`，再安装依赖并启动：

```sh
npm ci
npm run dev
```

打开 http://localhost:5173。演示环境里任意非空账号和密码都能登录，注册验证码固定为 `483920`。

> Mock 只模拟界面和接口协议，不会执行真实的 GitHub 操作、Agent 工具调用或对象存储读写。本文顶部的截图就来自这条路径。

### 方案二：启动真实本地环境

#### 1. 获取代码

后端与前端是相邻的两个仓库：

```sh
git clone https://github.com/Hiiii113/qgents.git
git clone https://github.com/Hiiii113/qgents-frontend.git
cd qgents
```

#### 2. 准备环境变量

```sh
cp .env.example .env
```

按 `.env.example` 的注释填写数据库密码、Redis 密码、模型 API Key、SMTP、`JWT_SECRET` 等值。`JWT_SECRET` 至少需要 32 字节。没有配置有效的模型 Key 时，模型调用不可用。

`.env.example` 同时列出了可选服务的开关。只想完成首次本地启动时，先把必填占位值替换掉即可；OSS、FCM、GitHub App 和公网 MCP 都可以稍后再配。

#### 3. 准备登录密钥

登录密码由前端用 RSA 公钥加密，后端用私钥解密。两者必须成对，并且两侧 `keyId` 一致。

仓库只带公钥。没有现成私钥时，可以生成一把：

```sh
openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 -out src/main/resources/rsa/private_key.pem
openssl pkey -in src/main/resources/rsa/private_key.pem -pubout
```

第二条命令会把公钥打印到终端。后端私钥路径由 `.env` 的 `RSA_PRIVATE_KEY_PATH` 指向，`RSA_KEY_ID` 默认是 `rsa-2026-08`。前端把刚才输出的公钥内容（从 `BEGIN PUBLIC KEY` 到 `END PUBLIC KEY`）填进 `VITE_RSA_PUBLIC_KEY`，并保持 `VITE_RSA_KEY_ID` 与后端一致。公钥可以保留换行，也可以写成带 `\n` 的单行字符串。

#### 4. 启动 MySQL、Redis 并构建沙箱镜像

```sh
docker compose up -d --wait mysql redis
docker compose --profile images build
```

等 MySQL 和 Redis 都健康后再启动后端。两个依赖默认只发布到本机：

| 服务 | 本机地址 |
| --- | --- |
| MySQL | `127.0.0.1:13306` |
| Redis | `127.0.0.1:16379` |

#### 5. 启动后端

```sh
mvn spring-boot:run
```

看到 `Started QgentsApplication` 即表示后端已启动。默认入口：

| 入口 | 地址 |
| --- | --- |
| API | http://localhost:8080/api/v1 |
| Swagger UI | http://localhost:8080/swagger-ui.html |
| 健康检查与指标 | http://127.0.0.1:8081/actuator/health |

业务端口是 `8080`。运维端口 `8081` 默认只监听回环地址，提供 `health`、`info`、`metrics`、`prometheus`。

Docker 暂时不可用时，后端仍能启动；聊天、附件和 GitHub 只读工具不依赖 Docker，但编码命令和其他沙箱工具会失败。

#### 6. 启动连接真实后端的前端

```sh
cd ../qgents-frontend
cp .env.example .env
```

确认前端 `.env` 中：

- `VITE_USE_MOCK=false`，请求真实后端。
- `VITE_API_BASE_URL=/api`，Vite 会通过 `API_PROXY_TARGET=http://localhost:8080` 代理到后端。
- `VITE_RSA_KEY_ID` 和 `VITE_RSA_PUBLIC_KEY` 与后端私钥配套。

然后安装依赖并启动：

```sh
npm ci
npm run dev
```

打开 http://localhost:5173，注册并登录，就可以创建团队和项目。后端默认会在新项目里创建一个名为 **Qgent** 的 Agent 和默认 Topic。

## 从一条消息到可审查分支

下面是 Qgents 希望团队实际采用的工作方式。

1. **在 Topic 里说清目标。** 例如“@Qgent 看一下登录失败的分支，补上错误处理并跑相关测试”。
2. **只有被 @ 才触发运行。** 普通成员对话保持为聊天。Agent 读取当前会话和项目允许共享的上下文，组装本次运行需要的提示词、记忆、Skill、附件与工具。
3. **模型决定下一步。** 自研工具循环把模型的工具调用交给后端执行，再把结果送回模型。只读工具可以并行，需要写入或改变状态时通过非并行屏障串行执行。
4. **代码操作发生在隔离工作区。** 项目仓库使用 Git Workspace 和 worktree 管理，命令进入独立 Docker 沙箱。Agent 可以读文件、改代码、执行构建和测试。
5. **进展实时回到讨论。** Agent 的文本、工具状态和运行进度增量推送到前端。团队成员可以观察它正在做什么，也可以取消某次运行。
6. **交付真实改动。** 改动留在分支上供人审查。配置 GitHub App 后，Agent 还可以按任务要求推送分支、读取或操作 PR 与 Issue；是否合并仍由团队决定。

### 架构概览

```mermaid
flowchart LR
    UI["React 工作台<br/>Topic · 私聊 · 工具状态"]
    API["Qgents 后端<br/>Spring Boot / Java 21"]
    DB[("MySQL 8.4<br/>业务与权限")]
    Cache[("Redis 7<br/>令牌 · 验证码 · 限流")]
    Model["OpenAI 兼容模型端点<br/>默认 DeepSeek"]
    Docker["Docker Engine"]
    Sandbox["沙箱容器<br/>独立资源与超时"]
    Data["项目数据目录<br/>记忆 · Git · Workspace"]
    Files["本地附件目录或 OSS<br/>附件内容"]
    GitHub["GitHub App（可选）"]

    UI <-->|"HTTP · WebSocket /api/v1"| API
    API --> DB
    API --> Cache
    API --> Model
    API --> Docker
    Docker --> Sandbox
    API --- Data
    Sandbox --> Data
    API -.-> GitHub
    API -.-> Files
```

后端是单个 Java 21 / Spring Boot 应用，同时承载协作业务、Agent Harness、工具调度和沙箱管理。前端在相邻仓库 `qgents-frontend`，使用 React 19。MySQL 保存需要事务和查询的业务数据，包括项目 Skill 和附件元数据；项目记忆、Git 仓库和代码工作区保存在项目数据目录中，附件内容保存在本地附件目录或阿里云 OSS。

更完整的架构决策见 [`docs/adr/`](docs/adr/)。

## 功能

### 协作与触发

- **团队、项目、Topic 三层组织。** 团队成员属于团队，项目负责权限、仓库、记忆和 Agent。一个项目可以有多个 Topic，分别承载不同讨论。
- **项目内 Agent。** 新建项目会自动创建默认 Agent `Qgent`。也支持申请和审批自定义 Agent，每个 Agent 在项目内有独立身份和私有记忆。
- **精确触发运行。** Topic 中只有消息有效 @ 了其中的 Agent 才启动运行，普通聊天不调用模型。Agent 私聊收到用户消息时直接运行。
- **会话能力。** Topic 支持消息、提及、回复、已读和置顶；项目内的历史消息检索也属于 Agent 可用的上下文工具。

### Agent Harness

- **自己的工具循环。** Qgents 自己维护模型请求、工具注册、执行和结果回填，默认最多 100 轮，可通过 `APP_AGENT_MAX_ROUNDS` 调整。
- **并行只读工具。** 一轮最多并行执行 4 个工具调用，写操作前设置非并行屏障，避免同一工作区中的竞态。
- **后台子 Agent。** 主 Agent 可以把独立子任务交给临时子 Agent，让它后台运行并收回结果。子 Agent 不能继续委派，默认上限为 8 个。
- **可取消。** 用户可以从消息上停止正在进行的运行，取消信号会传递给模型调用和工具执行。
- **模型接口兼容。** 通过 OpenAI Java SDK 调用 OpenAI 兼容端点，默认地址和模型由 `AI_BASE_URL`、`AI_MODEL` 控制。
- **上下文压缩。** 运行接近 Token 预算时，会对历史上下文进行整理和压缩，保留继续完成任务所需的信息。

### 隔离沙箱与代码工作区

- **不把用户命令跑在宿主机。** 命令通过 Docker 在独立容器中执行，使用非 root 的 UID/GID、CPU、内存、PID 与进程资源限制；后端进程与容器按相同 UID/GID 运行，直接共享工作区目录权限，不做启动期递归改属主。
- **默认有资源边界。** 每个沙箱默认 2 核 / 4 GiB，空闲 30 分钟回收，最长空闲 2 小时；单条命令默认 15 分钟超时，上限 1 小时。这些值均可在配置中调整。
- **为编码准备的工具镜像。** `sandbox-images/dev-tools/` 提供 JDK 21、Node 22、Maven、Gradle 等常用工具，见[沙箱镜像说明](sandbox-images/dev-tools/README.md)。
- **Git 工作区。** 项目仓库克隆到项目数据目录，按任务生成 worktree。写租约、会话互斥与状态恢复用于约束多个 Agent 对同一仓库的并发修改。

### 项目上下文、记忆与工具

- **三层 Markdown 记忆。** 项目共享 `memory.md`、Topic 记忆 `topics/<topicId>/memory.md`、Agent 私有记忆 `agent-memory/<agentId>/memory.md` 都保存在项目数据目录，而不是数据库表中。三层记忆的写入由统一的文档模型管理。
- **项目 Skill。** 项目可以维护可复用的 Skill，运行按当前项目与 Agent 需要装配。
- **附件与知识。** 支持图片和文本附件，单文件默认上限 50 MB，可存本地磁盘或阿里云 OSS。OSS 模式下浏览器可以直接上传，但需要正确配置 Bucket CORS 与可访问的端点。
- **GitHub App（可选）。** 团队安装、项目管理员导入仓库后，Agent 可以在授权范围内列仓库、请求 GitHub API、携带项目令牌执行 fetch/pull/push 等 Git 操作。安装令牌只对当前项目已导入的仓库有效。
- **项目级 MCP（可选）。** MCP 服务配置归项目共享，凭证加密保存，支持 OAuth 授权回调；连接授权按发起人区分，不把一个人的授权自动借给另一个人。
- **只读范围受约束。** Agent 的历史读取限于当前会话中的成员有权访问的内容，具体边界由 [ADR-0003](docs/adr/0003-agent-reads-are-confined-to-current-conversation.md) 定义。

### 实时体验与通知

- **统一 WebSocket 事件流。** 项目、团队、通知和 Agent 的增量事件走 `/api/v1/ws/realtime`。前端展示流式文本和工具状态，断线后会重新拉取快照。
- **站内通知与移动推送。** 任务、提及和审批产生站内通知；需要时还可以接入 FCM 推送到手机。

### 内置评测

评测不经过聊天，使用独立数据库、文件结果和验收环境；相关入口位于 `eval` 包，设计见 [ADR-0004](docs/adr/0004-eval-runs-outside-chat.md)。本地代码题库、隐藏测试与报告样例在 `evals/` 中，模型配置见 `evals/models.yaml`。这部分主要服务 Harness 研发与回归，不属于普通用户的日常聊天流程。

## 架构与技术栈

| 领域 | 选型 |
| --- | --- |
| 后端运行时 | Java 21、Spring Boot 4.1 |
| 数据访问 | MyBatis-Plus 3.5、MySQL 8.4、Redis 7 |
| 模型接入 | OpenAI Java SDK，默认 DeepSeek OpenAI 兼容端点 |
| 沙箱 | docker-java 3.7，用户命令在独立容器中执行 |
| 外部集成 | 阿里云 OSS、GitHub App、SMTP、FCM、MCP OAuth |
| 前端 | React 19、TypeScript、Vite 8、Ant Design 6（独立仓库） |
| 构建与测试 | Maven、JUnit、Spring Boot Test；GitHub Actions 执行 `mvn test` |

### 目录结构

```text
src/main/java/qg/qgent/     业务代码，按业务领域分包
src/main/resources/         配置、建表脚本、日志配置、登录公钥
src/test/java/              单元测试与按条件启用的集成测试
assets/                     README 使用的界面截图
sandbox-images/dev-tools/   Agent 命令沙箱镜像（JDK 21、Node 22、Maven、Gradle）
evals/                      评测模型配置、用例、隐藏测试与夹具
docs/adr/                   架构决策记录
Dockerfile                  后端运行镜像
docker-compose.yml          本地依赖、生产部署与可选 profile
.env.example                环境变量模板
```

### 业务包

| 包 | 职责 |
| --- | --- |
| `auth` / `user` | 邮箱验证码注册、RSA + JWT 登录、资料与头像 |
| `team` / `project` | 团队与邀请、项目成员与权限 |
| `agent` | 项目内 Agent、默认 Agent、自定义 Agent 的申请与审批 |
| `chat` | Topic、私聊、消息、提及、回复、已读、会话历史检索 |
| `harness` | Agent 运行生命周期、上下文装配、工具循环、提示词、压缩与子 Agent |
| `workspace` / `sandbox` | 项目仓库 worktree、写租约、沙箱容器与编码工具 |
| `skill` / `memory` | 项目 Skill 与项目、Topic、Agent 三层记忆 |
| `attachment` / `github` | 附件与对象存储、GitHub App、仓库与 GitHub 工具 |
| `mcp` | 项目共享 MCP 服务、加密凭证与按发起人的 OAuth 授权 |
| `eval` | 评测用例、运行器、基线与报告 |
| `notification` / `realtime` | 站内通知、FCM、WebSocket 事件出口 |
| `common` | 统一响应与异常、存储和公共基础设施 |

## 配置

常见配置入口：

| 要调整的内容 | 文件 |
| --- | --- |
| 数据库地址、模型 key、可选服务开关 | `.env`（从 `.env.example` 复制） |
| Agent 轮次与并发、沙箱资源与超时、附件上限、压缩预算 | `src/main/resources/application.yaml` |
| 服务编排、端口、卷与 profile | `docker-compose.yml` |
| 日志文件、滚动与保留 | `src/main/resources/logback-spring.xml` |
| 业务表结构 | `src/main/resources/db/qgents_schema.sql` |

### 常用环境变量

| 变量 | 作用 | 默认值或备注 |
| --- | --- | --- |
| `DEEPSEEK_API_KEY` | 模型服务 API Key | 必填；空值时模型请求不可用 |
| `AI_BASE_URL` | OpenAI 兼容模型端点 | `https://api.deepseek.com` |
| `AI_MODEL` | 模型名称 | `deepseek-flash` |
| `JWT_SECRET` | 登录后会话令牌签名 | 至少 32 字节 |
| `RSA_KEY_ID` / `RSA_PRIVATE_KEY_PATH` | 登录密码解密的密钥标识和私钥 | 默认标识 `rsa-2026-08` |
| `DB_URL` / `DB_USERNAME` / `DB_PASSWORD` | 业务数据库连接 | `.env.example` 默认指向本机 `13306` |
| `REDIS_HOST` / `REDIS_PORT` / `REDIS_PASSWORD` | Redis 连接 | 默认本机 `16379` |
| `APP_AGENT_MAX_ROUNDS` | 单次运行的模型工具轮次上限 | `100` |
| `APP_AGENT_MAX_PARALLEL_TOOL_CALLS` | 单轮并行工具调用上限 | `4` |
| `APP_AGENT_MAX_SUBAGENTS` | 子 Agent 上限 | `8` |
| `PROJECT_DATA_ROOT` / `PROJECT_DATA_DOCKER_HOST_ROOT` | 后端与 Docker 看到的项目数据目录 | 两者应指向同一个宿主机目录 |
| `SANDBOX_DOCKER_HOST` | Docker Engine 地址 | Linux 用 Unix socket；Windows 用 named pipe |
| `SANDBOX_DEV_TOOLS_IMAGE` | 编码沙箱镜像 | `qgents/sandbox-dev-tools:0.2.0` |

完整可选项直接查看 [`.env.example`](.env.example)。修改环境变量后需要重启后端；仅改前端构建期变量时需要重新构建或重启 Vite。

### 平台与路径

- Linux 和 macOS 把 `SANDBOX_DOCKER_HOST` 改成 `unix:///var/run/docker.sock`，并让 `PROJECT_DATA_ROOT` 与 `PROJECT_DATA_DOCKER_HOST_ROOT` 指向同一个宿主机目录。
- Windows Docker Desktop 使用默认 named pipe，路径写正斜杠。
- 后端容器启动时使用的路径和宿主机的 bind mount 路径可能不同，分别由项目数据目录的两个变量描述。

### 数据库升级

数据库表只在 MySQL 数据卷第一次初始化时创建。此后 `qgents_schema.sql` 增加了表，需要手动把变更应用进已有数据库，或者在接受数据丢失的前提下用 `docker compose down -v` 重建。

聊天消息的 `CODE` 类型已移除，代码内容统一放入 `TEXT`。MVP 不提供历史 `CODE` 消息的自动迁移兼容：升级已有数据库时，请先停止应用并备份，自行删除 `messages` 中 `message_type = 'CODE'` 的行（也可以重建数据库），或将这些行的 `message_type` 改为 `TEXT` 并把 `content.code` 移入 `content.text`（只改类型会让旧代码正文无法解析和检索），再执行 [`src/main/resources/db/remove_chat_code_type.sql`](src/main/resources/db/remove_chat_code_type.sql) 添加 `chk_message_type` 约束。该约束与现有的 `chk_message_sender` 并存；若仍存在 `CODE` 行，脚本会失败。

从旧版 MCP 表升级时，先停止应用并执行 [`src/main/resources/db/remove_personal_mcp.sql`](src/main/resources/db/remove_personal_mcp.sql)。脚本删除个人 MCP 选项、凭证及其分配，保留项目共享连接；不会把个人凭证转换为共享凭证。

从旧版聊天消息表升级时，先停止应用与后台任务并备份数据库，再执行 [`src/main/resources/db/add_message_search.sql`](src/main/resources/db/add_message_search.sql)。脚本为已有消息回填可检索正文与附件文件名生成列，并建立 MySQL `ngram` 全文索引和会话时间范围索引；需要 MySQL 8.4。

从旧版“项目默认工作区”结构升级时，先停止应用和所有沙箱任务，备份数据库与项目数据目录，再按以下顺序执行一次：

1. 在旧库执行 `SELECT project_id, id AS workspace_id FROM workspaces WHERE is_default = 1 ORDER BY project_id;` 取得每个项目的历史默认工作区 ID。
2. 按映射将 `<项目数据目录>/<project_id>/workspaces/default` 重命名为 `<项目数据目录>/<project_id>/workspaces/<workspace_id>`，并将 `<项目数据目录>/<project_id>/.git/qgents/workspaces/default` 重命名为 `<项目数据目录>/<project_id>/.git/qgents/workspaces/<workspace_id>`；其他已按工作区 ID 命名的目录保持不变。项目数据目录以实际挂载的 `PROJECT_DATA_ROOT` 为准；源目录不存在时跳过，目标已存在时停止核对，禁止覆盖。
3. 在项目根挂载为 `/qgents/project` 的沙箱镜像中，对重命名后的历史工作区逐个执行 `git worktree repair`，把共享 bare 仓中的反向指针从 `workspaces/default/...` 改为新路径：
   ```powershell
   docker run --rm --entrypoint sh -v "<宿主机项目数据目录>/<project_id>:/qgents/project" qgents/sandbox-dev-tools:0.2.0 -c 'for repo in /qgents/project/workspaces/<workspace_id>/*/.git; do [ -f "$repo" ] || continue; git -C "${repo%/.git}" worktree repair || exit 1; done'
   ```
   Linux 和 macOS 将 `-v` 的宿主机路径换成实际路径；若文件属主不同于镜像默认 UID/GID `10001`，追加 `--user <uid:gid>`（与 `SANDBOX_CONTAINER_USER` 一致）。只处理直属仓库的 linked worktree，没有工作树时自动跳过。
4. 使用相同挂载验证每个相关工作树的 `git worktree list --porcelain` 均不包含 `prunable`：
   ```powershell
   docker run --rm --entrypoint sh -v "<宿主机项目数据目录>/<project_id>:/qgents/project" qgents/sandbox-dev-tools:0.2.0 -c 'for repo in /qgents/project/workspaces/<workspace_id>/*/.git; do [ -f "$repo" ] || continue; output=$(git -C "${repo%/.git}" worktree list --porcelain) || exit 1; if printf "%s\n" "$output" | grep -q "^prunable"; then exit 1; fi; done'
   ```
5. 待所有映射工作区都完成第 2–4 步后，执行 [`src/main/resources/db/migrate_workspaces_to_conversation.sql`](src/main/resources/db/migrate_workspaces_to_conversation.sql)，删除 `is_default`、`default_slot` 与 `uk_workspace_default`，新增 `topic_id`、`uk_workspace_topic` 与 `fk_workspace_topic`。

历史默认工作区保留原 ID 与全部文件，升级后成为 `topic_id` 为空的额外隔离工作区，不会自动归属任何 Topic 或私聊；新会话会在首次需要代码环境时懒创建各自的工作区。脚本只适用于旧结构，不可重复执行；DDL 自动提交，任一步失败时用数据库和目录备份整体恢复后再重试，迁移完成前不要启动应用。

## 配置 GitHub App

不配置 GitHub 也能创建项目、聊天和使用本地沙箱，只是不能导入远程仓库、读取 GitHub 数据或推分支。配置一次后，团队内安装该 App 的项目共享同一份安装授权。

### 1. 创建 GitHub App

到 `github.com/settings/apps` → **New GitHub App**，如果由组织统一安装，则进入组织设置创建。填写：

- **Homepage URL**：你的站点地址。
- **Setup URL（Post installation）**：`https://<你的域名>/api/integrations/github/callback`。
- **Webhook URL**：`https://<你的域名>/api/integrations/github/webhook`，并设置自己生成的随机 Webhook secret。

Setup URL 是安装完成后跳回前端的地址，由 GitHub 保存，代码无法替换。走 nginx 时外部路径是 `/api/...`，反向代理再改写到 `/api/v1/...`。本地开发直连后端则写 `http://localhost:8080/api/v1/integrations/github/callback`。

Webhook 只用于同步安装、卸载和仓库授权变化。本地机器不能被 GitHub 访问时可以先不配 Webhook，App 仍可使用，只是授权变化后需要在界面上手动点“刷新授权”。

### 2. 开启仓库权限

| 权限 | 级别 | 用途 |
| --- | --- | --- |
| Contents | Read and write | 克隆、拉取、推送分支 |
| Pull requests | Read and write | 读 PR 列表和详情；按任务创建 PR、发表评论 |
| Issues | Read and write | 读 Issue；创建 Issue、修改标签 |
| Metadata | Read-only | GitHub 必选，自动开启 |

如果只想让 Agent 读取而不写入，可以把 Pull requests 和 Issues 设为 Read-only。对应写操作会被 GitHub 以 403 拒绝，应用不会绕过权限。

### 3. 订阅事件

**Subscribe to events** 只勾选 `Installation` 和 `Installation repositories`。Qgents 不依赖 push、PR 或 Issue Webhook。

### 4. 放置私钥并配置环境变量

在 GitHub App 页面底部选择 **Generate a private key**，把下载的 `.pem` 放到宿主机指定位置。这里说的是 GitHub App 的私钥，与上面的登录 RSA 密钥不同。生产环境默认路径是 `$QGENTS_DATA_ROOT/github-app/private-key.pem`。

在 `.env` 中填写：

```sh
GITHUB_APP_ID=1234567
GITHUB_APP_SLUG=your-app-slug
GITHUB_APP_PRIVATE_KEY_PATH=/srv/qgents/github-app/private-key.pem
GITHUB_WEBHOOK_SECRET=你生成的随机串
FRONTEND_URL_WEB=https://你的域名
```

`GITHUB_APP_ID`、`GITHUB_APP_SLUG` 和私钥任意缺失时，后端会当作未配置 GitHub，团队页面上的连接按钮会提示未配置。

### 5. 在界面里安装和导入

进入团队的 **GitHub → 连接**，跳转到 `github.com/apps/<slug>/installations/new`，选择仓库安装后会自动回到前端。随后由项目管理员在项目的“仓库”页导入需要的仓库。

## 测试

```sh
mvn test              # 运行测试；缺少所需环境时会跳过对应的条件集成测试
mvn clean package     # 编译、运行测试并打包
```

仓库里的 GitHub Actions 会在 Java 21 上执行 `mvn test`，并提供隔离 MySQL 与 Docker 沙箱镜像。本地运行条件集成测试时：

- 业务 MySQL 套件需要 `QGENTS_TEST_MYSQL_PASSWORD`；`EvalIsolatedMysqlTest` 需要 `EVAL_TEST_MYSQL_PASSWORD`（未设置时回退 `MYSQL_ROOT_PASSWORD`）。
- Docker 沙箱测试需要可用的 Docker 引擎与沙箱镜像。
- `FixedAccountAuthIntegrationTest` 需要设置 `QGENTS_INTEGRATION_TESTS=true`，并准备本地 MySQL、Redis 与 `.env`。

详细配置见 [`docs/agents/testing-and-env.md`](docs/agents/testing-and-env.md)。

## 部署

仓库提供 Docker Compose 的生产编排：

```sh
docker compose --profile images build
docker compose --profile production up -d --build
```

`production` profile 同时启动 API、沙箱镜像服务和前端 Web 服务。Web 默认发布到宿主机 `80` 端口并反向代理 `/api` 与 WebSocket；API 只发布到 `127.0.0.1:8080`，运维端口不发布到宿主机。

部署前准备：

- `QGENTS_DATA_ROOT`：宿主机上的绝对数据目录，默认 `/srv/qgents`，提前创建 `projects`、`workspace-metadata`、`github-app` 并允许 UID/GID `10001` 写入；后端进程与沙箱容器都使用 `10001:10001`。
- `DOCKER_GID`：`stat -c '%g' /var/run/docker.sock` 得到的 Docker 组 ID。
- `RSA_PRIVATE_KEY_FILE`：宿主机上已有的登录私钥文件。
- `FRONTEND_DIRECTORY`：前端仓库目录。
- `FRONTEND_RSA_PUBLIC_KEY`：前端构建期写入的公钥；修改后需要重建 Web 镜像。

也可以用环境变量覆盖 `WEB_HOST_PORT` 等端口。生产环境中的域名、HTTPS、反向代理和真实密钥需要按实际部署环境补全。

仓库还提供两个可选 profile：

| profile | 作用 |
| --- | --- |
| `proxy` | 启动本机 Mihomo 代理，默认只绑定回环地址的 `7890` 端口。 |
| `tunnel` | 启动 Cloudflare Tunnel，需要填写 `CLOUDFLARE_TUNNEL_TOKEN`。 |

## 已知边界

- **不是通用聊天机器人。** 普通 Topic 聊天不会调用模型；只有 @ 了项目内 Agent 或向 Agent 私聊时才触发运行。
- **不会替团队做合并决定。** Agent 可以产出分支，也可以按明确要求操作 PR 或 Issue，但合并代码仍由人决定。
- **MVP 不保证兼容旧实现。** 接口、库表和迁移脚本都会随着实现直接调整。升级前应停止写入、备份数据库和项目数据目录，再按迁移说明操作。
- **沙箱隔离依赖 Docker 配置正确。** 默认通过非 root 用户、资源限制与独立容器降低风险。模型和命令仍具有任务目标授予的能力，不要向 Agent 提供你根本不希望它访问的外部资源。
## 参与开发

- 读代码和提交变更前先看 [`AGENTS.md`](AGENTS.md)、[`CODING_STANDARDS.md`](CODING_STANDARDS.md) 与 [`GLOSSARY.md`](GLOSSARY.md)。
- 涉及运行环境、数据库集成测试、Docker 沙箱和独立评测时，先看 [`docs/agents/testing-and-env.md`](docs/agents/testing-and-env.md)。
- 评测与 Harness 对照记录在 `docs/` 与 `evals/`；模型调用默认使用可控配置，未经明确同意不要用真实 DeepSeek 官方 Key 发起批量实验。
- 发现问题可以直接在 [GitHub Issues](https://github.com/Hiiii113/qgents/issues) 反馈，或提交 Pull Request 并附上验证命令与结果。

## License

[MIT](LICENSE)
