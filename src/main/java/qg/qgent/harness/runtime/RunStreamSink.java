package qg.qgent.harness.runtime;

/**
 * 运行中向实时层上报可展示进度；实现必须忽略已结束运行的迟到回调。
 */
public interface RunStreamSink {
    /**
     * 新的模型轮次开始，实时层分配自己的单调轮次编号。
     */
    void roundStarted();

    /**
     * 模型正文增量，可分批上报。
     */
    void delta(String text);

    /**
     * input 是模型给出的原始入参，可为 null。
     */
    void toolStarted(String toolCallId, String toolName, String input);

    /**
     * 工具调用结束。
     *
     * @param state 终态：ok（明确成功）、failed（明确失败）、done（无显式成功标志的中性返回）、cancelled（取消）
     * @param errorCode 稳定错误码，取自结构化结果或异常映射；仅失败时填写，其余为 null
     * @param output 工具返回的原始结果，可为 null
     */
    void toolFinished(
        String toolCallId, String toolName, String state, String errorCode, String output);

    /**
     * 单次模型调用返回用量后增量上报，供运行中实时展示累计 token 与缓存命中率。
     */
    default void usageRecorded(long promptTokens, long cachedTokens) {}

    /**
     * 运行终态；由收尾流程在数据库状态写好之后调用，终态取自运行记录。
     */
    void finished();

    RunStreamSink NONE =
        new RunStreamSink() {
            public void roundStarted() {
            }

            public void delta(String text) {
            }

            public void toolStarted(String toolCallId, String toolName, String input) {
            }

            public void toolFinished(
                String toolCallId,
                String toolName,
                String state,
                String errorCode,
                String output) {
            }

            public void finished() {
            }
        };
}
