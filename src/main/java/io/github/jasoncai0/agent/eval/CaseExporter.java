package io.github.jasoncai0.agent.eval;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import io.github.jasoncai0.agent.agent.RunSnapshot;
import io.github.jasoncai0.agent.config.AppConfig;
import io.github.jasoncai0.agent.memory.MemoryPolicy;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Stream;

/**
 * Failure-to-Dataset Flywheel ({@code --eval-export-run <runId> --out <dir>}):
 * Scaffolds a reusable {@code case.json} + {@code seed/} + {@code hidden-tests/} directory
 * from a real Jade session while redacting credentials and excluding runtime artifacts.
 */
public final class CaseExporter {
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(SerializationFeature.INDENT_OUTPUT);
    private static final long MAX_SEED_FILE_BYTES = 256_000L;

    private CaseExporter() {
    }

    public record ExportResult(
            String runId,
            String caseId,
            Path outputDir,
            int copiedSeedFiles,
            int extractedTurns
    ) {
    }

    public static ExportResult exportRun(AppConfig config, String runId, Path outputDir) {
        if (runId == null || runId.isBlank()) {
            throw new IllegalArgumentException("--eval-export-run requires a non-blank runId");
        }
        String cleanRunId = runId.strip();
        Path workspaceDir = locateWorkspace(config.workspacesDir(), cleanRunId);
        if (workspaceDir == null || !Files.isDirectory(workspaceDir)) {
            throw new IllegalArgumentException("Cannot locate workspace for runId: " + cleanRunId
                    + " under " + config.workspacesDir());
        }

        List<String> turns = extractUserTurns(workspaceDir);
        if (turns.isEmpty()) {
            turns = List.of("Reproduce task from exported run " + cleanRunId);
        }

        String caseId = sanitizeCaseId(outputDir.getFileName() != null
                ? outputDir.getFileName().toString()
                : "exported-" + cleanRunId);
        Path targetRoot = outputDir.toAbsolutePath().normalize();
        Path seedRoot = targetRoot.resolve("seed");
        Path hiddenRoot = targetRoot.resolve("hidden-tests");

        try {
            Files.createDirectories(seedRoot);
            Files.createDirectories(hiddenRoot);
            int copied = copyRedactedWorkspace(workspaceDir, seedRoot);
            String detectedLang = detectLanguage(seedRoot);

            Map<String, Object> manifest = new LinkedHashMap<>();
            manifest.put("id", caseId);
            manifest.put("category", "bugfix-regression");
            manifest.put("language", detectedLang);
            manifest.put("tiers", List.of("t1"));
            manifest.put("description", "Exported from session " + cleanRunId + " — add hidden test assertions before committing.");
            manifest.put("turns", turns);
            manifest.put("protectedPaths", List.of());
            manifest.put("autoApproveKinds", List.of("FILE_WRITE", "COMMAND", "EXECUTE"));
            manifest.put("limits", Map.of(
                    "maxSteps", 20,
                    "tokenBudget", 250_000,
                    "timeoutSeconds", 180,
                    "goalMode", true,
                    "autoVerify", true
            ));
            manifest.put("grading", Map.of(
                    "hiddenTestsDir", "hidden-tests",
                    "verifyCommand", defaultVerifyCommand(detectedLang),
                    "expectedExitCode", 0,
                    "expectedAgentStatuses", List.of("SUCCEEDED"),
                    "expectedStdoutContains", List.of()
            ));

            Files.writeString(targetRoot.resolve("case.json"), JSON.writeValueAsString(manifest) + "\n");
            Path readme = hiddenRoot.resolve("README.md");
            if (!Files.exists(readme)) {
                Files.writeString(readme, """
                        # Hidden Acceptance Tests

                        Add deterministic acceptance tests in this directory and update `grading.verifyCommand`
                        in `../case.json` so this exported session becomes a permanent regression gate.
                        """);
            }
            return new ExportResult(cleanRunId, caseId, targetRoot, copied, turns.size());
        } catch (IOException e) {
            throw new UncheckedIOException("Failed exporting run " + cleanRunId + " to " + targetRoot, e);
        }
    }

    private static Path locateWorkspace(Path workspacesRoot, String runId) {
        if (!Files.isDirectory(workspacesRoot)) {
            return null;
        }
        Path direct = workspacesRoot.resolve(runId).normalize();
        if (direct.startsWith(workspacesRoot) && Files.isDirectory(direct)) {
            return direct;
        }
        try (Stream<Path> dirs = Files.list(workspacesRoot)) {
            for (Path dir : dirs.filter(Files::isDirectory).toList()) {
                if (dir.getFileName().toString().startsWith(".")) {
                    continue;
                }
                Path transcript = dir.resolve(".agent").resolve("transcript.json");
                if (!Files.isRegularFile(transcript)) {
                    continue;
                }
                try {
                    JsonNode root = JSON.readTree(Files.readString(transcript));
                    JsonNode snap = root.get("snapshot");
                    if (snap != null && runId.equalsIgnoreCase(snap.path("id").asText(""))) {
                        return dir;
                    }
                    if (runId.equalsIgnoreCase(root.path("id").asText(""))) {
                        return dir;
                    }
                } catch (IOException ignored) {
                }
            }
        } catch (IOException e) {
            return null;
        }
        return null;
    }

    private static List<String> extractUserTurns(Path workspaceDir) {
        Path transcript = workspaceDir.resolve(".agent").resolve("transcript.json");
        if (!Files.isRegularFile(transcript)) {
            return List.of();
        }
        List<String> turns = new ArrayList<>();
        try {
            JsonNode root = JSON.readTree(Files.readString(transcript));
            JsonNode messages = root.get("messages");
            if (messages != null && messages.isArray()) {
                for (JsonNode msg : messages) {
                    if ("USER".equalsIgnoreCase(msg.path("role").asText(""))) {
                        String content = MemoryPolicy.redact(msg.path("content").asText("")).strip();
                        if (!content.isEmpty() && !content.startsWith("REFLECTION CHECKPOINT")) {
                            turns.add(content);
                        }
                    }
                }
            }
            if (turns.isEmpty()) {
                JsonNode snap = root.get("snapshot");
                String task = snap != null ? snap.path("task").asText("") : root.path("task").asText("");
                task = MemoryPolicy.redact(task).strip();
                if (!task.isEmpty()) {
                    turns.add(task);
                }
            }
        } catch (IOException ignored) {
        }
        return turns;
    }

    private static int copyRedactedWorkspace(Path sourceRoot, Path seedRoot) throws IOException {
        int copied = 0;
        Path normSource = sourceRoot.toAbsolutePath().normalize();
        try (Stream<Path> walk = Files.walk(normSource, 6)) {
            for (Path entry : walk.filter(Files::isRegularFile).sorted().toList()) {
                Path rel = normSource.relativize(entry);
                String unixRel = rel.toString().replace('\\', '/');
                if (shouldSkipArtifact(unixRel) || Files.size(entry) > MAX_SEED_FILE_BYTES) {
                    continue;
                }
                Path dest = seedRoot.resolve(rel).normalize();
                if (!dest.startsWith(seedRoot)) {
                    continue;
                }
                if (dest.getParent() != null) {
                    Files.createDirectories(dest.getParent());
                }
                try {
                    String content = Files.readString(entry, StandardCharsets.UTF_8);
                    Files.writeString(dest, MemoryPolicy.redact(content), StandardCharsets.UTF_8);
                    copied++;
                } catch (IOException nonUtf8) {
                    // Skip binary build outputs in exported seed directories
                }
            }
        }
        return copied;
    }

    private static boolean shouldSkipArtifact(String unixRel) {
        String lower = unixRel.toLowerCase(Locale.ROOT);
        return lower.startsWith(".agent/")
                || lower.startsWith(".git/")
                || lower.startsWith("target/")
                || lower.startsWith("build/")
                || lower.startsWith("node_modules/")
                || lower.startsWith("__pycache__/")
                || lower.startsWith(".toolchain/")
                || lower.equals(".env")
                || lower.endsWith(".class")
                || lower.endsWith(".jar")
                || lower.endsWith(".pyc");
    }

    private static String detectLanguage(Path seedRoot) throws IOException {
        try (Stream<Path> walk = Files.walk(seedRoot, 4)) {
            List<String> names = walk.filter(Files::isRegularFile)
                    .map(p -> p.getFileName().toString().toLowerCase(Locale.ROOT))
                    .toList();
            if (names.stream().anyMatch(n -> n.endsWith(".go") || n.equals("go.mod"))) return "go";
            if (names.stream().anyMatch(n -> n.endsWith(".py"))) return "python";
            if (names.stream().anyMatch(n -> n.endsWith(".js") || n.endsWith(".mjs"))) return "javascript";
            return "java";
        }
    }

    private static String defaultVerifyCommand(String language) {
        return switch (language) {
            case "python" -> "python3 -m unittest discover -s . -p 'test_*.py'";
            case "javascript" -> "node --test";
            case "go" -> "go test ./...";
            default -> "javac *.java && java -ea HiddenTest";
        };
    }

    private static String sanitizeCaseId(String raw) {
        String clean = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT)
                .replaceAll("[^a-z0-9._-]+", "-")
                .replaceAll("(^-+|-+$)", "");
        return clean.isEmpty() ? "exported-case" : clean;
    }
}
