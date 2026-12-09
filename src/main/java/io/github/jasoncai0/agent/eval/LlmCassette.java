package io.github.jasoncai0.agent.eval;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import io.github.jasoncai0.agent.llm.ChatRequest;
import io.github.jasoncai0.agent.llm.ChatResult;
import io.github.jasoncai0.agent.llm.ResponseFormat;
import io.github.jasoncai0.agent.llm.ToolCall;
import io.github.jasoncai0.agent.llm.ToolSpec;
import io.github.jasoncai0.agent.llm.Usage;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Deterministic LLM response cassette for T0 offline replay and recording.
 * Steps are demultiplexed by call channel ({@code agent}, {@code goal_review},
 * {@code compaction}, {@code memory_admission}, {@code subagent}, {@code team})
 * so concurrent virtual-thread calls never race on step ordering.
 */
public record LlmCassette(
        String caseId,
        boolean defaultGoalAligned,
        List<Step> steps
) {
    public static final String CH_AGENT = "agent";
    public static final String CH_GOAL_REVIEW = "goal_review";
    public static final String CH_COMPACTION = "compaction";
    public static final String CH_MEMORY_ADMISSION = "memory_admission";
    public static final String CH_SUBAGENT = "subagent";
    public static final String CH_TEAM = "team";

    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(SerializationFeature.INDENT_OUTPUT);

    public LlmCassette {
        caseId = caseId == null ? "" : caseId.strip();
        steps = steps == null ? List.of() : List.copyOf(steps);
    }

    public record Step(
            String channel,
            String content,
            String reasoningContent,
            List<ToolCall> toolCalls,
            String finishReason,
            Usage usage
    ) {
        public Step {
            channel = channel == null || channel.isBlank() ? CH_AGENT : channel.strip();
            toolCalls = toolCalls == null ? List.of() : List.copyOf(toolCalls);
            finishReason = finishReason == null || finishReason.isBlank()
                    ? (toolCalls.isEmpty() ? "stop" : "tool_calls")
                    : finishReason.strip();
            usage = usage == null ? new Usage(120, 60, 180) : usage;
        }

        public ChatResult toChatResult() {
            return new ChatResult(content, reasoningContent, toolCalls, finishReason, usage);
        }

        public static Step fromChatResult(String channel, ChatResult result) {
            return new Step(
                    channel,
                    result.content(),
                    result.reasoningContent(),
                    result.toolCalls(),
                    result.finishReason(),
                    result.usage()
            );
        }
    }

    /** Classifies any Jade {@link ChatRequest} into its deterministic execution channel. */
    public static String classifyChannel(ChatRequest request) {
        List<ToolSpec> tools = request.tools();
        if (tools.size() == 1 && "emit_memory".equals(tools.get(0).name())) {
            return CH_MEMORY_ADMISSION;
        }
        if (tools.isEmpty()) {
            if (request.responseFormat() == ResponseFormat.JSON_OBJECT) {
                return CH_GOAL_REVIEW;
            }
            return CH_COMPACTION;
        }
        Set<String> names = tools.stream().map(ToolSpec::name).collect(Collectors.toSet());
        if (!names.contains("write_file")) {
            return CH_SUBAGENT;
        }
        if (!names.contains("ask_user")) {
            return CH_TEAM;
        }
        return CH_AGENT;
    }

    public static LlmCassette load(Path file) {
        if (file == null || !Files.isRegularFile(file)) {
            throw new IllegalArgumentException("LLM replay cassette not found: " + file);
        }
        try {
            JsonNode root = JSON.readTree(Files.readString(file));
            String caseId = root.path("caseId").asText("");
            boolean defaultGoalAligned = root.path("defaultGoalAligned").asBoolean(true);
            List<Step> steps = new ArrayList<>();
            JsonNode arr = root.get("steps");
            if (arr != null && arr.isArray()) {
                for (JsonNode item : arr) {
                    String channel = item.path("channel").asText(CH_AGENT);
                    String content = item.hasNonNull("content") ? item.get("content").asText() : null;
                    String reasoning = item.hasNonNull("reasoningContent") ? item.get("reasoningContent").asText() : null;
                    String finishReason = item.path("finishReason").asText("");
                    List<ToolCall> calls = new ArrayList<>();
                    JsonNode tcNode = item.get("toolCalls");
                    if (tcNode != null && tcNode.isArray()) {
                        for (JsonNode tc : tcNode) {
                            String id = tc.path("id").asText("");
                            String name = tc.path("name").asText("");
                            JsonNode argsNode = tc.get("arguments");
                            String args = argsNode == null ? "{}"
                                    : (argsNode.isTextual() ? argsNode.asText() : JSON.writeValueAsString(argsNode));
                            calls.add(new ToolCall(id, name, args));
                        }
                    }
                    Usage usage = new Usage(120, 60, 180);
                    JsonNode uNode = item.get("usage");
                    if (uNode != null && uNode.isObject()) {
                        int p = uNode.path("promptTokens").asInt(120);
                        int c = uNode.path("completionTokens").asInt(60);
                        int t = uNode.path("totalTokens").asInt(p + c);
                        usage = new Usage(p, c, t);
                    }
                    steps.add(new Step(channel, content, reasoning, calls, finishReason, usage));
                }
            }
            return new LlmCassette(caseId, defaultGoalAligned, steps);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to read cassette " + file, e);
        }
    }

    public void save(Path file) {
        try {
            if (file.getParent() != null) {
                Files.createDirectories(file.getParent());
            }
            Map<String, Object> root = new LinkedHashMap<>();
            root.put("caseId", caseId);
            root.put("defaultGoalAligned", defaultGoalAligned);
            List<Map<String, Object>> stepList = new ArrayList<>();
            for (Step step : steps) {
                Map<String, Object> s = new LinkedHashMap<>();
                s.put("channel", step.channel());
                if (step.content() != null) {
                    s.put("content", step.content());
                }
                if (step.reasoningContent() != null && !step.reasoningContent().isEmpty()) {
                    s.put("reasoningContent", step.reasoningContent());
                }
                if (!step.toolCalls().isEmpty()) {
                    List<Map<String, Object>> calls = new ArrayList<>();
                    for (ToolCall tc : step.toolCalls()) {
                        Map<String, Object> c = new LinkedHashMap<>();
                        c.put("id", tc.id());
                        c.put("name", tc.name());
                        c.put("arguments", tc.arguments());
                        calls.add(c);
                    }
                    s.put("toolCalls", calls);
                }
                s.put("finishReason", step.finishReason());
                s.put("usage", Map.of(
                        "promptTokens", step.usage().promptTokens(),
                        "completionTokens", step.usage().completionTokens(),
                        "totalTokens", step.usage().totalTokens()
                ));
                stepList.add(s);
            }
            root.put("steps", stepList);
            Files.writeString(file, JSON.writeValueAsString(root) + "\n");
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to write cassette " + file, e);
        }
    }
}
