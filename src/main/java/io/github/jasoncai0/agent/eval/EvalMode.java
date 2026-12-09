package io.github.jasoncai0.agent.eval;

import java.util.Locale;

/** Execution mode for Jade Eval runs. */
public enum EvalMode {
    /** Offline deterministic replay from per-case JSON cassettes (zero API cost, real compiler/test grading). */
    REPLAY("replay"),
    /** Live execution against configured LLM endpoint (e.g., DeepSeek API). */
    LIVE("live"),
    /** Live execution that also records LLM responses into case cassettes. */
    RECORD("record");

    private final String id;

    EvalMode(String id) {
        this.id = id;
    }

    public String id() {
        return id;
    }

    public static EvalMode fromId(String raw) {
        if (raw == null || raw.isBlank()) {
            return LIVE;
        }
        return switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "replay", "offline" -> REPLAY;
            case "live", "online" -> LIVE;
            case "record", "capture" -> RECORD;
            default -> throw new IllegalArgumentException(
                    "Invalid --eval-mode '" + raw + "' (expected: replay, live, record)");
        };
    }
}
