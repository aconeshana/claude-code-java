package com.claudecode.core.telemetry;

import java.util.List;
import java.util.Map;

/**
 * Lightweight, SDK-agnostic span handle exposed to lower modules via {@link TelemetryBridge}.
 * Implementations wrap an OpenTelemetry {@code Span} and are safe to {@link #close()} repeatedly.
 */
public interface TelemetrySpan extends AutoCloseable {

    TelemetrySpan NOOP = new NoOpTelemetrySpan();

    /** Makes this span current on the calling thread until the returned scope is closed. */
    Scope makeCurrent();

    TelemetrySpan setAttribute(String key, String value);

    TelemetrySpan setAttribute(String key, long value);

    TelemetrySpan setAttribute(String key, double value);

    TelemetrySpan setAttribute(String key, boolean value);

    TelemetrySpan setAttribute(String key, List<String> values);

    TelemetrySpan setAttributes(Map<String, Object> attributes);

    TelemetrySpan addEvent(String name, Map<String, Object> attributes);

    TelemetrySpan setStatusError(String message);

    TelemetrySpan recordException(Throwable throwable);

    /** W3C {@code traceparent} header value for this span, or {@code null} when non-recording. */
    String traceparent();

    String traceId();

    String spanId();

    boolean isRecording();

    /** Ends this span idempotently. */
    void end();

    @Override
    default void close() {
        end();
    }

    /** Context-activation scope matching OpenTelemetry's {@code Scope}. */
    interface Scope extends AutoCloseable {
        Scope NOOP = () -> {};

        @Override
        void close();
    }

    final class NoOpTelemetrySpan implements TelemetrySpan {
        private NoOpTelemetrySpan() {}

        @Override public Scope makeCurrent() { return Scope.NOOP; }
        @Override public TelemetrySpan setAttribute(String key, String value) { return this; }
        @Override public TelemetrySpan setAttribute(String key, long value) { return this; }
        @Override public TelemetrySpan setAttribute(String key, double value) { return this; }
        @Override public TelemetrySpan setAttribute(String key, boolean value) { return this; }
        @Override public TelemetrySpan setAttribute(String key, List<String> values) { return this; }
        @Override public TelemetrySpan setAttributes(Map<String, Object> attributes) { return this; }
        @Override public TelemetrySpan addEvent(String name, Map<String, Object> attributes) { return this; }
        @Override public TelemetrySpan setStatusError(String message) { return this; }
        @Override public TelemetrySpan recordException(Throwable throwable) { return this; }
        @Override public String traceparent() { return null; }
        @Override public String traceId() { return null; }
        @Override public String spanId() { return null; }
        @Override public boolean isRecording() { return false; }
        @Override public void end() {}
    }
}
