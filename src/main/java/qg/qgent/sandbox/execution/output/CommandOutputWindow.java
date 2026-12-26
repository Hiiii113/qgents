package qg.qgent.sandbox.execution.output;

/** 命令输出尾部及沙箱内完整日志的保存结果。 */
public record CommandOutputWindow(
    CommandTail stdout,
    CommandTail stderr,
    String fullLogPath,
    boolean fullLogSaveFailed) {
}
