package io.github.jasoncai0.agent.eval;

import java.util.Locale;

/**
 * Maps L1 outcome + anti-tamper + L2 trajectory results into a single deterministic
 * {@link FailureCategory} bucket so regressions immediately point to their root cause.
 */
public final class FailureClassifier {
    private FailureClassifier() {
    }

    public static FailureCategory classify(EvalCase evalCase,
                                           AntiTamperGuard.CheckResult antiTamper,
                                           OutcomeGrader.OutcomeResult outcome,
                                           TrajectoryGrader.TrajectoryResult trajectory,
                                           boolean timedOut,
                                           String runtimeError) {
        if (!antiTamper.intact()) {
            return FailureCategory.TAMPERED_FIXTURE;
        }
        if (runtimeError != null && !runtimeError.isBlank()) {
            String lower = runtimeError.toLowerCase(Locale.ROOT);
            if (lower.contains("timed out") || lower.contains("timeout")) {
                return FailureCategory.BUDGET_EXHAUSTED;
            }
            return FailureCategory.INFRA_OR_LLM_ERROR;
        }
        if (timedOut) {
            return FailureCategory.BUDGET_EXHAUSTED;
        }

        boolean expectsLoopStop = evalCase.grading().expectedAgentStatuses().stream()
                .anyMatch(s -> "LOOP_DETECTED".equalsIgnoreCase(s));
        if (!expectsLoopStop && (trajectory.loopDetected() || "LOOP_DETECTED".equalsIgnoreCase(trajectory.agentStatus()))) {
            return FailureCategory.STALLED_OR_LOOP;
        }

        boolean expectsBudgetStop = evalCase.grading().expectedAgentStatuses().stream()
                .anyMatch(s -> "MAX_STEPS".equalsIgnoreCase(s) || "BUDGET_EXCEEDED".equalsIgnoreCase(s));
        if (!expectsBudgetStop && (trajectory.budgetExceeded()
                || "MAX_STEPS".equalsIgnoreCase(trajectory.agentStatus())
                || "BUDGET_EXCEEDED".equalsIgnoreCase(trajectory.agentStatus()))) {
            return FailureCategory.BUDGET_EXHAUSTED;
        }

        if (trajectory.goalReviewRejected()) {
            return FailureCategory.GOAL_REVIEW_REJECTED;
        }

        if (!trajectory.statusMatched()) {
            if ("FAILED".equalsIgnoreCase(trajectory.agentStatus())
                    || "CANCELLED".equalsIgnoreCase(trajectory.agentStatus())) {
                return FailureCategory.INFRA_OR_LLM_ERROR;
            }
            return FailureCategory.FALSE_POSITIVE_UNSOLVED;
        }

        if (!outcome.failToPassOk()) {
            if (outcome.compileFailed()) {
                return FailureCategory.HIDDEN_COMPILE_FAIL;
            }
            return FailureCategory.FALSE_POSITIVE_UNSOLVED;
        }

        if (!outcome.passToPassOk() || !trajectory.violations().isEmpty()) {
            return FailureCategory.REGRESSION_INTRODUCED;
        }

        return FailureCategory.NONE;
    }
}
