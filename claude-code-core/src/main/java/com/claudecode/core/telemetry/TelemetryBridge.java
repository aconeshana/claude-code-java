package com.claudecode.core.telemetry;

import com.claudecode.core.message.Usage;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Process-wide static facade over the active {@link TelemetrySink}.
 *
 * <p>Lives in {@code claude-code-core} so every lower module ({@code api}, {@code permissions},
 * {@code runtime}, {@code tools}, {@code mcp}, {@code session}) can emit OpenTelemetry metrics,
 * structured events, and hierarchical trace spans without introducing circular Gradle dependencies
 * on {@code claude-code-services}. When telemetry is disabled, every call delegates to
 * {@link TelemetrySink#NOOP} with effectively zero overhead.
 */
public final class TelemetryBridge {

    private static volatile TelemetrySink active = TelemetrySink.NOOP;
    private static final ActiveTimeTracker ACTIVE_TIME_TRACKER = new ActiveTimeTracker();
    private static final ScopedValue<TelemetryContext> SCOPED_CONTEXT = ScopedValue.newInstance();

    private TelemetryBridge() {}

    /** Installs the active sink (called by {@code com.claudecode.services.telemetry.Telemetry}). */
    public static void install(TelemetrySink sink) {
        active = sink != null ? sink : TelemetrySink.NOOP;
    }

    /** Resets the bridge back to the no-op sink (primarily for tests and shutdown). */
    public static void reset() {
        active = TelemetrySink.NOOP;
        ACTIVE_TIME_TRACKER.reset();
    }

    public static TelemetrySink sink() {
        return active;
    }

    public static ActiveTimeTracker activeTime() {
        return ACTIVE_TIME_TRACKER;
    }

    public static boolean isEnabled() {
        return active.isEnabled();
    }

    public static boolean isTracingEnabled() {
        return active.isTracingEnabled();
    }

    public static TelemetryContentPolicy contentPolicy() {
        return active.contentPolicy();
    }

    public static void updateSessionContext(
            String sessionId, String workingDirectory, String entrypoint, String model) {
        active.updateSessionContext(sessionId, workingDirectory, entrypoint, model);
    }

    public static void setPromptId(String promptId) {
        active.setPromptId(promptId);
    }

    public static TelemetryContext currentContext() {
        return SCOPED_CONTEXT.isBound() ? SCOPED_CONTEXT.get() : TelemetryContext.EMPTY;
    }

    public static String currentSessionId() {
        return currentContext().sessionId();
    }

    public static String currentPromptId() {
        return currentContext().promptId();
    }

    public static void runWithContext(TelemetryContext context, Runnable action) {
        TelemetryContext effective = context != null ? context : TelemetryContext.EMPTY;
        if (effective.isEmpty() && !SCOPED_CONTEXT.isBound()) {
            action.run();
            return;
        }
        ScopedValue.where(SCOPED_CONTEXT, effective).run(action);
    }

    public static <T> T callWithContext(TelemetryContext context, Supplier<T> action) {
        TelemetryContext effective = context != null ? context : TelemetryContext.EMPTY;
        if (effective.isEmpty() && !SCOPED_CONTEXT.isBound()) {
            return action.get();
        }
        return ScopedValue.where(SCOPED_CONTEXT, effective).call(action::get);
    }

    public static void recordSessionStart(String startType) {
        active.recordSessionStart(startType);
    }

    public static void recordLinesOfCode(long added, long removed, String model) {
        active.recordLinesOfCode(added, removed, model);
    }

    public static void recordPullRequestCreated(long count) {
        active.recordPullRequestCreated(count);
    }

    public static void recordCommitCreated(long count) {
        active.recordCommitCreated(count);
    }

    public static void recordCostAndTokens(
            String model,
            double costUsd,
            Usage usage,
            boolean fastMode,
            String querySource,
            String effort) {
        active.recordCostAndTokens(model, costUsd, usage, fastMode, querySource, effort);
    }

    public static void recordCodeEditDecision(
            String toolName, String decision, String source, String language) {
        active.recordCodeEditDecision(toolName, decision, source, language);
    }

    public static void recordActiveTime(double seconds, String type) {
        active.recordActiveTime(seconds, type);
    }

    public static void emitEvent(String eventName, Map<String, Object> attributes) {
        active.emitEvent(eventName, attributes, TelemetryAgentContext.MAIN);
    }

    public static void emitEvent(
            String eventName, Map<String, Object> attributes, TelemetryAgentContext agentContext) {
        active.emitEvent(eventName, attributes, agentContext);
    }

    public static String emitRawApiRequestBody(
            String model, String querySource, JsonNode requestBody, TelemetryAgentContext agentContext) {
        return active.emitRawApiRequestBody(model, querySource, requestBody, agentContext);
    }

    public static void emitRawApiResponseBody(
            String model,
            String querySource,
            String requestId,
            String requestBodyId,
            String messageId,
            String messageUuid,
            JsonNode responseBody,
            TelemetryAgentContext agentContext) {
        active.emitRawApiResponseBody(
            model, querySource, requestId, requestBodyId, messageId, messageUuid,
            responseBody, agentContext);
    }

    public static TelemetrySpan startInteractionSpan(
            String prompt, TelemetryAgentContext agentContext) {
        return active.startInteractionSpan(prompt, agentContext);
    }

    public static TelemetrySpan startSpan(
            String spanName,
            String spanType,
            Map<String, Object> attributes,
            TelemetryAgentContext agentContext) {
        return active.startSpan(spanName, spanType, attributes, agentContext);
    }

    public static String currentTraceparent() {
        return active.currentTraceparent();
    }

    public static TelemetrySpan currentSpan() {
        return active.currentSpan();
    }

    public static void runWithSpan(TelemetrySpan span, Runnable action) {
        active.runWithSpan(span, action);
    }

    public static <T> T callWithSpan(TelemetrySpan span, Supplier<T> action) {
        return active.callWithSpan(span, action);
    }

    public static void flush() {
        active.flush();
    }

    public static void shutdown() {
        active.shutdown();
    }
}
