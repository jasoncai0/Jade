package io.github.jasoncai0.agent.eval;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

/**
 * Durable local archive store under {@code <workspacesDir>/.archives/evals/<evalId>/report.json}
 * and {@code report.md}. Works identically when MySQL is disabled ({@code JADE_MYSQL_URL=off})
 * and produces human-readable reports alongside MySQL persistence when enabled.
 */
public final class FileEvalStore implements EvalStore {
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(SerializationFeature.INDENT_OUTPUT);

    private final Path evalArchivesRoot;

    public FileEvalStore(Path workspacesDir) {
        this.evalArchivesRoot = workspacesDir.toAbsolutePath().normalize()
                .resolve(".archives").resolve("evals");
    }

    public Path archiveDir(String evalId) {
        return evalArchivesRoot.resolve(safeId(evalId));
    }

    @Override
    public void saveRun(EvalRunSummary summary, List<EvalTrialResult> trials) {
        try {
            Path dir = archiveDir(summary.evalId());
            Files.createDirectories(dir);
            Map<String, Object> doc = new LinkedHashMap<>();
            doc.put("summary", summary);
            doc.put("breakdown", EvalMetrics.breakdown(trials, summary.trialsPerCase()));
            doc.put("trials", trials == null ? List.of() : trials);

            Path tmpJson = dir.resolve("report.json.tmp");
            Files.writeString(tmpJson, JSON.writeValueAsString(doc) + "\n");
            Files.move(tmpJson, dir.resolve("report.json"), StandardCopyOption.REPLACE_EXISTING);

            String md = EvalReportRenderer.renderMarkdown(summary, trials == null ? List.of() : trials, null);
            Files.writeString(dir.resolve("report.md"), md);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to write eval report for " + summary.evalId(), e);
        }
    }

    @Override
    public List<EvalRunSummary> listRuns(String suiteName, int limit) {
        if (!Files.isDirectory(evalArchivesRoot)) {
            return List.of();
        }
        int cap = Math.max(1, Math.min(limit, 200));
        List<EvalRunSummary> runs = new ArrayList<>();
        try (Stream<Path> dirs = Files.list(evalArchivesRoot)) {
            for (Path dir : dirs.filter(Files::isDirectory).toList()) {
                Path report = dir.resolve("report.json");
                if (!Files.isRegularFile(report)) continue;
                try {
                    JsonNode root = JSON.readTree(Files.readString(report));
                    JsonNode sNode = root.get("summary");
                    if (sNode != null && sNode.isObject()) {
                        EvalRunSummary s = JSON.treeToValue(sNode, EvalRunSummary.class);
                        if (suiteName == null || suiteName.isBlank()
                                || s.suiteName().equalsIgnoreCase(suiteName.strip())) {
                            runs.add(s);
                        }
                    }
                } catch (Exception ignored) {
                    // Ignore corrupted partial report directories
                }
            }
        } catch (IOException e) {
            return List.of();
        }
        runs.sort(Comparator.comparingLong(EvalRunSummary::createdAtMs).reversed());
        return runs.size() <= cap ? List.copyOf(runs) : List.copyOf(runs.subList(0, cap));
    }

    @Override
    public Optional<EvalRunSummary> findRun(String evalId) {
        if (evalId == null || evalId.isBlank()) {
            return Optional.empty();
        }
        Path report = archiveDir(evalId).resolve("report.json");
        if (!Files.isRegularFile(report)) {
            return Optional.empty();
        }
        try {
            JsonNode root = JSON.readTree(Files.readString(report));
            JsonNode sNode = root.get("summary");
            if (sNode == null || !sNode.isObject()) {
                return Optional.empty();
            }
            return Optional.of(JSON.treeToValue(sNode, EvalRunSummary.class));
        } catch (IOException e) {
            return Optional.empty();
        }
    }

    @Override
    public List<EvalTrialResult> listTrials(String evalId, int limit) {
        if (evalId == null || evalId.isBlank()) {
            return List.of();
        }
        Path report = archiveDir(evalId).resolve("report.json");
        if (!Files.isRegularFile(report)) {
            return List.of();
        }
        int cap = Math.max(1, Math.min(limit, 1_000));
        try {
            JsonNode root = JSON.readTree(Files.readString(report));
            JsonNode tNode = root.get("trials");
            if (tNode == null || !tNode.isArray()) {
                return List.of();
            }
            List<EvalTrialResult> out = new ArrayList<>();
            for (JsonNode item : tNode) {
                out.add(JSON.treeToValue(item, EvalTrialResult.class));
                if (out.size() >= cap) break;
            }
            out.sort(Comparator.comparing(EvalTrialResult::caseId).thenComparingInt(EvalTrialResult::trialNo));
            return List.copyOf(out);
        } catch (IOException e) {
            return List.of();
        }
    }

    private static String safeId(String raw) {
        String clean = raw == null ? "" : raw.strip();
        if (!clean.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,63}")) {
            throw new IllegalArgumentException("Invalid evalId: " + raw);
        }
        return clean;
    }
}
