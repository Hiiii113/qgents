-- Qgents 全新数据库建表脚本，MySQL 8.0.16+。
-- mysql -u <user> -p <database> < src/main/resources/db/qgents_schema.sql
SET
    NAMES utf8mb4;

CREATE TABLE IF NOT EXISTS
    users (
        id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY COMMENT '用户ID',
        email VARCHAR(320) NOT NULL COMMENT '归一化后的用户登录邮箱，用于大小写无关唯一校验',
        display_name VARCHAR(120) NOT NULL COMMENT '用户展示名称',
        avatar_url TEXT NULL COMMENT '用户头像URL',
        last_team_id BIGINT NULL COMMENT '用户最近选择的团队，失去权限后回退到首个可用团队',
        password_hash VARCHAR(255) NOT NULL COMMENT '密码单向哈希，禁止存储明文',
        status VARCHAR(32) NOT NULL DEFAULT 'ACTIVE' COMMENT '账号状态枚举：ACTIVE/DISABLED',
        created_at DATETIME (6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) COMMENT '创建时间（UTC）',
        updated_at DATETIME (6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6) COMMENT '更新时间（UTC）',
        UNIQUE KEY uk_users_email (email)
    ) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '用户账号与登录凭据';

CREATE TABLE IF NOT EXISTS
    teams (
        id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY COMMENT '团队ID',
        owner_user_id BIGINT NOT NULL COMMENT '团队所有者用户ID',
        name VARCHAR(255) NOT NULL COMMENT '团队名称',
        description TEXT NULL COMMENT '团队简介',
        avatar_url TEXT NULL COMMENT '团队头像URL（OSS 公共读长期地址，可为空）',
        status VARCHAR(32) NOT NULL DEFAULT 'ACTIVE' COMMENT '团队状态枚举：ACTIVE/ARCHIVED',
        created_at DATETIME (6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) COMMENT '创建时间（UTC）',
        updated_at DATETIME (6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6) COMMENT '更新时间（UTC）',
        KEY idx_team_owner (owner_user_id),
        CONSTRAINT fk_team_owner FOREIGN KEY (owner_user_id) REFERENCES users (id)
    ) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '团队协作顶层边界';

CREATE TABLE IF NOT EXISTS
    team_members (
        team_id BIGINT NOT NULL COMMENT '团队ID',
        user_id BIGINT NOT NULL COMMENT '成员用户ID',
        role VARCHAR(32) NOT NULL COMMENT '团队角色枚举：TEAM_OWNER/TEAM_ADMIN/TEAM_MEMBER',
        joined_at DATETIME (6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) COMMENT '加入时间（UTC）',
        PRIMARY KEY (team_id, user_id),
        KEY idx_tm_user (user_id),
        CONSTRAINT fk_tm_team FOREIGN KEY (team_id) REFERENCES teams (id) ON DELETE CASCADE,
        CONSTRAINT fk_tm_user FOREIGN KEY (user_id) REFERENCES users (id) ON DELETE CASCADE
    ) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '团队成员及角色关系';

CREATE TABLE IF NOT EXISTS
    team_invitations (
        id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY COMMENT '团队邀请ID',
        team_id BIGINT NOT NULL COMMENT '目标团队ID',
        invited_by BIGINT NOT NULL COMMENT '邀请发起用户ID',
        email_normalized VARCHAR(320) NOT NULL COMMENT '被邀请邮箱归一化值',
        token_hash BINARY(32) NOT NULL COMMENT '邀请令牌SHA-256哈希',
        status VARCHAR(32) NOT NULL DEFAULT 'PENDING' COMMENT '邀请状态枚举：PENDING/ACCEPTED/REVOKED；过期按 expires_at 动态判定',
        expires_at DATETIME (6) NOT NULL COMMENT '邀请过期时间（UTC）',
        accepted_at DATETIME (6) NULL COMMENT '接受邀请时间（UTC）',
        created_at DATETIME (6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) COMMENT '创建时间（UTC）',
        UNIQUE KEY uk_invite_hash (token_hash),
        KEY idx_invite_team (team_id, status),
        KEY idx_invite_user (invited_by),
        CONSTRAINT fk_invite_team FOREIGN KEY (team_id) REFERENCES teams (id) ON DELETE CASCADE,
        CONSTRAINT fk_invite_user FOREIGN KEY (invited_by) REFERENCES users (id)
    ) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '团队邮箱邀请';

CREATE TABLE IF NOT EXISTS
    projects (
        id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY COMMENT '项目ID',
        team_id BIGINT NOT NULL COMMENT '所属团队ID',
        created_by BIGINT NOT NULL COMMENT '项目创建用户ID',
        name VARCHAR(255) NOT NULL COMMENT '项目名称',
        description TEXT NULL COMMENT '项目说明',
        avatar_url TEXT NULL COMMENT '项目头像URL（OSS 公共读长期地址，可为空）',
        status VARCHAR(32) NOT NULL DEFAULT 'ACTIVE' COMMENT '项目状态枚举：ACTIVE/ARCHIVED',
        created_at DATETIME (6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) COMMENT '创建时间（UTC）',
        updated_at DATETIME (6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6) COMMENT '更新时间（UTC）',
        KEY idx_project_team (team_id, status),
        KEY idx_project_creator (created_by),
        CONSTRAINT fk_project_team FOREIGN KEY (team_id) REFERENCES teams (id),
        CONSTRAINT fk_project_creator FOREIGN KEY (created_by) REFERENCES users (id)
    ) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '项目隔离边界';

CREATE TABLE IF NOT EXISTS
    project_members (
        project_id BIGINT NOT NULL COMMENT '项目ID',
        user_id BIGINT NOT NULL COMMENT '项目成员用户ID',
        role VARCHAR(32) NOT NULL COMMENT '项目角色枚举：PROJECT_ADMIN/PROJECT_MEMBER',
        joined_at DATETIME (6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) COMMENT '加入项目时间（UTC）',
        PRIMARY KEY (project_id, user_id),
        KEY idx_pm_user (user_id),
        CONSTRAINT fk_pm_project FOREIGN KEY (project_id) REFERENCES projects (id) ON DELETE CASCADE,
        CONSTRAINT fk_pm_user FOREIGN KEY (user_id) REFERENCES users (id) ON DELETE CASCADE
    ) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '项目成员及角色关系';

CREATE TABLE IF NOT EXISTS agents (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY COMMENT '项目内 Agent ID，自增且各项目互不复用',
    project_id BIGINT NOT NULL COMMENT '所属项目ID',
    name VARCHAR(120) NOT NULL COMMENT 'Agent 名称，在 Topic 成员与消息发送者中展示',
    description TEXT NULL COMMENT 'Agent 职责描述；默认 Agent 为空',
    system_prompt MEDIUMTEXT NULL COMMENT 'Agent 自有系统提示词，追加在内置提示词之后',
    avatar_url TEXT NULL COMMENT 'Agent 头像URL，可为空',
    default_agent TINYINT(1) NOT NULL DEFAULT 0 COMMENT '是否项目默认 Agent；每项目唯一',
    status VARCHAR(16) NOT NULL DEFAULT 'ACTIVE' COMMENT '状态枚举：PENDING/ACTIVE/DISABLED/REJECTED；只有 ACTIVE 可邀请加入 Topic、发起私聊和运行',
    proposed_by BIGINT NULL COMMENT '提出申请的真实用户ID；默认 Agent 为空',
    approved_by BIGINT NULL COMMENT '审批的管理员用户ID',
    approved_at DATETIME(6) NULL COMMENT '审批完成时间（UTC）',
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) COMMENT '创建时间（UTC）',
    -- 生成列只对默认 Agent 取 project_id，其余为 NULL；唯一索引允许多个 NULL，保证每项目只有一个默认 Agent。
    default_slot BIGINT GENERATED ALWAYS AS (IF(default_agent = 1, project_id, NULL)) STORED,
    UNIQUE KEY uk_agent_default (default_slot),
    KEY idx_agent_project (project_id, status),
    CONSTRAINT fk_agent_project FOREIGN KEY (project_id) REFERENCES projects (id),
    CONSTRAINT fk_agent_proposed_by FOREIGN KEY (proposed_by) REFERENCES users (id),
    CONSTRAINT fk_agent_approved_by FOREIGN KEY (approved_by) REFERENCES users (id),
    CONSTRAINT chk_agent_status CHECK (status IN ('PENDING', 'ACTIVE', 'DISABLED', 'REJECTED'))
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '项目内 Agent：默认 Agent 与经管理员审批的自定义 Agent';

CREATE TABLE IF NOT EXISTS mcp_servers (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    project_id BIGINT NOT NULL,
    name VARCHAR(120) NOT NULL,
    endpoint VARCHAR(2048) NOT NULL,
    auth_mode VARCHAR(16) NOT NULL,
    enabled TINYINT(1) NOT NULL DEFAULT 1,
    oauth_client TEXT NULL,
    KEY idx_mcp_servers_project (project_id),
    CONSTRAINT fk_mcp_servers_project FOREIGN KEY (project_id) REFERENCES projects (id) ON DELETE CASCADE,
    CONSTRAINT chk_mcp_auth_mode CHECK (auth_mode IN ('BEARER', 'OAUTH'))
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '项目共享 MCP 连接';

CREATE TABLE IF NOT EXISTS mcp_credentials (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    server_id BIGINT NOT NULL,
    access_token TEXT NULL COMMENT 'AES-GCM 加密后的访问凭证',
    refresh_token TEXT NULL COMMENT 'AES-GCM 加密后的刷新凭证',
    expires_at DATETIME(6) NULL COMMENT '访问凭证过期时间（UTC）',
    reauth_required TINYINT(1) NOT NULL DEFAULT 0,
    revision BIGINT NOT NULL DEFAULT 0,
    UNIQUE KEY uk_mcp_credential_server (server_id),
    CONSTRAINT fk_mcp_credential_server FOREIGN KEY (server_id) REFERENCES mcp_servers (id) ON DELETE CASCADE
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '项目共享 MCP 凭证';

CREATE TABLE IF NOT EXISTS mcp_agent_assignments (
    credential_id BIGINT NOT NULL,
    agent_id BIGINT NOT NULL,
    PRIMARY KEY (credential_id, agent_id),
    KEY idx_mcp_assignment_agent (agent_id, credential_id),
    CONSTRAINT fk_mcp_assignment_credential FOREIGN KEY (credential_id) REFERENCES mcp_credentials (id) ON DELETE CASCADE,
    CONSTRAINT fk_mcp_assignment_agent FOREIGN KEY (agent_id) REFERENCES agents (id) ON DELETE CASCADE
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '项目共享 MCP 连接的 Agent 分配';

CREATE TABLE IF NOT EXISTS
    topics (
        id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY COMMENT '项目 Topic ID',
        project_id BIGINT NOT NULL COMMENT '所属项目ID',
        created_by BIGINT NOT NULL COMMENT '创建用户ID',
        default_topic TINYINT(1) NOT NULL DEFAULT 0 COMMENT '是否为项目自动创建的默认 Topic',
        kind VARCHAR(16) NOT NULL DEFAULT 'TOPIC' COMMENT '会话类型枚举：TOPIC 话题 / DIRECT 私聊',
        name VARCHAR(255) NOT NULL COMMENT 'Topic 名称',
        last_message_at DATETIME (6) NULL COMMENT '最近消息时间（UTC）',
        created_at DATETIME (6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) COMMENT '创建时间（UTC）',
        updated_at DATETIME (6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6) COMMENT '更新时间（UTC）',
        KEY idx_chat_project (project_id),
        default_project_id BIGINT GENERATED ALWAYS AS (IF(default_topic, project_id, NULL)) STORED,
        UNIQUE KEY uk_chat_default_project (default_project_id),
        KEY idx_rg_creator (created_by),
        CONSTRAINT fk_rg_project FOREIGN KEY (project_id) REFERENCES projects (id),
        CONSTRAINT fk_rg_creator FOREIGN KEY (created_by) REFERENCES users (id),
        CONSTRAINT chk_chat_kind CHECK (kind IN ('TOPIC', 'DIRECT'))
    ) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '项目需求讨论与协作上下文 Topic 与私聊会话';

CREATE TABLE IF NOT EXISTS topic_users (
    topic_id BIGINT NOT NULL,
    user_id BIGINT NOT NULL,
    PRIMARY KEY (topic_id, user_id),
    CONSTRAINT fk_gu_topic FOREIGN KEY (topic_id) REFERENCES topics(id) ON DELETE CASCADE,
    CONSTRAINT fk_gu_user FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '新建 Topic 的用户成员';

CREATE TABLE IF NOT EXISTS topic_agents (
    topic_id BIGINT NOT NULL,
    agent_id BIGINT NOT NULL,
    PRIMARY KEY (topic_id, agent_id),
    CONSTRAINT fk_ga_topic FOREIGN KEY (topic_id) REFERENCES topics(id) ON DELETE CASCADE,
    CONSTRAINT fk_ga_agent FOREIGN KEY (agent_id) REFERENCES agents(id) ON DELETE CASCADE
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = 'Topic 的 Agent 成员；邀请即加入';

-- 私聊会话：复用 topics/messages 的行（topic_id 即会话 ID），参与者固定为两位。
-- 参与者按类型（USER 在前）与 ID 升序规范化存储，唯一键保证同一项目同一对端只有一条会话。
CREATE TABLE IF NOT EXISTS direct_conversations (
    topic_id BIGINT NOT NULL PRIMARY KEY COMMENT '私聊会话ID，等于 topics.id',
    project_id BIGINT NOT NULL COMMENT '所属项目ID',
    participant_a_type VARCHAR(16) NOT NULL COMMENT '参与者A类型，固定为 USER',
    participant_a_id BIGINT NOT NULL COMMENT '参与者A ID（用户）',
    participant_b_type VARCHAR(16) NOT NULL COMMENT '参与者B类型：USER/AGENT',
    participant_b_id BIGINT NOT NULL COMMENT '参与者B ID',
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) COMMENT '创建时间（UTC）',
    UNIQUE KEY uk_direct_pair (project_id, participant_a_type, participant_a_id, participant_b_type, participant_b_id),
    KEY idx_direct_a (participant_a_id),
    KEY idx_direct_b (participant_b_id),
    CONSTRAINT fk_direct_topic FOREIGN KEY (topic_id) REFERENCES topics (id) ON DELETE CASCADE,
    CONSTRAINT fk_direct_project FOREIGN KEY (project_id) REFERENCES projects (id),
    CONSTRAINT chk_direct_pair CHECK (
        participant_a_type = 'USER'
        AND participant_b_type IN ('USER', 'AGENT')
        AND (participant_b_type = 'AGENT' OR participant_a_id < participant_b_id)
    )
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '一对一会话参与者（人与人、人与Agent）';

CREATE TABLE IF NOT EXISTS
    messages (
        id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY COMMENT '消息ID',
        topic_id BIGINT NOT NULL COMMENT '所属项目 Topic ID',
        sequence_no BIGINT UNSIGNED NOT NULL COMMENT 'Topic 内单调递增消息序号',
        sender_type VARCHAR(16) NOT NULL COMMENT '发送方 USER/AGENT/SYSTEM',
        author_user_id BIGINT NULL COMMENT '用户作者ID；Agent/系统消息时为空',
        sender_agent_id BIGINT NULL COMMENT '发送 Agent ID；AGENT 消息必填，其余为空',
        client_message_id VARCHAR(128) NULL COMMENT '客户端生成的消息幂等ID',
        message_type VARCHAR(32) NOT NULL DEFAULT 'TEXT' COMMENT '消息类型枚举：TEXT/IMAGE/FILE/SYSTEM',
        content JSON NOT NULL COMMENT '按消息类型校验的结构化内容JSON',
        search_text LONGTEXT GENERATED ALWAYS AS (
            TRIM(CONCAT_WS(' ',
                COALESCE(JSON_UNQUOTE(JSON_EXTRACT(content, '$.text')), ''),
                COALESCE(JSON_UNQUOTE(JSON_EXTRACT(content, '$.name')), '')
            ))
        ) STORED COMMENT '可检索正文与附件原始文件名，供全文索引与精确回退共用',
        mentions JSON NULL COMMENT '提及对象JSON数组，元素含type(USER/AGENT)和id',
        reply_to_message_id BIGINT NULL COMMENT '回复或引用的原消息ID',
        created_at DATETIME (6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) COMMENT '发送时间（UTC）',
        UNIQUE KEY uk_msg_seq (topic_id, sequence_no),
        UNIQUE KEY uk_msg_client (topic_id, client_message_id),
        KEY idx_msg_user (author_user_id),
        KEY idx_msg_agent (sender_agent_id),
        KEY idx_msg_reply (reply_to_message_id),
        KEY idx_msg_topic_created_at (topic_id, created_at),
        FULLTEXT KEY ft_msg_search_text (search_text) WITH PARSER ngram,
        CONSTRAINT fk_msg_topic FOREIGN KEY (topic_id) REFERENCES topics (id),
        CONSTRAINT fk_msg_user FOREIGN KEY (author_user_id) REFERENCES users (id),
        CONSTRAINT fk_msg_agent FOREIGN KEY (sender_agent_id) REFERENCES agents (id),
        CONSTRAINT fk_msg_reply FOREIGN KEY (reply_to_message_id) REFERENCES messages (id),
        CONSTRAINT chk_message_type CHECK (
            message_type IN ('TEXT', 'IMAGE', 'FILE', 'SYSTEM')
        ),
        CONSTRAINT chk_message_sender CHECK (
            (
                message_type = 'SYSTEM'
                AND sender_type = 'SYSTEM'
                AND author_user_id IS NULL
                AND sender_agent_id IS NULL
            )
            OR (
                message_type <> 'SYSTEM'
                AND
                ((sender_type = 'USER' AND author_user_id IS NOT NULL AND sender_agent_id IS NULL)
                 OR (sender_type = 'AGENT' AND author_user_id IS NULL AND sender_agent_id IS NOT NULL))
            )
        )
    ) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '项目 Topic 有序消息，提及在MVP内以JSON保存';

CREATE TABLE IF NOT EXISTS
    attachments (
        id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY COMMENT '附件ID',
        project_id BIGINT NOT NULL COMMENT '附件所属项目ID，用于上传前权限隔离',
        uploaded_by BIGINT NOT NULL COMMENT '上传用户ID',
        object_key VARCHAR(512) NULL COMMENT '对象存储内部键（含附件自增ID），不含临时访问凭证',
        file_name VARCHAR(512) NOT NULL COMMENT '原始文件名',
        media_type VARCHAR(255) NULL COMMENT 'MIME媒体类型',
        size_bytes BIGINT UNSIGNED NULL COMMENT '文件大小，单位字节',
        status VARCHAR(32) NOT NULL DEFAULT 'PENDING' COMMENT '附件上传状态：PENDING/READY',
        created_at DATETIME (6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) COMMENT '上传记录创建时间（UTC）',
        UNIQUE KEY uk_attachment_object (object_key),
        KEY idx_attachment_user (uploaded_by),
        CONSTRAINT fk_attachment_project FOREIGN KEY (project_id) REFERENCES projects (id),
        CONSTRAINT fk_attachment_user FOREIGN KEY (uploaded_by) REFERENCES users (id)
    ) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '消息文件、图片和Diff附件元数据';

CREATE TABLE IF NOT EXISTS
    skills (
        id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY COMMENT 'Skill ID',
        project_id BIGINT NOT NULL COMMENT '所属项目ID',
        created_by BIGINT NOT NULL COMMENT '创建用户ID',
        name VARCHAR(255) NOT NULL COMMENT 'Skill名称',
        description TEXT NOT NULL COMMENT 'Skill用途描述',
        content MEDIUMTEXT NOT NULL COMMENT '完整SKILL.md内容',
        tags JSON NULL COMMENT '标签JSON字符串数组',
        visibility VARCHAR(32) NOT NULL DEFAULT 'PRIVATE' COMMENT '可见性枚举：PRIVATE/PROJECT_SHARED',
        status VARCHAR(32) NOT NULL DEFAULT 'DRAFT' COMMENT '状态枚举：DRAFT/PENDING_REVIEW/PUBLISHED/REJECTED/ARCHIVED',
        submitted_by BIGINT NULL COMMENT '最近提交审核用户ID',
        submitted_at DATETIME (6) NULL COMMENT '最近提交审核时间（UTC）',
        reviewer_id BIGINT NULL COMMENT '最近审核用户ID',
        rejection_reason TEXT NULL COMMENT '最近驳回原因',
        reviewed_at DATETIME (6) NULL COMMENT '最近审核时间（UTC）',
        created_at DATETIME (6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) COMMENT '创建时间（UTC）',
        updated_at DATETIME (6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6) COMMENT '更新时间（UTC）',
        KEY idx_skill_project (project_id, status, updated_at),
        KEY idx_skill_creator (created_by),
        KEY idx_skill_reviewer (reviewer_id),
        CONSTRAINT fk_skill_project FOREIGN KEY (project_id) REFERENCES projects (id),
        CONSTRAINT fk_skill_creator FOREIGN KEY (created_by) REFERENCES users (id),
        CONSTRAINT fk_skill_reviewer FOREIGN KEY (reviewer_id) REFERENCES users (id),
        CONSTRAINT fk_skill_submitter FOREIGN KEY (submitted_by) REFERENCES users (id)
    ) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '项目Skill，MVP标签内嵌JSON';

-- 聊天 Agent 执行记录；关联触发消息、实际 Agent 身份与工作区，子 Agent 关联父运行。
CREATE TABLE IF NOT EXISTS agent_runs (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    project_id BIGINT NOT NULL,
    topic_id BIGINT NOT NULL,
    agent_id BIGINT NOT NULL COMMENT '执行该轮运行的项目内 Agent',
    trigger_message_id BIGINT NULL,
    parent_run_id BIGINT NULL,
    workspace_id BIGINT NULL COMMENT '本轮最近使用的工作区',
    created_by BIGINT NOT NULL,
    status VARCHAR(16) NOT NULL,
    failure_code VARCHAR(32) NULL COMMENT '失败分类：UPSTREAM_RATE_LIMITED/UPSTREAM_SERVER_ERROR/UPSTREAM_TIMEOUT/AGENT_FAILURE；成功与取消为空',
    instruction TEXT NOT NULL,
    result MEDIUMTEXT NULL,
    rounds INT NOT NULL DEFAULT 0,
    prompt_tokens BIGINT NOT NULL DEFAULT 0 COMMENT '累计输入 token 数（根运行含子运行汇总）',
    completion_tokens BIGINT NOT NULL DEFAULT 0 COMMENT '累计输出 token 数（根运行含子运行汇总）',
    cached_tokens BIGINT NOT NULL DEFAULT 0 COMMENT '累计缓存命中输入 token 数',
    reasoning_tokens BIGINT NOT NULL DEFAULT 0 COMMENT '累计推理 token 数',
    ttft_ms BIGINT NULL COMMENT '首字延迟（毫秒）',
    model_time_ms BIGINT NOT NULL DEFAULT 0 COMMENT '累计模型调用耗时（毫秒）',
    tool_time_ms BIGINT NOT NULL DEFAULT 0 COMMENT '累计工具执行耗时（毫秒）',
    tool_calls INT NOT NULL DEFAULT 0 COMMENT '累计工具调用次数',
    failed_tool_calls INT NOT NULL DEFAULT 0 COMMENT '累计失败工具调用次数',
    model_name VARCHAR(128) NULL COMMENT '实际使用的模型 ID',
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    finished_at DATETIME(6) NULL,
    KEY idx_agent_run_topic (topic_id, created_at),
    KEY idx_agent_run_parent (parent_run_id),
    KEY idx_agent_run_message (trigger_message_id, status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='Agent loop 根运行及 subagent 运行';

-- 工具调用明细落库：运行结束或进程重启后，聊天里的工具列表与日常维护统计仍可回看。
CREATE TABLE IF NOT EXISTS agent_run_tools (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    run_id BIGINT NOT NULL COMMENT '所属 agent_runs',
    tool_call_id VARCHAR(128) NOT NULL COMMENT '模型给出的工具调用 ID',
    tool VARCHAR(64) NOT NULL COMMENT '工具名',
    round INT NOT NULL COMMENT '开始时的模型轮次',
    state VARCHAR(16) NOT NULL COMMENT 'running/ok/failed/done/cancelled/interrupted',
    error_code VARCHAR(64) NULL COMMENT '稳定错误码；取自结构化结果或异常映射，不受输出截断影响',
    input TEXT NULL COMMENT '模型入参，超过 2000 字截断',
    output TEXT NULL COMMENT '工具结果，超过 2000 字截断',
    started_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    finished_at DATETIME(6) NULL,
    UNIQUE KEY uk_agent_run_tool (run_id, tool_call_id),
    KEY idx_agent_run_tool_started_tool (started_at, tool),
    KEY idx_agent_run_tool_state_started (state, started_at),
    CONSTRAINT fk_agent_run_tool_run FOREIGN KEY (run_id) REFERENCES agent_runs (id) ON DELETE CASCADE,
    CONSTRAINT chk_agent_run_tool_state CHECK (
        state IN ('running', 'ok', 'failed', 'done', 'cancelled', 'interrupted')
    )
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='Agent 运行内的工具调用明细';

-- Agent 计划：每个会话（Topic 或私聊）里每个 Agent 唯一持久化当前有序清单，可替换或清空。
CREATE TABLE IF NOT EXISTS agent_plans (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    project_id BIGINT NOT NULL COMMENT '所属项目ID',
    topic_id BIGINT NOT NULL COMMENT '所属会话ID（Topic 或私聊，等于 topics.id）',
    agent_id BIGINT NOT NULL COMMENT '所属 Agent ID',
    steps_json JSON NOT NULL COMMENT '当前有序计划步骤 JSON 数组：[{content, status}]',
    revision BIGINT NOT NULL DEFAULT 1 COMMENT '每次替换或清空单调递增版本号',
    updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) COMMENT '最后更新时间（UTC）',
    UNIQUE KEY uk_agent_plan_topic_agent (topic_id, agent_id),
    KEY idx_agent_plan_project_topic (project_id, topic_id),
    CONSTRAINT fk_agent_plan_project FOREIGN KEY (project_id) REFERENCES projects (id),
    CONSTRAINT fk_agent_plan_topic FOREIGN KEY (topic_id) REFERENCES topics (id) ON DELETE CASCADE,
    CONSTRAINT fk_agent_plan_agent FOREIGN KEY (agent_id) REFERENCES agents (id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='会话内每个 Agent 维护的当前计划（可替换或清空）';

-- 已有旧 workspaces 表的库需按 README「数据库升级」迁移历史 default 目录并执行 db/migrate_workspaces_to_conversation.sql。
CREATE TABLE IF NOT EXISTS workspaces (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY, project_id BIGINT NOT NULL,
    topic_id BIGINT NULL COMMENT '所属会话ID（Topic或私聊，等于topics.id）；额外隔离工作区为空',
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6), updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
    UNIQUE KEY uk_workspace_topic (topic_id),
    KEY idx_workspace_project_id (project_id, id),
    CONSTRAINT fk_workspace_project FOREIGN KEY(project_id) REFERENCES projects(id),
    CONSTRAINT fk_workspace_topic FOREIGN KEY(topic_id) REFERENCES topics(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='Persistent conversation or isolated development workspace';

CREATE TABLE IF NOT EXISTS
    notifications (
        id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY COMMENT '通知ID',
        recipient_user_id BIGINT NOT NULL COMMENT '接收通知的用户ID',
        project_id BIGINT NULL COMMENT '关联项目ID；系统级通知为空',
        topic_id BIGINT NULL COMMENT '关联项目 Topic ID；非 Topic 通知为空',
        kind VARCHAR(64) NOT NULL COMMENT '通知类型：MESSAGE_MENTION/INVITED/TEAM_JOINED/PROJECT_ADDED',
        title VARCHAR(255) NOT NULL COMMENT '一行通知标题',
        description TEXT NULL COMMENT '通知描述正文',
        resource_id VARCHAR(128) NULL COMMENT '关联资源ID字符串，如messageId',
        is_read TINYINT (1) NOT NULL DEFAULT 0 COMMENT '是否已读：0未读1已读',
        created_at DATETIME (6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) COMMENT '产生时间（UTC）',
        read_at DATETIME (6) NULL COMMENT '已读时间（UTC），未读为空',
        KEY idx_notif_user (recipient_user_id, is_read, created_at),
        KEY idx_notif_project (project_id),
        KEY idx_notif_topic (topic_id),
        CONSTRAINT fk_notif_user FOREIGN KEY (recipient_user_id) REFERENCES users (id) ON DELETE CASCADE,
        CONSTRAINT fk_notif_project FOREIGN KEY (project_id) REFERENCES projects (id),
        CONSTRAINT fk_notif_topic FOREIGN KEY (topic_id) REFERENCES topics (id)
    ) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '用户通知中心';

CREATE TABLE IF NOT EXISTS
    topic_read_state (
        user_id BIGINT NOT NULL COMMENT '用户ID',
        topic_id BIGINT NOT NULL COMMENT '项目 Topic ID',
        last_read_sequence_no BIGINT UNSIGNED NULL COMMENT '已读游标（Topic 内消息序号，NULL 视为 0）',
        updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) COMMENT '更新时间（UTC）',
        PRIMARY KEY (user_id, topic_id),
        KEY idx_grs_topic (topic_id),
        CONSTRAINT fk_grs_topic FOREIGN KEY (topic_id) REFERENCES topics (id)
    ) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = 'Topic 成员已读游标（未读数=最新sequence-游标，排除本人）';

-- 已存在的库不会重建表（README 第 2 步：数据卷初始化过的库不会重跑本脚本）；从上一个版本升级时手工执行：
-- 聊天 CODE 消息类型已移除且不做存量数据自动迁移兼容，升级已有库前先执行 remove_chat_code_type.sql：
-- 先删除旧 CODE 消息或将其转为 TEXT 并把 content.code 移入 content.text，否则约束会失败。
-- 1. 先执行本文件中新增的建表语句（CREATE TABLE IF NOT EXISTS，已存在则跳过）：
--    agents、topic_agents、agent_run_tools。
-- 2. 再补已有表上新增的列、索引与约束；重复执行会报 Duplicate column/key，跳过即可：
-- ALTER TABLE messages
--     ADD COLUMN sender_agent_id BIGINT NULL COMMENT '发送 Agent ID；AGENT 消息必填，其余为空' AFTER author_user_id,
--     ADD KEY idx_msg_agent (sender_agent_id),
--     DROP CHECK chk_message_sender,
--     ADD CONSTRAINT fk_msg_agent FOREIGN KEY (sender_agent_id) REFERENCES agents (id),
--     ADD CONSTRAINT chk_message_sender CHECK (
--         (message_type = 'SYSTEM' AND sender_type = 'SYSTEM'
--             AND author_user_id IS NULL AND sender_agent_id IS NULL)
--         OR (message_type <> 'SYSTEM'
--             AND ((sender_type = 'USER' AND author_user_id IS NOT NULL AND sender_agent_id IS NULL)
--                 OR (sender_type = 'AGENT' AND author_user_id IS NULL AND sender_agent_id IS NOT NULL))));
-- -- 旧 agent_runs 行没有 Agent 身份，加列前先清空（MVP 不保留执行历史）：
-- DELETE FROM agent_runs;
-- ALTER TABLE agent_runs
--     ADD COLUMN agent_id BIGINT NOT NULL COMMENT '执行该轮运行的项目内 Agent' AFTER topic_id;
-- -- 运行失败分类：不改 status，仅补充失败来源（成功与取消为空）：
-- ALTER TABLE agent_runs
--     ADD COLUMN failure_code VARCHAR(32) NULL COMMENT '失败分类：UPSTREAM_RATE_LIMITED/UPSTREAM_SERVER_ERROR/UPSTREAM_TIMEOUT/AGENT_FAILURE；成功与取消为空' AFTER status;
-- -- Topic 不再有单独的启用开关，Agent 以 Topic 成员的身份存在：
-- ALTER TABLE topics DROP COLUMN qgent_enabled;
-- -- 项目记忆改成管理员在默认 Topic 确认后由 Agent 直接写入，旧候选表不再使用：
-- DROP TABLE IF EXISTS project_memory_proposals;
-- -- 项目 Agent 审批改为按申请 ID 进行，不再把申请绑定到 Agent 公布消息：
-- ALTER TABLE agents DROP INDEX uk_agent_announced_message, DROP COLUMN announced_message_id;
-- -- Agent 可停用后再启用；已有库需重建状态约束（已支持 DISABLED 的库重复执行会报错，跳过即可）：
-- ALTER TABLE agents
--     DROP CHECK chk_agent_status,
--     ADD CONSTRAINT chk_agent_status CHECK (status IN ('PENDING', 'ACTIVE', 'DISABLED', 'REJECTED'));
-- -- 私聊复用 topics 行，新增会话类型列（direct_conversations 由上方建表语句创建）：
-- ALTER TABLE topics
--     ADD COLUMN kind VARCHAR(16) NOT NULL DEFAULT 'TOPIC' COMMENT '会话类型枚举：TOPIC 话题 / DIRECT 私聊' AFTER default_topic,
--     ADD CONSTRAINT chk_chat_kind CHECK (kind IN ('TOPIC', 'DIRECT'));
-- -- 日常工具调用日志：补充可聚合的稳定错误码、状态约束与查询索引，命令执行补充 tool_call_id 关联：
-- ALTER TABLE agent_run_tools
--     ADD COLUMN error_code VARCHAR(64) NULL COMMENT '稳定错误码；取自结构化结果或异常映射，不受输出截断影响' AFTER state,
--     ADD KEY idx_agent_run_tool_started_tool (started_at, tool),
--     ADD KEY idx_agent_run_tool_state_started (state, started_at),
--     ADD CONSTRAINT chk_agent_run_tool_state CHECK (
--         state IN ('running', 'ok', 'failed', 'done', 'cancelled', 'interrupted')
--     );
-- ALTER TABLE tool_executions
--     ADD COLUMN tool_call_id VARCHAR(128) NULL COMMENT '所属工具调用 ID，与 agent_run_tools(run_id, tool_call_id) 对应' AFTER agent_run_id,
--     ADD KEY idx_tool_execution_run_call (agent_run_id, tool_call_id);

-- 全新整库初始化时上方 users 建表已含该列，此处仅服务已存在的库；已存在该列的库自动跳过。
CREATE TABLE IF NOT EXISTS
    user_topic_preference (
        user_id BIGINT NOT NULL COMMENT '用户ID',
        topic_id BIGINT NOT NULL COMMENT '项目 Topic ID',
        pinned TINYINT(1) NOT NULL DEFAULT 0 COMMENT '是否置顶（0/1）',
        updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6) COMMENT '更新时间（UTC）',
        PRIMARY KEY (user_id, topic_id),
        KEY idx_ugp_topic (topic_id)
    ) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '用户×Topic 置顶偏好（跨设备同步）';

-- 团队 App 连接和项目仓库导入；不绑定 Workspace。
CREATE TABLE IF NOT EXISTS github_installations (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    team_id BIGINT NOT NULL,
    provider_installation_id BIGINT NOT NULL,
    account_login VARCHAR(255) NOT NULL,
    account_type VARCHAR(32) NOT NULL,
    suspended TINYINT(1) NOT NULL DEFAULT 0,
    UNIQUE KEY uk_github_installation (provider_installation_id),
    CONSTRAINT fk_github_installation_team FOREIGN KEY (team_id) REFERENCES teams(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='团队 GitHub App 安装授权';

CREATE TABLE IF NOT EXISTS github_installation_states (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    team_id BIGINT NOT NULL,
    actor_id BIGINT NOT NULL,
    state_hash BINARY(32) NOT NULL,
    client VARCHAR(16) NOT NULL,
    expires_at DATETIME(6) NOT NULL,
    used_at DATETIME(6) NULL,
    UNIQUE KEY uk_github_installation_state (state_hash),
    CONSTRAINT fk_github_state_team FOREIGN KEY (team_id) REFERENCES teams(id) ON DELETE CASCADE,
    CONSTRAINT fk_github_state_actor FOREIGN KEY (actor_id) REFERENCES users(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='一次性 App 安装回调凭据';

CREATE TABLE IF NOT EXISTS project_repositories (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    project_id BIGINT NOT NULL,
    installation_id BIGINT NOT NULL,
    provider_repository_id BIGINT NOT NULL,
    full_name VARCHAR(255) NOT NULL,
    default_branch VARCHAR(255) NOT NULL,
    html_url VARCHAR(1024) NOT NULL,
    private_repository TINYINT(1) NOT NULL,
    UNIQUE KEY uk_project_imported_repository (project_id, provider_repository_id),
    CONSTRAINT fk_import_project FOREIGN KEY (project_id) REFERENCES projects(id) ON DELETE CASCADE,
    CONSTRAINT fk_import_installation FOREIGN KEY (installation_id) REFERENCES github_installations(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='项目显式导入的 GitHub 仓库';

CREATE TABLE IF NOT EXISTS tool_executions (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY COMMENT '执行编号',
    owner_instance_id VARCHAR(128) NOT NULL COMMENT '实际运行该执行的应用实例编号',
    sandbox_id CHAR(36) NOT NULL COMMENT '沙箱编号',
    agent_run_id BIGINT NULL COMMENT '实际调用的 AgentRun 编号',
    tool_call_id VARCHAR(128) NULL COMMENT '所属工具调用 ID，与 agent_run_tools(run_id, tool_call_id) 对应',
    workspace_id BIGINT NULL COMMENT '实际使用的 Workspace 编号',
    tool_name VARCHAR(64) NOT NULL COMMENT '服务端注册的工具名称',
    arguments_json JSON NOT NULL COMMENT '工具结构化参数',
    status VARCHAR(24) NOT NULL COMMENT '执行状态',
    exit_code INT NULL COMMENT '进程类工具退出码',
    result_json JSON NULL COMMENT '结构化工具结果',
    failure_code VARCHAR(64) NULL COMMENT '稳定失败码',
    failure_reason VARCHAR(1024) NULL COMMENT '失败原因',
    created_at DATETIME(6) NOT NULL COMMENT '创建时间（UTC）',
    started_at DATETIME(6) NULL COMMENT '开始时间（UTC）',
    finished_at DATETIME(6) NULL COMMENT '结束时间（UTC）',
    updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
    CONSTRAINT chk_tool_execution_status CHECK (
        status IN ('QUEUED', 'RUNNING', 'SUCCEEDED', 'FAILED', 'TIMED_OUT', 'CANCELLED', 'INTERRUPTED')
    ),
    KEY idx_tool_execution_sandbox (sandbox_id, owner_instance_id, created_at),
    KEY idx_tool_execution_run (agent_run_id, created_at),
    KEY idx_tool_execution_run_call (agent_run_id, tool_call_id),
    KEY idx_tool_execution_workspace (workspace_id, created_at),
    KEY idx_tool_execution_status (status, updated_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='沙箱工具执行记录';

CREATE TABLE IF NOT EXISTS tool_execution_logs (
    execution_id BIGINT NOT NULL COMMENT '工具执行编号',
    sequence_no BIGINT NOT NULL COMMENT '执行内递增序号',
    stream VARCHAR(16) NOT NULL COMMENT '日志流类型',
    content TEXT NOT NULL COMMENT '经过长度限制的日志内容',
    created_at DATETIME(6) NOT NULL COMMENT '创建时间（UTC）',
    CONSTRAINT chk_tool_execution_log_stream CHECK (stream IN ('SYSTEM', 'STDOUT', 'STDERR')),
    PRIMARY KEY (execution_id, sequence_no),
    CONSTRAINT fk_tool_execution_log_execution FOREIGN KEY (execution_id)
        REFERENCES tool_executions(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='沙箱工具执行日志';
