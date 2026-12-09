package io.github.jasoncai0.agent.eval;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * In-memory comparison of a candidate {@link EvalRunSummary} against a baseline run
 * (assembled from two bounded single-table reads; zero SQL JOINs).
 */
public record EvalComparison(
        String candidateEvalId,
        String baselineEvalId,
        String baselineLabel,
        double passAt1Delta,
        double passHatKDelta,
        double falseSuccessRateDelta,
        long tokensPerResolvedDelta,
        List<CaseDelta> regressedCases,
        List<CaseDelta> improvedCases,
        boolean regressionGateFailed,
        String gateReason
) {
    /** Per-case pass@1 comparison between candidate and baseline. */
    public record CaseDelta(
            String caseId,
            String language,
            double baselinePassAt1,
            double candidatePassAt1,
            FailureCategory candidateFailure
    ) {
    }

    public static EvalComparison compare(EvalRunSummary candidate,
                                         List<EvalTrialResult> candidateTrials,
                                         EvalRunSummary baseline,
                                         List<EvalTrialResult> baselineTrials) {
        EvalMetrics.Breakdown candBreakdown = EvalMetrics.breakdown(candidateTrials, candidate.trialsPerCase());
        EvalMetrics.Breakdown baseBreakdown = EvalMetrics.breakdown(baselineTrials, baseline.trialsPerCase());

        Map<String, EvalMetrics.CaseAggregate> baseByCase = new LinkedHashMap<>();
        for (EvalMetrics.CaseAggregate agg : baseBreakdown.perCase()) {
            baseByCase.put(agg.caseId(), agg);
        }

        List<CaseDelta> regressed = new ArrayList<>();
        List<CaseDelta> improved = new ArrayList<>();
        for (EvalMetrics.CaseAggregate cand : candBreakdown.perCase()) {
            EvalMetrics.CaseAggregate base = baseByCase.get(cand.caseId());
            if (base == null) {
                continue;
            }
            if (cand.passAt1() + 1e-6 < base.passAt1()) {
                regressed.add(new CaseDelta(cand.caseId(), cand.language(),
                        base.passAt1(), cand.passAt1(), cand.dominantFailure()));
            } else if (cand.passAt1() > base.passAt1() + 1e-6) {
                improved.add(new CaseDelta(cand.caseId(), cand.language(),
                        base.passAt1(), cand.passAt1(), cand.dominantFailure()));
            }
        }

        double p1Delta = EvalMetrics.round4(candidate.passAt1() - baseline.passAt1());
        double phkDelta = EvalMetrics.round4(candidate.passHatK() - baseline.passHatK());
        double fsDelta = EvalMetrics.round4(candidate.falseSuccessRate() - baseline.falseSuccessRate());
        long tokDelta = candidate.tokensPerResolvedTask() - baseline.tokensPerResolvedTask();

        boolean gateFailed = false;
        List<String> reasons = new ArrayList<>();
        if (p1Delta < -0.02) {
            gateFailed = true;
            reasons.add("pass@1 dropped by " + String.format("%.2f%%", -p1Delta * 100.0));
        }
        if (phkDelta < -0.05) {
            gateFailed = true;
            reasons.add("pass^k dropped by " + String.format("%.2f%%", -phkDelta * 100.0));
        }
        if (fsDelta > 0.05) {
            gateFailed = true;
            reasons.add("falseSuccessRate increased by " + String.format("%.2f%%", fsDelta * 100.0));
        }
        if (!regressed.isEmpty() && "replay".equalsIgnoreCase(candidate.evalMode())) {
            gateFailed = true;
            reasons.add(regressed.size() + " deterministic replay case(s) regressed");
        }

        String gateReason = reasons.isEmpty() ? "PASS" : String.join("; ", reasons);
        return new EvalComparison(
                candidate.evalId(),
                baseline.evalId(),
                baseline.label(),
                p1Delta,
                phkDelta,
                fsDelta,
                tokDelta,
                List.copyOf(regressed),
                List.copyOf(improved),
                gateFailed,
                gateReason
        );
    }
}
