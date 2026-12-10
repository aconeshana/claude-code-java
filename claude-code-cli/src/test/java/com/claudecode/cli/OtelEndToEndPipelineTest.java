package com.claudecode.cli;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.claudecode.api.AnthropicSdkClient;
import com.claudecode.api.ApiConfig;
import com.claudecode.core.engine.SessionIdentity;
import com.claudecode.core.engine.SubmitOptions;
import com.claudecode.core.message.SDKMessage;
import com.claudecode.core.serialization.JsonUtils;
import com.claudecode.core.telemetry.OtelNames;
import com.claudecode.core.telemetry.TelemetryBridge;
import com.claudecode.permissions.PermissionGate;
import com.claudecode.permissions.PermissionMode;
import com.claudecode.permissions.ToolPermissionContext;
import com.claudecode.runtime.query.DefaultQuerySession;
import com.claudecode.runtime.query.QuerySessionSpec;
import com.claudecode.services.telemetry.Telemetry;
import com.claudecode.tools.ToolRegistry;
import com.claudecode.tools.bash.BashTool;
import com.claudecode.tools.files.FileWriteTool;
import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpServer;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.commons.lang3.Strings;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Real end-to-end integration test running {@link DefaultQuerySession} + {@link LlmClientAdapter}
 * + {@link AnthropicSdkClient} + {@link ToolRegistry} ({@link FileWriteTool}, {@link BashTool})
 * + {@link PermissionGate} against a live local HTTP SSE Anthropic server, verifying the entire
 * OpenTelemetry pipeline exports valid correlated OTLP/JSON logs, metrics, traces, raw bodies,
 * and propagated W3C {@code traceparent} headers.
 */
class OtelEndToEndPipelineTest {

    @AfterEach
    void tearDown() {
        Telemetry.shutdown();
        TelemetryBridge.reset();
    }

    @Test
    void fullQueryTurnWithToolCallExportsCorrelatedOtlpLogsMetricsTracesAndTraceparent(
            @TempDir Path tempDir) throws Exception {
        Path workspace = tempDir.resolve("workspace");
        Files.createDirectories(workspace);
        Path otelDir = tempDir.resolve("telemetry");
        Path rawBodiesDir = tempDir.resolve("raw-bodies");
        Path createdFile = workspace.resolve("hello.java");

        AtomicInteger requestCount = new AtomicInteger(0);
        List<String> receivedTraceparents = new CopyOnWriteArrayList<>();

        HttpServer mockAnthropic = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mockAnthropic.createContext("/v1/messages", exchange -> {
            int turn = requestCount.incrementAndGet();
            String tp = exchange.getRequestHeaders().getFirst("traceparent");
            if (tp != null) {
                receivedTraceparents.add(tp);
            }
            exchange.getRequestBody().readAllBytes();

            String sseBody;
            if (turn == 1) {
                String toolInputJson = JsonUtils.toJson(Map.of(
                    "file_path", createdFile.toString(),
                    "content", "class Hello {\n    String msg = \"hi\";\n}\n"));
                sseBody = buildToolUseSse(
                    "msg_turn_1", "claude-sonnet-4-6", "toolu_write_1", "Write", toolInputJson);
            } else {
                sseBody = buildTextSse("msg_turn_2", "claude-sonnet-4-6", "Created hello.java successfully.");
            }
            byte[] bytes = sseBody.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.getResponseHeaders().set("request-id", "req_mock_" + turn);
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        mockAnthropic.start();

        try {
            Map<String, String> env = new LinkedHashMap<>();
            env.put("CLAUDE_CODE_ENABLE_TELEMETRY", "1");
            env.put("CLAUDE_CODE_OTEL_FILE_DIR", otelDir.toString());
            env.put("OTEL_LOG_USER_PROMPTS", "1");
            env.put("OTEL_LOG_TOOL_DETAILS", "1");
            env.put("OTEL_LOG_RAW_API_BODIES", "file:" + rawBodiesDir);
            env.put("CLAUDE_CODE_PROPAGATE_TRACEPARENT", "1");
            env.put("OTEL_SERVICE_NAME", "claude-code-e2e");

            Telemetry.initialize(env, false, null, "sess-e2e-1", workspace, "cli");
            TelemetryBridge.recordSessionStart("headless");

            String baseUrl = "http://127.0.0.1:" + mockAnthropic.getAddress().getPort();
            ApiConfig.AnthropicConfig anthropicConfig = new ApiConfig.AnthropicConfig(
                "sk-ant-test-key", null, "claude-sonnet-4-6", baseUrl);
            AnthropicSdkClient apiClient = new AnthropicSdkClient(anthropicConfig);
            LlmClientAdapter streamingClient = new LlmClientAdapter(apiClient);

            PermissionGate gate = new PermissionGate(
                ToolPermissionContext.builder()
                    .workingDirectory(workspace)
                    .mode(PermissionMode.BYPASS_PERMISSIONS)
                    .build());
            ToolRegistry toolRegistry = new ToolRegistry();
            toolRegistry.setPermissionGate(gate);
            toolRegistry.register(new FileWriteTool());
            toolRegistry.register(new BashTool());

            QuerySessionSpec spec = QuerySessionSpec.builder()
                .llmClient(streamingClient)
                .model("claude-sonnet-4-6")
                .systemPrompt("You are a helpful coding assistant.")
                .maxTokens(1024)
                .tools(List.of("Write", "Bash"))
                .toolExecutor(toolRegistry)
                .workingDirectory(workspace.toString())
                .sessionIdentity(SessionIdentity.of("sess-e2e-1"))
                .build();

            DefaultQuerySession session = new DefaultQuerySession(spec, null);
            Iterator<SDKMessage> it = session.submission().submitMessage(
                "Create hello.java", SubmitOptions.DEFAULT);
            List<SDKMessage> messages = new ArrayList<>();
            while (it.hasNext()) {
                messages.add(it.next());
            }
            assertTrue(Files.isRegularFile(createdFile), "Write tool should have created hello.java");
            assertTrue(messages.stream().anyMatch(SDKMessage.Result.class::isInstance));

            // Trigger a permission mode transition to verify permission_mode_changed event
            gate.setMode(PermissionMode.PLAN);

            Telemetry.flush();
            Telemetry.shutdown();

            // 1. Verify W3C traceparent was propagated to both HTTP LLM calls under the same traceId
            assertEquals(2, receivedTraceparents.size(), "Both HTTP requests should carry traceparent");
            String traceId1 = receivedTraceparents.getFirst().split("-")[1];
            String traceId2 = receivedTraceparents.get(1).split("-")[1];
            assertEquals(traceId1, traceId2, "Both LLM calls in one turn must share one W3C traceId");

            // 2. Verify all 3 OTLP/JSONL files exist and parse cleanly
            Path logsFile = otelDir.resolve("otel-logs.jsonl");
            Path metricsFile = otelDir.resolve("otel-metrics.jsonl");
            Path tracesFile = otelDir.resolve("otel-traces.jsonl");
            assertTrue(Files.isRegularFile(logsFile));
            assertTrue(Files.isRegularFile(metricsFile));
            assertTrue(Files.isRegularFile(tracesFile));

            // Collect event records & verify api_request/assistant_response correlate to llm_request span
            List<String> eventBodies = new ArrayList<>();
            List<JsonNode> allLogRecords = new ArrayList<>();
            for (String line : Files.readAllLines(logsFile)) {
                JsonNode doc = JsonUtils.getMapper().readTree(line);
                for (JsonNode rec : doc.at("/resourceLogs/0/scopeLogs/0/logRecords")) {
                    eventBodies.add(rec.path("body").path("stringValue").asText());
                    allLogRecords.add(rec);
                }
            }
            assertTrue(eventBodies.contains("claude_code.user_prompt"), "Missing user_prompt in " + eventBodies);
            assertTrue(eventBodies.contains("claude_code.api_request"), "Missing api_request in " + eventBodies);
            assertTrue(eventBodies.contains("claude_code.assistant_response"), "Missing assistant_response in " + eventBodies);
            assertTrue(eventBodies.contains("claude_code.tool_decision"), "Missing tool_decision in " + eventBodies);
            assertTrue(eventBodies.contains("claude_code.tool_result"), "Missing tool_result in " + eventBodies);
            assertTrue(eventBodies.contains("claude_code.permission_mode_changed"),
                "Missing permission_mode_changed in " + eventBodies);

            // Collect span names and verify single trace hierarchy
            List<JsonNode> spans = new ArrayList<>();
            for (String line : Files.readAllLines(tracesFile)) {
                JsonNode doc = JsonUtils.getMapper().readTree(line);
                for (JsonNode s : doc.at("/resourceSpans/0/scopeSpans/0/spans")) {
                    spans.add(s);
                }
            }
            List<String> spanNames = spans.stream().map(s -> s.path("name").asText()).toList();
            assertTrue(spanNames.contains(OtelNames.SPAN_INTERACTION), "Missing interaction span in " + spanNames);
            assertTrue(spanNames.contains(OtelNames.SPAN_LLM_REQUEST), "Missing llm_request span in " + spanNames);
            assertTrue(spanNames.contains(OtelNames.SPAN_TOOL), "Missing tool span in " + spanNames);
            assertTrue(spanNames.contains(OtelNames.SPAN_TOOL_EXECUTION), "Missing tool.execution span in " + spanNames);
            for (JsonNode s : spans) {
                assertEquals(traceId1, s.path("traceId").asText(),
                    "Every span in turn should share traceId " + traceId1);
            }

            List<String> llmSpanIds = spans.stream()
                .filter(s -> Strings.CS.equals(OtelNames.SPAN_LLM_REQUEST, s.path("name").asText()))
                .map(s -> s.path("spanId").asText())
                .toList();
            for (JsonNode rec : allLogRecords) {
                String body = rec.path("body").path("stringValue").asText();
                if (Strings.CS.equals("claude_code.api_request", body)
                        || Strings.CS.equals("claude_code.assistant_response", body)) {
                    assertTrue(llmSpanIds.contains(rec.path("spanId").asText()),
                        body + " should carry an llm_request spanId, got " + rec.path("spanId").asText()
                            + " vs llmSpanIds=" + llmSpanIds);
                }
                if (Strings.CS.equals("claude_code.api_request_body", body)) {
                    String sid = null;
                    for (JsonNode attr : rec.path("attributes")) {
                        if (Strings.CS.equals("session.id", attr.path("key").asText())) {
                            sid = attr.path("value").path("stringValue").asText();
                        }
                    }
                    assertEquals("sess-e2e-1", sid,
                        "api_request_body must carry clean session.id UUID, not composite metadata.user_id");
                }
            }

            // Collect metric names across all scopeMetrics entries
            List<String> metricNames = new ArrayList<>();
            for (String line : Files.readAllLines(metricsFile)) {
                JsonNode doc = JsonUtils.getMapper().readTree(line);
                for (JsonNode rm : doc.path("resourceMetrics")) {
                    for (JsonNode sm : rm.path("scopeMetrics")) {
                        for (JsonNode m : sm.path("metrics")) {
                            metricNames.add(m.path("name").asText());
                        }
                    }
                }
            }
            assertTrue(metricNames.contains(OtelNames.METRIC_SESSION_COUNT), "Missing session.count in " + metricNames);
            assertTrue(metricNames.contains(OtelNames.METRIC_TOKEN_USAGE), "Missing token.usage in " + metricNames);
            assertTrue(metricNames.contains(OtelNames.METRIC_COST_USAGE), "Missing cost.usage in " + metricNames);
            assertTrue(metricNames.contains(OtelNames.METRIC_LINES_OF_CODE_COUNT),
                "Missing lines_of_code.count in " + metricNames);
            assertTrue(metricNames.contains(OtelNames.METRIC_CODE_EDIT_TOOL_DECISION),
                "Missing code_edit_tool.decision in " + metricNames);
            assertTrue(metricNames.contains(OtelNames.METRIC_ACTIVE_TIME_TOTAL),
                "Missing active_time.total in " + metricNames);

            // 3. Verify raw API bodies index written (one combined request+response row per LLM call)
            Path indexFile = rawBodiesDir.resolve("index.jsonl");
            assertTrue(Files.isRegularFile(indexFile));
            List<String> indexLines = Files.readAllLines(indexFile);
            assertEquals(2, indexLines.size(), "Expected 2 request+response index rows, got " + indexLines.size());
        } finally {
            mockAnthropic.stop(0);
        }
    }

    private static String buildToolUseSse(
            String msgId, String model, String toolUseId, String toolName, String inputJson) {
        String escapedInput = JsonUtils.toJson(inputJson);
        return ""
            + "event: message_start\n"
            + "data: {\"type\":\"message_start\",\"message\":{\"id\":\"" + msgId + "\",\"type\":\"message\","
            + "\"role\":\"assistant\",\"model\":\"" + model + "\",\"content\":[],\"stop_reason\":null,"
            + "\"usage\":{\"input_tokens\":120,\"output_tokens\":10,\"cache_creation_input_tokens\":0,\"cache_read_input_tokens\":0}}}\n\n"
            + "event: content_block_start\n"
            + "data: {\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"tool_use\","
            + "\"id\":\"" + toolUseId + "\",\"name\":\"" + toolName + "\",\"input\":{}}}\n\n"
            + "event: content_block_delta\n"
            + "data: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"input_json_delta\","
            + "\"partial_json\":" + escapedInput + "}}\n\n"
            + "event: content_block_stop\n"
            + "data: {\"type\":\"content_block_stop\",\"index\":0}\n\n"
            + "event: message_delta\n"
            + "data: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"tool_use\",\"stop_sequence\":null},"
            + "\"usage\":{\"output_tokens\":45}}\n\n"
            + "event: message_stop\n"
            + "data: {\"type\":\"message_stop\"}\n\n";
    }

    private static String buildTextSse(String msgId, String model, String text) {
        String escapedText = JsonUtils.toJson(text);
        return ""
            + "event: message_start\n"
            + "data: {\"type\":\"message_start\",\"message\":{\"id\":\"" + msgId + "\",\"type\":\"message\","
            + "\"role\":\"assistant\",\"model\":\"" + model + "\",\"content\":[],\"stop_reason\":null,"
            + "\"usage\":{\"input_tokens\":200,\"output_tokens\":5,\"cache_creation_input_tokens\":0,\"cache_read_input_tokens\":50}}}\n\n"
            + "event: content_block_start\n"
            + "data: {\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"text\",\"text\":\"\"}}\n\n"
            + "event: content_block_delta\n"
            + "data: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":" + escapedText + "}}\n\n"
            + "event: content_block_stop\n"
            + "data: {\"type\":\"content_block_stop\",\"index\":0}\n\n"
            + "event: message_delta\n"
            + "data: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\",\"stop_sequence\":null},"
            + "\"usage\":{\"output_tokens\":25}}\n\n"
            + "event: message_stop\n"
            + "data: {\"type\":\"message_stop\"}\n\n";
    }
}
