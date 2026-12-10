package com.claudecode.core.telemetry;

import com.claudecode.core.config.EnvUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.Path;
import java.util.Map;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;

/**
 * Privacy, redaction, raw-body capture, and attribute truncation policy matching Claude Code 2.1.311
 * ({@code OTEL_LOG_USER_PROMPTS}, {@code OTEL_LOG_ASSISTANT_RESPONSES}, {@code OTEL_LOG_TOOL_DETAILS},
 * {@code OTEL_LOG_TOOL_CONTENT}, {@code OTEL_LOG_MANAGED_SETTINGS}, {@code OTEL_LOG_RAW_API_BODIES},
 * {@code CLAUDE_CODE_OTEL_CONTENT_MAX_LENGTH}, {@code CLAUDE_CODE_PROPAGATE_TRACEPARENT}).
 */
public record TelemetryContentPolicy(
    boolean logUserPrompts,
    boolean logAssistantResponses,
    boolean logToolDetails,
    boolean logToolContent,
    boolean logManagedSettings,
    RawApiBodiesMode rawApiBodiesMode,
    Path rawApiBodiesDir,
    int contentMaxLength,
    boolean propagateTraceparent
) {
    /** Default content cap in 2.1.311 ({@code Lt = 61440}, 60 KiB). */
    public static final int DEFAULT_CONTENT_MAX_LENGTH = 61_440;

    public static final TelemetryContentPolicy DEFAULT_RESTRICTED = new TelemetryContentPolicy(
        false, false, false, false, false, RawApiBodiesMode.DISABLED, null,
        DEFAULT_CONTENT_MAX_LENGTH, false);

    public enum RawApiBodiesMode {
        DISABLED,
        INLINE,
        FILE
    }

    public record TruncationResult(String content, boolean truncated, int originalLength) {}

    public static TelemetryContentPolicy fromEnvironment(Map<String, String> env) {
        if (env == null || env.isEmpty()) {
            return DEFAULT_RESTRICTED;
        }
        boolean logUserPrompts = EnvUtils.isEnvTruthy(env.get("OTEL_LOG_USER_PROMPTS"));
        String assistantRaw = env.get("OTEL_LOG_ASSISTANT_RESPONSES");
        boolean logAssistantResponses = assistantRaw != null
            ? EnvUtils.isEnvTruthy(assistantRaw)
            : logUserPrompts;
        boolean logToolDetails = EnvUtils.isEnvTruthy(env.get("OTEL_LOG_TOOL_DETAILS"));
        boolean logToolContent = EnvUtils.isEnvTruthy(env.get("OTEL_LOG_TOOL_CONTENT"));
        boolean logManagedSettings = EnvUtils.isEnvTruthy(env.get("OTEL_LOG_MANAGED_SETTINGS"));

        RawApiBodiesMode rawMode = RawApiBodiesMode.DISABLED;
        Path rawDir = null;
        String rawBodies = env.get("OTEL_LOG_RAW_API_BODIES");
        if (StringUtils.isNotBlank(rawBodies)) {
            String trimmed = rawBodies.trim();
            if (Strings.CS.startsWith(trimmed, "file:")) {
                String pathPart = trimmed.substring(5).trim();
                if (!pathPart.isEmpty()) {
                    rawMode = RawApiBodiesMode.FILE;
                    rawDir = Path.of(pathPart).toAbsolutePath().normalize();
                }
            } else if (EnvUtils.isEnvTruthy(trimmed)) {
                rawMode = RawApiBodiesMode.INLINE;
            }
        }

        int maxLength = DEFAULT_CONTENT_MAX_LENGTH;
        maxLength = Math.min(maxLength, parsePositiveInt(env.get("CLAUDE_CODE_OTEL_CONTENT_MAX_LENGTH"), maxLength));
        maxLength = Math.min(maxLength, parsePositiveInt(env.get("OTEL_ATTRIBUTE_VALUE_LENGTH_LIMIT"), maxLength));
        maxLength = Math.min(maxLength, parsePositiveInt(env.get("OTEL_LOGRECORD_ATTRIBUTE_VALUE_LENGTH_LIMIT"), maxLength));
        maxLength = Math.min(maxLength, parsePositiveInt(env.get("OTEL_SPAN_ATTRIBUTE_VALUE_LENGTH_LIMIT"), maxLength));

        boolean propagateTraceparent = EnvUtils.isEnvTruthy(env.get("CLAUDE_CODE_PROPAGATE_TRACEPARENT"));
        return new TelemetryContentPolicy(
            logUserPrompts, logAssistantResponses, logToolDetails, logToolContent,
            logManagedSettings, rawMode, rawDir, maxLength, propagateTraceparent);
    }

    /** Truncates content per 2.1.311 {@code aM(n)}. */
    public TruncationResult truncate(String content) {
        if (content == null) {
            return new TruncationResult("", false, 0);
        }
        int limit = Math.max(1, contentMaxLength);
        if (content.length() <= limit) {
            return new TruncationResult(content, false, content.length());
        }
        String label = limit >= 1024 ? (limit / 1024) + "KB" : limit + " character";
        String suffix = "\n\n[TRUNCATED - Content exceeds " + label + " limit]";
        if (suffix.length() >= limit) {
            return new TruncationResult(content.substring(0, limit), true, content.length());
        }
        return new TruncationResult(
            content.substring(0, limit - suffix.length()) + suffix, true, content.length());
    }

    public String promptTextOrRedacted(String prompt) {
        if (!logUserPrompts || prompt == null) {
            return OtelNames.REDACTED;
        }
        return truncate(prompt).content();
    }

    public String assistantResponseOrRedacted(String response) {
        if (!logAssistantResponses || response == null) {
            return OtelNames.REDACTED;
        }
        return truncate(response).content();
    }

    /**
     * Returns a deep copy of an API request/response JSON body with {@code thinking} and
     * {@code redacted_thinking} content redacted, matching 2.1.311 {@code Hrn}/{@code far}.
     */
    public static JsonNode redactThinkingBlocks(JsonNode root) {
        if (root == null) {
            return null;
        }
        JsonNode copy = root.deepCopy();
        redactNodeInPlace(copy);
        return copy;
    }

    private static void redactNodeInPlace(JsonNode node) {
        if (node instanceof ObjectNode obj) {
            String type = obj.path("type").asText("");
            if (Strings.CS.equals("thinking", type) && obj.has("thinking")) {
                obj.put("thinking", OtelNames.REDACTED);
                return;
            }
            if (Strings.CS.equals("redacted_thinking", type) && obj.has("data")) {
                obj.put("data", OtelNames.REDACTED);
                return;
            }
            obj.properties().forEach(entry -> redactNodeInPlace(entry.getValue()));
        } else if (node instanceof ArrayNode arr) {
            for (JsonNode child : arr) {
                redactNodeInPlace(child);
            }
        }
    }

    private static int parsePositiveInt(String raw, int fallback) {
        if (StringUtils.isBlank(raw)) {
            return fallback;
        }
        try {
            int parsed = Integer.parseInt(raw.trim());
            return parsed > 0 ? parsed : fallback;
        } catch (NumberFormatException _) {
            return fallback;
        }
    }
}
