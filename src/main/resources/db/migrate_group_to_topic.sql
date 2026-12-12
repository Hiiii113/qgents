-- Run once on the pre-Topic schema, after stopping all application writers and taking a backup.
-- Rebuild the generated column because MySQL cannot rename a referenced column.
ALTER TABLE chat_groups DROP CHECK chk_chat_kind;
ALTER TABLE chat_groups DROP INDEX uk_chat_default_project, DROP COLUMN default_project_id;
ALTER TABLE chat_groups RENAME COLUMN default_group TO default_topic;
ALTER TABLE chat_groups ADD COLUMN default_project_id BIGINT GENERATED ALWAYS AS (IF(default_topic, project_id, NULL)) STORED,
    ADD UNIQUE KEY uk_chat_default_project (default_project_id);
ALTER TABLE chat_groups ALTER COLUMN kind SET DEFAULT 'TOPIC';
UPDATE chat_groups SET kind = 'TOPIC' WHERE kind = 'GROUP';
ALTER TABLE chat_groups ADD CONSTRAINT chk_chat_kind CHECK (kind IN ('TOPIC', 'DIRECT'));
RENAME TABLE chat_groups TO topics, group_users TO topic_users, group_agents TO topic_agents,
    group_read_state TO topic_read_state, user_group_preference TO user_topic_preference;
ALTER TABLE topic_users RENAME COLUMN group_id TO topic_id;
ALTER TABLE topic_agents RENAME COLUMN group_id TO topic_id;
ALTER TABLE topic_read_state RENAME COLUMN group_id TO topic_id;
ALTER TABLE user_topic_preference RENAME COLUMN group_id TO topic_id;
ALTER TABLE direct_conversations RENAME COLUMN group_id TO topic_id;
ALTER TABLE messages RENAME COLUMN group_id TO topic_id;
ALTER TABLE agent_runs RENAME COLUMN group_id TO topic_id;
ALTER TABLE notifications RENAME COLUMN group_id TO topic_id;
