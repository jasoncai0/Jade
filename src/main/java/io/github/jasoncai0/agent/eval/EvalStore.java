package io.github.jasoncai0.agent.eval;

import java.util.List;
import java.util.Optional;

/**
 * Persistence contract for {@code Jade Eval} run headers and trial records.
 * Implementations avoid SQL JOINs, JSON business columns, and N+1 queries.
 */
public interface EvalStore extends AutoCloseable {
    void saveRun(EvalRunSummary summary, List<EvalTrialResult> trials);

    List<EvalRunSummary> listRuns(String suiteName, int limit);

    default List<EvalRunSummary> listRuns(int limit) {
        return listRuns("", limit);
    }

    Optional<EvalRunSummary> findRun(String evalId);

    List<EvalTrialResult> listTrials(String evalId, int limit);

    default List<EvalTrialResult> listTrials(String evalId) {
        return listTrials(evalId, 1_000);
    }

    @Override
    default void close() {
        // no-op
    }
}
