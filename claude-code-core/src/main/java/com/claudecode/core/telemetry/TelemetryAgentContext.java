package com.claudecode.core.telemetry;

import org.apache.commons.lang3.StringUtils;

/**
 * Session/agent attribution stamped onto OTEL log events and trace spans.
 * Mirrors Claude Code 2.1.311's {@code agentContext} metadata ({@code Z()} and {@code B()}).
 */
public record TelemetryAgentContext(
    String sessionId,
    String agentId,
    String parentAgentId,
    String promptId,
    String agentType,
    boolean mainSession
) {
    public static final TelemetryAgentContext MAIN =
        new TelemetryAgentContext(null, null, null, null, "main", true);

    public static TelemetryAgentContext forSession(String sessionId) {
        return new TelemetryAgentContext(sessionId, null, null, null, "main", true);
    }

    public static TelemetryAgentContext forSessionAgent(String sessionId, String agentId) {
        if (StringUtils.isBlank(agentId)) {
            return forSession(sessionId);
        }
        return new TelemetryAgentContext(sessionId, agentId, null, null, "subagent", false);
    }

    public static TelemetryAgentContext forSubagent(
            String sessionId, String agentId, String parentAgentId, String agentType) {
        return new TelemetryAgentContext(
            sessionId, agentId, parentAgentId, null,
            StringUtils.isBlank(agentType) ? "subagent" : agentType, false);
    }

    public TelemetryAgentContext withPromptId(String newPromptId) {
        return new TelemetryAgentContext(
            sessionId, agentId, parentAgentId, newPromptId, agentType, mainSession);
    }
}
