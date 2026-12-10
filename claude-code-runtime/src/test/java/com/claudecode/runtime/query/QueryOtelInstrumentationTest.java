package com.claudecode.runtime.query;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.claudecode.core.engine.MessageCompactor;
import com.claudecode.core.engine.StreamingClient;
import com.claudecode.core.message.Message;
import com.claudecode.core.message.MessageContent;
import com.claudecode.core.message.Usage;
import com.claudecode.core.message.UserMessage;
import com.claudecode.core.model.PermissionModeKind;
import com.claudecode.core.telemetry.OtelNames;
import com.claudecode.core.telemetry.TelemetryAgentContext;
import com.claudecode.core.telemetry.TelemetryBridge;
import com.claudecode.core.telemetry.TelemetryContentPolicy;
import com.claudecode.core.telemetry.TelemetrySink;
import com.claudecode.core.telemetry.TelemetrySpan;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.commons.lang3.Strings;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class QueryOtelInstrumentationTest {

    @AfterEach
    void tearDown() {
        TelemetryBridge.reset();
    }

    @Test
    void emitToolDecisionUsesCamelCaseWirePermissionMode() {
        List<Map<String, Object>> captured = new ArrayList<>();
        TelemetryBridge.install(new RecordingSink() {
            @Override
            public void emitEvent(String eventName, Map<String, Object> attrs, TelemetryAgentContext ctx) {
                if (OtelNames.EVENT_TOOL_DECISION.equals(eventName)) {
                    captured.add(attrs);
                }
            }
        });

        QueryOtelInstrumentation.emitToolDecision(
            null, "Write", "toolu_1", null, null, "accept", "user_temporary",
            PermissionModeKind.BYPASS_PERMISSIONS);

        assertEquals(1, captured.size());
        assertEquals("bypassPermissions", captured.getFirst().get("permission_mode"));
    }

    @Test
    void startLlmRequestSpanMapsOpenAiAndGeminiProvidersAccurately() {
        List<Map<String, Object>> startedAttrs = new ArrayList<>();
        TelemetryBridge.install(new RecordingSink() {
            @Override
            public TelemetrySpan startSpan(
                    String name, String type, Map<String, Object> attrs, TelemetryAgentContext ctx) {
                startedAttrs.add(attrs);
                return TelemetrySpan.NOOP;
            }
        });

        DefaultQuerySession openaiSession = new DefaultQuerySession(
            QuerySessionSpec.builder()
                .llmClient(stubClient("openai", "gpt-5"))
                .model("gpt-5")
                .build(),
            null);
        QueryOtelInstrumentation.startLlmRequestSpan(openaiSession, "gpt-5", "user", false, null);

        DefaultQuerySession geminiSession = new DefaultQuerySession(
            QuerySessionSpec.builder()
                .llmClient(stubClient("gemini", "gemini-2.5-pro"))
                .model("gemini-2.5-pro")
                .build(),
            null);
        QueryOtelInstrumentation.startLlmRequestSpan(geminiSession, "gemini-2.5-pro", "user", false, null);

        assertEquals(2, startedAttrs.size());
        assertEquals("openai", startedAttrs.getFirst().get(OtelNames.ATTR_GEN_AI_PROVIDER_NAME));
        assertEquals("openai", startedAttrs.getFirst().get(OtelNames.ATTR_GEN_AI_SYSTEM));
        assertEquals("gcp.gemini", startedAttrs.get(1).get(OtelNames.ATTR_GEN_AI_PROVIDER_NAME));
        assertEquals("gcp.gemini", startedAttrs.get(1).get(OtelNames.ATTR_GEN_AI_SYSTEM));
    }

    @Test
    void autocompactExceptionStillEndsCompactionSpanWithErrorStatus() {
        AtomicBoolean compactSpanStarted = new AtomicBoolean(false);
        AtomicBoolean compactSpanEnded = new AtomicBoolean(false);
        AtomicReference<String> compactErrorStatus = new AtomicReference<>();
        TelemetryBridge.install(new RecordingSink() {
            @Override
            public TelemetrySpan startSpan(
                    String name, String type, Map<String, Object> attrs, TelemetryAgentContext ctx) {
                if (OtelNames.SPAN_COMPACTION.equals(name)) {
                    compactSpanStarted.set(true);
                    return new TelemetrySpan() {
                        @Override public Scope makeCurrent() { return Scope.NOOP; }
                        @Override public TelemetrySpan setAttribute(String k, String v) { return this; }
                        @Override public TelemetrySpan setAttribute(String k, long v) { return this; }
                        @Override public TelemetrySpan setAttribute(String k, double v) { return this; }
                        @Override public TelemetrySpan setAttribute(String k, boolean v) { return this; }
                        @Override public TelemetrySpan setAttribute(String k, List<String> v) { return this; }
                        @Override public TelemetrySpan setAttributes(Map<String, Object> a) { return this; }
                        @Override public TelemetrySpan addEvent(String n, Map<String, Object> a) { return this; }
                        @Override public TelemetrySpan setStatusError(String m) { compactErrorStatus.set(m); return this; }
                        @Override public TelemetrySpan recordException(Throwable t) { return this; }
                        @Override public String traceparent() { return null; }
                        @Override public String traceId() { return null; }
                        @Override public String spanId() { return null; }
                        @Override public boolean isRecording() { return true; }
                        @Override public void end() { compactSpanEnded.set(true); }
                    };
                }
                return TelemetrySpan.NOOP;
            }
        });

        MessageCompactor stubCompactor = new MessageCompactor() {
            @Override
            public MicrocompactResult microcompactMessages(List<Message> messages) {
                return new MicrocompactResult(messages);
            }

            @Override
            public boolean shouldAutoCompact(List<Message> messages, String model, String querySource) {
                return true;
            }

            @Override
            public CompactionResult compactConversation(List<Message> messages, boolean isAutoCompact) {
                throw new IllegalStateException("compaction boom");
            }
        };

        DefaultQuerySession engine = new DefaultQuerySession(
            QuerySessionSpec.builder()
                .llmClient(stubClient("anthropic", "claude-sonnet-4-6"))
                .model("claude-sonnet-4-6")
                .build(),
            stubCompactor);
        engine.getMutableMessages().add(new UserMessage("u-1", new MessageContent("hi", null)));

        QueryParams params = QueryParams.builder()
            .model("claude-sonnet-4-6")
            .deps(new QueryDeps() {
                @Override
                public Iterator<StreamingClient.StreamingEvent> callModel(StreamingClient.StreamRequest request) {
                    return List.<StreamingClient.StreamingEvent>of().iterator();
                }

                @Override
                public MessageCompactor.MicrocompactResult microcompact(List<Message> messages) {
                    return new MessageCompactor.MicrocompactResult(messages);
                }

                @Override
                public boolean shouldAutoCompact(List<Message> messages, String model, String querySource) {
                    return true;
                }

                @Override
                public AutoCompactResult autocompact(
                        List<Message> messages, String model, String querySource,
                        AutoCompactTrackingState tracking, String customInstructions, long snipTokensFreed) {
                    throw new IllegalStateException("compaction boom");
                }

                @Override
                public String uuid() {
                    return UUID.randomUUID().toString();
                }
            })
            .build();

        QueryLoop loop = new QueryLoop(engine, params);
        while (loop.hasNext()) {
            loop.next();
        }

        assertTrue(compactSpanStarted.get(), "Compaction span must have been started");
        assertTrue(compactSpanEnded.get(), "Compaction span must be ended even when autocompact throws");
        assertTrue(Strings.CS.contains(compactErrorStatus.get(), "compaction boom"),
            "Compaction span should carry error status on exception, got: " + compactErrorStatus.get());
    }

    private static StreamingClient stubClient(String providerName, String modelName) {
        return new StreamingClient() {
            @Override
            public Iterator<StreamingEvent> createStream(StreamRequest request) {
                return List.<StreamingEvent>of().iterator();
            }

            @Override
            public String getModel() {
                return modelName;
            }

            @Override
            public String provider() {
                return providerName;
            }
        };
    }

    private static class RecordingSink implements TelemetrySink {
        @Override public boolean isEnabled() { return true; }
        @Override public boolean isTracingEnabled() { return true; }
        @Override public TelemetryContentPolicy contentPolicy() { return TelemetryContentPolicy.DEFAULT_RESTRICTED; }
        @Override public void updateSessionContext(String s, String w, String e, String m) {}
        @Override public void setPromptId(String promptId) {}
        @Override public void recordSessionStart(String startType) {}
        @Override public void recordLinesOfCode(long added, long removed, String model) {}
        @Override public void recordPullRequestCreated(long count) {}
        @Override public void recordCommitCreated(long count) {}
        @Override public void recordCostAndTokens(String m, double c, Usage u, boolean f, String q, String e) {}
        @Override public void recordCodeEditDecision(String t, String d, String s, String l) {}
        @Override public void recordActiveTime(double seconds, String type) {}
        @Override public void recordMetric(String name, double value, Map<String, String> tags) {}
        @Override public void emitEvent(String e, Map<String, Object> a, TelemetryAgentContext c) {}
        @Override public void recordLog(String level, String message) {}
        @Override public String emitRawApiRequestBody(String m, String q, JsonNode r, TelemetryAgentContext c) { return null; }
        @Override public void emitRawApiResponseBody(String m, String q, String r, String b, String mi, String mu, JsonNode resp, TelemetryAgentContext c) {}
        @Override public TelemetrySpan startInteractionSpan(String p, TelemetryAgentContext c) { return TelemetrySpan.NOOP; }
        @Override public TelemetrySpan startSpan(String n, String t, Map<String, Object> a, TelemetryAgentContext c) { return TelemetrySpan.NOOP; }
        @Override public String currentTraceparent() { return null; }
        @Override public TelemetrySpan currentSpan() { return TelemetrySpan.NOOP; }
        @Override public void flush() {}
        @Override public void shutdown() {}
    }
}
