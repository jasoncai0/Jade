package io.github.jasoncai0.agent.eval;

/** MyBatis scalar row for {@code jade_eval_runs} (zero JSON columns). */
public final class EvalRunRow {
    public String evalId;
    public String suiteName;
    public String label;
    public String evalMode;
    public String gitSha;
    public String model;
    public String sandboxBackend;
    public int trialsPerCase;
    public int totalCases;
    public int totalTrials;
    public int passedTrials;
    public int resolvedCases;
    public double passAt1;
    public double passAtK;
    public double passHatK;
    public double falseSuccessRate;
    public int p50Steps;
    public long p50DurationMs;
    public long p95DurationMs;
    public long totalTokens;
    public long tokensPerResolvedTask;
    public long createdAtMs;
}
