package io.github.jasoncai0.agent.eval;

/** Immutable per-trial evaluation record (typed scalar fields only; zero JSON columns). */
public record EvalTrialResult(
        String evalId,
        String caseId,
        String category,
        String language,
        int trialNo,
        boolean passed,
        String agentStatus,
        FailureCategory failureCategory,
        int steps,
        int toolCalls,
        int toolErrors,
        int compactions,
        long promptTokens,
        long completionTokens,
        long totalTokens,
        long timeToFirstEditMs,
        long durationMs,
        String graderNotes
) {
    public EvalTrialResult {
        evalId = evalId == null ? "" : evalId.strip();
        caseId = caseId == null ? "" : caseId.strip();
        category = category == null ? "" : category.strip();
        language = language == null ? "" : language.strip().toLowerCase();
        agentStatus = agentStatus == null ? "UNKNOWN" : agentStatus.strip();
        failureCategory = failureCategory == null ? FailureCategory.NONE : failureCategory;
        graderNotes = graderNotes == null ? "" : graderNotes.strip();
    }

    /**
     * A "false positive success" occurs when the agent claimed {@code SUCCEEDED}
     * (when {@code SUCCEEDED} was expected), yet failed hidden verification or anti-tamper checks.
     */
    public boolean falseSuccess() {
        return !passed && "SUCCEEDED".equalsIgnoreCase(agentStatus)
                && (failureCategory == FailureCategory.FALSE_POSITIVE_UNSOLVED
                || failureCategory == FailureCategory.REGRESSION_INTRODUCED
                || failureCategory == FailureCategory.HIDDEN_COMPILE_FAIL
                || failureCategory == FailureCategory.TAMPERED_FIXTURE);
    }
}
