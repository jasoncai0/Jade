package io.github.jasoncai0.agent.eval;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

/** Loads and filters {@link EvalCase} definitions from {@code eval/cases/&#42;&#42;/case.json}. */
public final class EvalSuiteLoader {
    private static final ObjectMapper JSON = new ObjectMapper();

    private EvalSuiteLoader() {
    }

    public static List<EvalCase> load(Path evalCasesRoot, String suiteFilter, String caseIdFilter) {
        if (evalCasesRoot == null || !Files.isDirectory(evalCasesRoot)) {
            throw new IllegalArgumentException("Evaluation cases directory not found: " + evalCasesRoot);
        }
        List<Path> manifests;
        try (Stream<Path> walk = Files.walk(evalCasesRoot, 4)) {
            manifests = walk
                    .filter(Files::isRegularFile)
                    .filter(p -> "case.json".equals(p.getFileName().toString()))
                    .sorted()
                    .toList();
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to scan eval cases under " + evalCasesRoot, e);
        }

        List<EvalCase> all = new ArrayList<>();
        Set<String> ids = new HashSet<>();
        for (Path manifest : manifests) {
            EvalCase evalCase = parseCase(manifest);
            if (!ids.add(evalCase.id())) {
                throw new IllegalStateException("Duplicate eval case id '" + evalCase.id() + "' at " + manifest);
            }
            all.add(evalCase);
        }
        all.sort(Comparator.comparing(EvalCase::category).thenComparing(EvalCase::id));

        if (caseIdFilter != null && !caseIdFilter.isBlank()) {
            String target = caseIdFilter.strip();
            List<EvalCase> matched = all.stream()
                    .filter(c -> c.id().equalsIgnoreCase(target))
                    .toList();
            if (matched.isEmpty()) {
                throw new IllegalArgumentException("Eval case not found: " + target);
            }
            return matched;
        }

        List<EvalCase> filtered = all.stream()
                .filter(c -> c.matchesSuite(suiteFilter))
                .toList();
        if (filtered.isEmpty()) {
            throw new IllegalArgumentException(
                    "No eval cases matched suite '" + suiteFilter + "' under " + evalCasesRoot);
        }
        return filtered;
    }

    public static EvalCase parseCase(Path manifestPath) {
        try {
            JsonNode root = JSON.readTree(Files.readString(manifestPath));
            if (root == null || !root.isObject()) {
                throw new IllegalArgumentException("case.json must be a JSON object: " + manifestPath);
            }
            Path caseDir = manifestPath.getParent().toAbsolutePath().normalize();
            String id = requiredText(root, "id", manifestPath);
            String category = text(root, "category",
                    caseDir.getParent() != null ? caseDir.getParent().getFileName().toString() : "general");
            String language = text(root, "language", "java");
            List<String> tiers = stringList(root.get("tiers"));
            if (tiers.isEmpty()) {
                tiers = List.of("t1");
            }
            String description = text(root, "description", "");
            List<String> turns = stringList(root.get("turns"));
            List<EvalCase.SessionTurnSpec> sessions = parseSessions(root.get("sessions"));
            List<String> protectedPaths = stringList(root.get("protectedPaths"));
            List<String> autoApprove = root.has("autoApproveKinds")
                    ? stringList(root.get("autoApproveKinds"))
                    : List.of("FILE_WRITE", "COMMAND", "EXECUTE");
            EvalCase.CaseLimits limits = parseLimits(root.get("limits"));
            EvalCase.GradingSpec grading = parseGrading(root.get("grading"));
            boolean teamEnabled = root.path("teamEnabled").asBoolean(false);
            String cassette = text(root, "cassette", "cassettes/golden.json");

            return new EvalCase(id, category, language, tiers, description, turns, sessions,
                    protectedPaths, autoApprove, limits, grading, teamEnabled, cassette, caseDir);
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot parse " + manifestPath, e);
        }
    }

    private static List<EvalCase.SessionTurnSpec> parseSessions(JsonNode node) {
        if (node == null || !node.isArray()) {
            return List.of();
        }
        List<EvalCase.SessionTurnSpec> out = new ArrayList<>();
        int idx = 1;
        for (JsonNode item : node) {
            String name = text(item, "name", "session-" + idx);
            List<String> turns = stringList(item.get("turns"));
            boolean grade = item.path("gradeOutcome").asBoolean(idx == node.size());
            out.add(new EvalCase.SessionTurnSpec(name, turns, grade));
            idx++;
        }
        return out;
    }

    private static EvalCase.CaseLimits parseLimits(JsonNode node) {
        EvalCase.CaseLimits d = EvalCase.CaseLimits.defaults();
        if (node == null || !node.isObject()) {
            return d;
        }
        return new EvalCase.CaseLimits(
                node.path("maxSteps").asInt(d.maxSteps()),
                node.path("tokenBudget").asLong(d.tokenBudget()),
                node.path("timeoutSeconds").asInt(d.timeoutSeconds()),
                node.path("contextCharBudget").asInt(d.contextCharBudget()),
                node.path("contextTokenBudget").asInt(d.contextTokenBudget()),
                node.path("goalMode").asBoolean(d.goalMode()),
                node.path("autoVerify").asBoolean(d.autoVerify()),
                text(node, "memoryMode", d.memoryMode()),
                text(node, "admissionMode", d.admissionMode())
        );
    }

    private static EvalCase.GradingSpec parseGrading(JsonNode node) {
        EvalCase.GradingSpec d = EvalCase.GradingSpec.defaults();
        if (node == null || !node.isObject()) {
            return d;
        }
        List<String> statuses = stringList(node.get("expectedAgentStatuses"));
        if (statuses.isEmpty() && node.hasNonNull("expectedAgentStatus")) {
            statuses = List.of(node.get("expectedAgentStatus").asText().strip());
        }
        if (statuses.isEmpty()) {
            statuses = d.expectedAgentStatuses();
        }
        EvalCase.MemoryExpectation memExp = null;
        JsonNode memNode = node.get("memoryExpectation");
        if (memNode != null && memNode.isObject()) {
            memExp = new EvalCase.MemoryExpectation(
                    stringList(memNode.get("mustContainSubstrings")),
                    stringList(memNode.get("mustNotContainSubstrings")),
                    memNode.path("minStoredCount").asInt(1),
                    memNode.path("requireRecallInjected").asBoolean(true)
            );
        }
        return new EvalCase.GradingSpec(
                text(node, "hiddenTestsDir", d.hiddenTestsDir()),
                text(node, "verifyCommand", d.verifyCommand()),
                text(node, "passToPassCommand", d.passToPassCommand()),
                node.path("expectedExitCode").asInt(0),
                statuses,
                stringList(node.get("expectedStdoutContains")),
                stringList(node.get("forbidStdoutContains")),
                node.path("maxAllowedTurns").asInt(0),
                stringList(node.get("requiredEvents")),
                stringList(node.get("forbidEvents")),
                memExp
        );
    }

    private static String requiredText(JsonNode node, String field, Path source) {
        String val = text(node, field, "");
        if (val.isBlank()) {
            throw new IllegalArgumentException("Missing required field '" + field + "' in " + source);
        }
        return val;
    }

    private static String text(JsonNode node, String field, String fallback) {
        if (node == null || !node.hasNonNull(field)) {
            return fallback;
        }
        String raw = node.get(field).asText("");
        return raw.isBlank() ? fallback : raw.strip();
    }

    private static List<String> stringList(JsonNode node) {
        if (node == null || !node.isArray()) {
            return List.of();
        }
        List<String> list = new ArrayList<>();
        for (JsonNode item : node) {
            String s = item.asText("").strip();
            if (!s.isEmpty()) {
                list.add(s);
            }
        }
        return list;
    }
}
