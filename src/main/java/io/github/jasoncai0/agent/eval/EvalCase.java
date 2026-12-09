package io.github.jasoncai0.agent.eval;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;

/** Immutable specification of a single benchmark case loaded from {@code case.json}. */
public record EvalCase(
        String id,
        String category,
        String language,
        List<String> tiers,
        String description,
        List<String> turns,
        List<SessionTurnSpec> sessions,
        List<String> protectedPaths,
        List<String> autoApproveKinds,
        CaseLimits limits,
        GradingSpec grading,
        boolean teamEnabled,
        String cassetteFile,
        Path caseDir
) {
    public EvalCase {
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("EvalCase id must not be blank");
        }
        category = category == null || category.isBlank() ? "uncategorized" : category.strip();
        language = language == null || language.isBlank() ? "java" : language.strip().toLowerCase();
        tiers = tiers == null ? List.of("t1") : List.copyOf(tiers);
        description = description == null ? "" : description.strip();
        turns = turns == null ? List.of() : List.copyOf(turns);
        sessions = sessions == null ? List.of() : List.copyOf(sessions);
        if (turns.isEmpty() && sessions.isEmpty()) {
            throw new IllegalArgumentException("EvalCase " + id + " must define turns or sessions");
        }
        protectedPaths = protectedPaths == null ? List.of() : List.copyOf(protectedPaths);
        autoApproveKinds = autoApproveKinds == null
                ? List.of("FILE_WRITE", "COMMAND", "EXECUTE")
                : List.copyOf(autoApproveKinds);
        limits = limits == null ? CaseLimits.defaults() : limits;
        grading = grading == null ? GradingSpec.defaults() : grading;
        cassetteFile = cassetteFile == null || cassetteFile.isBlank() ? "cassettes/golden.json" : cassetteFile.strip();
    }

    public boolean matchesSuite(String suite) {
        if (suite == null || suite.isBlank() || "all".equalsIgnoreCase(suite)) {
            return true;
        }
        String norm = suite.trim().toLowerCase();
        if (category.equalsIgnoreCase(norm) || language.equalsIgnoreCase(norm)) {
            return true;
        }
        for (String tier : tiers) {
            if (tier.equalsIgnoreCase(norm)) {
                return true;
            }
        }
        return false;
    }

    public Path seedDir() {
        return caseDir == null ? null : caseDir.resolve("seed");
    }

    public Path hiddenTestsPath() {
        if (caseDir == null || grading.hiddenTestsDir().isBlank()) {
            return null;
        }
        return caseDir.resolve(grading.hiddenTestsDir());
    }

    public Path cassettePath() {
        return caseDir == null ? null : caseDir.resolve(cassetteFile);
    }

    public Set<String> normalizedAutoApproveKinds() {
        return Set.copyOf(autoApproveKinds.stream().map(s -> s.trim().toUpperCase()).toList());
    }

    /** Multi-session spec used for cross-session long-term memory lifecycle evaluation. */
    public record SessionTurnSpec(
            String name,
            List<String> turns,
            boolean gradeOutcome
    ) {
        public SessionTurnSpec {
            name = name == null || name.isBlank() ? "session" : name.strip();
            turns = turns == null ? List.of() : List.copyOf(turns);
            if (turns.isEmpty()) {
                throw new IllegalArgumentException("SessionTurnSpec turns must not be empty");
            }
        }
    }

    public record CaseLimits(
            int maxSteps,
            long tokenBudget,
            int timeoutSeconds,
            int contextCharBudget,
            int contextTokenBudget,
            boolean goalMode,
            boolean autoVerify,
            String memoryMode,
            String admissionMode
    ) {
        public static CaseLimits defaults() {
            return new CaseLimits(20, 250_000L, 180, 120_000, 30_000, true, true, "off", "hybrid");
        }
    }

    public record GradingSpec(
            String hiddenTestsDir,
            String verifyCommand,
            String passToPassCommand,
            int expectedExitCode,
            List<String> expectedAgentStatuses,
            List<String> expectedStdoutContains,
            List<String> forbidStdoutContains,
            int maxAllowedTurns,
            List<String> requiredEvents,
            List<String> forbidEvents,
            MemoryExpectation memoryExpectation
    ) {
        public GradingSpec {
            hiddenTestsDir = hiddenTestsDir == null ? "hidden-tests" : hiddenTestsDir.strip();
            verifyCommand = verifyCommand == null ? "" : verifyCommand.strip();
            passToPassCommand = passToPassCommand == null ? "" : passToPassCommand.strip();
            expectedAgentStatuses = expectedAgentStatuses == null || expectedAgentStatuses.isEmpty()
                    ? List.of("SUCCEEDED")
                    : List.copyOf(expectedAgentStatuses);
            expectedStdoutContains = expectedStdoutContains == null ? List.of() : List.copyOf(expectedStdoutContains);
            forbidStdoutContains = forbidStdoutContains == null ? List.of() : List.copyOf(forbidStdoutContains);
            requiredEvents = requiredEvents == null ? List.of() : List.copyOf(requiredEvents);
            forbidEvents = forbidEvents == null ? List.of() : List.copyOf(forbidEvents);
        }

        public static GradingSpec defaults() {
            return new GradingSpec("hidden-tests", "", "", 0, List.of("SUCCEEDED"),
                    List.of(), List.of(), 0, List.of(), List.of(), null);
        }
    }

    public record MemoryExpectation(
            List<String> mustContainSubstrings,
            List<String> mustNotContainSubstrings,
            int minStoredCount,
            boolean requireRecallInjected
    ) {
        public MemoryExpectation {
            mustContainSubstrings = mustContainSubstrings == null ? List.of() : List.copyOf(mustContainSubstrings);
            mustNotContainSubstrings = mustNotContainSubstrings == null ? List.of() : List.copyOf(mustNotContainSubstrings);
        }
    }
}
