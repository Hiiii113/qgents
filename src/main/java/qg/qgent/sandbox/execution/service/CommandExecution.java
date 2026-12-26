package qg.qgent.sandbox.execution.service;

import qg.qgent.sandbox.execution.output.CommandOutputWindow;

public record CommandExecution(
    Status status,
    Integer exitCode,
    CommandOutputWindow output,
    String failureCode,
    String failureReason) {

    public enum Status {
        SUCCEEDED("succeeded"),
        FAILED("failed"),
        TIMED_OUT("timeout"),
        CANCELLED("cancelled");

        private final String metricOutcome;

        Status(String metricOutcome) {
            this.metricOutcome = metricOutcome;
        }

        String metricOutcome() {
            return metricOutcome;
        }
    }
}
