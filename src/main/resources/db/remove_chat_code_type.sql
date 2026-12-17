-- 对已有数据库执行一次；先停止应用并备份数据库。
-- MVP 不提供历史 CODE 消息的自动迁移兼容：必须先自行删除 message_type = 'CODE' 的行
-- （或重建数据库），或把类型改为 TEXT 并把 content.code 移入 content.text，否则本脚本添加约束会失败。
ALTER TABLE messages
    ADD CONSTRAINT chk_message_type CHECK (
        message_type IN ('TEXT', 'IMAGE', 'FILE', 'SYSTEM')
    );
