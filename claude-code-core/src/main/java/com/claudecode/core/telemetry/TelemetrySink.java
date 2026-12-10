package com.claudecode.core.telemetry;

import com.claudecode.core.message.Usage;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Core telemetry SPI registered by the OpenTelemetry SDK backend in {@code claude-code-services}
 * and invoked across {@code core}, {@code api}, {@code permissions}, {@code runtime},
 * {@code tools}, {@code mcp}, {@code session}, and {@code cli}.
 */
public interface TelemetrySink {

    TelemetrySink NOOP = new NoOpTelemetrySink();

    boolean isEnabled();

    boolean isTracingEnabled();

    TelemetryContentPolicy contentPolicy();

    /** Updates session-level metadata carried onto resource/event/metric attributes. */
    void updateSessionContext(String sessionId, String workingDirectory, String entrypoint, String model);

    /** Sets or clears the current prompt correlation ID ({@code prompt.id}). */
    void setPromptId(String promptId);

    // ── Canonical 2.1.311 metrics (8 counters) ───────────────────────────────

    void recordSessionStart(String startType);

    void recordLinesOfCode(long added, long removed, String model);

    void recordPullRequestCreated(long count);

    void recordCommitCreated(long count);

    void recordCostAndTokens(
        String model,
        double costUsd,
        Usage usage,
        boolean fastMode,
        String querySource,
        String effort);

    void recordCodeEditDecision(String toolName, String decision, String source, String language);

    void recordActiveTime(double seconds, String type);

    /** Generic counter escape hatch (backward compatible with legacy {@code TelemetryProvider}). */
    void recordMetric(String name, double value, Map<String, String> tags);

    // ── Structured OTEL log events ───────────────────────────────────────────

    void emitEvent(String eventName, Map<String, Object> attributes, TelemetryAgentContext agentContext);

    void recordLog(String level, String message);

    /**
     * Captures a raw API request body when {@code OTEL_LOG_RAW_API_BODIES} is enabled.
     *
     * @return generated {@code request_body_id} or {@code null} when raw body capture is disabled
     */
    String emitRawApiRequestBody(
        String model, String querySource, JsonNode requestBody, TelemetryAgentContext agentContext);

    /** Captures a raw API response body when {@code OTEL_LOG_RAW_API_BODIES} is enabled. */
    void emitRawApiResponseBody(
        String model,
        String querySource,
        String requestId,
        String requestBodyId,
        String messageId,
        String messageUuid,
        JsonNode responseBody,
        TelemetryAgentContext agentContext);

    // ── Hierarchical distributed trace spans ─────────────────────────────────

    TelemetrySpan startInteractionSpan(String prompt, TelemetryAgentContext agentContext);

    TelemetrySpan startSpan(
        String spanName,
        String spanType,
        Map<String, Object> attributes,
        TelemetryAgentContext agentContext);

    /** W3C {@code traceparent} of the active span on the current thread, or {@code null}. */
    String currentTraceparent();

    /** Active span on the current thread, or {@link TelemetrySpan#NOOP}. */
    TelemetrySpan currentSpan();

    /** Runs {@code action} with {@code span} active in the thread's OTEL context. */
    default void runWithSpan(TelemetrySpan span, Runnable action) {
        if (span == null || !span.isRecording()) {
            action.run();
            return;
        }
        try (TelemetrySpan.Scope _ = span.makeCurrent()) {
            action.run();
        }
    }

    /** Calls {@code action} with {@code span} active in the thread's OTEL context. */
    default <T> T callWithSpan(TelemetrySpan span, Supplier<T> action) {
        if (span == null || !span.isRecording()) {
            return action.get();
        }
        try (TelemetrySpan.Scope _ = span.makeCurrent()) {
            return action.get();
        }
    }

    void flush();

    void shutdown();

    final class NoOpTelemetrySink implements TelemetrySink {
        private NoOpTelemetrySink() {}

        @Override public boolean isEnabled() { return false; }
        @Override public boolean isTracingEnabled() { return false; }
        @Override public TelemetryContentPolicy contentPolicy() { return TelemetryContentPolicy.DEFAULT_RESTRICTED; }
        @Override public void updateSessionContext(String sessionId, String workingDirectory, String entrypoint, String model) {}
        @Override public void setPromptId(String promptId) {}
        @Override public void recordSessionStart(String startType) {}
        @Override public void recordLinesOfCode(long added, long removed, String model) {}
        @Override public void recordPullRequestCreated(long count) {}
        @Override public void recordCommitCreated(long count) {}
        @Override public void recordCostAndTokens(String model, double costUsd, Usage usage, boolean fastMode, String querySource, String effort) {}
        @Override public void recordCodeEditDecision(String toolName, String decision, String source, String language) {}
        @Override public void recordActiveTime(double seconds, String type) {}
        @Override public void recordMetric(String name, double value, Map<String, String> tags) {}
        @Override public void emitEvent(String eventName, Map<String, Object> attributes, TelemetryAgentContext agentContext) {}
        @Override public void recordLog(String level, String message) {}
        @Override public String emitRawApiRequestBody(String model, String querySource, JsonNode requestBody, TelemetryAgentContext agentContext) { return null; }
        @Override public void emitRawApiResponseBody(String model, String querySource, String requestId, String requestBodyId, String messageId, String messageUuid, JsonNode responseBody, TelemetryAgentContext agentContext) {}
        @Override public TelemetrySpan startInteractionSpan(String prompt, TelemetryAgentContext agentContext) { return TelemetrySpan.NOOP; }
        @Override public TelemetrySpan startSpan(String spanName, String spanType, Map<String, Object> attributes, TelemetryAgentContext agentContext) { return TelemetrySpan.NOOP; }
        @Override public String currentTraceparent() { return null; }
        @Override public TelemetrySpan currentSpan() { return TelemetrySpan.NOOP; }
        @Override public void flush() {}
        @Override public void shutdown() {}
    }
}
