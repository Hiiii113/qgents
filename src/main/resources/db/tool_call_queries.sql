-- 日常运行工具调用只读查询示例（MySQL 8.0+）。
-- 所有查询均直接基于 agent_run_tools 实际调用明细计数，不叠加 agent_runs.tool_calls 的根运行汇总值；
-- 成功率口径：ok / NULLIF(ok + failed, 0)，没有已判定样本时返回 NULL；
-- 单次耗时口径：finished_at - started_at（毫秒），缺少 finished_at 时保留 NULL，不按 0ms 统计。

-- 1. 按工具聚合：调用总数、各状态分布、成功率、平均耗时与慢调用分布（近 7 天）
WITH timed AS (
    SELECT
        t.tool,
        t.state,
        TIMESTAMPDIFF(MICROSECOND, t.started_at, t.finished_at) / 1000.0 AS duration_ms,
        CASE
            WHEN t.finished_at IS NOT NULL THEN
                ROW_NUMBER() OVER (
                    PARTITION BY t.tool, (t.finished_at IS NOT NULL)
                    ORDER BY TIMESTAMPDIFF(MICROSECOND, t.started_at, t.finished_at)
                )
            ELSE NULL
        END AS duration_rn,
        CASE
            WHEN t.finished_at IS NOT NULL THEN
                COUNT(*) OVER (
                    PARTITION BY t.tool, (t.finished_at IS NOT NULL)
                )
            ELSE NULL
        END AS duration_cnt
    FROM agent_run_tools t
    WHERE t.started_at >= UTC_TIMESTAMP(6) - INTERVAL 7 DAY
)
SELECT
    tool,
    COUNT(*) AS total_calls,
    SUM(state = 'ok') AS ok_calls,
    SUM(state = 'failed') AS failed_calls,
    SUM(state = 'done') AS unknown_calls,
    SUM(state = 'running') AS running_calls,
    SUM(state = 'cancelled') AS cancelled_calls,
    SUM(state = 'interrupted') AS interrupted_calls,
    ROUND(
        SUM(state = 'ok') / NULLIF(SUM(state IN ('ok', 'failed')), 0),
        4
    ) AS success_rate,
    COUNT(duration_ms) AS timed_calls,
    ROUND(AVG(duration_ms), 2) AS avg_duration_ms,
    ROUND(
        MIN(CASE WHEN duration_rn = CEIL(duration_cnt * 0.50) THEN duration_ms END),
        2
    ) AS p50_duration_ms,
    ROUND(
        MIN(CASE WHEN duration_rn = CEIL(duration_cnt * 0.95) THEN duration_ms END),
        2
    ) AS p95_duration_ms,
    ROUND(MAX(duration_ms), 2) AS max_duration_ms,
    SUM(CASE WHEN duration_ms >= 5000 THEN 1 ELSE 0 END) AS slow_calls_ge_5s
FROM timed
GROUP BY tool
ORDER BY failed_calls DESC, total_calls DESC, tool ASC;

-- 2. 按工具与稳定错误码分组汇总失败原因（近 7 天）
SELECT
    t.tool,
    COALESCE(t.error_code, 'UNSPECIFIED') AS error_code,
    COUNT(*) AS failed_calls,
    COUNT(DISTINCT t.run_id) AS affected_runs,
    MIN(t.started_at) AS first_seen_at,
    MAX(t.started_at) AS last_seen_at
FROM agent_run_tools t
WHERE t.state = 'failed'
  AND t.started_at >= UTC_TIMESTAMP(6) - INTERVAL 7 DAY
GROUP BY t.tool, COALESCE(t.error_code, 'UNSPECIFIED')
ORDER BY failed_calls DESC, t.tool ASC, error_code ASC;

-- 3. 按模型与工具对比表现（关联 agent_runs，按实际明细计数并区分根运行与子 Agent）
SELECT
    COALESCE(r.model_name, 'UNKNOWN') AS model_name,
    t.tool,
    COUNT(*) AS total_calls,
    SUM(CASE WHEN r.parent_run_id IS NULL THEN 1 ELSE 0 END) AS root_calls,
    SUM(CASE WHEN r.parent_run_id IS NOT NULL THEN 1 ELSE 0 END) AS subagent_calls,
    SUM(t.state = 'ok') AS ok_calls,
    SUM(t.state = 'failed') AS failed_calls,
    SUM(t.state = 'done') AS unknown_calls,
    SUM(t.state = 'running') AS running_calls,
    SUM(t.state = 'cancelled') AS cancelled_calls,
    SUM(t.state = 'interrupted') AS interrupted_calls,
    ROUND(
        SUM(t.state = 'ok') / NULLIF(SUM(t.state IN ('ok', 'failed')), 0),
        4
    ) AS success_rate,
    ROUND(AVG(TIMESTAMPDIFF(MICROSECOND, t.started_at, t.finished_at) / 1000.0), 2) AS avg_duration_ms
FROM agent_run_tools t
INNER JOIN agent_runs r ON r.id = t.run_id
WHERE t.started_at >= UTC_TIMESTAMP(6) - INTERVAL 7 DAY
GROUP BY COALESCE(r.model_name, 'UNKNOWN'), t.tool
ORDER BY t.tool ASC, model_name ASC;

-- 4. 命令工具明细：关联 tool_executions 区分工具状态、启动失败/超时与正常非零退出码（近 7 天）
SELECT
    t.run_id,
    r.parent_run_id,
    r.model_name,
    t.round,
    t.tool_call_id,
    t.state AS tool_state,
    t.error_code AS tool_error_code,
    e.id AS execution_id,
    e.status AS execution_status,
    e.exit_code,
    e.failure_code AS execution_failure_code,
    ROUND(TIMESTAMPDIFF(MICROSECOND, t.started_at, t.finished_at) / 1000.0, 2) AS duration_ms,
    t.started_at,
    t.finished_at
FROM agent_run_tools t
INNER JOIN agent_runs r ON r.id = t.run_id
LEFT JOIN tool_executions e
    ON e.agent_run_id = t.run_id
   AND e.tool_call_id = t.tool_call_id
WHERE t.tool = 'run_command'
  AND t.started_at >= UTC_TIMESTAMP(6) - INTERVAL 7 DAY
ORDER BY t.started_at DESC, t.id DESC;

-- 5. 单次工具调用明细下钻：关联运行、模型、轮次、重试与未完成调用（近 7 天）
SELECT
    t.id,
    t.run_id,
    r.parent_run_id,
    CASE WHEN r.parent_run_id IS NULL THEN 'root' ELSE 'subagent' END AS run_scope,
    r.status AS run_status,
    r.model_name,
    t.round,
    t.tool_call_id,
    t.tool,
    t.state,
    t.error_code,
    ROUND(TIMESTAMPDIFF(MICROSECOND, t.started_at, t.finished_at) / 1000.0, 2) AS duration_ms,
    t.started_at,
    t.finished_at
FROM agent_run_tools t
INNER JOIN agent_runs r ON r.id = t.run_id
WHERE t.started_at >= UTC_TIMESTAMP(6) - INTERVAL 7 DAY
ORDER BY t.run_id DESC, t.id ASC;
