-- 对使用旧“项目默认工作区”表结构的数据库执行一次；先停止应用与沙箱任务，备份数据库和项目数据目录。
-- 历史 is_default=1 工作区保留原 ID，升级后 topic_id 为空，成为不归属会话的额外隔离工作区，不删除数据。
-- 执行前按 README「数据库升级」把各项目的 workspaces/default 与 .git/qgents/workspaces/default 重命名为对应工作区 ID，
-- 并在沙箱镜像内对重命名后的各仓库工作树执行 git worktree repair，确认 git worktree list --porcelain 无 prunable；
-- 迁移完成前不要启动应用。DDL 自动提交且脚本不可重复执行；任一步失败时用数据库和目录备份整体恢复后再重试。

ALTER TABLE workspaces
    DROP INDEX uk_workspace_default,
    DROP COLUMN default_slot,
    DROP COLUMN is_default,
    ADD COLUMN topic_id BIGINT NULL COMMENT '所属会话ID（Topic或私聊，等于topics.id）；额外隔离工作区为空' AFTER project_id,
    ADD UNIQUE KEY uk_workspace_topic (topic_id),
    ADD CONSTRAINT fk_workspace_topic FOREIGN KEY(topic_id) REFERENCES topics(id) ON DELETE CASCADE;
