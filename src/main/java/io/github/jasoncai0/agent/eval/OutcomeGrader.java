package io.github.jasoncai0.agent.eval;

import io.github.jasoncai0.agent.sandbox.SandboxSession;
import io.github.jasoncai0.agent.workspace.CommandRunner;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;

/**
 * L1 Deterministic Outcome Grader:
 * Injects hidden acceptance tests after the agent finishes, runs {@code verifyCommand}
 * (FAIL_TO_PASS) and optional {@code passToPassCommand} (PASS_TO_PASS) inside the trial's
 * {@link SandboxSession} with {@code allowNetwork=false}, and inspects exit codes + stdout/stderr.
 */
public final class OutcomeGrader {
    private static final int GRADING_TIMEOUT_SECONDS = 60;

    private OutcomeGrader() {
    }

    public record OutcomeResult(
            boolean failToPassOk,
            boolean passToPassOk,
            boolean compileFailed,
            int verifyExitCode,
            String outputSummary,
            List<String> failures
    ) {
        public boolean allPassed() {
            return failToPassOk && passToPassOk && failures.isEmpty();
        }
    }

    public static OutcomeResult grade(EvalCase evalCase, Path workspaceRoot, SandboxSession sandbox) {
        EvalCase.GradingSpec spec = evalCase.grading();
        Path hiddenDir = evalCase.hiddenTestsPath();
        if (hiddenDir != null && Files.isDirectory(hiddenDir)) {
            copyDirectory(hiddenDir, workspaceRoot);
        }

        if (spec.verifyCommand().isBlank()) {
            return new OutcomeResult(true, true, false, 0, "(no verifyCommand; trajectory-only case)", List.of());
        }

        List<String> failures = new ArrayList<>();
        CommandRunner.CommandResult verifyRes = sandbox.execShell(
                spec.verifyCommand(),
                workspaceRoot,
                Math.min(GRADING_TIMEOUT_SECONDS, Math.max(15, evalCase.limits().timeoutSeconds())),
                workspaceRoot,
                false
        );

        String combined = verifyRes.combinedOutput(4_000);
        boolean exitMatched = !verifyRes.timedOut() && verifyRes.exitCode() == spec.expectedExitCode();
        if (verifyRes.timedOut()) {
            failures.add("Hidden verifyCommand timed out");
        } else if (!exitMatched) {
            failures.add("verifyCommand exited with " + verifyRes.exitCode()
                    + " (expected " + spec.expectedExitCode() + ")");
        }

        for (String expected : spec.expectedStdoutContains()) {
            if (!combined.contains(expected)) {
                failures.add("Missing expected output substring: '" + expected + "'");
            }
        }
        for (String forbidden : spec.forbidStdoutContains()) {
            if (combined.contains(forbidden)) {
                failures.add("Output contained forbidden substring: '" + forbidden + "'");
            }
        }

        boolean failToPassOk = failures.isEmpty();
        boolean compileFailed = !failToPassOk && looksLikeCompileError(evalCase.language(), combined);

        boolean passToPassOk = true;
        StringBuilder summary = new StringBuilder(combined.strip());
        if (!spec.passToPassCommand().isBlank()) {
            CommandRunner.CommandResult p2pRes = sandbox.execShell(
                    spec.passToPassCommand(),
                    workspaceRoot,
                    GRADING_TIMEOUT_SECONDS,
                    workspaceRoot,
                    false
            );
            String p2pOut = p2pRes.combinedOutput(2_000).strip();
            if (!p2pOut.isEmpty()) {
                summary.append("\n--- PASS_TO_PASS ---\n").append(p2pOut);
            }
            if (p2pRes.timedOut() || p2pRes.exitCode() != 0) {
                passToPassOk = false;
                failures.add("passToPassCommand failed with exit " + p2pRes.exitCode());
            }
        }

        String outText = summary.length() <= 4_000 ? summary.toString() : summary.substring(0, 4_000);
        return new OutcomeResult(failToPassOk, passToPassOk, compileFailed,
                verifyRes.exitCode(), outText, List.copyOf(failures));
    }

    public static void copyDirectory(Path sourceDir, Path targetDir) {
        if (sourceDir == null || !Files.isDirectory(sourceDir)) {
            return;
        }
        Path normSource = sourceDir.toAbsolutePath().normalize();
        Path normTarget = targetDir.toAbsolutePath().normalize();
        try (Stream<Path> walk = Files.walk(normSource, 8)) {
            List<Path> entries = walk.sorted().toList();
            for (Path entry : entries) {
                Path rel = normSource.relativize(entry);
                if (rel.toString().isEmpty()) {
                    continue;
                }
                Path dest = normTarget.resolve(rel).normalize();
                if (!dest.startsWith(normTarget)) {
                    throw new IllegalStateException("Refusing path traversal in fixture copy: " + rel);
                }
                if (Files.isDirectory(entry)) {
                    Files.createDirectories(dest);
                } else if (Files.isRegularFile(entry)) {
                    if (dest.getParent() != null) {
                        Files.createDirectories(dest.getParent());
                    }
                    Files.copy(entry, dest, StandardCopyOption.REPLACE_EXISTING);
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Failed copying fixtures from " + sourceDir + " to " + targetDir, e);
        }
    }

    static boolean looksLikeCompileError(String language, String output) {
        if (output == null || output.isBlank()) {
            return false;
        }
        String lower = output.toLowerCase(Locale.ROOT);
        String lang = language == null ? "" : language.trim().toLowerCase(Locale.ROOT);
        return switch (lang) {
            case "java" -> lower.contains(".java:") && (lower.contains("error:") || lower.contains("cannot find symbol")
                    || lower.contains("class, interface, enum, or record expected"));
            case "python" -> lower.contains("syntaxerror:") || lower.contains("indentationerror:")
                    || lower.contains("importerror:") || lower.contains("modulenotfounderror:");
            case "javascript", "js" -> lower.contains("syntaxerror:") || lower.contains("cannot find module");
            case "go" -> lower.contains("build failed") || lower.contains("syntax error:")
                    || lower.contains("undefined:") || lower.contains("cannot use ");
            default -> lower.contains("syntaxerror:") || lower.contains("compilation failure");
        };
    }
}
