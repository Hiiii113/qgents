-- 对旧版消息表执行一次；先停止应用与后台任务并备份数据库。
-- MySQL 8.4 会为已有消息回填生成列，并建立 ngram 全文索引与时间范围索引。
ALTER TABLE messages
    ADD COLUMN search_text LONGTEXT GENERATED ALWAYS AS (
        TRIM(CONCAT_WS(' ',
            COALESCE(JSON_UNQUOTE(JSON_EXTRACT(content, '$.text')), ''),
            COALESCE(JSON_UNQUOTE(JSON_EXTRACT(content, '$.name')), '')
        ))
    ) STORED COMMENT '可检索正文与附件原始文件名，供全文索引与精确回退共用' AFTER content,
    ADD KEY idx_msg_topic_created_at (topic_id, created_at),
    ADD FULLTEXT KEY ft_msg_search_text (search_text) WITH PARSER ngram;
