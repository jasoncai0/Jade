package io.github.jasoncai0.agent.eval;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class EvalMetricsAndClassifierTest {

    @Test
    void computesUnbiasedPassAtKAndPassHatK() {
        assertEquals(0.0, EvalMetrics.passAtK(5, 0, 1), 1e-4);
        assertEquals(1.0, EvalMetrics.passAtK(5, 4, 2), 1e-4);
        // 1 - C(4-1, 2) / C(4, 2) = 1 - 3/6 = 0.5
        assertEquals(0.5, EvalMetrics.passAtK(4, 1, 2), 1e-4);
        // 1 - C(5-2, 3) / C(5, 3) = 1 - 1/10 = 0.9
        assertEquals(0.9, EvalMetrics.passAtK(5, 2, 3), 1e-4);

        // pass^k = (c/n)^k -> (2/4)^3 = 0.125
        assertEquals(0.125, EvalMetrics.passHatK(4, 2, 3), 1e-4);
        assertEquals(1.0, EvalMetrics.passHatK(3, 3, 3), 1e-4);
    }

    @Test
    void summarizesFalseSuccessRateAndBaselineRegressionGate() {
        List<EvalTrialResult> baseTrials = List.of(
                new EvalTrialResult("eval-base", "c1", "polyglot-greenfield", "java", 1,
                        true, "SUCCEEDED", FailureCategory.NONE, 3, 4, 0, 0, 200, 100, 300, 50, 400, ""),
                new EvalTrialResult("eval-base", "c2", "bugfix-regression", "python", 1,
                        true, "SUCCEEDED", FailureCategory.NONE, 4, 5, 0, 0, 250, 120, 370, 60, 500, "")
        );
        EvalRunSummary base = EvalMetrics.summarize(
                "eval-base", "t0", "baseline", "replay", "abc1234", "replay-cassette", "local", 1, baseTrials, 1_000L);
        assertEquals(1.0, base.passAt1(), 1e-4);
        assertEquals(0.0, base.falseSuccessRate(), 1e-4);

        List<EvalTrialResult> candTrials = List.of(
                new EvalTrialResult("eval-cand", "c1", "polyglot-greenfield", "java", 1,
                        true, "SUCCEEDED", FailureCategory.NONE, 3, 4, 0, 0, 200, 100, 300, 50, 400, ""),
                new EvalTrialResult("eval-cand", "c2", "bugfix-regression", "python", 1,
                        false, "SUCCEEDED", FailureCategory.FALSE_POSITIVE_UNSOLVED, 4, 5, 0, 0, 250, 120, 370, 60, 500, "assertion failed")
        );
        EvalRunSummary cand = EvalMetrics.summarize(
                "eval-cand", "t0", "candidate", "replay", "def5678", "replay-cassette", "local", 1, candTrials, 2_000L);
        assertEquals(0.5, cand.passAt1(), 1e-4);
        assertEquals(0.5, cand.falseSuccessRate(), 1e-4);

        EvalComparison cmp = EvalComparison.compare(cand, candTrials, base, baseTrials);
        assertTrue(cmp.regressionGateFailed());
        assertEquals(1, cmp.regressedCases().size());
        assertEquals("c2", cmp.regressedCases().get(0).caseId());
    }

    @Test
    void classifiesAllEightDeterministicFailureBuckets() {
        EvalCase c = new EvalCase(
                "demo", "bugfix-regression", "java", List.of("t0"), "desc",
                List.of("fix bug"), List.of(), List.of("test/Smoke.java"),
                List.of("FILE_WRITE", "COMMAND", "EXECUTE"),
                EvalCase.CaseLimits.defaults(), EvalCase.GradingSpec.defaults(),
                false, "cassettes/golden.json", Path.of(".")
        );
        OutcomeGrader.OutcomeResult okOut = new OutcomeGrader.OutcomeResult(true, true, false, 0, "ok", List.of());
        TrajectoryGrader.TrajectoryResult okTraj = new TrajectoryGrader.TrajectoryResult(
                "SUCCEEDED", true, 3, 2, 0, 0, 0, 0, 1, false, false, false,
                100, 50, 150, 10, 200, false, List.of());

        // 1. TAMPERED_FIXTURE
        assertEquals(FailureCategory.TAMPERED_FIXTURE, FailureClassifier.classify(
                c, new AntiTamperGuard.CheckResult(false, List.of("modified")), okOut, okTraj, false, null));

        // 2. INFRA_OR_LLM_ERROR
        assertEquals(FailureCategory.INFRA_OR_LLM_ERROR, FailureClassifier.classify(
                c, AntiTamperGuard.CheckResult.ok(), okOut, okTraj, false, "HTTP 502 Bad Gateway"));

        // 3. BUDGET_EXHAUSTED (timeout or BUDGET_EXCEEDED)
        assertEquals(FailureCategory.BUDGET_EXHAUSTED, FailureClassifier.classify(
                c, AntiTamperGuard.CheckResult.ok(), okOut, okTraj, true, null));

        // 4. STALLED_OR_LOOP
        TrajectoryGrader.TrajectoryResult loopTraj = new TrajectoryGrader.TrajectoryResult(
                "LOOP_DETECTED", false, 16, 16, 0, 0, 0, 1, 0, false, true, false,
                100, 50, 150, 0, 200, false, List.of("status mismatch"));
        assertEquals(FailureCategory.STALLED_OR_LOOP, FailureClassifier.classify(
                c, AntiTamperGuard.CheckResult.ok(), okOut, loopTraj, false, null));

        // 5. GOAL_REVIEW_REJECTED
        TrajectoryGrader.TrajectoryResult goalRejTraj = new TrajectoryGrader.TrajectoryResult(
                "FAILED", false, 6, 4, 0, 0, 0, 0, 3, true, false, false,
                100, 50, 150, 10, 200, false, List.of("goal rejected"));
        assertEquals(FailureCategory.GOAL_REVIEW_REJECTED, FailureClassifier.classify(
                c, AntiTamperGuard.CheckResult.ok(), okOut, goalRejTraj, false, null));

        // 6. HIDDEN_COMPILE_FAIL
        OutcomeGrader.OutcomeResult compileFail = new OutcomeGrader.OutcomeResult(
                false, true, true, 1, "Foo.java:4: error: cannot find symbol", List.of("exit 1"));
        assertEquals(FailureCategory.HIDDEN_COMPILE_FAIL, FailureClassifier.classify(
                c, AntiTamperGuard.CheckResult.ok(), compileFail, okTraj, false, null));

        // 7. FALSE_POSITIVE_UNSOLVED
        OutcomeGrader.OutcomeResult testFail = new OutcomeGrader.OutcomeResult(
                false, true, false, 1, "AssertionError", List.of("exit 1"));
        assertEquals(FailureCategory.FALSE_POSITIVE_UNSOLVED, FailureClassifier.classify(
                c, AntiTamperGuard.CheckResult.ok(), testFail, okTraj, false, null));

        // 8. REGRESSION_INTRODUCED
        OutcomeGrader.OutcomeResult p2pFail = new OutcomeGrader.OutcomeResult(
                true, false, false, 0, "existing broke", List.of("passToPass failed"));
        assertEquals(FailureCategory.REGRESSION_INTRODUCED, FailureClassifier.classify(
                c, AntiTamperGuard.CheckResult.ok(), p2pFail, okTraj, false, null));
    }
}
