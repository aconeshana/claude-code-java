package com.claudecode.cli;

import static org.assertj.core.api.Assertions.assertThat;

import com.claudecode.api.ApiMessage;
import com.claudecode.api.CreateMessageRequest;
import com.claudecode.api.LlmClient;
import com.claudecode.api.StreamEvent;
import com.claudecode.core.engine.StreamingClient;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * Pins that web headless sessions do not cap stream response-header waits to 60s:
 * large-context compaction and long turns routinely exceed 60s before the first byte
 * and must defer to {@code ApiTimeouts.apiTimeout()} (default 10m / {@code API_TIMEOUT_MS}).
 */
class WebHeadlessSessionsTest {

    @Test
    void headlessStreamingClientDefersConnectTimeoutToApiTimeouts() {
        AtomicReference<CreateMessageRequest> captured = new AtomicReference<>();
        LlmClient stubClient = new LlmClient() {
            @Override public ApiMessage createMessage(CreateMessageRequest request) {
                throw new UnsupportedOperationException();
            }
            @Override public Iterator<StreamEvent> createMessageStream(CreateMessageRequest request) {
                captured.set(request);
                return List.<StreamEvent>of().iterator();
            }
            @Override public String getModel() { return "claude-opus-5-5"; }
        };

        StreamingClient adapter = WebHeadlessSessions.newHeadlessStreamingClient(stubClient);
        adapter.createStream(new StreamingClient.StreamRequest(
            "claude-opus-5-5", 1024, "System",
            List.of(new StreamingClient.StreamRequest.RequestMessage("user", "Hello")), true));

        assertThat(captured.get()).isNotNull();
        assertThat(captured.get().streamConnectTimeout())
            .as("web headless sessions must not impose a short 60s TTFB cap that breaks compaction")
            .isNull();
    }
}
