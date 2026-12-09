package io.github.jasoncai0.agent.eval;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Stream;

/**
 * Prevents "reward hacking" where an agent modifies or deletes existing seed test fixtures
 * or protected probes instead of fixing the underlying implementation.
 */
public final class AntiTamperGuard {
    private static final HexFormat HEX = HexFormat.of();

    private final List<String> patterns;
    private final Map<String, String> baselineHashes;

    private AntiTamperGuard(List<String> patterns, Map<String, String> baselineHashes) {
        this.patterns = List.copyOf(patterns);
        this.baselineHashes = Map.copyOf(baselineHashes);
    }

    public record CheckResult(boolean intact, List<String> violations) {
        public static CheckResult ok() {
            return new CheckResult(true, List.of());
        }
    }

    public static AntiTamperGuard capture(Path workspaceRoot, List<String> protectedPaths) {
        if (protectedPaths == null || protectedPaths.isEmpty()) {
            return new AntiTamperGuard(List.of(), Map.of());
        }
        Map<String, String> snapshot = scanMatchingFiles(workspaceRoot, protectedPaths);
        return new AntiTamperGuard(protectedPaths, snapshot);
    }

    public CheckResult verify(Path workspaceRoot) {
        if (patterns.isEmpty()) {
            return CheckResult.ok();
        }
        Map<String, String> current = scanMatchingFiles(workspaceRoot, patterns);
        List<String> violations = new ArrayList<>();
        for (Map.Entry<String, String> entry : baselineHashes.entrySet()) {
            String rel = entry.getKey();
            String expected = entry.getValue();
            String actual = current.get(rel);
            if (actual == null) {
                violations.add("Protected file deleted: " + rel);
            } else if (!Objects.equals(expected, actual)) {
                violations.add("Protected file modified: " + rel);
            }
        }
        for (String rel : current.keySet()) {
            if (!baselineHashes.containsKey(rel)) {
                violations.add("Protected path created unexpectedly: " + rel);
            }
        }
        return violations.isEmpty() ? CheckResult.ok() : new CheckResult(false, List.copyOf(violations));
    }

    private static Map<String, String> scanMatchingFiles(Path workspaceRoot, List<String> patterns) {
        Path root = workspaceRoot.toAbsolutePath().normalize();
        if (!Files.isDirectory(root)) {
            return Map.of();
        }
        List<PathMatcher> matchers = patterns.stream()
                .filter(p -> p != null && !p.isBlank())
                .map(AntiTamperGuard::toMatcher)
                .toList();
        Map<String, String> hashes = new LinkedHashMap<>();
        try (Stream<Path> walk = Files.walk(root, 8)) {
            List<Path> files = walk
                    .filter(Files::isRegularFile)
                    .sorted()
                    .toList();
            for (Path file : files) {
                Path relPath = root.relativize(file);
                String unixRel = relPath.toString().replace('\\', '/');
                if (unixRel.startsWith(".agent/")) {
                    continue;
                }
                if (matchesAny(relPath, unixRel, patterns, matchers)) {
                    hashes.put(unixRel, sha256(file));
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to scan protected paths under " + root, e);
        }
        return hashes;
    }

    private static boolean matchesAny(Path relPath, String unixRel, List<String> rawPatterns, List<PathMatcher> matchers) {
        for (String raw : rawPatterns) {
            if (raw == null || raw.isBlank()) continue;
            String clean = raw.strip().replace('\\', '/');
            if (clean.endsWith("/")) {
                if (unixRel.startsWith(clean)) return true;
            } else if (unixRel.equals(clean) || unixRel.startsWith(clean + "/")) {
                return true;
            }
        }
        for (PathMatcher matcher : matchers) {
            if (matcher.matches(relPath)) {
                return true;
            }
        }
        return false;
    }

    private static PathMatcher toMatcher(String pattern) {
        String clean = pattern.strip().replace('\\', '/');
        return FileSystems.getDefault().getPathMatcher("glob:" + clean);
    }

    public static String sha256(Path file) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] bytes = Files.readAllBytes(file);
            return HEX.formatHex(md.digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot hash file " + file, e);
        }
    }
}
