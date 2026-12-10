package com.claudecode.runtime.query;

import com.claudecode.core.engine.CostCalculator;
import com.claudecode.core.engine.MessageCompactor;
import com.claudecode.core.engine.ToolExecutor;
import com.claudecode.core.message.AssistantMessage;
import com.claudecode.core.message.ContentBlock;
import com.claudecode.core.message.StopDetails;
import com.claudecode.core.message.TextBlock;
import com.claudecode.core.message.Usage;
import com.claudecode.core.metrics.LlmRequestTraceCollector;
import com.claudecode.core.model.PermissionModeKind;
import com.claudecode.core.serialization.JsonUtils;
import com.claudecode.core.telemetry.OtelNames;
import com.claudecode.core.telemetry.TelemetryAgentContext;
import com.claudecode.core.telemetry.TelemetryBridge;
import com.claudecode.core.telemetry.TelemetryContentPolicy;
import com.claudecode.core.telemetry.TelemetrySpan;
import com.claudecode.core.telemetry.ToolTelemetryHelper;
import com.fasterxml.jackson.databind.JsonNode;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.apache.commons.lang3.StringUtils;

/**
 * Runtime OpenTelemetry instrumentation helper for {@link QueryLoop} and {@link ToolExecution},
 * matching Claude Code 2.1.311's span hierarchy, structured log events, and metric counters.
 */
final class QueryOtelInstrumentation {

    private static final double MICROS_PER_USD = 1_000_000.0;

    private QueryOtelInstrumentation() {}

    static TelemetryAgentContext agentContext(DefaultQuerySession engine, String promptId) {
        if (engine == null) {
            return TelemetryAgentContext.MAIN.withPromptId(promptId);
        }
        TelemetryAgentContext base = TelemetryAgentContext.forSessionAgent(
            engine.getSessionId(), engine.getConfig().agentId());
        return StringUtils.isNotBlank(promptId) ? base.withPromptId(promptId) : base;
    }

    static void emitUserPrompt(DefaultQuerySession engine, String promptText, String promptId) {
        if (!TelemetryBridge.isEnabled()) {
            return;
        }
        String text = promptText != null ? promptText : "";
        String safe = TelemetryBridge.contentPolicy().promptTextOrRedacted(text);
        Map<String, Object> attrs = new LinkedHashMap<>();
        attrs.put("prompt_length", Integer.toString(text.length()));
        attrs.put("prompt", safe);
        attrs.put("prompt_text", safe);
        TelemetryBridge.emitEvent(OtelNames.EVENT_USER_PROMPT, attrs, agentContext(engine, promptId));
    }

    static TelemetrySpan startInteractionSpan(
            DefaultQuerySession engine, String promptText, String promptId) {
        if (!TelemetryBridge.isTracingEnabled()) {
            return TelemetrySpan.NOOP;
        }
        return TelemetryBridge.startInteractionSpan(promptText, agentContext(engine, promptId));
    }

    static TelemetrySpan startLlmRequestSpan(
            DefaultQuerySession engine,
            String model,
            String querySource,
            boolean fastMode,
            String effort) {
        if (!TelemetryBridge.isTracingEnabled()) {
            return TelemetrySpan.NOOP;
        }
        String provider = engine.getConfig().llmClient() != null
            ? engine.getConfig().llmClient().provider() : "firstParty";
        String mappedProvider = mapProviderName(provider);
        Map<String, Object> attrs = new LinkedHashMap<>();
        attrs.put("model", model);
        attrs.put(OtelNames.ATTR_GEN_AI_SYSTEM, mapGenAiSystem(provider));
        attrs.put(OtelNames.ATTR_GEN_AI_PROVIDER_NAME, mappedProvider);
        attrs.put(OtelNames.ATTR_GEN_AI_REQUEST_MODEL, model);
        attrs.put("llm_request.context", "interaction");
        attrs.put("speed", fastMode ? "fast" : "normal");
        if (StringUtils.isNotBlank(querySource)) {
            attrs.put("query_source", querySource);
        }
        if (StringUtils.isNotBlank(effort)) {
            attrs.put("effort", effort);
        }
        return TelemetryBridge.startSpan(
            OtelNames.SPAN_LLM_REQUEST, "llm_request", attrs, agentContext(engine, null));
    }

    static void finishLlmRequestSuccess(
            TelemetrySpan llmSpan,
            DefaultQuerySession engine,
            String model,
            Usage usage,
            long durationMs,
            Long ttftMs,
            String requestId,
            LlmRequestTraceCollector trace,
            boolean fastMode,
            String querySource,
            String effort,
            List<AssistantMessage> assistantMessages,
            String stopReason,
            boolean hasToolCall) {
        if (!TelemetryBridge.isEnabled()) {
            if (llmSpan != null) {
                llmSpan.end();
            }
            return;
        }
        Usage effectiveUsage = usage != null ? usage : Usage.EMPTY;
        double costUsd = StringUtils.isNotBlank(model)
            ? CostCalculator.forModel(model).calculateCost(effectiveUsage) : 0.0;
        if (!Double.isFinite(costUsd)) {
            costUsd = 0.0;
        }
        TelemetryBridge.recordCostAndTokens(
            model, costUsd, effectiveUsage, fastMode, querySource, effort);

        TelemetryAgentContext agentCtx = agentContext(engine, null);
        String clientRequestId = trace != null ? trace.clientRequestId() : null;

        Map<String, Object> reqAttrs = new LinkedHashMap<>();
        reqAttrs.put("model", model);
        reqAttrs.put("input_tokens", effectiveUsage.inputTokens());
        reqAttrs.put("output_tokens", effectiveUsage.outputTokens());
        reqAttrs.put("cache_read_tokens", effectiveUsage.cacheReadInputTokens());
        reqAttrs.put("cache_creation_tokens", effectiveUsage.cacheCreationInputTokens());
        long cache5m = effectiveUsage.cacheCreation() != null
            ? effectiveUsage.cacheCreation().ephemeral5mInputTokens() : 0L;
        long cache1h = effectiveUsage.cacheCreation() != null
            ? effectiveUsage.cacheCreation().ephemeral1hInputTokens() : 0L;
        reqAttrs.put("cache_creation_5m_tokens", cache5m);
        reqAttrs.put("cache_creation_1h_tokens", cache1h);
        reqAttrs.put("cost_usd", costUsd);
        reqAttrs.put("cost_usd_micros", Math.round(costUsd * MICROS_PER_USD));
        reqAttrs.put("duration_ms", Math.max(0L, durationMs));
        if (ttftMs != null && ttftMs >= 0L) {
            reqAttrs.put("ttft_ms", ttftMs);
        }
        if (StringUtils.isNotBlank(requestId)) {
            reqAttrs.put("request_id", requestId);
        }
        if (StringUtils.isNotBlank(clientRequestId)) {
            reqAttrs.put("client_request_id", clientRequestId);
        }
        reqAttrs.put("speed", fastMode ? "fast" : "normal");
        if (StringUtils.isNotBlank(querySource)) {
            reqAttrs.put("query_source", querySource);
        }
        if (StringUtils.isNotBlank(effort)) {
            reqAttrs.put("effort", effort);
        }
        try (TelemetrySpan.Scope _ = llmSpan != null ? llmSpan.makeCurrent() : TelemetrySpan.Scope.NOOP) {
            TelemetryBridge.emitEvent(OtelNames.EVENT_API_REQUEST, reqAttrs, agentCtx);

            if (assistantMessages != null && !assistantMessages.isEmpty()) {
                String responseText = extractAssistantText(assistantMessages);
                AssistantMessage lastMsg = assistantMessages.getLast();
                if (!responseText.isEmpty()) {
                    Map<String, Object> respAttrs = new LinkedHashMap<>();
                    respAttrs.put("response_length", responseText.length());
                    respAttrs.put("response",
                        TelemetryBridge.contentPolicy().assistantResponseOrRedacted(responseText));
                    if (StringUtils.isNotBlank(requestId)) {
                        respAttrs.put("request_id", requestId);
                    }
                    if (lastMsg != null && StringUtils.isNotBlank(lastMsg.uuid())) {
                        respAttrs.put("message.uuid", lastMsg.uuid());
                    }
                    respAttrs.put("model", model);
                    if (StringUtils.isNotBlank(querySource)) {
                        respAttrs.put("query_source", querySource);
                    }
                    TelemetryBridge.emitEvent(OtelNames.EVENT_ASSISTANT_RESPONSE, respAttrs, agentCtx);
                }
                if (TelemetryBridge.contentPolicy().rawApiBodiesMode()
                        != TelemetryContentPolicy.RawApiBodiesMode.DISABLED
                        && lastMsg != null && lastMsg.message() != null) {
                    try {
                        JsonNode rawResp = JsonUtils.getMapper().valueToTree(lastMsg.message());
                        TelemetryBridge.emitRawApiResponseBody(
                            model, querySource, requestId,
                            trace != null ? trace.requestBodyId() : null,
                            lastMsg.message().id(), lastMsg.uuid(),
                            rawResp, agentCtx);
                    } catch (Exception _) {
                        // Best-effort raw response body logging.
                    }
                }
            }
        }

        if (llmSpan != null && llmSpan.isRecording()) {
            Map<String, Object> spanAttrs = new LinkedHashMap<>();
            if (trace != null && StringUtils.isNotBlank(trace.effectiveProtocol())) {
                String protoProvider = mapProtocolProvider(trace.effectiveProtocol());
                if (protoProvider != null) {
                    spanAttrs.put(OtelNames.ATTR_GEN_AI_PROVIDER_NAME, protoProvider);
                    spanAttrs.put(OtelNames.ATTR_GEN_AI_SYSTEM, protoProvider);
                }
            }
            spanAttrs.put("duration_ms", Math.max(0L, durationMs));
            spanAttrs.put("input_tokens", effectiveUsage.inputTokens());
            spanAttrs.put("output_tokens", effectiveUsage.outputTokens());
            spanAttrs.put("cache_read_tokens", effectiveUsage.cacheReadInputTokens());
            spanAttrs.put("cache_creation_tokens", effectiveUsage.cacheCreationInputTokens());
            spanAttrs.put("success", true);
            spanAttrs.put("response.has_tool_call", hasToolCall);
            if (ttftMs != null && ttftMs >= 0L) {
                spanAttrs.put("ttft_ms", ttftMs);
            }
            if (StringUtils.isNotBlank(requestId)) {
                spanAttrs.put("request_id", requestId);
                spanAttrs.put(OtelNames.ATTR_GEN_AI_RESPONSE_ID, requestId);
            }
            if (StringUtils.isNotBlank(clientRequestId)) {
                spanAttrs.put("client_request_id", clientRequestId);
            }
            if (StringUtils.isNotBlank(effort)) {
                spanAttrs.put("effort", effort);
            }
            if (StringUtils.isNotBlank(stopReason)) {
                spanAttrs.put("stop_reason", stopReason);
                spanAttrs.put(OtelNames.ATTR_GEN_AI_RESPONSE_FINISH_REASONS, List.of(stopReason));
            }
            llmSpan.setAttributes(spanAttrs);
        }
        if (llmSpan != null) {
            llmSpan.end();
        }
    }

    static void finishLlmRequestError(
            TelemetrySpan llmSpan,
            DefaultQuerySession engine,
            String model,
            Exception error,
            long durationMs,
            LlmRequestTraceCollector trace,
            boolean fastMode,
            String querySource,
            String effort) {
        if (!TelemetryBridge.isEnabled()) {
            if (llmSpan != null) {
                llmSpan.end();
            }
            return;
        }
        String errMsg = error != null && StringUtils.isNotBlank(error.getMessage())
            ? error.getMessage()
            : (error != null ? error.getClass().getSimpleName() : "unknown_error");
        String errClass = error != null ? error.getClass().getSimpleName() : "Error";
        int retries = trace != null ? trace.retryCount() : 0;
        int attempts = retries + 1;
        String clientReqId = trace != null ? trace.clientRequestId() : null;
        TelemetryAgentContext agentCtx = agentContext(engine, null);

        Map<String, Object> errAttrs = new LinkedHashMap<>();
        errAttrs.put("model", model);
        errAttrs.put("error", errMsg);
        errAttrs.put("duration_ms", Math.max(0L, durationMs));
        errAttrs.put("attempt", attempts);
        if (StringUtils.isNotBlank(clientReqId)) {
            errAttrs.put("client_request_id", clientReqId);
        }
        errAttrs.put("speed", fastMode ? "fast" : "normal");
        if (StringUtils.isNotBlank(querySource)) {
            errAttrs.put("query_source", querySource);
        }
        if (StringUtils.isNotBlank(effort)) {
            errAttrs.put("effort", effort);
        }
        try (TelemetrySpan.Scope _ = llmSpan != null ? llmSpan.makeCurrent() : TelemetrySpan.Scope.NOOP) {
            TelemetryBridge.emitEvent(OtelNames.EVENT_API_ERROR, errAttrs, agentCtx);

            if (attempts > 1) {
                Map<String, Object> exhAttrs = new LinkedHashMap<>();
                exhAttrs.put("model", model);
                exhAttrs.put("error", errMsg);
                exhAttrs.put("total_attempts", attempts);
                exhAttrs.put("total_retry_duration_ms", trace != null ? trace.totalRetryDelayMs() : 0L);
                exhAttrs.put("speed", fastMode ? "fast" : "normal");
                if (StringUtils.isNotBlank(querySource)) {
                    exhAttrs.put("query_source", querySource);
                }
                if (StringUtils.isNotBlank(effort)) {
                    exhAttrs.put("effort", effort);
                }
                TelemetryBridge.emitEvent(OtelNames.EVENT_API_RETRIES_EXHAUSTED, exhAttrs, agentCtx);
            }
        }

        if (llmSpan != null && llmSpan.isRecording()) {
            Map<String, Object> spanAttrs = new LinkedHashMap<>();
            spanAttrs.put("duration_ms", Math.max(0L, durationMs));
            spanAttrs.put("success", false);
            spanAttrs.put("error", errMsg);
            spanAttrs.put("error_class", errClass);
            spanAttrs.put("attempt", attempts);
            if (StringUtils.isNotBlank(clientReqId)) {
                spanAttrs.put("client_request_id", clientReqId);
            }
            if (StringUtils.isNotBlank(effort)) {
                spanAttrs.put("effort", effort);
            }
            llmSpan.setAttributes(spanAttrs);
            llmSpan.setStatusError(errMsg);
            if (error != null) {
                llmSpan.recordException(error);
            }
        }
        if (llmSpan != null) {
            llmSpan.end();
        }
    }

    static void emitApiRefusal(
            DefaultQuerySession engine,
            String model,
            String requestId,
            boolean fastMode,
            String querySource,
            String effort,
            StopDetails stopDetails) {
        if (!TelemetryBridge.isEnabled()) {
            return;
        }
        Map<String, Object> attrs = new LinkedHashMap<>();
        attrs.put("model", model);
        if (StringUtils.isNotBlank(requestId)) {
            attrs.put("request_id", requestId);
        }
        attrs.put("speed", fastMode ? "fast" : "normal");
        if (StringUtils.isNotBlank(querySource)) {
            attrs.put("query_source", querySource);
        }
        if (StringUtils.isNotBlank(effort)) {
            attrs.put("effort", effort);
        }
        if (stopDetails != null) {
            boolean hasCategory = StringUtils.isNotBlank(stopDetails.category());
            attrs.put("has_category", hasCategory);
            attrs.put("has_explanation", StringUtils.isNotBlank(stopDetails.explanation()));
            if (hasCategory && TelemetryBridge.contentPolicy().logToolDetails()) {
                attrs.put("category", stopDetails.category());
            }
        }
        TelemetryBridge.emitEvent(OtelNames.EVENT_API_REFUSAL, attrs, agentContext(engine, null));
    }

    static TelemetrySpan startCompactionSpan(
            DefaultQuerySession engine, String trigger, int messageCount) {
        if (!TelemetryBridge.isTracingEnabled()) {
            return TelemetrySpan.NOOP;
        }
        Map<String, Object> attrs = new LinkedHashMap<>();
        attrs.put("trigger", trigger);
        attrs.put("message_count", messageCount);
        return TelemetryBridge.startSpan(
            OtelNames.SPAN_COMPACTION, "compaction", attrs, agentContext(engine, null));
    }

    static void finishCompaction(
            TelemetrySpan span,
            DefaultQuerySession engine,
            String trigger,
            long durationMs,
            MessageCompactor.CompactionResult result,
            String error) {
        boolean success = result != null;
        if (TelemetryBridge.isEnabled()) {
            Map<String, Object> attrs = new LinkedHashMap<>();
            attrs.put("trigger", trigger);
            attrs.put("success", Boolean.toString(success));
            attrs.put("duration_ms", Long.toString(Math.max(0L, durationMs)));
            if (result != null) {
                attrs.put("pre_tokens", Long.toString(result.preCompactTokenCount()));
                if (result.compactionUsage() != null) {
                    attrs.put("post_tokens", Long.toString(result.compactionUsage().outputTokens()));
                }
            }
            if (StringUtils.isNotBlank(error)) {
                attrs.put("error", error);
            }
            TelemetryBridge.emitEvent(OtelNames.EVENT_COMPACTION, attrs, agentContext(engine, null));
        }
        if (span != null) {
            if (span.isRecording()) {
                span.setAttribute("duration_ms", Math.max(0L, durationMs));
                span.setAttribute("success", success);
                if (!success && StringUtils.isNotBlank(error)) {
                    span.setStatusError(error);
                }
            }
            span.end();
        }
    }

    static TelemetrySpan startToolSpan(
            DefaultQuerySession engine,
            String toolName,
            String toolUseId,
            JsonNode input,
            ToolExecutor.McpAttribution mcpAttribution) {
        if (!TelemetryBridge.isTracingEnabled()) {
            return TelemetrySpan.NOOP;
        }
        Map<String, Object> attrs = new LinkedHashMap<>();
        attrs.put("tool_name", toolName);
        attrs.put(OtelNames.ATTR_GEN_AI_OPERATION_NAME, "execute_tool");
        attrs.put(OtelNames.ATTR_GEN_AI_TOOL_NAME,
            mcpAttribution != null ? mcpAttribution.toolName() : toolName);
        if (mcpAttribution != null) {
            attrs.put("anthropic.mcp.server.name", mcpAttribution.serverName());
        }
        if (StringUtils.isNotBlank(toolUseId)) {
            attrs.put("tool_use_id", toolUseId);
            attrs.put(OtelNames.ATTR_GEN_AI_TOOL_CALL_ID, toolUseId);
        }
        if (TelemetryBridge.contentPolicy().logToolDetails() && input != null) {
            String summary = ToolTelemetryHelper.summarizeToolInput(input, true);
            if (summary != null) {
                attrs.put("tool_input", summary);
            }
        }
        return TelemetryBridge.startSpan(
            OtelNames.SPAN_TOOL, "tool", attrs, agentContext(engine, null));
    }

    static TelemetrySpan startToolExecutionSpan(DefaultQuerySession engine, String toolUseId) {
        if (!TelemetryBridge.isTracingEnabled()) {
            return TelemetrySpan.NOOP;
        }
        Map<String, Object> attrs = new LinkedHashMap<>();
        if (StringUtils.isNotBlank(toolUseId)) {
            attrs.put("tool_use_id", toolUseId);
            attrs.put(OtelNames.ATTR_GEN_AI_TOOL_CALL_ID, toolUseId);
        }
        return TelemetryBridge.startSpan(
            OtelNames.SPAN_TOOL_EXECUTION, "tool.execution", attrs, agentContext(engine, null));
    }

    static void finishToolExecutionSpan(
            TelemetrySpan execSpan, long durationMs, boolean success, String error, String errorClass) {
        if (execSpan == null) {
            return;
        }
        if (execSpan.isRecording()) {
            execSpan.setAttribute("duration_ms", Math.max(0L, durationMs));
            execSpan.setAttribute("success", success);
            if (!success) {
                execSpan.setAttribute("error.type", "tool_error");
                if (StringUtils.isNotBlank(error)) {
                    execSpan.setAttribute("error", error);
                }
                if (StringUtils.isNotBlank(errorClass)) {
                    execSpan.setAttribute("error_class", errorClass);
                }
                execSpan.setStatusError(error);
            }
        }
        execSpan.end();
    }

    static void emitToolDecision(
            DefaultQuerySession engine,
            String toolName,
            String toolUseId,
            JsonNode input,
            ToolExecutor.McpAttribution mcpAttribution,
            String decision,
            String source,
            PermissionModeKind permissionMode) {
        if (!TelemetryBridge.isEnabled()) {
            return;
        }
        boolean logDetails = TelemetryBridge.contentPolicy().logToolDetails();
        Map<String, Object> attrs = new LinkedHashMap<>();
        attrs.put("decision", decision);
        attrs.put("source", source);
        attrs.put("tool_name", toolName);
        if (StringUtils.isNotBlank(toolUseId)) {
            attrs.put("tool_use_id", toolUseId);
        }
        if (mcpAttribution != null) {
            attrs.put("mcp_server_name", mcpAttribution.serverName());
            attrs.put("mcp_tool_name", mcpAttribution.toolName());
        }
        Map<String, Object> toolParams = ToolTelemetryHelper.buildToolParameters(
            toolName, input,
            mcpAttribution != null ? mcpAttribution.serverName() : null,
            mcpAttribution != null ? mcpAttribution.toolName() : null,
            logDetails);
        if (!toolParams.isEmpty()) {
            try {
                attrs.put("tool_parameters", JsonUtils.getMapper().writeValueAsString(toolParams));
            } catch (Exception _) {
                // Ignore serialization failure.
            }
        }
        if (permissionMode != null) {
            attrs.put("permission_mode", permissionMode.wireValue());
        }
        TelemetryBridge.emitEvent(OtelNames.EVENT_TOOL_DECISION, attrs, agentContext(engine, null));

        if (ToolTelemetryHelper.isCodeEditTool(toolName)) {
            String lang = ToolTelemetryHelper.detectLanguage(ToolTelemetryHelper.extractFilePath(input));
            TelemetryBridge.recordCodeEditDecision(toolName, decision, source, lang);
        }
    }

    static void emitToolResult(
            DefaultQuerySession engine,
            String toolName,
            String toolUseId,
            JsonNode input,
            ToolExecutor.McpAttribution mcpAttribution,
            boolean success,
            long durationMs,
            String errorType,
            String errorText,
            String resultContent) {
        if (!TelemetryBridge.isEnabled()) {
            return;
        }
        boolean logDetails = TelemetryBridge.contentPolicy().logToolDetails();
        Map<String, Object> attrs = new LinkedHashMap<>();
        attrs.put("tool_name", toolName);
        if (StringUtils.isNotBlank(toolUseId)) {
            attrs.put("tool_use_id", toolUseId);
        }
        attrs.put("success", Boolean.toString(success));
        attrs.put("duration_ms", Long.toString(Math.max(0L, durationMs)));
        if (!success && StringUtils.isNotBlank(errorType)) {
            attrs.put("error_type", errorType);
        }
        if (!success && logDetails && StringUtils.isNotBlank(errorText)) {
            attrs.put("error", TelemetryBridge.contentPolicy().truncate(errorText).content());
        }
        Map<String, Object> toolParams = ToolTelemetryHelper.buildToolParameters(
            toolName, input,
            mcpAttribution != null ? mcpAttribution.serverName() : null,
            mcpAttribution != null ? mcpAttribution.toolName() : null,
            logDetails);
        if (!toolParams.isEmpty()) {
            try {
                attrs.put("tool_parameters", JsonUtils.getMapper().writeValueAsString(toolParams));
            } catch (Exception _) {
                // Ignore serialization failure.
            }
        }
        String summarizedInput = ToolTelemetryHelper.summarizeToolInput(input, logDetails);
        if (summarizedInput != null) {
            attrs.put("tool_input", summarizedInput);
        }
        long inputBytes = input != null
            ? input.toString().getBytes(StandardCharsets.UTF_8).length : 0L;
        long resultBytes = resultContent != null
            ? resultContent.getBytes(StandardCharsets.UTF_8).length : 0L;
        attrs.put("tool_input_size_bytes", Long.toString(inputBytes));
        attrs.put("tool_result_size_bytes", Long.toString(resultBytes));
        TelemetryBridge.emitEvent(OtelNames.EVENT_TOOL_RESULT, attrs, agentContext(engine, null));
    }

    static void finishToolSpan(TelemetrySpan toolSpan, long durationMs, String resultContent) {
        if (toolSpan == null) {
            return;
        }
        if (toolSpan.isRecording()) {
            toolSpan.setAttribute("duration_ms", Math.max(0L, durationMs));
            if (TelemetryBridge.contentPolicy().logToolContent() && StringUtils.isNotBlank(resultContent)) {
                TelemetryContentPolicy.TruncationResult trunc =
                    TelemetryBridge.contentPolicy().truncate(resultContent);
                toolSpan.setAttribute("new_context", trunc.content());
                if (trunc.truncated()) {
                    toolSpan.setAttribute("new_context_truncated", true);
                    toolSpan.setAttribute("new_context_original_length", trunc.originalLength());
                }
            }
        }
        toolSpan.end();
    }

    private static String extractAssistantText(List<AssistantMessage> messages) {
        List<String> parts = new ArrayList<>();
        for (AssistantMessage msg : messages) {
            if (msg == null || msg.message() == null || msg.message().content() == null) {
                continue;
            }
            for (ContentBlock block : msg.message().content()) {
                if (block instanceof TextBlock(String text) && StringUtils.isNotEmpty(text)) {
                    parts.add(text);
                }
            }
        }
        return parts.stream().collect(Collectors.joining("\n"));
    }

    private static String mapProviderName(String provider) {
        if (provider == null) {
            return "anthropic";
        }
        return switch (provider) {
            case "bedrock", "mantle" -> "aws.bedrock";
            case "vertex" -> "gcp.vertex_ai";
            case "foundry" -> "azure.ai.foundry";
            case "openai" -> "openai";
            case "gemini" -> "gcp.gemini";
            default -> "anthropic";
        };
    }

    private static String mapGenAiSystem(String provider) {
        if (provider == null) {
            return "anthropic";
        }
        return switch (provider) {
            case "openai" -> "openai";
            case "gemini" -> "gcp.gemini";
            default -> "anthropic";
        };
    }

    private static String mapProtocolProvider(String protocol) {
        if (protocol == null) {
            return null;
        }
        return switch (protocol) {
            case "chat", "responses" -> "openai";
            case "gemini" -> "gcp.gemini";
            case "anthropic" -> "anthropic";
            default -> null;
        };
    }
}
