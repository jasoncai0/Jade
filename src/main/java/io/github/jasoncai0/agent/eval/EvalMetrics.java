package io.github.jasoncai0.agent.eval;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Computes unbiased {@code pass@k}, {@code pass^k} (tau-bench reliability metric),
 * false-positive success rate, latency/step percentiles, and per-language / failure breakdowns.
 */
public final class EvalMetrics {
    private EvalMetrics() {
    }

    public record CaseAggregate(
            String caseId,
            String category,
            String language,
            int trials,
            int passed,
            double passAt1,
            double passAtK,
            double passHatK,
            FailureCategory dominantFailure
    ) {
    }

    public record Breakdown(
            List<CaseAggregate> perCase,
            Map<String, Double> passAt1ByLanguage,
            Map<String, Double> passAt1ByCategory,
            Map<String, Integer> failureCounts
    ) {
    }

    /**
     * Unbiased combinatorial estimator from Chen et al. (HumanEval):
     * {@code pass@k = 1 - C(n - c, k) / C(n, k)}.
     */
    public static double passAtK(int n, int c, int k) {
        if (n <= 0 || k <= 0 || c <= 0) {
            return 0.0;
        }
        int effK = Math.min(k, n);
        if (n - c < effK) {
            return 1.0;
        }
        double prod = 1.0;
        for (int i = 0; i < effK; i++) {
            prod *= (double) (n - c - i) / (double) (n - i);
        }
        return round4(Math.max(0.0, Math.min(1.0, 1.0 - prod)));
    }

    /**
     * Reliability estimator from Yao et al. (tau-bench):
     * probability that all {@code k} independent trials succeed = {@code (c / n)^k}.
     */
    public static double passHatK(int n, int c, int k) {
        if (n <= 0 || k <= 0 || c <= 0) {
            return 0.0;
        }
        double p = (double) c / (double) n;
        return round4(Math.pow(p, k));
    }

    public static EvalRunSummary summarize(String evalId,
                                           String suiteName,
                                           String label,
                                           String evalMode,
                                           String gitSha,
                                           String model,
                                           String sandboxBackend,
                                           int trialsPerCase,
                                           List<EvalTrialResult> trials,
                                           long createdAtMs) {
        List<EvalTrialResult> safe = trials == null ? List.of() : trials;
        int k = Math.max(1, trialsPerCase);
        Map<String, List<EvalTrialResult>> byCase = groupByCase(safe);
        int totalCases = byCase.size();
        int totalTrials = safe.size();
        int passedTrials = 0;
        int agentSucceededTrials = 0;
        int falseSuccessTrials = 0;
        long totalTokens = 0L;
        List<Integer> steps = new ArrayList<>();
        List<Long> durations = new ArrayList<>();

        for (EvalTrialResult t : safe) {
            if (t.passed()) {
                passedTrials++;
            }
            if ("SUCCEEDED".equalsIgnoreCase(t.agentStatus())) {
                agentSucceededTrials++;
            }
            if (t.falseSuccess()) {
                falseSuccessTrials++;
            }
            totalTokens += Math.max(0L, t.totalTokens());
            steps.add(Math.max(0, t.steps()));
            durations.add(Math.max(0L, t.durationMs()));
        }

        int resolvedCases = 0;
        double sumPassAt1 = 0.0;
        double sumPassAtK = 0.0;
        double sumPassHatK = 0.0;

        for (List<EvalTrialResult> group : byCase.values()) {
            int n = group.size();
            int c = (int) group.stream().filter(EvalTrialResult::passed).count();
            if (c > 0) {
                resolvedCases++;
            }
            sumPassAt1 += passAtK(n, c, 1);
            sumPassAtK += passAtK(n, c, Math.min(k, n));
            sumPassHatK += passHatK(n, c, Math.min(k, n));
        }

        double meanPassAt1 = totalCases == 0 ? 0.0 : round4(sumPassAt1 / totalCases);
        double meanPassAtK = totalCases == 0 ? 0.0 : round4(sumPassAtK / totalCases);
        double meanPassHatK = totalCases == 0 ? 0.0 : round4(sumPassHatK / totalCases);
        double falseSuccessRate = agentSucceededTrials == 0
                ? 0.0
                : round4((double) falseSuccessTrials / (double) agentSucceededTrials);

        int p50Steps = percentileInt(steps, 0.50);
        long p50DurationMs = percentileLong(durations, 0.50);
        long p95DurationMs = percentileLong(durations, 0.95);
        long tokensPerResolved = passedTrials == 0 ? totalTokens : (totalTokens / passedTrials);

        return new EvalRunSummary(
                evalId,
                suiteName,
                label,
                evalMode,
                gitSha,
                model,
                sandboxBackend,
                k,
                totalCases,
                totalTrials,
                passedTrials,
                resolvedCases,
                meanPassAt1,
                meanPassAtK,
                meanPassHatK,
                falseSuccessRate,
                p50Steps,
                p50DurationMs,
                p95DurationMs,
                totalTokens,
                tokensPerResolved,
                createdAtMs
        );
    }

    public static Breakdown breakdown(List<EvalTrialResult> trials, int trialsPerCase) {
        List<EvalTrialResult> safe = trials == null ? List.of() : trials;
        int k = Math.max(1, trialsPerCase);
        Map<String, List<EvalTrialResult>> byCase = groupByCase(safe);
        List<CaseAggregate> perCase = new ArrayList<>();
        Map<String, List<Double>> langScores = new LinkedHashMap<>();
        Map<String, List<Double>> catScores = new LinkedHashMap<>();
        Map<String, Integer> failureCounts = new LinkedHashMap<>();

        for (Map.Entry<String, List<EvalTrialResult>> entry : byCase.entrySet()) {
            List<EvalTrialResult> group = entry.getValue();
            EvalTrialResult first = group.get(0);
            int n = group.size();
            int c = (int) group.stream().filter(EvalTrialResult::passed).count();
            double p1 = passAtK(n, c, 1);
            double pk = passAtK(n, c, Math.min(k, n));
            double phk = passHatK(n, c, Math.min(k, n));
            FailureCategory dom = group.stream()
                    .map(EvalTrialResult::failureCategory)
                    .filter(f -> f != FailureCategory.NONE)
                    .findFirst()
                    .orElse(FailureCategory.NONE);
            perCase.add(new CaseAggregate(first.caseId(), first.category(), first.language(),
                    n, c, p1, pk, phk, dom));
            langScores.computeIfAbsent(first.language(), x -> new ArrayList<>()).add(p1);
            catScores.computeIfAbsent(first.category(), x -> new ArrayList<>()).add(p1);
        }

        for (EvalTrialResult t : safe) {
            if (!t.passed() && t.failureCategory() != FailureCategory.NONE) {
                failureCounts.merge(t.failureCategory().name(), 1, Integer::sum);
            }
        }

        perCase.sort(Comparator.comparing(CaseAggregate::category).thenComparing(CaseAggregate::caseId));
        return new Breakdown(
                List.copyOf(perCase),
                meanMap(langScores),
                meanMap(catScores),
                Map.copyOf(failureCounts)
        );
    }

    private static Map<String, List<EvalTrialResult>> groupByCase(List<EvalTrialResult> trials) {
        Map<String, List<EvalTrialResult>> byCase = new LinkedHashMap<>();
        for (EvalTrialResult t : trials) {
            byCase.computeIfAbsent(t.caseId(), id -> new ArrayList<>()).add(t);
        }
        return byCase;
    }

    private static Map<String, Double> meanMap(Map<String, List<Double>> groups) {
        Map<String, Double> out = new LinkedHashMap<>();
        for (Map.Entry<String, List<Double>> e : groups.entrySet()) {
            double avg = e.getValue().stream().mapToDouble(Double::doubleValue).average().orElse(0.0);
            out.put(e.getKey(), round4(avg));
        }
        return Map.copyOf(out);
    }

    static int percentileInt(List<Integer> values, double quantile) {
        if (values == null || values.isEmpty()) return 0;
        List<Integer> sorted = new ArrayList<>(values);
        sorted.sort(Integer::compareTo);
        int idx = Math.min(sorted.size() - 1, Math.max(0, (int) Math.ceil(quantile * sorted.size()) - 1));
        return sorted.get(idx);
    }

    static long percentileLong(List<Long> values, double quantile) {
        if (values == null || values.isEmpty()) return 0L;
        List<Long> sorted = new ArrayList<>(values);
        sorted.sort(Long::compareTo);
        int idx = Math.min(sorted.size() - 1, Math.max(0, (int) Math.ceil(quantile * sorted.size()) - 1));
        return sorted.get(idx);
    }

    static double round4(double v) {
        return Math.round(v * 10_000.0) / 10_000.0;
    }
}
