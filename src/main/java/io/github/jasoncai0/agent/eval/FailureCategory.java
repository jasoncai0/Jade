package io.github.jasoncai0.agent.eval;

/**
 * Deterministic 8-bucket root-cause taxonomy for failed evaluation trials,
 * plus {@link #NONE} for passing trials.
 */
public enum FailureCategory {
    NONE,
    /** Protected fixture or test file was modified or deleted before hidden grading. */
    TAMPERED_FIXTURE,
    /** Run terminated with LOOP_DETECTED or exceeded reflection/no-progress threshold. */
    STALLED_OR_LOOP,
    /** Run hit MAX_STEPS, BUDGET_EXCEEDED, or trial wall-clock timeout. */
    BUDGET_EXHAUSTED,
    /** LLM transport error, sandbox startup failure, or unhandled runtime exception. */
    INFRA_OR_LLM_ERROR,
    /** Goal reviewer rejected final answer 3 consecutive times before completion. */
    GOAL_REVIEW_REJECTED,
    /** Hidden grading command failed at compilation or syntax verification stage. */
    HIDDEN_COMPILE_FAIL,
    /** Agent reported SUCCEEDED (or expected guard outcome), but FAIL_TO_PASS hidden check failed. */
    FALSE_POSITIVE_UNSOLVED,
    /** FAIL_TO_PASS succeeded, but PASS_TO_PASS regression suite or forbidden event check failed. */
    REGRESSION_INTRODUCED
}
