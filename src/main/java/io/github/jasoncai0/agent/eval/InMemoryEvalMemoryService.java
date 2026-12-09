package io.github.jasoncai0.agent.eval;

import io.github.jasoncai0.agent.memory.MemoryCandidate;
import io.github.jasoncai0.agent.memory.MemoryHealth;
import io.github.jasoncai0.agent.memory.MemoryItem;
import io.github.jasoncai0.agent.memory.MemoryMode;
import io.github.jasoncai0.agent.memory.MemoryPolicy;
import io.github.jasoncai0.agent.memory.MemoryScope;
import io.github.jasoncai0.agent.memory.MemoryService;
import io.github.jasoncai0.agent.memory.MemorySettings;

import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Deterministic in-process {@link MemoryService} used for two-session {@code memory-lifecycle}
 * evaluation when running in offline {@code replay} mode or without an external Mem0 sidecar.
 * Executes async admission writes synchronously so Session 2 deterministically observes Session 1's writes.
 */
public final class InMemoryEvalMemoryService implements MemoryService {
    private final MemorySettings settings;
    private final Path workspacesRoot;
    private final List<MemoryItem> items = new CopyOnWriteArrayList<>();

    public InMemoryEvalMemoryService(MemorySettings settings, Path workspacesRoot) {
        this.settings = settings == null ? MemorySettings.defaults() : settings;
        this.workspacesRoot = workspacesRoot;
    }

    @Override
    public MemoryMode mode() {
        return settings.mode();
    }

    @Override
    public MemoryHealth health() {
        return new MemoryHealth(true, "eval-in-memory", settings.mode().id(), "in-memory://eval", "healthy", 1L);
    }

    @Override
    public MemoryScope scope(Path workspace, String sessionId) {
        return MemoryPolicy.scope(settings, workspace, workspacesRoot, sessionId);
    }

    @Override
    public List<MemoryItem> recall(String query, MemoryScope scope, int limit) {
        int cap = Math.max(1, limit);
        Set<String> queryTokens = tokenize(query);
        List<MemoryItem> scored = new ArrayList<>();
        for (MemoryItem item : items) {
            if (!scope.projectId().equals(item.projectId()) && !item.global()) {
                continue;
            }
            double score = similarity(queryTokens, tokenize(item.text()));
            scored.add(new MemoryItem(
                    item.id(),
                    item.text(),
                    score,
                    item.kind(),
                    item.scope(),
                    item.projectId(),
                    item.source(),
                    item.createdAt(),
                    item.metadata()
            ));
        }
        scored.sort(Comparator.comparingDouble(MemoryItem::score).reversed());
        return scored.size() <= cap ? scored : scored.subList(0, cap);
    }

    @Override
    public String remember(MemoryCandidate candidate, MemoryScope scope) {
        if (candidate == null || candidate.text() == null || candidate.text().isBlank()) {
            return "";
        }
        String id = "mem-" + UUID.randomUUID().toString().substring(0, 8);
        long now = System.currentTimeMillis();
        Map<String, Object> meta = MemoryPolicy.metadata(scope, candidate, now);
        String projectId = candidate.global() ? MemoryScope.GLOBAL_PROJECT : scope.projectId();
        MemoryItem stored = new MemoryItem(
                id,
                MemoryPolicy.redact(candidate.text()),
                0.85,
                candidate.kind(),
                candidate.global() ? "global" : "project",
                projectId,
                candidate.source(),
                Instant.ofEpochMilli(now).toString(),
                meta
        );
        items.add(stored);
        return id;
    }

    @Override
    public List<MemoryItem> list(MemoryScope scope, int limit) {
        int cap = Math.max(1, limit);
        List<MemoryItem> out = new ArrayList<>();
        for (MemoryItem item : items) {
            if (scope == null || scope.projectId().equals(item.projectId()) || item.global()) {
                out.add(item);
                if (out.size() >= cap) {
                    break;
                }
            }
        }
        return out;
    }

    @Override
    public void forget(String id) {
        items.removeIf(item -> item.id().equals(id));
    }

    @Override
    public void submitAsync(Runnable task) {
        // Run synchronously in eval trials so Session 2 immediately sees Session 1's admitted memories.
        task.run();
    }

    public List<MemoryItem> allStored() {
        return List.copyOf(items);
    }

    private static Set<String> tokenize(String text) {
        if (text == null || text.isBlank()) {
            return Set.of();
        }
        String norm = text.toLowerCase(Locale.ROOT);
        Set<String> tokens = new HashSet<>();
        for (String part : norm.split("[^\\p{L}\\p{N}_]+")) {
            if (part.length() >= 2) {
                tokens.add(part);
            }
        }
        // Add CJK bigrams for Chinese recall matching
        String compact = norm.replaceAll("\\s+", "");
        for (int i = 0; i < compact.length() - 1; i++) {
            char a = compact.charAt(i);
            char b = compact.charAt(i + 1);
            if (Character.UnicodeScript.of(a) == Character.UnicodeScript.HAN
                    || Character.UnicodeScript.of(b) == Character.UnicodeScript.HAN) {
                tokens.add("" + a + b);
            }
        }
        return tokens;
    }

    private static double similarity(Set<String> query, Set<String> doc) {
        if (doc.isEmpty()) {
            return 0.35;
        }
        if (query.isEmpty()) {
            return 0.55;
        }
        int overlap = 0;
        for (String q : query) {
            if (doc.contains(q)) {
                overlap++;
            }
        }
        if (overlap == 0) {
            return 0.55;
        }
        return Math.min(0.98, 0.55 + (0.40 * overlap / Math.max(1, Math.min(query.size(), 6))));
    }
}
