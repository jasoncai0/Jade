package io.github.jasoncai0.agent.eval;

import io.github.jasoncai0.agent.config.Log;
import io.github.jasoncai0.agent.config.MysqlSettings;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Creates an {@link EvalStore} writing durable local reports ({@link FileEvalStore})
 * and indexing structured metrics in MySQL ({@link MySqlEvalStore}) when configured.
 */
public final class EvalStores {
    private EvalStores() {
    }

    public static EvalStore create(MysqlSettings mysql, Path workspacesDir) {
        FileEvalStore fileStore = new FileEvalStore(workspacesDir);
        if (mysql == null) {
            return fileStore;
        }
        try {
            MySqlEvalStore mysqlStore = new MySqlEvalStore(mysql);
            return new CompositeEvalStore(mysqlStore, fileStore);
        } catch (RuntimeException e) {
            Log.warn("eval.mysql_unavailable", Map.of("reason", String.valueOf(e.getMessage())));
            return fileStore;
        }
    }

    private static final class CompositeEvalStore implements EvalStore {
        private final MySqlEvalStore primary;
        private final FileEvalStore archive;

        CompositeEvalStore(MySqlEvalStore primary, FileEvalStore archive) {
            this.primary = primary;
            this.archive = archive;
        }

        @Override
        public void saveRun(EvalRunSummary summary, List<EvalTrialResult> trials) {
            archive.saveRun(summary, trials);
            primary.saveRun(summary, trials);
        }

        @Override
        public List<EvalRunSummary> listRuns(String suiteName, int limit) {
            List<EvalRunSummary> dbRuns = primary.listRuns(suiteName, limit);
            return dbRuns.isEmpty() ? archive.listRuns(suiteName, limit) : dbRuns;
        }

        @Override
        public Optional<EvalRunSummary> findRun(String evalId) {
            Optional<EvalRunSummary> db = primary.findRun(evalId);
            return db.isPresent() ? db : archive.findRun(evalId);
        }

        @Override
        public List<EvalTrialResult> listTrials(String evalId, int limit) {
            List<EvalTrialResult> dbTrials = primary.listTrials(evalId, limit);
            return dbTrials.isEmpty() ? archive.listTrials(evalId, limit) : dbTrials;
        }

        @Override
        public void close() {
            primary.close();
            archive.close();
        }
    }
}
