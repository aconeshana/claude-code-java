package com.claudecode.core.telemetry;

import org.apache.commons.lang3.StringUtils;

/**
 * Immutable per-turn / per-session correlation context bound via {@link ScopedValue} in
 * {@link TelemetryBridge} so concurrent sessions (e.g. {@code claude web}) never leak
 * {@code prompt.id} or omit {@code session.id} on metrics and events.
 */
public record TelemetryContext(String sessionId, String promptId) {

    public static final TelemetryContext EMPTY = new TelemetryContext(null, null);

    public TelemetryContext {
        sessionId = StringUtils.trimToNull(sessionId);
        promptId = StringUtils.trimToNull(promptId);
    }

    public static TelemetryContext of(String sessionId, String promptId) {
        String sid = StringUtils.trimToNull(sessionId);
        String pid = StringUtils.trimToNull(promptId);
        if (sid == null && pid == null) {
            return EMPTY;
        }
        return new TelemetryContext(sid, pid);
    }

    public static TelemetryContext forSession(String sessionId) {
        return of(sessionId, null);
    }

    public TelemetryContext withPromptId(String newPromptId) {
        return of(sessionId, newPromptId);
    }

    public boolean isEmpty() {
        return sessionId == null && promptId == null;
    }
}
