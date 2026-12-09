package io.github.jasoncai0.agent.eval;

import io.github.jasoncai0.agent.agent.AgentEvent;
import io.github.jasoncai0.agent.agent.RunSnapshot;
import io.github.jasoncai0.agent.memory.MemoryItem;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * L2 Deterministic Trajectory & Telemetry Grader:
 * Inspects {@link RunSnapshot} and emitted {@link AgentEvent} stream to measure efficiency,
 * tool errors, compactions, reflection/loop triggers, memory recall/admission behavior,
 * and required/forbidden event contracts.
 */
public final class TrajectoryGrader {
    private TrajectoryGrader() {
    }

    public record TrajectoryResult(
            String agentStatus,
            boolean statusMatched,
            int steps,
            int toolCalls,
            int toolErrors,
            int compactions,
            int contextOverflows,
            int reflections,
            int goalReviews,
            boolean goalReviewRejected,
            boolean loopDetected,
            boolean budgetExceeded,
            long promptTokens,
            long completionTokens,
            long totalTokens,
            long timeToFirstEditMs,
            long durationMs,
            boolean memoryRecalled,
            List<String> violations
    ) {
        public boolean trajectoryValid() {
            return statusMatched && violations.isEmpty();
        }
    }

    public static TrajectoryResult grade(EvalCase evalCase,
                                         List<RunSnapshot> snapshots,
                                         List<AgentEvent> events,
                                         List<MemoryItem> storedMemories,
                                         long wallDurationMs) {
        EvalCase.GradingSpec spec = evalCase.grading();
        RunSnapshot primary = snapshots.isEmpty() ? null : snapshots.get(snapshots.size() - 1);
        String agentStatus = primary == null ? "UNKNOWN" : primary.status();
        boolean statusMatched = spec.expectedAgentStatuses().stream()
                .anyMatch(s -> s.equalsIgnoreCase(agentStatus));

        int totalSteps = 0;
        long promptTokens = 0;
        long completionTokens = 0;
        long totalTokens = 0;
        for (RunSnapshot snap : snapshots) {
            totalSteps += Math.max(0, snap.step());
            if (snap.usage() != null) {
                promptTokens += snap.usage().promptTokens();
                completionTokens += snap.usage().completionTokens();
                totalTokens += snap.usage().totalTokens();
            }
        }

        int toolCalls = 0;
        int toolErrors = 0;
        int compactions = 0;
        int contextOverflows = 0;
        int reflections = 0;
        int goalReviews = 0;
        boolean lastGoalReviewAligned = true;
        boolean loopDetected = "LOOP_DETECTED".equalsIgnoreCase(agentStatus);
        boolean budgetExceeded = "BUDGET_EXCEEDED".equalsIgnoreCase(agentStatus);
        boolean memoryRecalled = false;
        long runStartedTs = primary != null && primary.startedAt() > 0 ? primary.startedAt() : 0L;
        long firstEditTs = -1L;

        Set<String> seenEventTypes = new HashSet<>();
        for (AgentEvent event : events) {
            String type = event.type();
            seenEventTypes.add(type);
            Map<String, Object> data = event.data();
            if ("run.started".equals(type) && runStartedTs <= 0L) {
                runStartedTs = event.timestamp();
            } else if ("tool.end".equals(type)) {
                toolCalls++;
                boolean ok = Boolean.TRUE.equals(data.get("ok"));
                if (!ok) {
                    toolErrors++;
                }
                String name = String.valueOf(data.getOrDefault("name", ""));
                if (ok && firstEditTs < 0L && ("write_file".equals(name) || "edit_file".equals(name))) {
                    firstEditTs = event.timestamp();
                }
            } else if ("compaction".equals(type) || "context.compacted".equals(type)) {
                compactions++;
            } else if ("context.overflow".equals(type)) {
                contextOverflows++;
            } else if ("reflection.requested".equals(type)) {
                reflections++;
            } else if ("loop.detected".equals(type)) {
                loopDetected = true;
            } else if ("budget.exceeded".equals(type)) {
                budgetExceeded = true;
            } else if ("goal.review".equals(type)) {
                goalReviews++;
                Object alignedObj = data.get("aligned");
                if (alignedObj instanceof Boolean b) {
                    lastGoalReviewAligned = b;
                }
            } else if ("memory.injected".equals(type) || "memory.recall.completed".equals(type)) {
                Object injected = data.get("injectedCount");
                Object selected = data.get("selectedCount");
                if ("memory.injected".equals(type)
                        || (injected instanceof Number n && n.intValue() > 0)
                        || (selected instanceof Number s && s.intValue() > 0)) {
                    memoryRecalled = true;
                }
            }
        }

        boolean goalReviewRejected = goalReviews > 0 && !lastGoalReviewAligned && "FAILED".equalsIgnoreCase(agentStatus);
        long timeToFirstEditMs = (firstEditTs > 0L && runStartedTs > 0L && firstEditTs >= runStartedTs)
                ? (firstEditTs - runStartedTs)
                : 0L;

        List<String> violations = new ArrayList<>();
        if (!statusMatched) {
            violations.add("Agent status '" + agentStatus + "' did not match expected " + spec.expectedAgentStatuses());
        }
        if (spec.maxAllowedTurns() > 0 && totalSteps > spec.maxAllowedTurns()) {
            violations.add("Steps " + totalSteps + " exceeded maxAllowedTurns " + spec.maxAllowedTurns());
        }
        for (String reqEvent : spec.requiredEvents()) {
            if (!seenEventTypes.contains(reqEvent)) {
                violations.add("Missing required trajectory event: " + reqEvent);
            }
        }
        for (String badEvent : spec.forbidEvents()) {
            if (seenEventTypes.contains(badEvent)) {
                violations.add("Hit forbidden trajectory event: " + badEvent);
            }
        }

        EvalCase.MemoryExpectation memExp = spec.memoryExpectation();
        if (memExp != null) {
            List<MemoryItem> safeMemories = storedMemories == null ? List.of() : storedMemories;
            if (safeMemories.size() < memExp.minStoredCount()) {
                violations.add("Stored memories " + safeMemories.size() + " < expected " + memExp.minStoredCount());
            }
            String joined = String.join("\n", safeMemories.stream().map(MemoryItem::text).toList());
            for (String must : memExp.mustContainSubstrings()) {
                if (!joined.toLowerCase().contains(must.toLowerCase())) {
                    violations.add("Stored memories missing expected phrase: '" + must + "'");
                }
            }
            for (String mustNot : memExp.mustNotContainSubstrings()) {
                if (joined.toLowerCase().contains(mustNot.toLowerCase())) {
                    violations.add("Stored memories leaked forbidden phrase: '" + mustNot + "'");
                }
            }
            if (memExp.requireRecallInjected() && !memoryRecalled) {
                violations.add("Expected memory recall injection in follow-up session, but none occurred");
            }
        }

        return new TrajectoryResult(
                agentStatus,
                statusMatched,
                totalSteps,
                toolCalls,
                toolErrors,
                compactions,
                contextOverflows,
                reflections,
                goalReviews,
                goalReviewRejected,
                loopDetected,
                budgetExceeded,
                promptTokens,
                completionTokens,
                totalTokens,
                timeToFirstEditMs,
                Math.max(1L, wallDurationMs),
                memoryRecalled,
                List.copyOf(violations)
        );
    }
}
