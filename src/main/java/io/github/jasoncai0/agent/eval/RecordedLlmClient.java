package io.github.jasoncai0.agent.eval;

import io.github.jasoncai0.agent.llm.ChatMessage;
import io.github.jasoncai0.agent.llm.ChatRequest;
import io.github.jasoncai0.agent.llm.ChatResult;
import io.github.jasoncai0.agent.llm.LlmClient;
import io.github.jasoncai0.agent.llm.LlmException;
import io.github.jasoncai0.agent.llm.Role;
import io.github.jasoncai0.agent.llm.ToolCall;
import io.github.jasoncai0.agent.llm.Usage;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Thread-safe deterministic {@link LlmClient} backed by an {@link LlmCassette}.
 * Used in {@code --eval-mode replay} (including T0 CI gates) so real compilers,
 * workspace tools, compaction, permissions, memory admission, and hidden tests
 * execute against reproducible model steps with zero network cost.
 */
public final class RecordedLlmClient implements LlmClient {
    private static final Pattern SPILL_PATH_PATTERN =
            Pattern.compile("(\\.agent/tool-results/[^;\\s\\]]+\\.txt)");

    private final LlmCassette cassette;
    private final Map<String, Deque<LlmCassette.Step>> queues = new HashMap<>();

    public RecordedLlmClient(LlmCassette cassette) {
        this.cassette = cassette;
        for (LlmCassette.Step step : cassette.steps()) {
            queues.computeIfAbsent(step.channel(), k -> new ArrayDeque<>()).addLast(step);
        }
    }

    @Override
    public synchronized ChatResult chat(ChatRequest request) throws LlmException {
        String channel = LlmCassette.classifyChannel(request);
        Deque<LlmCassette.Step> queue = queues.get(channel);
        if (queue != null && !queue.isEmpty()) {
            return substitutePlaceholders(queue.removeFirst().toChatResult(), request);
        }
        if (LlmCassette.CH_GOAL_REVIEW.equals(channel) && cassette.defaultGoalAligned()) {
            return new ChatResult(
                    "{\"aligned\":true,\"missing\":[],\"issues\":[]}",
                    null,
                    List.of(),
                    "stop",
                    new Usage(80, 20, 100)
            );
        }
        if (LlmCassette.CH_COMPACTION.equals(channel)) {
            return new ChatResult(
                    "Pinned summary: preserved user constraints, edited files, and verification state.",
                    null,
                    List.of(),
                    "stop",
                    new Usage(100, 30, 130)
            );
        }
        throw new LlmException("Replay cassette '" + cassette.caseId()
                + "' exhausted for channel '" + channel + "'");
    }

    @Override
    public String requestBody(ChatRequest request) {
        return "{\"replay\":true,\"caseId\":\"" + cassette.caseId()
                + "\",\"channel\":\"" + LlmCassette.classifyChannel(request)
                + "\",\"messages\":" + request.messages().size() + "}";
    }

    private static ChatResult substitutePlaceholders(ChatResult raw, ChatRequest request) {
        if (raw.toolCalls().isEmpty()) {
            return raw;
        }
        boolean hasTemplate = raw.toolCalls().stream()
                .anyMatch(tc -> tc.arguments().contains("{{LAST_SPILL_PATH}}"));
        if (!hasTemplate) {
            return raw;
        }
        String spillPath = findLastSpillPath(request.messages());
        if (spillPath.isEmpty()) {
            return raw;
        }
        List<ToolCall> updated = new ArrayList<>();
        for (ToolCall tc : raw.toolCalls()) {
            updated.add(new ToolCall(
                    tc.id(),
                    tc.name(),
                    tc.arguments().replace("{{LAST_SPILL_PATH}}", spillPath)
            ));
        }
        return new ChatResult(raw.content(), raw.reasoningContent(), updated, raw.finishReason(), raw.usage());
    }

    private static String findLastSpillPath(List<ChatMessage> messages) {
        for (int i = messages.size() - 1; i >= 0; i--) {
            ChatMessage m = messages.get(i);
            if (m.role() == Role.TOOL && m.content() != null) {
                Matcher matcher = SPILL_PATH_PATTERN.matcher(m.content());
                if (matcher.find()) {
                    return matcher.group(1);
                }
            }
        }
        return "";
    }
}
