package com.claudecode.runtime.query;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.claudecode.core.engine.StreamingClient;
import com.claudecode.core.message.Usage;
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
