package com.claudecode.api;

import com.claudecode.core.telemetry.TelemetryBridge;
import com.claudecode.core.telemetry.TelemetrySpan;
import okhttp3.Request;
import org.apache.commons.lang3.StringUtils;

/**
 * Captures the calling thread's active OpenTelemetry span onto outbound OkHttp {@link Request}s
 * before async dispatch (e.g., OkHttp {@code EventSource} SSE threads) so {@link RetryInterceptor}
 * always records {@code gen_ai.request.attempt} on the originating {@code claude_code.llm_request}
 * span and propagates W3C {@code traceparent} when {@code CLAUDE_CODE_PROPAGATE_TRACEPARENT=1}.
 */
final class ApiTelemetrySupport {

    private ApiTelemetrySupport() {}

    static void attachRequestTelemetry(Request.Builder builder) {
        if (builder == null || !TelemetryBridge.isEnabled()) {
            return;
        }
        TelemetrySpan activeSpan = TelemetryBridge.currentSpan();
        if (activeSpan != null && activeSpan.isRecording()) {
            builder.tag(TelemetrySpan.class, activeSpan);
        }
        if (TelemetryBridge.contentPolicy().propagateTraceparent()) {
            String traceparent = activeSpan != null && activeSpan.isRecording()
                ? activeSpan.traceparent()
                : TelemetryBridge.currentTraceparent();
            if (StringUtils.isNotBlank(traceparent)) {
                builder.header("traceparent", traceparent);
            }
        }
    }
}
