-- 对已有数据库执行一次；先停止应用并备份数据库。
-- MVP 不提供历史 CODE 消息的自动迁移兼容：必须先自行将 message_type = 'CODE' 的行
-- 转换为 TEXT 或删除（也可以重建数据库），否则本脚本添加约束会失败。
ALTER TABLE messages
    ADD CONSTRAINT chk_message_type CHECK (
        message_type IN ('TEXT', 'IMAGE', 'FILE', 'SYSTEM')
    );
