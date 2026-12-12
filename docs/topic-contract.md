# Topic 迁移契约

本契约用于 #45 的前后端迁移；迁移完成后只提供 Topic 命名，不提供 Group 双契约。这里只替换群聊领域的 Group，不替换无关概念。

## 标识与存储

- `topics` 替代 `chat_groups`，`kind` 为 `TOPIC` 或 `DIRECT`，`default_topic` 标识默认 Topic。每个项目至多一个默认 Topic，默认 Topic 的用户成员来自项目成员；受限 Topic 的用户和 Agent 成员来自邀请关系。
- `topic_users`、`topic_agents` 分别替代 `group_users`、`group_agents`；`topic_read_state` 和 `user_topic_preference` 保存已读与置顶。
- 上述关系以及 `messages`、`agent_runs`、`notifications`、`direct_conversations` 的 `group_id` 改为 `topic_id`。消息序号和客户端幂等键仍在该 ID 下唯一。
- 私聊仍为 `DIRECT`，会话 ID 等于 `topics.id`，其参与者固定为两位；它与 Topic 共用消息、已读和实时事件的存储标识，不因此成为 Topic 或获得 Topic 记忆。
- `ChatGroupEntity` 改为 `TopicEntity`，`defaultGroup` 改为 `defaultTopic`，`KIND_GROUP` 改为 `KIND_TOPIC`。引用会话标识的实体属性统一为 `topicId`。

## HTTP 与实时事件

- 项目 Topic 路径由 `/projects/{projectId}/groups` 改为 `/projects/{projectId}/topics`；详情、成员、已读、置顶、消息与增量消息路径保持原有后缀，路径参数改为 `{topicId}`。私聊路径不变。
- 群聊请求和响应类型中的 `Group` 改为 `Topic`；JSON 字段 `groupId` 改为 `topicId`，`defaultGroup` 改为 `defaultTopic`。Topic 列表项的 `id` 保持不变。消息、通知、运行及私聊相关响应中指向共享会话的 `groupId` 也改为 `topicId`；私聊响应自己的 `id` 保持不变。ID 仍以字符串传输。
- 实时帧顶层 `groupId` 改为 `topicId`，payload 内相同字段也改名；`group.created`、`group.updated`、`group.member.updated` 分别改为 `topic.created`、`topic.updated`、`topic.member.updated`。其他事件名和路由范围保持原语义，私聊帧的 `topicId` 是其会话 ID。
- 群聊领域的错误码中的 `GROUP` 改为 `TOPIC`，消息和提示词使用词汇表中的 Topic 术语。

## 记忆与行为

- Topic 记忆路径由 `groups/<groupId>/memory.md` 改为 `topics/<topicId>/memory.md`；项目记忆和 Agent 私有记忆路径不变。私聊没有 Topic 记忆。
- 默认 Topic 的成员、受限 Topic 的受邀成员、各自的消息和访问范围保持原有语义；私聊收到用户消息仍直接触发 Agent。新数据库不需要旧表或旧字段兼容。
- 消费方完成迁移后，从消息发送公共入口验证默认和受限 Topic 的成员、消息及访问范围，并回归私聊；单独迁移数据模型时不能证明端到端行为。

### 升级已有 Group 数据

停止应用和后台任务并备份数据库及项目目录后，在已有数据库上执行 `src/main/resources/db/migrate_group_to_topic.sql` 一次。脚本保留会话 ID、成员、消息、已读、通知、运行和私聊关联；`GROUP` 转为 `TOPIC`，`DIRECT` 保持不变。它针对迁移前的 MySQL 8 表结构，DDL 自动提交，不可重复运行；失败时从备份恢复后重试。

将每个项目目录下的 `groups` 目录完整移动为同级 `topics`，保留其中以会话 ID 命名的子目录及 `memory.md`、`memory-meta.json` 等文件。确认目标目录不存在或逐项核对冲突后再移动，勿覆盖已有数据。项目记忆和 Agent 私有记忆不移动。数据库和文件均迁移完成后再启动应用。
