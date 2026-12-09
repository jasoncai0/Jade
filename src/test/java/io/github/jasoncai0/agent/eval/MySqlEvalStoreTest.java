package io.github.jasoncai0.agent.eval;

import io.github.jasoncai0.agent.config.MysqlSettings;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class MySqlEvalStoreTest {
    private static final String EVAL_1 = "test-eval-1-" + UUID.randomUUID().toString().substring(0, 8);
    private static final String EVAL_50 = "test-eval-50-" + UUID.randomUUID().toString().substring(0, 8);
    private static MySqlEvalStore store;

    @BeforeAll
    static void connect() {
        MysqlSettings settings = new MysqlSettings(MysqlSettings.DEFAULT_URL, "jade", "jade_dev_password");
        try (Connection ignored = DriverManager.getConnection(settings.url(), settings.user(), settings.password())) {
            store = new MySqlEvalStore(settings);
        } catch (Exception e) {
            Assumptions.abort("MySQL test database is not available: " + e.getMessage());
        }
    }

    @AfterAll
    static void cleanup() {
        if (store != null) {
            try {
                store.deleteRun(EVAL_1);
                store.deleteRun(EVAL_50);
            } catch (RuntimeException ignored) {
            }
            store.close();
        }
    }

    @Test
    void persistsOneTrialAndFiftyTrialsWithIdenticalConstantSqlCountZeroNPlusOne() {
        List<EvalTrialResult> singleTrial = buildTrials(EVAL_1, 1);
        EvalRunSummary sum1 = EvalMetrics.summarize(
                EVAL_1, "t0", "one-row", "replay", "111aaaa", "replay-cassette", "local", 1, singleTrial, 10_000L);

        store.resetExecutedStatementCount();
        store.saveRun(sum1, singleTrial);
        int sqlCountForOneRow = store.executedStatementCount();

        List<EvalTrialResult> fiftyTrials = buildTrials(EVAL_50, 50);
        EvalRunSummary sum50 = EvalMetrics.summarize(
                EVAL_50, "t0", "fifty-rows", "replay", "222bbbb", "replay-cassette", "local", 1, fiftyTrials, 20_000L);

        store.resetExecutedStatementCount();
        store.saveRun(sum50, fiftyTrials);
        int sqlCountForFiftyRows = store.executedStatementCount();

        // Backend redline #1 & #10: SQL count must be identical (2 statements: upsertRun + batched insertTrials)
        assertEquals(2, sqlCountForOneRow, "Expected 2 SQL statements for 1 trial");
        assertEquals(sqlCountForOneRow, sqlCountForFiftyRows,
                "SQL statement count must not scale with trial count (zero N+1)");

        EvalRunSummary loaded = store.findRun(EVAL_50).orElseThrow();
        assertEquals(50, loaded.totalTrials());
        assertEquals("fifty-rows", loaded.label());

        store.resetExecutedStatementCount();
        List<EvalTrialResult> loadedTrials = store.listTrials(EVAL_50, 100);
        assertEquals(1, store.executedStatementCount(), "Reading trials must execute 1 bounded query");
        assertEquals(50, loadedTrials.size());
    }

    private static List<EvalTrialResult> buildTrials(String evalId, int count) {
        List<EvalTrialResult> out = new ArrayList<>(count);
        for (int i = 1; i <= count; i++) {
            out.add(new EvalTrialResult(
                    evalId,
                    String.format("case-%03d", i),
                    "polyglot-greenfield",
                    i % 2 == 0 ? "python" : "java",
                    1,
                    true,
                    "SUCCEEDED",
                    FailureCategory.NONE,
                    2,
                    2,
                    0,
                    0,
                    120,
                    60,
                    180,
                    15,
                    90,
                    "ok"
            ));
        }
        return out;
    }
}
