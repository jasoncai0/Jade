package io.github.jasoncai0.agent.eval;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/** Renders terminal tables and durable Markdown reports for {@code Jade Eval} runs. */
public final class EvalReportRenderer {
    private EvalReportRenderer() {
    }

    public static String renderMarkdown(EvalRunSummary summary,
                                        List<EvalTrialResult> trials,
                                        EvalComparison comparison) {
        EvalMetrics.Breakdown breakdown = EvalMetrics.breakdown(trials, summary.trialsPerCase());
        StringBuilder sb = new StringBuilder();
        sb.append("# Jade Eval Report — `").append(summary.evalId()).append("`\n\n");
        sb.append("- **Suite**: `").append(summary.suiteName()).append("`\n");
        if (!summary.label().isEmpty()) {
            sb.append("- **Label**: `").append(summary.label()).append("`\n");
        }
        sb.append("- **Mode**: `").append(summary.evalMode()).append("` | **Sandbox**: `")
                .append(summary.sandboxBackend()).append("` | **Model**: `").append(summary.model()).append("`\n");
        sb.append("- **Git SHA**: `").append(summary.gitSha()).append("` | **Created**: `")
                .append(Instant.ofEpochMilli(summary.createdAtMs())).append("`\n\n");

        sb.append("## Headline Metrics\n\n");
        sb.append("| Metric | Value |\n|---|---|\n");
        sb.append("| Cases Resolved | ").append(summary.resolvedCases()).append(" / ").append(summary.totalCases()).append(" |\n");
        sb.append("| Trials Passed | ").append(summary.passedTrials()).append(" / ").append(summary.totalTrials())
                .append(" (k=").append(summary.trialsPerCase()).append(") |\n");
        sb.append("| `pass@1` | ").append(pct(summary.passAt1())).append(" |\n");
        sb.append("| `pass@").append(summary.trialsPerCase()).append("` | ").append(pct(summary.passAtK())).append(" |\n");
        sb.append("| `pass^").append(summary.trialsPerCase()).append("` | ").append(pct(summary.passHatK())).append(" |\n");
        sb.append("| False Success Rate | ").append(pct(summary.falseSuccessRate())).append(" |\n");
        sb.append("| P50 Turns | ").append(summary.p50Steps()).append(" |\n");
        sb.append("| P50 / P95 Duration | ").append(summary.p50DurationMs()).append(" ms / ")
                .append(summary.p95DurationMs()).append(" ms |\n");
        sb.append("| Total Tokens / Tokens per Resolved | ").append(summary.totalTokens())
                .append(" / ").append(summary.tokensPerResolvedTask()).append(" |\n\n");

        if (comparison != null) {
            sb.append("## Baseline Comparison vs `").append(comparison.baselineEvalId()).append("`\n\n");
            sb.append("- **Gate Status**: `").append(comparison.regressionGateFailed() ? "FAIL" : "PASS")
                    .append("` (").append(comparison.gateReason()).append(")\n");
            sb.append("- **Δ pass@1**: ").append(signedPct(comparison.passAt1Delta()))
                    .append(" | **Δ pass^k**: ").append(signedPct(comparison.passHatKDelta()))
                    .append(" | **Δ False Success**: ").append(signedPct(comparison.falseSuccessRateDelta()))
                    .append("\n\n");
        }

        if (!breakdown.passAt1ByLanguage().isEmpty()) {
            sb.append("## Language Breakdown\n\n| Language | pass@1 |\n|---|---|\n");
            for (Map.Entry<String, Double> e : breakdown.passAt1ByLanguage().entrySet()) {
                sb.append("| `").append(e.getKey()).append("` | ").append(pct(e.getValue())).append(" |\n");
            }
            sb.append("\n");
        }

        if (!breakdown.failureCounts().isEmpty()) {
            sb.append("## Failure Taxonomy\n\n| Failure Category | Trials |\n|---|---|\n");
            for (Map.Entry<String, Integer> e : breakdown.failureCounts().entrySet()) {
                sb.append("| `").append(e.getKey()).append("` | ").append(e.getValue()).append(" |\n");
            }
            sb.append("\n");
        }

        sb.append("## Trial Results\n\n");
        sb.append("| Case | Category | Lang | Trial | Result | Agent Status | Failure Bucket | Steps | Tools (Err) | Tokens | Duration |\n");
        sb.append("|---|---|---|---:|---|---|---|---:|---:|---:|---:|\n");
        for (EvalTrialResult t : trials) {
            sb.append("| `").append(t.caseId()).append("` | ")
                    .append(t.category()).append(" | ")
                    .append(t.language()).append(" | ")
                    .append(t.trialNo()).append(" | ")
                    .append(t.passed() ? "PASS" : "FAIL").append(" | `")
                    .append(t.agentStatus()).append("` | `")
                    .append(t.failureCategory().name()).append("` | ")
                    .append(t.steps()).append(" | ")
                    .append(t.toolCalls()).append(" (").append(t.toolErrors()).append(") | ")
                    .append(t.totalTokens()).append(" | ")
                    .append(t.durationMs()).append(" ms |\n");
        }
        return sb.toString();
    }

    public static String renderCliSummary(EvalRunSummary summary,
                                          List<EvalTrialResult> trials,
                                          EvalComparison comparison,
                                          String reportDir) {
        StringBuilder sb = new StringBuilder();
        sb.append("\n================================================================================\n");
        sb.append("Jade Eval Summary  ").append(summary.evalId());
        if (!summary.label().isEmpty()) {
            sb.append("  [").append(summary.label()).append("]");
        }
        sb.append("\n--------------------------------------------------------------------------------\n");
        sb.append(String.format("Suite: %-16s  Mode: %-8s  Sandbox: %-8s  Model: %s%n",
                summary.suiteName(), summary.evalMode(), summary.sandboxBackend(), summary.model()));
        sb.append(String.format("Cases: %d/%d resolved   Trials: %d/%d passed (k=%d)%n",
                summary.resolvedCases(), summary.totalCases(),
                summary.passedTrials(), summary.totalTrials(), summary.trialsPerCase()));
        sb.append(String.format("pass@1: %-8s  pass@%d: %-8s  pass^%d: %-8s  FalseSuccess: %s%n",
                pct(summary.passAt1()), summary.trialsPerCase(), pct(summary.passAtK()),
                summary.trialsPerCase(), pct(summary.passHatK()), pct(summary.falseSuccessRate())));
        sb.append(String.format("P50 Steps: %-5d  P50/P95 Latency: %d ms / %d ms   Tokens/Resolved: %d%n",
                summary.p50Steps(), summary.p50DurationMs(), summary.p95DurationMs(),
                summary.tokensPerResolvedTask()));
        if (comparison != null) {
            sb.append("--------------------------------------------------------------------------------\n");
            sb.append(String.format("Baseline %-18s  Δpass@1=%s  Δpass^k=%s  Gate=%s (%s)%n",
                    comparison.baselineEvalId(),
                    signedPct(comparison.passAt1Delta()),
                    signedPct(comparison.passHatKDelta()),
                    comparison.regressionGateFailed() ? "FAIL" : "PASS",
                    comparison.gateReason()));
        }
        sb.append("--------------------------------------------------------------------------------\n");
        for (EvalTrialResult t : trials) {
            sb.append(String.format("  [%-4s] %-38s (#%d) %-13s %-22s %2d steps %5d ms%n",
                    t.passed() ? "PASS" : "FAIL",
                    t.caseId(),
                    t.trialNo(),
                    t.agentStatus(),
                    t.failureCategory().name(),
                    t.steps(),
                    t.durationMs()));
            if (!t.passed() && !t.graderNotes().isBlank()) {
                String firstNote = t.graderNotes().lines().findFirst().orElse("");
                if (firstNote.length() > 110) {
                    firstNote = firstNote.substring(0, 110) + "...";
                }
                sb.append("         note: ").append(firstNote).append('\n');
            }
        }
        if (reportDir != null && !reportDir.isBlank()) {
            sb.append("Report saved to: ").append(reportDir).append('\n');
        }
        sb.append("================================================================================\n");
        return sb.toString();
    }

    private static String pct(double value) {
        return String.format("%.1f%%", value * 100.0);
    }

    private static String signedPct(double delta) {
        return String.format("%+.1f%%", delta * 100.0);
    }
}
