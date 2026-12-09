package io.github.jasoncai0.agent.eval;

import io.github.jasoncai0.agent.config.MysqlSettings;
import org.apache.ibatis.datasource.pooled.PooledDataSource;
import org.apache.ibatis.executor.statement.StatementHandler;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.plugin.Interceptor;
import org.apache.ibatis.plugin.Intercepts;
import org.apache.ibatis.plugin.Invocation;
import org.apache.ibatis.plugin.Signature;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.apache.ibatis.session.SqlSessionFactoryBuilder;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;

import java.sql.Connection;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * MySQL-backed {@link EvalStore} using parameterized MyBatis statements, batch inserts
 * (chunk size 500), bounded queries, and zero remote I/O inside DB transactions.
 */
public final class MySqlEvalStore implements EvalStore {
    private static final int MAX_RUNS_LIMIT = 200;
    private static final int MAX_TRIALS_LIMIT = 1_000;
    private static final int BATCH_CHUNK_SIZE = 500;

    private final PooledDataSource dataSource;
    private final SqlSessionFactory factory;
    private final AtomicInteger sqlStatementCounter = new AtomicInteger();

    public MySqlEvalStore(MysqlSettings settings) {
        if (settings == null || settings.url() == null || settings.url().isBlank()) {
            throw new IllegalArgumentException("MySQL settings are required");
        }
        this.dataSource = new PooledDataSource(
                "com.mysql.cj.jdbc.Driver",
                settings.url(),
                settings.user(),
                settings.password()
        );
        this.dataSource.setPoolMaximumActiveConnections(4);
        this.dataSource.setPoolMaximumIdleConnections(2);
        this.dataSource.setPoolPingEnabled(true);
        this.dataSource.setPoolPingQuery("SELECT 1");
        this.dataSource.setPoolPingConnectionsNotUsedFor(30_000);

        Configuration configuration = new Configuration(
                new Environment("jade_eval", new JdbcTransactionFactory(), dataSource));
        configuration.setMapUnderscoreToCamelCase(true);
        configuration.setDefaultStatementTimeout(10);
        configuration.addInterceptor(new SqlCountInterceptor(sqlStatementCounter));
        configuration.addMapper(EvalMapper.class);
        this.factory = new SqlSessionFactoryBuilder().build(configuration);
        try (SqlSession session = factory.openSession(true)) {
            EvalMapper mapper = session.getMapper(EvalMapper.class);
            mapper.createRunsTable();
            mapper.createTrialsTable();
        } catch (RuntimeException e) {
            dataSource.forceCloseAll();
            throw e;
        }
        sqlStatementCounter.set(0);
    }

    @Override
    public void saveRun(EvalRunSummary summary, List<EvalTrialResult> trials) {
        EvalRunRow runRow = toRunRow(summary);
        List<EvalTrialRow> trialRows = (trials == null ? List.<EvalTrialResult>of() : trials)
                .stream()
                .map(MySqlEvalStore::toTrialRow)
                .toList();
        try (SqlSession session = factory.openSession(false)) {
            EvalMapper mapper = session.getMapper(EvalMapper.class);
            mapper.upsertRun(runRow);
            for (int start = 0; start < trialRows.size(); start += BATCH_CHUNK_SIZE) {
                int end = Math.min(trialRows.size(), start + BATCH_CHUNK_SIZE);
                mapper.insertTrialsBatch(trialRows.subList(start, end));
            }
            session.commit();
        }
    }

    @Override
    public List<EvalRunSummary> listRuns(String suiteName, int limit) {
        int safeLimit = Math.max(1, Math.min(limit, MAX_RUNS_LIMIT));
        try (SqlSession session = factory.openSession(true)) {
            EvalMapper mapper = session.getMapper(EvalMapper.class);
            List<EvalRunRow> rows = (suiteName == null || suiteName.isBlank())
                    ? mapper.listAllRuns(safeLimit)
                    : mapper.listRunsBySuite(suiteName.strip(), safeLimit);
            return rows.stream().map(MySqlEvalStore::fromRunRow).toList();
        }
    }

    @Override
    public Optional<EvalRunSummary> findRun(String evalId) {
        if (evalId == null || evalId.isBlank()) {
            return Optional.empty();
        }
        try (SqlSession session = factory.openSession(true)) {
            EvalRunRow row = session.getMapper(EvalMapper.class).findRunById(evalId.strip());
            return row == null ? Optional.empty() : Optional.of(fromRunRow(row));
        }
    }

    @Override
    public List<EvalTrialResult> listTrials(String evalId, int limit) {
        if (evalId == null || evalId.isBlank()) {
            return List.of();
        }
        int safeLimit = Math.max(1, Math.min(limit, MAX_TRIALS_LIMIT));
        try (SqlSession session = factory.openSession(true)) {
            return session.getMapper(EvalMapper.class)
                    .listTrialsByEvalId(evalId.strip(), safeLimit)
                    .stream()
                    .map(MySqlEvalStore::fromTrialRow)
                    .toList();
        }
    }

    public void deleteRun(String evalId) {
        if (evalId == null || evalId.isBlank()) {
            return;
        }
        try (SqlSession session = factory.openSession(false)) {
            EvalMapper mapper = session.getMapper(EvalMapper.class);
            mapper.deleteTrialsByEvalId(evalId.strip());
            mapper.deleteRunByEvalId(evalId.strip());
            session.commit();
        }
    }

    /** Exposes statement counter for integration tests asserting constant O(1) SQL count (zero N+1). */
    public int executedStatementCount() {
        return sqlStatementCounter.get();
    }

    public void resetExecutedStatementCount() {
        sqlStatementCounter.set(0);
    }

    @Override
    public void close() {
        dataSource.forceCloseAll();
    }

    private static EvalRunRow toRunRow(EvalRunSummary s) {
        EvalRunRow r = new EvalRunRow();
        r.evalId = cut(s.evalId(), 64);
        r.suiteName = cut(s.suiteName(), 64);
        r.label = cut(s.label(), 128);
        r.evalMode = cut(s.evalMode(), 16);
        r.gitSha = cut(s.gitSha(), 40);
        r.model = cut(s.model(), 64);
        r.sandboxBackend = cut(s.sandboxBackend(), 24);
        r.trialsPerCase = s.trialsPerCase();
        r.totalCases = s.totalCases();
        r.totalTrials = s.totalTrials();
        r.passedTrials = s.passedTrials();
        r.resolvedCases = s.resolvedCases();
        r.passAt1 = s.passAt1();
        r.passAtK = s.passAtK();
        r.passHatK = s.passHatK();
        r.falseSuccessRate = s.falseSuccessRate();
        r.p50Steps = s.p50Steps();
        r.p50DurationMs = s.p50DurationMs();
        r.p95DurationMs = s.p95DurationMs();
        r.totalTokens = s.totalTokens();
        r.tokensPerResolvedTask = s.tokensPerResolvedTask();
        r.createdAtMs = s.createdAtMs();
        return r;
    }

    private static EvalRunSummary fromRunRow(EvalRunRow r) {
        return new EvalRunSummary(
                r.evalId,
                r.suiteName,
                r.label,
                r.evalMode,
                r.gitSha,
                r.model,
                r.sandboxBackend,
                r.trialsPerCase,
                r.totalCases,
                r.totalTrials,
                r.passedTrials,
                r.resolvedCases,
                r.passAt1,
                r.passAtK,
                r.passHatK,
                r.falseSuccessRate,
                r.p50Steps,
                r.p50DurationMs,
                r.p95DurationMs,
                r.totalTokens,
                r.tokensPerResolvedTask,
                r.createdAtMs
        );
    }

    private static EvalTrialRow toTrialRow(EvalTrialResult t) {
        EvalTrialRow r = new EvalTrialRow();
        r.evalId = cut(t.evalId(), 64);
        r.caseId = cut(t.caseId(), 96);
        r.category = cut(t.category(), 48);
        r.language = cut(t.language(), 24);
        r.trialNo = t.trialNo();
        r.passed = t.passed() ? 1 : 0;
        r.agentStatus = cut(t.agentStatus(), 32);
        r.failureCategory = cut(t.failureCategory().name(), 40);
        r.steps = t.steps();
        r.toolCalls = t.toolCalls();
        r.toolErrors = t.toolErrors();
        r.compactions = t.compactions();
        r.promptTokens = t.promptTokens();
        r.completionTokens = t.completionTokens();
        r.totalTokens = t.totalTokens();
        r.timeToFirstEditMs = t.timeToFirstEditMs();
        r.durationMs = t.durationMs();
        r.graderNotes = cut(t.graderNotes(), 1024);
        return r;
    }

    private static EvalTrialResult fromTrialRow(EvalTrialRow r) {
        FailureCategory cat;
        try {
            cat = FailureCategory.valueOf(r.failureCategory);
        } catch (RuntimeException e) {
            cat = r.passed != 0 ? FailureCategory.NONE : FailureCategory.INFRA_OR_LLM_ERROR;
        }
        return new EvalTrialResult(
                r.evalId,
                r.caseId,
                r.category,
                r.language,
                r.trialNo,
                r.passed != 0,
                r.agentStatus,
                cat,
                r.steps,
                r.toolCalls,
                r.toolErrors,
                r.compactions,
                r.promptTokens,
                r.completionTokens,
                r.totalTokens,
                r.timeToFirstEditMs,
                r.durationMs,
                r.graderNotes
        );
    }

    private static String cut(String value, int max) {
        if (value == null) return "";
        return value.length() <= max ? value : value.substring(0, max);
    }

    @Intercepts(@Signature(
            type = StatementHandler.class,
            method = "prepare",
            args = {Connection.class, Integer.class}
    ))
    private static final class SqlCountInterceptor implements Interceptor {
        private final AtomicInteger counter;

        SqlCountInterceptor(AtomicInteger counter) {
            this.counter = counter;
        }

        @Override
        public Object intercept(Invocation invocation) throws Throwable {
            counter.incrementAndGet();
            return invocation.proceed();
        }
    }
}
