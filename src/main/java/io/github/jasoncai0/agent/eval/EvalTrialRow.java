package io.github.jasoncai0.agent.eval;

/** MyBatis scalar row for {@code jade_eval_trials} (zero JSON columns). */
public final class EvalTrialRow {
    public String evalId;
    public String caseId;
    public String category;
    public String language;
    public int trialNo;
    public int passed;
    public String agentStatus;
    public String failureCategory;
    public int steps;
    public int toolCalls;
    public int toolErrors;
    public int compactions;
    public long promptTokens;
    public long completionTokens;
    public long totalTokens;
    public long timeToFirstEditMs;
    public long durationMs;
    public String graderNotes;
}
