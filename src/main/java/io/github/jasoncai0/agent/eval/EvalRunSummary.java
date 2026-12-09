package io.github.jasoncai0.agent.eval;

/** Immutable aggregate header for one evaluation run (typed scalar fields only). */
public record EvalRunSummary(
        String evalId,
        String suiteName,
        String label,
        String evalMode,
        String gitSha,
        String model,
        String sandboxBackend,
        int trialsPerCase,
        int totalCases,
        int totalTrials,
        int passedTrials,
        int resolvedCases,
        double passAt1,
        double passAtK,
        double passHatK,
        double falseSuccessRate,
        int p50Steps,
        long p50DurationMs,
        long p95DurationMs,
        long totalTokens,
        long tokensPerResolvedTask,
        long createdAtMs
) {
    public EvalRunSummary {
        evalId = evalId == null ? "" : evalId.strip();
        suiteName = suiteName == null ? "all" : suiteName.strip();
        label = label == null ? "" : label.strip();
        evalMode = evalMode == null ? "live" : evalMode.strip();
        gitSha = gitSha == null ? "unknown" : gitSha.strip();
        model = model == null ? "" : model.strip();
        sandboxBackend = sandboxBackend == null ? "local" : sandboxBackend.strip();
    }
}
