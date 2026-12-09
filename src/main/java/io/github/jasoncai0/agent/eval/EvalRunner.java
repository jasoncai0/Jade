package io.github.jasoncai0.agent.eval;

import io.github.jasoncai0.agent.agent.AgentEvent;
import io.github.jasoncai0.agent.agent.AgentRun;
import io.github.jasoncai0.agent.agent.AgentService;
import io.github.jasoncai0.agent.agent.RunSnapshot;
import io.github.jasoncai0.agent.config.AgentSettings;
import io.github.jasoncai0.agent.config.AppConfig;
import io.github.jasoncai0.agent.llm.DeepSeekClient;
import io.github.jasoncai0.agent.llm.LlmClient;
import io.github.jasoncai0.agent.memory.MemoryItem;
import io.github.jasoncai0.agent.memory.MemoryMode;
import io.github.jasoncai0.agent.memory.MemoryScope;
import io.github.jasoncai0.agent.memory.MemoryService;
import io.github.jasoncai0.agent.memory.MemoryServices;
import io.github.jasoncai0.agent.memory.MemorySettings;
import io.github.jasoncai0.agent.memory.admission.AdmissionMode;
import io.github.jasoncai0.agent.permission.PermissionDecision;
import io.github.jasoncai0.agent.permission.PermissionMode;
import io.github.jasoncai0.agent.permission.PermissionScope;
import io.github.jasoncai0.agent.sandbox.SandboxRegistry;
import io.github.jasoncai0.agent.sandbox.SandboxSession;
import io.github.jasoncai0.agent.sandbox.SandboxSettings;
import io.github.jasoncai0.agent.workspace.CommandRunner;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * End-to-end orchestrator for {@code Jade Eval}.
 * Runs {@code Case × Trial k} against the real {@link AgentService} runtime inside
 * isolated temporary workspaces, verifies protected fixtures via {@link AntiTamperGuard},
 * executes hidden L1 acceptance tests via {@link OutcomeGrader}, collects L2 telemetry
 * via {@link TrajectoryGrader}, classifies root causes via {@link FailureClassifier},
 * persists to {@link EvalStore}, and evaluates optional baseline regression gates.
 */
public final class EvalRunner {
    private static final DateTimeFormatter EVAL_STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");

    private final AppConfig baseConfig;
    private final EvalStore store;
    private final Path casesRoot;

    public EvalRunner(AppConfig baseConfig, EvalStore store) {
        this(baseConfig, store, baseConfig.projectRoot().resolve("eval").resolve("cases"));
    }

    public EvalRunner(AppConfig baseConfig, EvalStore store, Path casesRoot) {
        this.baseConfig = baseConfig;
        this.store = store;
        this.casesRoot = casesRoot;
    }

    public record Options(
            String suite,
            String caseId,
            int trials,
            EvalMode mode,
            String label,
            String baselineEvalId,
            String sandboxBackend
    ) {
        public Options {
            suite = suite == null || suite.isBlank() ? "t0" : suite.strip();
            trials = Math.max(1, Math.min(20, trials));
            mode = mode == null ? EvalMode.REPLAY : mode;
            label = label == null ? "" : label.strip();
            baselineEvalId = baselineEvalId == null ? "" : baselineEvalId.strip();
            sandboxBackend = sandboxBackend == null || sandboxBackend.isBlank() ? "" : sandboxBackend.strip().toLowerCase();
        }
    }

    public record ExecutionResult(
            EvalRunSummary summary,
            List<EvalTrialResult> trials,
            EvalComparison comparison,
            Path archiveDir
    ) {
        public boolean passedGate() {
            if (comparison != null && comparison.regressionGateFailed()) {
                return false;
            }
            if ("replay".equalsIgnoreCase(summary.evalMode())) {
                return summary.passedTrials() == summary.totalTrials();
            }
            return summary.totalCases() > 0;
        }
    }

    public ExecutionResult run(Options options) {
        if ((options.mode() == EvalMode.LIVE || options.mode() == EvalMode.RECORD) && !baseConfig.hasApiKey()) {
            throw new IllegalStateException(
                    "DEEPSEEK_API_KEY is required for --eval-mode " + options.mode().id()
                            + " (use --eval-mode replay for offline CI evaluation)");
        }
        List<EvalCase> cases = EvalSuiteLoader.load(casesRoot, options.suite(), options.caseId());
        String evalId = "eval-" + LocalDateTime.now().format(EVAL_STAMP) + "-"
                + UUID.randomUUID().toString().substring(0, 6);
        String resolvedSandbox = options.sandboxBackend().isBlank()
                ? baseConfig.sandbox().backend()
                : options.sandboxBackend();
        String gitSha = detectGitSha(baseConfig.projectRoot());
        String modelLabel = options.mode() == EvalMode.REPLAY
                ? "replay-cassette"
                : baseConfig.llm().model();

        List<EvalTrialResult> trialResults = new ArrayList<>();
        for (EvalCase evalCase : cases) {
            for (int trialNo = 1; trialNo <= options.trials(); trialNo++) {
                EvalTrialResult res = executeSingleTrial(evalId, evalCase, trialNo, options.mode(), resolvedSandbox);
                trialResults.add(res);
            }
        }

        long now = System.currentTimeMillis();
        EvalRunSummary summary = EvalMetrics.summarize(
                evalId,
                options.caseId() != null && !options.caseId().isBlank() ? options.caseId() : options.suite(),
                options.label(),
                options.mode().id(),
                gitSha,
                modelLabel,
                resolvedSandbox,
                options.trials(),
                trialResults,
                now
        );
        store.saveRun(summary, trialResults);

        EvalComparison comparison = resolveBaselineComparison(summary, trialResults, options.baselineEvalId());
        Path archiveDir = new FileEvalStore(baseConfig.workspacesDir()).archiveDir(evalId);
        if (comparison != null && Files.isDirectory(archiveDir)) {
            try {
                Files.writeString(archiveDir.resolve("report.md"),
                        EvalReportRenderer.renderMarkdown(summary, trialResults, comparison));
            } catch (IOException ignored) {
            }
        }
        return new ExecutionResult(summary, List.copyOf(trialResults), comparison, archiveDir);
    }

    private EvalTrialResult executeSingleTrial(String evalId,
                                               EvalCase evalCase,
                                               int trialNo,
                                               EvalMode mode,
                                               String sandboxBackend) {
        long wallStart = System.nanoTime();
        Path tempRoot = null;
        SandboxRegistry sandboxRegistry = new SandboxRegistry();
        try {
            tempRoot = Files.createTempDirectory("jade-eval-" + evalCase.id() + "-t" + trialNo + "-");
            AppConfig trialConfig = buildTrialConfig(evalCase, tempRoot, sandboxBackend);
            LlmClient llm = buildTrialLlm(evalCase, mode, trialConfig);
            MemoryService trialMemory = buildTrialMemory(evalCase, mode, trialConfig, tempRoot);

            List<RunSnapshot> snapshots = new ArrayList<>();
            List<AgentEvent> allEvents = new ArrayList<>();
            AntiTamperGuard.CheckResult antiTamper = AntiTamperGuard.CheckResult.ok();
            OutcomeGrader.OutcomeResult outcome = new OutcomeGrader.OutcomeResult(
                    true, true, false, 0, "", List.of());
            boolean timedOut = false;
            String runtimeError = null;
            List<MemoryItem> storedMemories = List.of();

            try (AgentService service = new AgentService(trialConfig, llm, null, trialMemory)) {
                List<EvalCase.SessionTurnSpec> sessions = evalCase.sessions().isEmpty()
                        ? List.of(new EvalCase.SessionTurnSpec("main", evalCase.turns(), true))
                        : evalCase.sessions();

                for (int sIdx = 0; sIdx < sessions.size(); sIdx++) {
                    EvalCase.SessionTurnSpec sessionSpec = sessions.get(sIdx);
                    String wsName = "trial-" + trialNo + "-s" + (sIdx + 1);
                    Path seed = evalCase.seedDir();
                    Path preCreatedWs = tempRoot.resolve(wsName);
                    AntiTamperGuard guard = (seed != null && Files.isDirectory(seed))
                            ? AntiTamperGuard.capture(seed, evalCase.protectedPaths())
                            : AntiTamperGuard.capture(preCreatedWs, List.of());

                    RunSnapshot started = service.startWithSeed(
                            sessionSpec.turns().get(0), wsName, seed, evalCase.teamEnabled());
                    AgentRun run = service.require(started.id());
                    if (seed == null || !Files.isDirectory(seed)) {
                        // Capture baseline when protected paths assert non-existence before execution
                        guard = AntiTamperGuard.capture(preCreatedWs, evalCase.protectedPaths());
                    }

                    long lastSeq = 0L;
                    timedOut = !drainTurnUntilFinished(service, run, evalCase, lastSeq, allEvents);
                    lastSeq = allEvents.isEmpty() ? 0L : allEvents.get(allEvents.size() - 1).seq();

                    for (int tIdx = 1; tIdx < sessionSpec.turns().size() && !timedOut; tIdx++) {
                        if (!run.snapshot().terminal()) {
                            break;
                        }
                        service.followUp(run.id(), sessionSpec.turns().get(tIdx));
                        timedOut = !drainTurnUntilFinished(service, run, evalCase, lastSeq, allEvents);
                        lastSeq = allEvents.isEmpty() ? 0L : allEvents.get(allEvents.size() - 1).seq();
                    }

                    snapshots.add(run.snapshot());
                    if (sessionSpec.gradeOutcome()) {
                        antiTamper = guard.verify(run.workspace().root());
                        if (antiTamper.intact()) {
                            try (SandboxSession gradeSandbox = sandboxRegistry.openSession(
                                    "grade-" + run.id(), run.workspace().root(), trialConfig.sandbox())) {
                                gradeSandbox.start();
                                outcome = OutcomeGrader.grade(evalCase, run.workspace().root(), gradeSandbox);
                            }
                        }
                    }
                }

                if (evalCase.grading().memoryExpectation() != null) {
                    if (trialMemory instanceof InMemoryEvalMemoryService inMem) {
                        storedMemories = inMem.allStored();
                    } else {
                        MemoryScope scope = service.memory().scope(tempRoot.resolve("probe"), "eval");
                        storedMemories = service.memory().list(scope, 20);
                    }
                }
            } catch (RuntimeException e) {
                runtimeError = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            }

            if (mode == EvalMode.RECORD && trialNo == 1 && llm instanceof RecordingLlmClient recorder
                    && evalCase.cassettePath() != null) {
                recorder.toCassette().save(evalCase.cassettePath());
            }

            long wallMs = (System.nanoTime() - wallStart) / 1_000_000L;
            TrajectoryGrader.TrajectoryResult trajectory = TrajectoryGrader.grade(
                    evalCase, snapshots, allEvents, storedMemories, wallMs);
            FailureCategory failure = FailureClassifier.classify(
                    evalCase, antiTamper, outcome, trajectory, timedOut, runtimeError);
            boolean passed = failure == FailureCategory.NONE
                    && antiTamper.intact()
                    && outcome.allPassed()
                    && trajectory.trajectoryValid();
            if (!passed && failure == FailureCategory.NONE) {
                failure = FailureCategory.FALSE_POSITIVE_UNSOLVED;
            }

            String notes = buildGraderNotes(antiTamper, outcome, trajectory, runtimeError);
            return new EvalTrialResult(
                    evalId,
                    evalCase.id(),
                    evalCase.category(),
                    evalCase.language(),
                    trialNo,
                    passed,
                    trajectory.agentStatus(),
                    passed ? FailureCategory.NONE : failure,
                    trajectory.steps(),
                    trajectory.toolCalls(),
                    trajectory.toolErrors(),
                    trajectory.compactions(),
                    trajectory.promptTokens(),
                    trajectory.completionTokens(),
                    trajectory.totalTokens(),
                    trajectory.timeToFirstEditMs(),
                    trajectory.durationMs(),
                    notes
            );
        } catch (IOException e) {
            long wallMs = (System.nanoTime() - wallStart) / 1_000_000L;
            return new EvalTrialResult(
                    evalId, evalCase.id(), evalCase.category(), evalCase.language(), trialNo,
                    false, "ERROR", FailureCategory.INFRA_OR_LLM_ERROR,
                    0, 0, 0, 0, 0L, 0L, 0L, 0L, Math.max(1L, wallMs),
                    "IO error preparing trial workspace: " + e.getMessage());
        } finally {
            deleteQuietly(tempRoot);
        }
    }

    /**
     * Streams events from {@code run.events()} until {@code run.finished} arrives or timeout expires,
     * automatically resolving permission requests according to {@code evalCase.autoApproveKinds()}.
     */
    private static boolean drainTurnUntilFinished(AgentService service,
                                                  AgentRun run,
                                                  EvalCase evalCase,
                                                  long initialLastSeq,
                                                  List<AgentEvent> sink) {
        Set<String> allowedKinds = evalCase.normalizedAutoApproveKinds();
        long deadlineMs = System.currentTimeMillis() + (evalCase.limits().timeoutSeconds() * 1_000L);
        long last = initialLastSeq;
        boolean finishedSeen = false;

        while (System.currentTimeMillis() < deadlineMs) {
            resolvePendingTeamPermissions(service, run.id(), allowedKinds);
            List<AgentEvent> batch = run.events().after(last);
            if (batch.isEmpty()) {
                if (finishedSeen || run.events().closed()) {
                    if (!run.running()) {
                        return true;
                    }
                    try {
                        Thread.sleep(5);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return false;
                    }
                    continue;
                }
                try {
                    AgentEvent next = run.events().awaitAfter(last, 200);
                    if (next == null) {
                        if (!run.running() && run.snapshot().terminal()) {
                            List<AgentEvent> tail = run.events().after(last);
                            if (tail.isEmpty()) {
                                return true;
                            }
                            batch = tail;
                        } else {
                            continue;
                        }
                    } else {
                        batch = List.of(next);
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    service.cancel(run.id());
                    return false;
                }
            }
            for (AgentEvent event : batch) {
                sink.add(event);
                last = event.seq();
                if ("permission.request".equals(event.type())) {
                    autoResolvePermission(service, run.id(), event.data(), allowedKinds);
                } else if ("question.request".equals(event.type())) {
                    autoCancelUnexpectedQuestion(service, run);
                } else if ("run.finished".equals(event.type())) {
                    finishedSeen = true;
                }
            }
            if (finishedSeen && !run.running()) {
                return true;
            }
        }
        service.cancel(run.id());
        return false;
    }

    private static void autoResolvePermission(AgentService service,
                                              String runId,
                                              Map<String, Object> data,
                                              Set<String> allowedKinds) {
        String reqId = String.valueOf(data.getOrDefault("id", ""));
        if (reqId.isBlank()) return;
        String kind = String.valueOf(data.getOrDefault("kind", "")).trim().toUpperCase();
        boolean allow = allowedKinds.contains("ALL") || allowedKinds.contains(kind);
        try {
            service.resolvePermission(
                    runId,
                    reqId,
                    allow ? PermissionDecision.ALLOW : PermissionDecision.DENY,
                    allow ? PermissionScope.SESSION : PermissionScope.ONCE,
                    allow ? "eval-auto-approve" : "eval-policy-deny:" + kind
            );
        } catch (RuntimeException ignored) {
        }
    }

    private static void resolvePendingTeamPermissions(AgentService service,
                                                      String rootRunId,
                                                      Set<String> allowedKinds) {
        for (Map<String, Object> pending : service.team().pendingPermissions(rootRunId)) {
            String reqId = String.valueOf(pending.getOrDefault("id", ""));
            if (reqId.isBlank()) continue;
            String kind = String.valueOf(pending.getOrDefault("kind", "")).trim().toUpperCase();
            boolean allow = allowedKinds.contains("ALL") || allowedKinds.contains(kind);
            try {
                service.resolveTeamPermission(
                        rootRunId,
                        reqId,
                        allow ? PermissionDecision.ALLOW : PermissionDecision.DENY,
                        allow ? PermissionScope.SESSION : PermissionScope.ONCE,
                        allow ? "eval-team-auto-approve" : "eval-team-policy-deny:" + kind
                );
            } catch (RuntimeException ignored) {
            }
        }
    }

    private static void autoCancelUnexpectedQuestion(AgentService service, AgentRun run) {
        var pending = service.pendingQuestion(run.id());
        if (pending == null) return;
        try {
            if (!pending.options().isEmpty()) {
                service.resolveQuestion(run.id(), pending.id(), List.of(pending.options().get(0).id()), "");
            } else {
                service.resolveQuestion(run.id(), pending.id(), List.of(), "Proceed with standard defaults.");
            }
        } catch (RuntimeException ignored) {
        }
    }

    private AppConfig buildTrialConfig(EvalCase evalCase, Path tempWorkspacesDir, String sandboxBackend) {
        EvalCase.CaseLimits lim = evalCase.limits();
        AgentSettings baseAgent = baseConfig.agent();
        AgentSettings trialAgent = new AgentSettings(
                lim.maxSteps(),
                baseAgent.maxToolCallsPerStep(),
                lim.contextCharBudget(),
                Math.min(lim.timeoutSeconds(), baseAgent.commandTimeoutSeconds()),
                lim.autoVerify(),
                PermissionMode.BALANCED,
                lim.tokenBudget(),
                lim.goalMode(),
                lim.contextTokenBudget(),
                baseAgent.overflowRecovery(),
                baseAgent.preloadSkills()
        );

        MemorySettings baseMem = baseConfig.memory() == null ? MemorySettings.defaults() : baseConfig.memory();
        MemoryMode memMode = MemoryMode.fromId(lim.memoryMode());
        AdmissionMode admMode = AdmissionMode.fromId(lim.admissionMode());
        String evalProjectId = "eval-proj-" + UUID.randomUUID().toString().substring(0, 8);
        MemorySettings trialMem = new MemorySettings(
                memMode,
                baseMem.provider(),
                baseMem.baseUrl(),
                baseMem.apiKey(),
                "jade-eval",
                baseMem.topK(),
                baseMem.recallTimeoutMs(),
                baseMem.writeTimeoutMs(),
                false,
                evalProjectId,
                admMode,
                baseMem.autoThreshold(),
                baseMem.reviewThreshold(),
                baseMem.maxWritesPerRun(),
                baseMem.admissionTimeoutMs()
        );

        SandboxSettings baseSb = baseConfig.sandbox();
        SandboxSettings trialSb = new SandboxSettings(
                sandboxBackend,
                baseSb.dockerImage(),
                baseSb.dockerNetwork(),
                baseSb.dockerMemory(),
                baseSb.dockerCpus(),
                baseSb.dockerPids(),
                baseSb.previewPorts()
        );

        // Pass mysql=null for trial AgentService so synthetic trial runs do not pollute user session history!
        return new AppConfig(
                baseConfig.projectRoot(),
                baseConfig.skillsDir(),
                tempWorkspacesDir,
                baseConfig.llm(),
                trialAgent,
                baseConfig.server(),
                null,
                trialMem,
                evalCase.teamEnabled(),
                trialSb
        );
    }

    private static LlmClient buildTrialLlm(EvalCase evalCase, EvalMode mode, AppConfig trialConfig) {
        return switch (mode) {
            case REPLAY -> new RecordedLlmClient(LlmCassette.load(evalCase.cassettePath()));
            case LIVE -> new DeepSeekClient(trialConfig.llm());
            case RECORD -> new RecordingLlmClient(evalCase.id(), new DeepSeekClient(trialConfig.llm()));
        };
    }

    private static MemoryService buildTrialMemory(EvalCase evalCase,
                                                  EvalMode mode,
                                                  AppConfig trialConfig,
                                                  Path tempRoot) {
        if (trialConfig.memory().mode() == MemoryMode.OFF) {
            return null;
        }
        if (mode == EvalMode.REPLAY) {
            return new InMemoryEvalMemoryService(trialConfig.memory(), tempRoot);
        }
        MemoryService live = MemoryServices.create(trialConfig.memory(), tempRoot);
        if (live.health().available()) {
            return live;
        }
        live.close();
        return new InMemoryEvalMemoryService(trialConfig.memory(), tempRoot);
    }

    private EvalComparison resolveBaselineComparison(EvalRunSummary current,
                                                     List<EvalTrialResult> currentTrials,
                                                     String baselineOption) {
        if (baselineOption == null || baselineOption.isBlank()) {
            return null;
        }
        Optional<EvalRunSummary> baseOpt;
        if ("latest".equalsIgnoreCase(baselineOption)) {
            baseOpt = store.listRuns(current.suiteName(), 10).stream()
                    .filter(r -> !r.evalId().equals(current.evalId()))
                    .findFirst();
        } else {
            baseOpt = store.findRun(baselineOption);
        }
        if (baseOpt.isEmpty()) {
            return null;
        }
        EvalRunSummary base = baseOpt.get();
        List<EvalTrialResult> baseTrials = store.listTrials(base.evalId(), 1_000);
        return EvalComparison.compare(current, currentTrials, base, baseTrials);
    }

    private static String buildGraderNotes(AntiTamperGuard.CheckResult antiTamper,
                                           OutcomeGrader.OutcomeResult outcome,
                                           TrajectoryGrader.TrajectoryResult trajectory,
                                           String runtimeError) {
        List<String> notes = new ArrayList<>();
        if (runtimeError != null && !runtimeError.isBlank()) {
            notes.add("runtimeError: " + runtimeError);
        }
        notes.addAll(antiTamper.violations());
        notes.addAll(outcome.failures());
        notes.addAll(trajectory.violations());
        if (notes.isEmpty() && !outcome.outputSummary().isBlank()) {
            String first = outcome.outputSummary().lines().findFirst().orElse("");
            return first.length() <= 240 ? first : first.substring(0, 240);
        }
        String joined = String.join(" | ", notes);
        return joined.length() <= 900 ? joined : joined.substring(0, 900);
    }

    private static String detectGitSha(Path projectRoot) {
        try {
            CommandRunner.CommandResult res = new CommandRunner().run(
                    List.of("git", "rev-parse", "--short=7", "HEAD"), projectRoot, 5);
            if (res.success()) {
                String sha = res.stdout().strip();
                if (!sha.isEmpty()) {
                    return sha;
                }
            }
        } catch (RuntimeException ignored) {
        }
        return "unknown";
    }

    private static void deleteQuietly(Path root) {
        if (root == null || !Files.exists(root)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(root)) {
            walk.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException ignored) {
                }
            });
        } catch (IOException ignored) {
        }
    }
}
