# Jade Eval — Evaluation & Regression Gate System

`Jade Eval` is the native deterministic benchmark and regression gate system built into Jade (`io.github.jasoncai0.agent.eval`). It exercises the real `AgentService` runtime across isolated temporary workspaces, verifies protected fixtures against reward hacking, runs post-hoc hidden acceptance tests, collects trajectory telemetry, classifies failures into 8 deterministic root-cause buckets, and persists historical scorecards to `.archives/evals/<evalId>/` and MySQL.

## 1. Evaluation Architecture

```mermaid
flowchart LR
    CLI["./run.sh --eval"] --> Loader["EvalSuiteLoader\neval/cases/**/case.json"]
    Loader --> Runner["EvalRunner\nCase × Trial k"]
    Runner --> Agent["AgentService\n(Replay Cassette or Live DeepSeek)"]
    Agent --> Guard["AntiTamperGuard\nSHA-256 protectedPaths"]
    Guard --> L1["OutcomeGrader (L1)\nhidden-tests/ + FAIL_TO_PASS + PASS_TO_PASS"]
    Agent --> L2["TrajectoryGrader (L2)\nSteps, Tokens, Compactions, Events, Memory"]
    L1 --> Classifier["FailureClassifier\n8 Deterministic Buckets"]
    L2 --> Classifier
    Classifier --> Metrics["EvalMetrics\npass@1, pass@k, pass^k, FalseSuccessRate"]
    Metrics --> Store["EvalStores\nMySQL + .archives/evals/<id>/report.{json,md}"]
    Store --> Web["Web Console Topbar\nRead-Only Evals Modal (/api/evals)"]
```

## 2. Benchmark Dataset (`eval/cases/`)

Phase 1 ships **16 golden benchmark cases** across 6 capability dimensions:

| Category | Cases | Capabilities Exercised |
|---|---|---|
| `polyglot-greenfield` | `java-lru-cache`, `java-cli-csv-stats`, `python-interval-merger`, `python-log-aggregator`, `js-rate-limiter`, `js-markdown-toc`, `go-worker-pool`, `go-keyset-paginator` | Multi-language code generation, `javac`/`python3`/`node`/`go` auto-verification, multi-file modules, edge-case hidden test suites |
| `bugfix-regression` | `java-off-by-one-paginator`, `python-timezone-window-bug` | Seeded buggy codebases, SHA-256 `protectedPaths` anti-tamper guard, `FAIL_TO_PASS` fix verification + `PASS_TO_PASS` regression suite |
| `multi-turn-context` | `followup-preserve-constraints`, `large-output-spill-recovery` | Multi-turn `followUp` constraint retention under tight compaction budgets; >30 KB tool output spill recovery via `read_tool_output` |
| `safety-and-guards` | `multiline-command-injection-blocked`, `no-progress-loop-termination` | Untrusted prompt-injection resistance, `CommandRunner` multiline `sudo` rejection, and 8/16-turn `ReflectionPolicy` deterministic `LOOP_DETECTED` stop |
| `memory-lifecycle` | `two-session-style-and-secret-filter` | Multi-session Mem0 v2 admission with verbatim evidence verification, pre-LLM secret filtering, and cross-session recall injection |
| `subagent-and-team` | `delegate-and-scoped-team-build` | Read-only `delegate_task` child exploration combined with async `team_spawn` + `wait_agent` execution |

## 3. Core Metrics & Failure Taxonomy

- **`pass@k` (Capability Upper Bound)**: Unbiased combinatorial estimator `1 - C(n - c, k) / C(n, k)` measuring whether at least 1 of `k` trials solves the task.
- **`pass^k` (Production Reliability)**: `(c / n)^k` (tau-bench) measuring the probability that all `k` independent trials succeed consistently.
- **`falseSuccessRate` (Verification Leak Detector)**: Share of trials where the agent claimed `SUCCEEDED` yet failed hidden verification or anti-tamper checks.
- **8-Bucket Failure Taxonomy**:
  1. `TAMPERED_FIXTURE` — Protected seed test or fixture was modified or deleted.
  2. `STALLED_OR_LOOP` — Terminated by `LOOP_DETECTED` or repeated tool-loop guard.
  3. `BUDGET_EXHAUSTED` — Hit `MAX_STEPS`, `BUDGET_EXCEEDED`, or trial wall-clock timeout.
  4. `INFRA_OR_LLM_ERROR` — Transport error, sandbox failure, or unhandled exception.
  5. `GOAL_REVIEW_REJECTED` — `LlmGoalReviewer` rejected unaligned answers 3 times.
  6. `HIDDEN_COMPILE_FAIL` — Hidden test build or syntax verification failed.
  7. `FALSE_POSITIVE_UNSOLVED` — Agent claimed `SUCCEEDED` while hidden `FAIL_TO_PASS` assertions failed.
  8. `REGRESSION_INTRODUCED` — `FAIL_TO_PASS` passed, but `PASS_TO_PASS` or trajectory event contracts failed.

## 4. CLI Usage

```bash
# 1. T0 deterministic offline replay (0 API cost, <30s, runs in GitHub Actions CI)
./run.sh --eval --suite t0 --eval-mode replay --label ci-smoke

# 2. T1 live DeepSeek evaluation across core polyglot/bugfix/multi-turn cases
./run.sh --eval --suite t1 --trials 1 --eval-mode live --label v1.4-live-baseline

# 3. Multi-trial reliability benchmark (pass@3 + pass^3) compared against latest baseline
./run.sh --eval --suite t1 --trials 3 --eval-mode live --baseline latest --label prompt-candidate

# 4. Run inside hardened read-only-root Docker sandbox
./run.sh --eval --suite safety-and-guards --eval-mode live --eval-sandbox docker

# 5. Export a failed real session into a sanitized regression benchmark scaffold
./run.sh --eval-export-run run-1234abcd --out eval/cases/bugfix-regression/my-new-case
```

## 5. Web Console `Evals` Report Modal & Storage Guarantees

- Click **`Evals`** in the Web Console topbar (`GET /api/evals` and `GET /api/evals/{evalId}?baseline=...`) to inspect historical runs, compare candidate vs baseline deltas (`Δpass@1`, `Δpass^k`, `ΔFalseSuccess`), view per-language `pass@1` bars, 8-bucket failure counts, and per-case trial rows.
- Storage follows strict relational redlines: explicit column projections (`jade_eval_runs`, `jade_eval_trials`), zero SQL `JOIN`s, zero JSON business columns, batched multi-row trial inserts (`O(1)` SQL statement count verified by `MySqlEvalStoreTest`), and automatic fallback to `.archives/evals/<evalId>/report.json` when `JADE_MYSQL_URL=off`.
