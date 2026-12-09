package io.github.jasoncai0.agent.eval;

import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

/**
 * Parameterized MyBatis mapper for {@code jade_eval_runs} and {@code jade_eval_trials}.
 * Enforces explicit columns (zero {@code SELECT *}), zero SQL JOINs, zero JSON columns,
 * and batched multi-row inserts (zero N+1).
 */
public interface EvalMapper {
    String RUN_COLUMNS = "eval_id, suite_name, label, eval_mode, git_sha, model, sandbox_backend, "
            + "trials_per_case, total_cases, total_trials, passed_trials, resolved_cases, "
            + "pass_at_1, pass_at_k, pass_hat_k, false_success_rate, p50_steps, "
            + "p50_duration_ms, p95_duration_ms, total_tokens, tokens_per_resolved_task, created_at_ms";

    String TRIAL_COLUMNS = "eval_id, case_id, category, language, trial_no, passed, agent_status, "
            + "failure_category, steps, tool_calls, tool_errors, compactions, "
            + "prompt_tokens, completion_tokens, total_tokens, time_to_first_edit_ms, duration_ms, grader_notes";

    @Update("""
            CREATE TABLE IF NOT EXISTS jade_eval_runs (
                eval_id VARCHAR(64) NOT NULL PRIMARY KEY,
                suite_name VARCHAR(64) NOT NULL,
                label VARCHAR(128) NOT NULL DEFAULT '',
                eval_mode VARCHAR(16) NOT NULL,
                git_sha VARCHAR(40) NOT NULL DEFAULT 'unknown',
                model VARCHAR(64) NOT NULL,
                sandbox_backend VARCHAR(24) NOT NULL DEFAULT 'local',
                trials_per_case INT NOT NULL,
                total_cases INT NOT NULL,
                total_trials INT NOT NULL,
                passed_trials INT NOT NULL,
                resolved_cases INT NOT NULL,
                pass_at_1 DOUBLE NOT NULL,
                pass_at_k DOUBLE NOT NULL,
                pass_hat_k DOUBLE NOT NULL,
                false_success_rate DOUBLE NOT NULL,
                p50_steps INT NOT NULL,
                p50_duration_ms BIGINT NOT NULL,
                p95_duration_ms BIGINT NOT NULL,
                total_tokens BIGINT NOT NULL,
                tokens_per_resolved_task BIGINT NOT NULL,
                created_at_ms BIGINT NOT NULL,
                INDEX idx_eval_runs_created (created_at_ms),
                INDEX idx_eval_runs_suite_created (suite_name, created_at_ms)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
            """)
    void createRunsTable();

    @Update("""
            CREATE TABLE IF NOT EXISTS jade_eval_trials (
                id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
                eval_id VARCHAR(64) NOT NULL,
                case_id VARCHAR(96) NOT NULL,
                category VARCHAR(48) NOT NULL,
                language VARCHAR(24) NOT NULL,
                trial_no INT NOT NULL,
                passed TINYINT NOT NULL,
                agent_status VARCHAR(32) NOT NULL,
                failure_category VARCHAR(40) NOT NULL,
                steps INT NOT NULL,
                tool_calls INT NOT NULL,
                tool_errors INT NOT NULL,
                compactions INT NOT NULL,
                prompt_tokens BIGINT NOT NULL,
                completion_tokens BIGINT NOT NULL,
                total_tokens BIGINT NOT NULL,
                time_to_first_edit_ms BIGINT NOT NULL,
                duration_ms BIGINT NOT NULL,
                grader_notes VARCHAR(1024) NOT NULL DEFAULT '',
                UNIQUE KEY uk_eval_case_trial (eval_id, case_id, trial_no),
                INDEX idx_eval_trials_case (case_id, passed)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
            """)
    void createTrialsTable();

    @Insert("""
            INSERT INTO jade_eval_runs (
                eval_id, suite_name, label, eval_mode, git_sha, model, sandbox_backend,
                trials_per_case, total_cases, total_trials, passed_trials, resolved_cases,
                pass_at_1, pass_at_k, pass_hat_k, false_success_rate, p50_steps,
                p50_duration_ms, p95_duration_ms, total_tokens, tokens_per_resolved_task, created_at_ms
            ) VALUES (
                #{evalId}, #{suiteName}, #{label}, #{evalMode}, #{gitSha}, #{model}, #{sandboxBackend},
                #{trialsPerCase}, #{totalCases}, #{totalTrials}, #{passedTrials}, #{resolvedCases},
                #{passAt1}, #{passAtK}, #{passHatK}, #{falseSuccessRate}, #{p50Steps},
                #{p50DurationMs}, #{p95DurationMs}, #{totalTokens}, #{tokensPerResolvedTask}, #{createdAtMs}
            )
            ON DUPLICATE KEY UPDATE
                label = VALUES(label),
                passed_trials = VALUES(passed_trials),
                resolved_cases = VALUES(resolved_cases),
                pass_at_1 = VALUES(pass_at_1),
                pass_at_k = VALUES(pass_at_k),
                pass_hat_k = VALUES(pass_hat_k),
                false_success_rate = VALUES(false_success_rate)
            """)
    int upsertRun(EvalRunRow row);

    @Insert({
            "<script>",
            "INSERT INTO jade_eval_trials (",
            "  eval_id, case_id, category, language, trial_no, passed, agent_status,",
            "  failure_category, steps, tool_calls, tool_errors, compactions,",
            "  prompt_tokens, completion_tokens, total_tokens, time_to_first_edit_ms, duration_ms, grader_notes",
            ") VALUES ",
            "<foreach collection='rows' item='r' separator=','>",
            "(",
            "  #{r.evalId}, #{r.caseId}, #{r.category}, #{r.language}, #{r.trialNo}, #{r.passed}, #{r.agentStatus},",
            "  #{r.failureCategory}, #{r.steps}, #{r.toolCalls}, #{r.toolErrors}, #{r.compactions},",
            "  #{r.promptTokens}, #{r.completionTokens}, #{r.totalTokens}, #{r.timeToFirstEditMs}, #{r.durationMs}, #{r.graderNotes}",
            ")",
            "</foreach>",
            "ON DUPLICATE KEY UPDATE",
            "  passed = VALUES(passed),",
            "  agent_status = VALUES(agent_status),",
            "  failure_category = VALUES(failure_category),",
            "  grader_notes = VALUES(grader_notes)",
            "</script>"
    })
    int insertTrialsBatch(@Param("rows") List<EvalTrialRow> rows);

    @Select("SELECT " + RUN_COLUMNS + " FROM jade_eval_runs ORDER BY created_at_ms DESC LIMIT #{limit}")
    List<EvalRunRow> listAllRuns(@Param("limit") int limit);

    @Select("SELECT " + RUN_COLUMNS + " FROM jade_eval_runs WHERE suite_name = #{suiteName} "
            + "ORDER BY created_at_ms DESC LIMIT #{limit}")
    List<EvalRunRow> listRunsBySuite(@Param("suiteName") String suiteName, @Param("limit") int limit);

    @Select("SELECT " + RUN_COLUMNS + " FROM jade_eval_runs WHERE eval_id = #{evalId} LIMIT 1")
    EvalRunRow findRunById(@Param("evalId") String evalId);

    @Select("SELECT " + TRIAL_COLUMNS + " FROM jade_eval_trials WHERE eval_id = #{evalId} "
            + "ORDER BY case_id ASC, trial_no ASC LIMIT #{limit}")
    List<EvalTrialRow> listTrialsByEvalId(@Param("evalId") String evalId, @Param("limit") int limit);

    @Delete("DELETE FROM jade_eval_trials WHERE eval_id = #{evalId}")
    int deleteTrialsByEvalId(@Param("evalId") String evalId);

    @Delete("DELETE FROM jade_eval_runs WHERE eval_id = #{evalId}")
    int deleteRunByEvalId(@Param("evalId") String evalId);
}
