package com.claudecode.services.telemetry;

import com.claudecode.core.serialization.JsonUtils;
import com.claudecode.core.telemetry.OtelNames;
import com.claudecode.core.telemetry.TelemetryAgentContext;
import com.claudecode.core.telemetry.TelemetryContentPolicy;
import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Implements {@code OTEL_LOG_RAW_API_BODIES} inline and file-backed capture matching Claude Code
 * 2.1.311 ({@code mod#501} {@code Brn}/{@code Urn}/{@code $rn}):
 * <ul>
 *   <li>{@code OTEL_LOG_RAW_API_BODIES=1} (inline): redacts thinking blocks, truncates to policy
 *       length limit, and emits {@code api_request_body} / {@code api_response_body} OTEL events.</li>
 *   <li>{@code OTEL_LOG_RAW_API_BODIES=file:/dir} (file): writes {@code <id>.request.json} and
 *       {@code <id>.response.json}, appends a correlation record to {@code index.jsonl}, and emits
 *       OTEL events referencing {@code body_ref} and {@code body_length}.</li>
 * </ul>
 */
final class OtelRawBodyWriter {

    private static final Logger log = LoggerFactory.getLogger(OtelRawBodyWriter.class);
    private static final String INDEX_FILE = "index.jsonl";
    private static final Pattern SAFE_ID = Pattern.compile("^[A-Za-z0-9_-]+$");

    private final TelemetryContentPolicy policy;
    private final Object indexLock = new Object();

    OtelRawBodyWriter(TelemetryContentPolicy policy) {
        this.policy = policy;
    }

    String emitRequestBody(
            String model,
            String querySource,
            JsonNode requestBody,
            TelemetryAgentContext agentContext,
            EventEmitter emitter) {
        if (policy.rawApiBodiesMode() == TelemetryContentPolicy.RawApiBodiesMode.DISABLED
                || requestBody == null) {
            return null;
        }
        String requestBodyId = UUID.randomUUID().toString();
        JsonNode redacted = TelemetryContentPolicy.redactThinkingBlocks(requestBody);
        Map<String, Object> extra = new LinkedHashMap<>();
        if (StringUtils.isNotBlank(model)) {
            extra.put("model", model);
        }
        if (StringUtils.isNotBlank(querySource)) {
            extra.put("query_source", querySource);
        }
        extra.put("request_body_id", requestBodyId);
        emitBody(OtelNames.EVENT_API_REQUEST_BODY, redacted, requestBodyId, "request", extra, agentContext, emitter);
        return requestBodyId;
    }

    void emitResponseBody(
            String sessionId,
            String model,
            String querySource,
            String requestId,
            String requestBodyId,
            String messageId,
            String messageUuid,
            JsonNode responseBody,
            TelemetryAgentContext agentContext,
            EventEmitter emitter) {
        if (policy.rawApiBodiesMode() == TelemetryContentPolicy.RawApiBodiesMode.DISABLED
                || responseBody == null) {
            return;
        }
        String responseFileId = safeId(requestId);
        JsonNode redacted = TelemetryContentPolicy.redactThinkingBlocks(responseBody);
        Map<String, Object> extra = new LinkedHashMap<>();
        if (StringUtils.isNotBlank(model)) {
            extra.put("model", model);
        }
        if (StringUtils.isNotBlank(querySource)) {
            extra.put("query_source", querySource);
        }
        if (StringUtils.isNotBlank(requestId)) {
            extra.put("request_id", requestId);
        }
        if (StringUtils.isNotBlank(requestBodyId)) {
            extra.put("request_body_id", requestBodyId);
        }
        if (StringUtils.isNotBlank(messageId)) {
            extra.put("message.id", messageId);
        }
        if (StringUtils.isNotBlank(messageUuid)) {
            extra.put("message.uuid", messageUuid);
        }
        emitBody(OtelNames.EVENT_API_RESPONSE_BODY, redacted, responseFileId, "response", extra, agentContext, emitter);

        if (policy.rawApiBodiesMode() == TelemetryContentPolicy.RawApiBodiesMode.FILE
                && policy.rawApiBodiesDir() != null) {
            Map<String, Object> indexRow = new LinkedHashMap<>();
            indexRow.put("timestamp", Instant.now().toString());
            if (StringUtils.isNotBlank(sessionId)) {
                indexRow.put("session_id", sessionId);
            }
            if (StringUtils.isNotBlank(querySource)) {
                indexRow.put("query_source", querySource);
            }
            if (StringUtils.isNotBlank(model)) {
                indexRow.put("model", model);
            }
            if (StringUtils.isNotBlank(requestId)) {
                indexRow.put("request_id", requestId);
            }
            if (StringUtils.isNotBlank(messageId)) {
                indexRow.put("message_id", messageId);
            }
            if (StringUtils.isNotBlank(messageUuid)) {
                indexRow.put("message_uuid", messageUuid);
            }
            if (StringUtils.isNotBlank(requestBodyId)) {
                indexRow.put("request_file", safeId(requestBodyId) + ".request.json");
            }
            indexRow.put("response_file", responseFileId + ".response.json");
            appendIndexRow(policy.rawApiBodiesDir(), indexRow);
        }
    }

    private void emitBody(
            String eventName,
            JsonNode redacted,
            String fileId,
            String suffix,
            Map<String, Object> extra,
            TelemetryAgentContext agentContext,
            EventEmitter emitter) {
        String json;
        try {
            json = JsonUtils.getMapper().writeValueAsString(redacted);
        } catch (Exception e) {
            log.warn("[3P telemetry] Failed serializing raw API body: {}", e.getMessage());
            return;
        }
        Map<String, Object> attrs = new LinkedHashMap<>();
        if (policy.rawApiBodiesMode() == TelemetryContentPolicy.RawApiBodiesMode.FILE
                && policy.rawApiBodiesDir() != null) {
            Path target = policy.rawApiBodiesDir().resolve(fileId + "." + suffix + ".json");
            byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
            writeFileSafely(policy.rawApiBodiesDir(), target, bytes);
            attrs.put("body_ref", target.toString());
            attrs.put("body_length", Integer.toString(bytes.length));
        } else {
            TelemetryContentPolicy.TruncationResult trunc = policy.truncate(json);
            attrs.put("body", trunc.content());
            attrs.put("body_length", Integer.toString(json.length()));
            if (trunc.truncated()) {
                attrs.put("body_truncated", "true");
            }
        }
        attrs.putAll(extra);
        emitter.emit(eventName, attrs, agentContext);
    }

    private void writeFileSafely(Path dir, Path target, byte[] bytes) {
        try {
            Files.createDirectories(dir);
            if (Files.exists(target) && Files.isSymbolicLink(target)) {
                log.warn("[3P telemetry] Refusing to write raw API body to symlink: {}", target);
                return;
            }
            Files.write(target, bytes,
                StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING);
        } catch (IOException e) {
            log.warn("[3P telemetry] OTEL raw body file write failed: {}", e.getMessage());
        }
    }

    private void appendIndexRow(Path dir, Map<String, Object> row) {
        synchronized (indexLock) {
            try {
                Files.createDirectories(dir);
                Path indexPath = dir.resolve(INDEX_FILE);
                if (Files.exists(indexPath) && Files.isSymbolicLink(indexPath)) {
                    return;
                }
                String line = JsonUtils.getMapper().writeValueAsString(row) + "\n";
                Files.writeString(indexPath, line, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND);
            } catch (IOException e) {
                log.warn("[3P telemetry] OTEL raw body index append failed: {}", e.getMessage());
            }
        }
    }

    private static String safeId(String candidate) {
        return candidate != null && SAFE_ID.matcher(candidate).matches()
            ? candidate
            : UUID.randomUUID().toString();
    }

    @FunctionalInterface
    interface EventEmitter {
        void emit(String eventName, Map<String, Object> attributes, TelemetryAgentContext agentContext);
    }
}
