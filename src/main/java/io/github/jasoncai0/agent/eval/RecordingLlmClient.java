package io.github.jasoncai0.agent.eval;

import io.github.jasoncai0.agent.llm.ChatRequest;
import io.github.jasoncai0.agent.llm.ChatResult;
import io.github.jasoncai0.agent.llm.LlmClient;
import io.github.jasoncai0.agent.llm.LlmException;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Wraps a live {@link LlmClient} and records every response into an {@link LlmCassette}. */
public final class RecordingLlmClient implements LlmClient {
    private final String caseId;
    private final LlmClient delegate;
    private final List<LlmCassette.Step> recorded = Collections.synchronizedList(new ArrayList<>());

    public RecordingLlmClient(String caseId, LlmClient delegate) {
        this.caseId = caseId;
        this.delegate = delegate;
    }

    @Override
    public ChatResult chat(ChatRequest request) throws LlmException {
        String channel = LlmCassette.classifyChannel(request);
        ChatResult result = delegate.chat(request);
        recorded.add(LlmCassette.Step.fromChatResult(channel, result));
        return result;
    }

    @Override
    public ChatResult stream(ChatRequest request, StreamListener listener) throws LlmException {
        String channel = LlmCassette.classifyChannel(request);
        ChatResult result = delegate.stream(request, listener);
        recorded.add(LlmCassette.Step.fromChatResult(channel, result));
        return result;
    }

    @Override
    public String requestBody(ChatRequest request) {
        return delegate.requestBody(request);
    }

    @Override
    public String requestBody(ChatRequest request, boolean stream) {
        return delegate.requestBody(request, stream);
    }

    public LlmCassette toCassette() {
        synchronized (recorded) {
            return new LlmCassette(caseId, true, List.copyOf(recorded));
        }
    }
}
