package com.claudecode.api;

import com.claudecode.core.annotation.Explanation;
import com.claudecode.core.message.ContentBlock;
import com.claudecode.core.message.OpenAiResponsesItemProjector;
import com.claudecode.core.message.RedactedThinkingBlock;
import com.claudecode.core.message.ServerToolResultBlock;
import com.claudecode.core.message.ServerToolUseBlock;
import com.claudecode.core.message.TextBlock;
import com.claudecode.core.message.ThinkingBlock;
import com.claudecode.core.message.ToolUseBlock;
import com.claudecode.core.message.Usage;
import com.claudecode.core.message.WebSearchToolResultBlock;
import com.claudecode.core.metrics.LlmRequestTraceCollector;
import com.claudecode.core.prompt.SystemPromptConstants;
import com.claudecode.core.serialization.JsonUtils;
import com.claudecode.http.HttpCalls;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.IDN;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * OpenAI Responses API adapter translating {@code /v1/responses} wire data to the shared
 * Anthropic-shaped {@link LlmClient} contract.
 */
@Explanation("OpenAI Responses wire adapter")
public final class OpenAiResponsesClient implements LlmClient {
    private static final Logger log = LoggerFactory.getLogger(OpenAiResponsesClient.class);
    private static final MediaType JSON = MediaType.get("application/json; charset=utf-8");

    private final ApiConfig.OpenAiConfig config;
    private final String apiUrl;
    private final OkHttpClient streamingHttpClient;
    private final OkHttpClient nonStreamingHttpClient;

    public OpenAiResponsesClient(ApiConfig.OpenAiConfig config) {
        this(config, HttpClientFactory.openAiStreaming(), HttpClientFactory.openAiNonStreaming());
    }

    public OpenAiResponsesClient(ApiConfig.OpenAiConfig config, OkHttpClient httpClient) {
        this(config, httpClient, httpClient);
    }

    OpenAiResponsesClient(
            ApiConfig.OpenAiConfig config,
            OkHttpClient streamingHttpClient,
            OkHttpClient nonStreamingHttpClient) {
        this.config = config;
        this.streamingHttpClient = streamingHttpClient;
        this.nonStreamingHttpClient = nonStreamingHttpClient;
        this.apiUrl = endpoint(config.baseUrl(), "responses");
    }

    @Override
    public Iterator<StreamEvent> createMessageStream(CreateMessageRequest request) {
        return createMessageStream(request, null);
    }

    @Override
    public Iterator<StreamEvent> createMessageStream(
            CreateMessageRequest request, Runnable onRequestSubmitted) {
        log.info("OpenAI Responses streaming request to {} model {}", apiUrl, config.model());
        try {
            Request httpRequest = buildRequest(request, true);
            Set<String> offeredTools = TextCallRescue.offeredToolNames(request.tools());
            return EventSourceStreamBridge.connect(
                streamingHttpClient, httpRequest, new ResponsesEventTranslator(offeredTools),
                ApiTimeouts.streamConnectTimeout(request), ApiTimeouts.watchdog(),
                request.cancellationRegistrar(), onRequestSubmitted,
                ApiTimeouts.byteWatchdog(ApiConfig.ApiProvider.OPENAI_COMPAT, config.baseUrl()));
        } catch (ApiException e) {
            throw e;
        } catch (Exception e) {
            throw new ApiException("Request failed: " + e.getMessage(), 0, e);
        }
    }

    @Override
    public ApiMessage createMessage(CreateMessageRequest request) {
        return createMessage(request, 0);
    }

    @Override
    public ApiMessage createMessage(CreateMessageRequest request, long timeoutMillis) {
        log.info("OpenAI Responses request to {} model {}", apiUrl, config.model());
        try {
            Request httpRequest = buildRequest(request, false);
            Duration timeout = timeoutMillis > 0
                ? Duration.ofMillis(timeoutMillis) : ApiTimeouts.apiTimeout();
            try (Response response = HttpCalls.execute(
                    nonStreamingHttpClient, httpRequest, timeout, request.cancellationRegistrar())) {
                String responseBody = response.body().string();
                if (!response.isSuccessful()) throw apiError(response.code(), responseBody);
                ApiMessage message = parseResponsesBodyStatic(
                    responseBody, config.model(), TextCallRescue.offeredToolNames(request.tools()));
                ApiRequestTiming timing = response.request().tag(ApiRequestTiming.class);
                return ApiMessageTiming.attach(message,
                    timing != null ? timing.lastAttemptStartMs() : 0L);
            }
        } catch (ApiException e) {
            throw e;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ApiException("Request interrupted", 0, e);
        } catch (Exception e) {
            throw new ApiException("Request failed: " + e.getMessage(), 0, e);
        }
    }

    private Request buildRequest(CreateMessageRequest request, boolean streaming) throws Exception {
        ObjectNode body = buildResponsesRequestNode(
            request, config.model(), streaming, config.baseUrl(), false);
        LlmRequestTraceCollector trace = LlmRequestTraceCollector.current();
        if (trace != null) {
            ObjectNode opts = LlmRequestTraceCollector.copyFields(body,
                "model", "max_output_tokens", "stream", "store", "temperature", "top_p",
                "reasoning", "include", "text", "tool_choice");
            opts.put("protocol", "responses");
            opts.put("endpoint", "/v1/responses");
            opts.put("tools_count", body.has("tools") ? body.path("tools").size() : 0);
            trace.recordWireDispatch("responses", config.baseUrl(),
                body.path("model").asText(config.model()), opts);
        }
        LlmRequestTraceCollector.captureRawRequestBodyIfEnabled(
            body.path("model").asText(config.model()),
            request.querySource(), null, null, body);
        Request.Builder builder = new Request.Builder()
            .url(apiUrl)
            .header("Accept", streaming ? "text/event-stream" : "application/json")
            .tag(RetryRequestPolicy.class,
                RetryRequestPolicy.forQuerySource(request.querySource()));
        if (trace != null) {
            builder.tag(LlmRequestTraceCollector.class, trace);
        }
        ApiTelemetrySupport.attachRequestTelemetry(builder);
        if (StringUtils.isNotBlank(config.apiKey())) {
            builder.header("Authorization", "Bearer " + config.apiKey());
        }
        config.headers().forEach(builder::header);
        return builder.post(RequestBody.create(JsonUtils.getMapper().writeValueAsBytes(body), JSON)).build();
    }

    static ObjectNode buildResponsesRequestNode(
            CreateMessageRequest request,
            String defaultModel,
            boolean streaming,
            String baseUrl,
            boolean forClientRelay) {
        ObjectNode root = JsonUtils.getMapper().createObjectNode();
        String effectiveModel = request.model() != null ? request.model() : defaultModel;
        root.put("model", effectiveModel);
        root.put("max_output_tokens", request.maxTokens());
        root.put("stream", streaming);
        root.put("store", false);

        String instructions = stripInternalBoundary(request.systemPrompt());
        if (StringUtils.isNotBlank(instructions)) root.put("instructions", instructions);
        if (request.temperature() != null) root.put("temperature", request.temperature());
        if (request.topP() != null) root.put("top_p", request.topP());

        String effort = ReasoningNormalizer.resolveExplicitOrBudgetEffort(request);
        boolean thinkingDisabled = request.thinking() != null
            && Strings.CS.equals("disabled", request.thinking().type());
        boolean reasoningEnabled = !thinkingDisabled
            && (request.thinking() != null || StringUtils.isNotBlank(effort));
        if (reasoningEnabled) {
            ObjectNode reasoning = root.putObject("reasoning");
            if (StringUtils.isNotBlank(effort)) reasoning.put("effort", effort);
            reasoning.put("summary", "auto");
            root.putArray("include").add("reasoning.encrypted_content");
        }
        if (request.outputConfig() != null && request.outputConfig().format() != null) {
            root.set("text", responsesTextFormat(request.outputConfig().format()));
        }

        ArrayNode input = root.putArray("input");
        if (request.messages() != null) {
            for (CreateMessageRequest.RequestMessage message : request.messages()) {
                if (forClientRelay && Strings.CS.equals("assistant", message.role())
                        && message.content() instanceof List<?> items
                        && containsRedactedThinking(items)) {
                    appendRelayedAssistantItems(input, items);
                    continue;
                }
                try {
                    for (ObjectNode item : OpenAiResponsesItemProjector.project(
                            message.role(), message.content(), OpenAiWireSupport::imageUrl,
                            OpenAiWireSupport::responsesToolContent)) {
                        sanitizeProjectedItemForResponses(item, forClientRelay, input);
                    }
                } catch (IllegalArgumentException e) {
                    throw new ApiException(e.getMessage(), 0, e);
                }
            }
        }

        boolean hasHostedWebSearch = false;
        if (request.tools() != null && !request.tools().isEmpty()) {
            ArrayNode tools = JsonUtils.getMapper().createArrayNode();
            for (CreateMessageRequest.ToolDefinition tool : request.tools()) {
                if (isWebSearchServerTool(tool)) {
                    hasHostedWebSearch = true;
                    ObjectNode item = tools.addObject();
                    item.put("type", "web_search");
                    if (tool.allowedDomains() != null && !tool.allowedDomains().isEmpty()) {
                        Set<String> normalized = new LinkedHashSet<>();
                        for (String domain : tool.allowedDomains()) {
                            String clean = normalizeFilterDomain(domain);
                            if (StringUtils.isNotBlank(clean)) {
                                normalized.add(clean);
                                if (normalized.size() >= 100) {
                                    break;
                                }
                            }
                        }
                        if (!normalized.isEmpty()) {
                            ArrayNode allowed = JsonUtils.getMapper().createArrayNode();
                            for (String clean : normalized) {
                                allowed.add(clean);
                            }
                            item.putObject("filters").set("allowed_domains", allowed);
                        }
                    }
                    continue;
                }
                if (tool.inputSchema() == null) continue;
                ObjectNode item = tools.addObject();
                item.put("type", "function");
                item.put("name", tool.name());
                if (tool.description() != null) item.put("description", tool.description());
                ObjectNode projected = OpenAiToolSchemaProjection.project(tool.inputSchema());
                item.set("parameters",
                    VendorSchemaSanitizer.sanitizeToolSchema(projected, baseUrl, effectiveModel));
                if (tool.strict() != null) item.put("strict", tool.strict());
            }
            if (!tools.isEmpty()) {
                root.set("tools", tools);
            }
        }
        if (request.toolChoice() != null) {
            if (Strings.CS.equals("tool", request.toolChoice().type())
                    && request.toolChoice().name() != null) {
                if (hasHostedWebSearch && Strings.CS.equals("web_search", request.toolChoice().name())) {
                    if (isOpenAiReasoningModel(effectiveModel)) {
                        root.put("tool_choice", "auto");
                    } else {
                        root.putObject("tool_choice").put("type", "web_search");
                    }
                } else {
                    ObjectNode choice = root.putObject("tool_choice");
                    choice.put("type", "function");
                    choice.put("name", request.toolChoice().name());
                }
            } else {
                root.put("tool_choice", openAiToolChoice(request.toolChoice().type()));
            }
        }
        return LlmWireBodyFinalizer.finalizeForApi(root);
    }

    static boolean isOpenAiReasoningModel(String model) {
        if (StringUtils.isBlank(model)) {
            return false;
        }
        String lower = model.trim().toLowerCase(Locale.ROOT);
        int slash = lower.lastIndexOf('/');
        String leaf = slash >= 0 ? lower.substring(slash + 1) : lower;
        return Strings.CS.startsWith(leaf, "o1")
            || Strings.CS.startsWith(leaf, "o3")
            || Strings.CS.startsWith(leaf, "o4")
            || Strings.CS.startsWith(leaf, "gpt-5")
            || Strings.CS.startsWith(leaf, "codex")
            || Strings.CS.contains(leaf, "-codex");
    }

    private static boolean isWebSearchServerTool(CreateMessageRequest.ToolDefinition tool) {
        if (tool == null) return false;
        return Strings.CS.startsWith(StringUtils.defaultString(tool.type()), "web_search")
            || (tool.inputSchema() == null && Strings.CS.equals("web_search", tool.name()));
    }

    static String normalizeFilterDomain(String raw) {
        if (StringUtils.isBlank(raw)) {
            return "";
        }
        String trimmed = raw.trim().toLowerCase(Locale.ROOT);
        if (Strings.CS.startsWith(trimmed, "http://")) {
            trimmed = trimmed.substring("http://".length());
        } else if (Strings.CS.startsWith(trimmed, "https://")) {
            trimmed = trimmed.substring("https://".length());
        }
        int end = trimmed.length();
        for (char sep : new char[] {'/', '?', '#', '\\'}) {
            int idx = trimmed.indexOf(sep);
            if (idx >= 0 && idx < end) {
                end = idx;
            }
        }
        trimmed = trimmed.substring(0, end);
        if (Strings.CS.contains(trimmed, "@")) {
            return "";
        }
        int colon = trimmed.indexOf(':');
        if (colon >= 0) {
            if (!isValidPortSuffix(trimmed.substring(colon + 1))) {
                return "";
            }
            trimmed = trimmed.substring(0, colon);
        }
        while (Strings.CS.startsWith(trimmed, "*.")) {
            trimmed = trimmed.substring(2);
        }
        while (Strings.CS.startsWith(trimmed, ".")) {
            trimmed = trimmed.substring(1);
        }
        while (Strings.CS.endsWith(trimmed, ".")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        if (StringUtils.isBlank(trimmed)) {
            return "";
        }
        int asciiDotsBefore = countDots(trimmed);
        try {
            trimmed = IDN.toASCII(trimmed, IDN.ALLOW_UNASSIGNED | IDN.USE_STD3_ASCII_RULES)
                .toLowerCase(Locale.ROOT);
        } catch (IllegalArgumentException _) {
            return "";
        }
        if (countDots(trimmed) != asciiDotsBefore) {
            return "";
        }
        if (Strings.CS.startsWith(trimmed, "www.")) {
            trimmed = trimmed.substring(4);
        }
        if (StringUtils.isBlank(trimmed) || !Strings.CS.contains(trimmed, ".")
                || Strings.CS.contains(trimmed, "..")
                || trimmed.charAt(0) == '-' || trimmed.charAt(trimmed.length() - 1) == '-'
                || trimmed.charAt(trimmed.length() - 1) == '.') {
            return "";
        }
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '.' || c == '-';
            if (!ok) {
                return "";
            }
        }
        return trimmed;
    }

    private static boolean isValidPortSuffix(String port) {
        if (port.isEmpty() || port.length() > 5) {
            return false;
        }
        int value = 0;
        for (int i = 0; i < port.length(); i++) {
            char c = port.charAt(i);
            if (c < '0' || c > '9') {
                return false;
            }
            value = value * 10 + (c - '0');
        }
        return value >= 1 && value <= 65535;
    }

    private static int countDots(String value) {
        int count = 0;
        for (int i = 0; i < value.length(); i++) {
            if (value.charAt(i) == '.') {
                count++;
            }
        }
        return count;
    }

    private static String extractHostedToolError(JsonNode item) {
        if (item == null || !item.isObject()) {
            return null;
        }
        if (item.hasNonNull("error")) {
            JsonNode err = item.get("error");
            if (err.isTextual() && StringUtils.isNotBlank(err.asText())) {
                return err.asText();
            }
            if (err.isObject()) {
                String code = err.path("code").asText("");
                String message = err.path("message").asText("");
                if (StringUtils.isNotBlank(code) && StringUtils.isNotBlank(message)) {
                    return code + ": " + message;
                }
                if (StringUtils.isNotBlank(code)) {
                    return code;
                }
                if (StringUtils.isNotBlank(message)) {
                    return message;
                }
            }
            return Strings.CS.equals("failed", item.path("status").asText())
                ? "web_search_failed" : "web_search_error";
        }
        if (Strings.CS.equals("failed", item.path("status").asText())) {
            return "web_search_failed";
        }
        return null;
    }

    private static boolean containsRedactedThinking(List<?> items) {
        for (Object item : items) {
            if (item instanceof RedactedThinkingBlock) return true;
        }
        return false;
    }

    private static void appendRelayedAssistantItems(ArrayNode input, List<?> items) {
        for (Object raw : items) {
            if (raw instanceof RedactedThinkingBlock(String data)) {
                ObjectNode r = input.addObject();
                r.put("type", "reasoning");
                r.putArray("summary");
                r.put("encrypted_content", ClaudeSeal.sealRedacted(data));
            } else {
                for (ObjectNode item : OpenAiResponsesItemProjector.project(
                        "assistant", List.of(raw), OpenAiWireSupport::imageUrl,
                        OpenAiWireSupport::responsesToolContent)) {
                    sanitizeProjectedItemForResponses(item, true, input);
                }
            }
        }
    }

    private static void sanitizeProjectedItemForResponses(
            ObjectNode item, boolean forClientRelay, ArrayNode target) {
        String type = item.path("type").asText("");
        if (Strings.CS.equals("reasoning", type)) {
            String enc = item.path("encrypted_content").asText("");
            if (!forClientRelay && ClaudeSeal.isSealed(enc)) {
                // Never forward magpie-claude1: sealed payloads to OpenAI Responses upstreams.
                item.remove("encrypted_content");
                if (item.path("summary").isEmpty()) {
                    return;
                }
            }
        } else if (Strings.CS.equals("function_call", type)
                || Strings.CS.equals("function_call_output", type)) {
            String callId = item.path("call_id").asText("");
            GeminiThoughtSignature.UnsignedToolId unsigned = GeminiThoughtSignature.unsignToolId(callId);
            if (StringUtils.isNotEmpty(unsigned.signature())) {
                item.put("call_id", unsigned.id());
            }
        }
        target.add(item);
    }

    private static String openAiToolChoice(String type) {
        return Strings.CS.equals("any", type) ? "required" : type;
    }

    private static ObjectNode responsesTextFormat(JsonNode format) {
        ObjectNode text = JsonUtils.getMapper().createObjectNode();
        if (!Strings.CS.equals("json_schema", format.path("type").asText())) {
            text.set("format", format);
            return text;
        }
        ObjectNode nativeFormat = text.putObject("format");
        nativeFormat.put("type", "json_schema");
        nativeFormat.put("name", format.path("name").asText("response"));
        nativeFormat.put("strict", format.path("strict").asBoolean(true));
        nativeFormat.set("schema", format.path("schema"));
        return text;
    }

    static ApiMessage parseResponsesBodyStatic(
            String responseBody, String fallbackModel, Set<String> offeredTools) throws Exception {
        JsonNode root = JsonUtils.getMapper().readTree(responseBody);
        List<ContentBlock> content = new ArrayList<>();
        JsonNode output = root.get("output");
        Map<String, WebSearchToolResultBlock.Hit> responseCitations = new LinkedHashMap<>();
        collectCitationsFromOutputArray(output, responseCitations);
        boolean sawFunctionCall = false;
        if (output != null && output.isArray()) {
            int lastSuccessfulWebSearchIdx = -1;
            for (int i = 0; i < output.size(); i++) {
                JsonNode candidate = output.get(i);
                String type = candidate.path("type").asText("");
                if ((Strings.CS.equals("web_search_call", type)
                        || Strings.CS.equals("web_search_preview_call", type))
                        && HostedTool.from(candidate) != null
                        && extractHostedToolError(candidate) == null) {
                    lastSuccessfulWebSearchIdx = i;
                }
            }
            for (int i = 0; i < output.size(); i++) {
                JsonNode item = output.get(i);
                if (Strings.CS.equals("function_call", item.path("type").asText())) {
                    sawFunctionCall = true;
                }
                boolean aggregatedIntoLaterSearch = lastSuccessfulWebSearchIdx >= 0
                    && i != lastSuccessfulWebSearchIdx
                    && extractHostedToolError(item) == null;
                appendOutputItem(
                    content,
                    item,
                    i == lastSuccessfulWebSearchIdx ? responseCitations : null,
                    aggregatedIntoLaterSearch);
            }
        }
        String stop = stopReason(root);
        if (!sawFunctionCall) {
            TextCallRescue.RescueOutcome rescued = TextCallRescue.rescueBlocks(content, offeredTools);
            if (rescued.rescuedTools()) {
                content = rescued.blocks();
                stop = "tool_use";
            }
        }
        return new ApiMessage(
            root.path("id").asText("resp_" + UUID.randomUUID()),
            "message", "assistant", List.copyOf(content),
            root.path("model").asText(fallbackModel), stop, null,
            parseUsage(root.get("usage")));
    }

    private static void appendOutputItem(
            List<ContentBlock> content,
            JsonNode item,
            Map<String, WebSearchToolResultBlock.Hit> responseCitations,
            boolean aggregatedIntoLaterSearch) {
        switch (item.path("type").asText()) {
            case "message" -> {
                JsonNode parts = item.get("content");
                if (parts != null) {
                    for (JsonNode part : parts) {
                        if (Strings.CS.equals("output_text", part.path("type").asText())) {
                            content.add(new TextBlock(part.path("text").asText("")));
                        }
                    }
                }
            }
            case "function_call" -> content.add(new ToolUseBlock(
                item.path("call_id").asText(item.path("id").asText("call_" + UUID.randomUUID())),
                item.path("name").asText(), parseArguments(item.path("arguments").asText("{}"))));
            case "reasoning" -> {
                String encrypted = item.path("encrypted_content").isTextual()
                    ? item.path("encrypted_content").asText() : null;
                if (encrypted != null && ClaudeSeal.isSealed(encrypted)) {
                    ContentBlock unsealed = ClaudeSeal.openToContentBlock(encrypted);
                    if (unsealed != null) {
                        content.add(unsealed);
                        return;
                    }
                }
                StringBuilder summary = new StringBuilder();
                for (JsonNode part : item.path("summary")) {
                    if (!summary.isEmpty()) summary.append('\n');
                    summary.append(part.path("text").asText(""));
                }
                content.add(new ThinkingBlock(summary.toString(), encrypted));
            }
            default -> appendHostedTool(content, item, responseCitations, aggregatedIntoLaterSearch);
        }
    }

    private static void appendHostedTool(
            List<ContentBlock> content,
            JsonNode item,
            Map<String, WebSearchToolResultBlock.Hit> responseCitations,
            boolean aggregatedIntoLaterSearch) {
        HostedTool hosted = HostedTool.from(item);
        if (hosted == null) return;
        content.add(new ServerToolUseBlock(hosted.id(), hosted.name(), hosted.input()));
        JsonNode resultPayload = item.deepCopy();
        if ((Strings.CS.equals("web_search", hosted.name())
                || Strings.CS.equals("web_search_preview", hosted.name()))
                && resultPayload instanceof ObjectNode obj) {
            if (aggregatedIntoLaterSearch) {
                if (obj.get("action") instanceof ObjectNode actionObj) {
                    actionObj.remove("sources");
                }
            } else if (responseCitations != null && !responseCitations.isEmpty()) {
                ArrayNode citations = obj.putArray("citations");
                for (WebSearchToolResultBlock.Hit hit : responseCitations.values()) {
                    ObjectNode entry = citations.addObject();
                    entry.put("title", hit.title());
                    entry.put("url", hit.url());
                }
            }
        }
        content.add(new ServerToolResultBlock(hosted.id(), hosted.name(), resultPayload,
            extractHostedToolError(item) != null, item.path("type").asText()));
    }

    private static void collectCitationsFromActionSources(
            JsonNode action, Map<String, WebSearchToolResultBlock.Hit> out) {
        if (action == null || !action.isObject()) return;
        JsonNode sources = action.get("sources");
        if (sources == null || !sources.isArray()) return;
        for (JsonNode source : sources) {
            String url = source.path("url").asText("");
            if (StringUtils.isBlank(url)) continue;
            String title = source.path("title").asText("");
            if (StringUtils.isBlank(title)) title = url;
            out.putIfAbsent(url, new WebSearchToolResultBlock.Hit(title, url));
        }
    }

    private static void collectCitationsFromAnnotation(
            JsonNode ann, Map<String, WebSearchToolResultBlock.Hit> out) {
        if (ann == null || !ann.isObject()) return;
        if (!Strings.CS.equals("url_citation", ann.path("type").asText())) return;
        String url = ann.path("url").asText("");
        if (StringUtils.isBlank(url)) return;
        String title = ann.path("title").asText("");
        if (StringUtils.isBlank(title)) title = url;
        out.putIfAbsent(url, new WebSearchToolResultBlock.Hit(title, url));
    }

    private static void collectCitationsFromMessageItem(
            JsonNode item, Map<String, WebSearchToolResultBlock.Hit> out) {
        if (item == null || !item.isObject()) return;
        JsonNode parts = item.get("content");
        if (parts == null || !parts.isArray()) return;
        for (JsonNode part : parts) {
            JsonNode annotations = part.get("annotations");
            if (annotations == null || !annotations.isArray()) continue;
            for (JsonNode ann : annotations) {
                collectCitationsFromAnnotation(ann, out);
            }
        }
    }

    private static void collectCitationsFromOutputArray(
            JsonNode output, Map<String, WebSearchToolResultBlock.Hit> out) {
        if (output == null || !output.isArray()) return;
        for (JsonNode item : output) {
            String type = item.path("type").asText("");
            if ((Strings.CS.equals("web_search_call", type) || Strings.CS.equals("web_search_preview_call", type))
                    && extractHostedToolError(item) == null) {
                collectCitationsFromActionSources(item.get("action"), out);
            } else if (Strings.CS.equals("message", type)) {
                collectCitationsFromMessageItem(item, out);
            }
        }
    }

    private static JsonNode parseArguments(String arguments) {
        try {
            return JsonUtils.getMapper().readTree(arguments);
        } catch (Exception e) {
            throw new ApiException("Invalid JSON input for OpenAI Responses tool call", 0, e);
        }
    }

    @Explanation("normalizes overlapping OpenAI cache detail into disjoint token buckets")
    private static Usage parseUsage(JsonNode usage) {
        if (usage == null || usage.isNull()) return Usage.EMPTY;
        long input = usage.path("input_tokens").asLong();
        long cached = usage.path("input_tokens_details").path("cached_tokens").asLong();
        long reasoning = usage.path("output_tokens_details").path("reasoning_tokens").asLong(0);
        return new Usage(Math.max(0, input - cached), usage.path("output_tokens").asLong(), 0,
            cached,
            usage.has("total_tokens") && !usage.get("total_tokens").isNull()
                ? usage.path("total_tokens").asLong() : null,
            reasoning > 0 ? reasoning : null);
    }

    private static String stopReason(JsonNode response) {
        if (Strings.CS.equals("incomplete", response.path("status").asText())) return "max_tokens";
        for (JsonNode item : response.path("output")) {
            if (Strings.CS.equals("function_call", item.path("type").asText())) return "tool_use";
        }
        return "end_turn";
    }

    private static ApiException apiError(int status, String body) {
        String promptTooLong = PromptTooLongException.extractFromResponseBody(body);
        if (promptTooLong != null) return new PromptTooLongException(promptTooLong, status, null, null);
        String message = body;
        try {
            JsonNode root = JsonUtils.getMapper().readTree(body);
            if (root.path("error").has("message")) message = root.path("error").path("message").asText();
        } catch (Exception _) { }
        return new ApiException("OpenAI Responses API error: " + status + " - " + message, status);
    }

    private static String stripInternalBoundary(String value) {
        if (value == null) return null;
        return value
            .replace("\n\n" + SystemPromptConstants.SYSTEM_PROMPT_DYNAMIC_BOUNDARY + "\n\n", "\n\n")
            .replace(SystemPromptConstants.SYSTEM_PROMPT_DYNAMIC_BOUNDARY, "");
    }

    private static String endpoint(String baseUrl, String path) {
        String base = StringUtils.isBlank(baseUrl) ? "https://api.openai.com/v1" : baseUrl;
        while (Strings.CS.endsWith(base, "/")) base = base.substring(0, base.length() - 1);
        return Strings.CS.endsWith(base, "/" + path) ? base : base + "/" + path;
    }

    @Override
    public String getModel() {
        return config.model();
    }

    @Override
    public String providerName() {
        return "openai_responses";
    }

    static final class ResponsesEventTranslator implements EventSourceStreamBridge.EventTranslator {
        private static final int WEB_SEARCH_RESULT_INDEX = -1000;
        private final Map<Integer, FunctionCallState> calls = new LinkedHashMap<>();
        private final Map<Integer, Boolean> textBlocks = new LinkedHashMap<>();
        private final Map<Integer, Boolean> reasoningBlocks = new LinkedHashMap<>();
        private final Map<String, Integer> reasoningParts = new LinkedHashMap<>();
        private final Map<String, Integer> activeReasoningByItem = new LinkedHashMap<>();
        private final Map<String, WebSearchToolResultBlock.Hit> webSearchCitations = new LinkedHashMap<>();
        private final Set<String> emittedHostedIds = new LinkedHashSet<>();
        private final Set<Integer> occupiedOutputIndices = new LinkedHashSet<>();
        private final TextCallRescue.StreamBuffer textRescue;
        private int nextReasoningIndex = -1;
        private int maxOutputIndex;
        private Integer lastTextIndex;
        private String lastWebSearchCallId;
        private String lastSuccessfulWebSearchCallId;
        private String lastWebSearchError;
        private String responseId;
        private String model;
        private boolean finished;

        ResponsesEventTranslator(Set<String> offeredTools) {
            this.textRescue = new TextCallRescue.StreamBuffer(offeredTools);
        }

        @Override
        public void translate(String eventType, String data, Consumer<StreamEvent> sink) {
            JsonNode event;
            try {
                event = JsonUtils.getMapper().readTree(data);
            } catch (Exception e) {
                throw new IllegalArgumentException("Invalid Responses SSE event", e);
            }
            String type = event.path("type").asText(eventType == null ? "" : eventType);
            switch (type) {
                case "response.created", "response.in_progress" -> startMessage(event, sink);
                case "response.output_text.delta" -> {
                    int index = event.path("output_index").asInt(0);
                    maxOutputIndex = Math.max(maxOutputIndex, index);
                    lastTextIndex = index;
                    String immediate = textRescue.onTextDelta(event.path("delta").asText(""));
                    if (StringUtils.isNotEmpty(immediate)) {
                        ensureTextStarted(index, sink);
                        sink.accept(new StreamEvent.ContentBlockDelta(index,
                            new Delta.TextDelta(immediate), event));
                    }
                }
                case "response.output_text.done" -> stopText(event.path("output_index").asInt(0), event, sink);
                case "response.output_text.annotation.added" ->
                    collectCitationsFromAnnotation(event.path("annotation"), webSearchCitations);
                case "response.reasoning_text.delta", "response.reasoning_summary.delta",
                     "response.reasoning_summary_text.delta" -> {
                    int index = reasoningIndex(event, sink);
                    sink.accept(new StreamEvent.ContentBlockDelta(index,
                        new Delta.ThinkingDelta(event.path("delta").asText("")), event));
                }
                case "response.reasoning_summary_part.added" -> reasoningIndex(event, sink);
                case "response.reasoning_summary_part.done" -> { }
                case "response.reasoning_summary_text.done" -> stopReasoningPart(event, sink);
                case "response.output_item.added" -> addOutputItem(event);
                case "response.function_call_arguments.delta" -> {
                    int index = event.path("output_index").asInt();
                    maxOutputIndex = Math.max(maxOutputIndex, index);
                    FunctionCallState state = calls.computeIfAbsent(index, _ -> new FunctionCallState());
                    state.arguments.append(event.path("delta").asText(""));
                }
                case "response.output_item.done" -> finishOutputItem(event, sink);
                case "response.completed", "response.incomplete" -> finish(event.path("response"), event, sink);
                case "response.failed", "error" -> throw streamApiException(event, type);
                default -> { }
            }
        }

        private static ApiException streamApiException(JsonNode event, String type) {
            JsonNode error = event.path("error");
            if (error.isMissingNode() || error.isNull()) error = event.path("response").path("error");
            String message = event.path("message").asText(error.path("message").asText(""));
            String code = event.path("code").asText(error.path("code").asText(""));
            String formatted;
            if (!StringUtils.isBlank(code) && !StringUtils.isBlank(message)) formatted = code + ": " + message;
            else if (!StringUtils.isBlank(message)) formatted = message;
            else if (!StringUtils.isBlank(code)) formatted = code;
            else formatted = Strings.CS.equals("response.failed", type)
                ? "OpenAI Responses response failed" : "OpenAI Responses stream error";
            return new ApiException(formatted, 0, StringUtils.isBlank(code) ? null : code);
        }

        private void startMessage(JsonNode event, Consumer<StreamEvent> sink) {
            JsonNode response = event.path("response");
            if (responseId != null) return;
            responseId = response.path("id").asText("resp_" + UUID.randomUUID());
            model = response.path("model").asText("");
            sink.accept(new StreamEvent.MessageStart(new ApiMessage(
                responseId, "message", "assistant", List.of(), model,
                null, null, Usage.EMPTY), event));
        }

        private void ensureTextStarted(int index, Consumer<StreamEvent> sink) {
            lastTextIndex = index;
            occupiedOutputIndices.add(index);
            if (textBlocks.putIfAbsent(index, Boolean.TRUE) == null) {
                sink.accept(new StreamEvent.ContentBlockStart(index, new TextBlock("")));
            }
        }

        private void stopText(int index, JsonNode event, Consumer<StreamEvent> sink) {
            if (textBlocks.remove(index) != null) sink.accept(new StreamEvent.ContentBlockStop(index, event));
        }

        private void addOutputItem(JsonNode event) {
            JsonNode item = event.path("item");
            int index = event.path("output_index").asInt();
            maxOutputIndex = Math.max(maxOutputIndex, index);
            if (Strings.CS.equals("reasoning", item.path("type").asText())) {
                return;
            }
            if (!Strings.CS.equals("function_call", item.path("type").asText())) return;
            textRescue.markNativeToolCall();
            FunctionCallState state = calls.computeIfAbsent(index, _ -> new FunctionCallState());
            state.id = item.path("call_id").asText(item.path("id").asText("call_" + UUID.randomUUID()));
            state.name = item.path("name").asText();
            state.arguments.append(item.path("arguments").asText(""));
        }

        private void finishOutputItem(JsonNode event, Consumer<StreamEvent> sink) {
            JsonNode item = event.path("item");
            int index = event.path("output_index").asInt();
            maxOutputIndex = Math.max(maxOutputIndex, index);
            if (Strings.CS.equals("reasoning", item.path("type").asText())) {
                String enc = item.path("encrypted_content").isTextual()
                    ? item.path("encrypted_content").asText() : null;
                if (enc != null && ClaudeSeal.isSealed(enc)) {
                    ContentBlock unsealed = ClaudeSeal.openToContentBlock(enc);
                    if (unsealed instanceof RedactedThinkingBlock redacted) {
                        int rIdx = nextReasoningIndex--;
                        sink.accept(new StreamEvent.ContentBlockStart(rIdx, redacted, event));
                        sink.accept(new StreamEvent.ContentBlockStop(rIdx, event));
                        return;
                    }
                    if (unsealed instanceof ThinkingBlock(var thinking, var signature)) {
                        String itemId = item.path("id").asText(event.path("item_id").asText("reasoning"));
                        Integer existingIdx = activeReasoningByItem.remove(itemId);
                        if (existingIdx != null) {
                            if (StringUtils.isNotEmpty(signature)) {
                                sink.accept(new StreamEvent.ContentBlockDelta(
                                    existingIdx, new Delta.SignatureDelta(signature), event));
                            }
                            stopReasoning(existingIdx, event, sink);
                        } else {
                            int rIdx = nextReasoningIndex--;
                            sink.accept(new StreamEvent.ContentBlockStart(rIdx, new ThinkingBlock("", null), event));
                            if (StringUtils.isNotEmpty(thinking)) {
                                sink.accept(new StreamEvent.ContentBlockDelta(
                                    rIdx, new Delta.ThinkingDelta(thinking), event));
                            }
                            if (StringUtils.isNotEmpty(signature)) {
                                sink.accept(new StreamEvent.ContentBlockDelta(
                                    rIdx, new Delta.SignatureDelta(signature), event));
                            }
                            sink.accept(new StreamEvent.ContentBlockStop(rIdx, event));
                        }
                        return;
                    }
                }
                String itemId = item.path("id").asText(event.path("item_id").asText("reasoning"));
                Integer reasoningIndex = activeReasoningByItem.get(itemId);
                if (reasoningIndex == null) {
                    reasoningIndex = startReasoningPart(itemId, 0, event, sink);
                }
                if (enc != null) {
                    sink.accept(new StreamEvent.ContentBlockDelta(reasoningIndex,
                        new Delta.SignatureDelta(enc), event));
                }
                stopReasoning(reasoningIndex, event, sink);
                activeReasoningByItem.remove(itemId);
                return;
            }
            HostedTool hosted = HostedTool.from(item);
            if (hosted != null) {
                emittedHostedIds.add(hosted.id());
                emitHostedTool(index, hosted, item, event, sink);
                return;
            }
            if (Strings.CS.equals("message", item.path("type").asText())) {
                collectCitationsFromMessageItem(item, webSearchCitations);
                stopText(index, event, sink);
                return;
            }
            if (!Strings.CS.equals("function_call", item.path("type").asText())) return;
            textRescue.markNativeToolCall();
            FunctionCallState state = calls.computeIfAbsent(index, _ -> new FunctionCallState());
            if (state.id == null) state.id = item.path("call_id").asText(item.path("id").asText());
            if (state.name == null) state.name = item.path("name").asText();
            if (state.arguments.isEmpty()) state.arguments.append(item.path("arguments").asText(""));
            emitCall(index, state, event, sink);
            calls.remove(index);
        }

        private void emitHostedTool(
                int index, HostedTool hosted, JsonNode item, JsonNode event, Consumer<StreamEvent> sink) {
            occupiedOutputIndices.add(index);
            sink.accept(new StreamEvent.ContentBlockStart(index,
                new ServerToolUseBlock(hosted.id(), hosted.name(), hosted.input()), event));
            if (hosted.input() != null && !hosted.input().isEmpty()) {
                sink.accept(new StreamEvent.ContentBlockDelta(index,
                    new Delta.InputJsonDelta(hosted.input().toString()), event));
            }
            sink.accept(new StreamEvent.ContentBlockStop(index, event));
            String hostedError = extractHostedToolError(item);
            sink.accept(new StreamEvent.ContentBlockStart(index,
                new ServerToolResultBlock(hosted.id(), hosted.name(), item.deepCopy(),
                    hostedError != null, item.path("type").asText()), event));
            sink.accept(new StreamEvent.ContentBlockStop(index, event));
            if (Strings.CS.equals("web_search", hosted.name())
                    || Strings.CS.equals("web_search_preview", hosted.name())) {
                lastWebSearchCallId = hosted.id();
                if (hostedError == null) {
                    lastSuccessfulWebSearchCallId = hosted.id();
                    collectCitationsFromActionSources(item.get("action"), webSearchCitations);
                }
                lastWebSearchError = hostedError;
            }
        }

        private void emitCall(int index, FunctionCallState state, JsonNode event, Consumer<StreamEvent> sink) {
            if (state.emitted) return;
            state.emitted = true;
            occupiedOutputIndices.add(index);
            String arguments = state.arguments.isEmpty() ? "{}" : state.arguments.toString();
            parseArguments(arguments);
            sink.accept(new StreamEvent.ContentBlockStart(index,
                new ToolUseBlock(state.id, state.name, JsonUtils.getMapper().createObjectNode()), event));
            sink.accept(new StreamEvent.ContentBlockDelta(index,
                new Delta.InputJsonDelta(arguments), event));
            sink.accept(new StreamEvent.ContentBlockStop(index, event));
        }

        private void ensureReasoningStarted(int index, Consumer<StreamEvent> sink) {
            if (reasoningBlocks.putIfAbsent(index, Boolean.TRUE) == null) {
                sink.accept(new StreamEvent.ContentBlockStart(index, new ThinkingBlock("", null)));
            }
        }

        private int reasoningIndex(JsonNode event, Consumer<StreamEvent> sink) {
            String itemId = event.path("item_id").asText("reasoning");
            int summaryIndex = event.path("summary_index").asInt(0);
            String key = itemId + ":" + summaryIndex;
            Integer existing = reasoningParts.get(key);
            return existing != null ? existing : startReasoningPart(itemId, summaryIndex, event, sink);
        }

        private int startReasoningPart(
                String itemId, int summaryIndex, JsonNode event, Consumer<StreamEvent> sink) {
            Integer previous = activeReasoningByItem.get(itemId);
            if (previous != null) stopReasoning(previous, event, sink);
            int index = nextReasoningIndex--;
            reasoningParts.put(itemId + ":" + summaryIndex, index);
            activeReasoningByItem.put(itemId, index);
            ensureReasoningStarted(index, sink);
            return index;
        }

        private void stopReasoningPart(JsonNode event, Consumer<StreamEvent> sink) {
            String itemId = event.path("item_id").asText("reasoning");
            Integer index = activeReasoningByItem.remove(itemId);
            if (index != null) stopReasoning(index, event, sink);
        }

        private void stopReasoning(int index, JsonNode event, Consumer<StreamEvent> sink) {
            if (reasoningBlocks.remove(index) != null) {
                sink.accept(new StreamEvent.ContentBlockStop(index, event));
            }
        }

        private void finish(JsonNode response, JsonNode raw, Consumer<StreamEvent> sink) {
            if (finished) return;
            finished = true;

            TextCallRescue.StreamFlushResult rescued = textRescue.finish();
            if (StringUtils.isNotEmpty(rescued.trailingText())) {
                int idx = lastTextIndex != null ? lastTextIndex : 0;
                ensureTextStarted(idx, sink);
                sink.accept(new StreamEvent.ContentBlockDelta(
                    idx, new Delta.TextDelta(rescued.trailingText()), raw));
            }

            List<Integer> texts = new ArrayList<>(textBlocks.keySet());
            for (int index : texts) stopText(index, raw, sink);
            List<Integer> reasoning = new ArrayList<>(reasoningBlocks.keySet());
            for (int index : reasoning) stopReasoning(index, raw, sink);
            activeReasoningByItem.clear();
            for (Map.Entry<Integer, FunctionCallState> call : calls.entrySet()) {
                emitCall(call.getKey(), call.getValue(), raw, sink);
            }

            String stop = stopReason(response);
            if (!rescued.calls().isEmpty()) {
                for (TextCallRescue.WrittenCall wc : rescued.calls()) {
                    int idx = ++maxOutputIndex;
                    occupiedOutputIndices.add(idx);
                    sink.accept(new StreamEvent.ContentBlockStart(idx,
                        new ToolUseBlock(TextCallRescue.nextCallId(), wc.name(),
                            JsonUtils.getMapper().createObjectNode()), raw));
                    sink.accept(new StreamEvent.ContentBlockDelta(idx,
                        new Delta.InputJsonDelta(wc.args().toString()), raw));
                    sink.accept(new StreamEvent.ContentBlockStop(idx, raw));
                }
                stop = "tool_use";
            }

            JsonNode output = response.path("output");
            collectCitationsFromOutputArray(output, webSearchCitations);
            if (output.isArray()) {
                for (int i = 0; i < output.size(); i++) {
                    JsonNode item = output.get(i);
                    HostedTool hosted = HostedTool.from(item);
                    if (hosted != null
                            && (Strings.CS.equals("web_search", hosted.name())
                                || Strings.CS.equals("web_search_preview", hosted.name()))
                            && emittedHostedIds.add(hosted.id())) {
                        int targetIdx = occupiedOutputIndices.contains(i) ? ++maxOutputIndex : i;
                        maxOutputIndex = Math.max(maxOutputIndex, targetIdx);
                        emitHostedTool(targetIdx, hosted, item, raw, sink);
                    }
                }
            }
            if (lastWebSearchCallId != null) {
                boolean hasSuccessfulSearch = lastSuccessfulWebSearchCallId != null;
                String targetId = hasSuccessfulSearch ? lastSuccessfulWebSearchCallId : lastWebSearchCallId;
                String errorCode = hasSuccessfulSearch ? null : lastWebSearchError;
                List<WebSearchToolResultBlock.Hit> hits = errorCode != null
                    ? null : List.copyOf(webSearchCitations.values());
                sink.accept(new StreamEvent.ContentBlockStart(WEB_SEARCH_RESULT_INDEX,
                    new WebSearchToolResultBlock(targetId, hits, errorCode), raw));
                sink.accept(new StreamEvent.ContentBlockStop(WEB_SEARCH_RESULT_INDEX, raw));
            }

            sink.accept(new StreamEvent.MessageDelta(
                new MessageDeltaData(stop, null), parseUsage(response.get("usage")), raw));
            sink.accept(new StreamEvent.MessageStop(raw));
        }

        @Override
        public void onClosed(Consumer<StreamEvent> sink) {
            if (!finished) throw new ApiException("Responses stream ended before response.completed", 0);
        }

        private static final class FunctionCallState {
            private String id;
            private String name;
            private final StringBuilder arguments = new StringBuilder();
            private boolean emitted;
        }
    }

    private record HostedTool(String id, String name, JsonNode input) {
        private static HostedTool from(JsonNode item) {
            String id = item.path("id").asText("");
            if (StringUtils.isBlank(id)) return null;
            String type = item.path("type").asText("");
            return switch (type) {
                case "web_search_call" -> new HostedTool(id, "web_search", objectOrEmpty(item.get("action")));
                case "web_search_preview_call" -> new HostedTool(id, "web_search_preview", objectOrEmpty(item.get("action")));
                case "file_search_call" -> new HostedTool(id, "file_search",
                    JsonUtils.getMapper().createObjectNode().set("queries", item.path("queries").deepCopy()));
                case "code_interpreter_call" -> {
                    ObjectNode input = JsonUtils.getMapper().createObjectNode();
                    if (item.has("code")) input.set("code", item.get("code"));
                    if (item.has("container_id")) input.set("container_id", item.get("container_id"));
                    yield new HostedTool(id, "code_interpreter", input);
                }
                case "computer_use_call" -> new HostedTool(id, "computer_use", objectOrEmpty(item.get("action")));
                case "image_generation_call" -> new HostedTool(id, "image_generation",
                    JsonUtils.getMapper().createObjectNode());
                case "mcp_call" -> {
                    ObjectNode input = JsonUtils.getMapper().createObjectNode();
                    for (String field : List.of("server_label", "name", "arguments")) {
                        if (item.has(field)) input.set(field, item.get(field));
                    }
                    yield new HostedTool(id, "mcp", input);
                }
                case "local_shell_call" -> new HostedTool(id, "local_shell", objectOrEmpty(item.get("action")));
                default -> null;
            };
        }

        private static JsonNode objectOrEmpty(JsonNode value) {
            return value != null && value.isObject()
                ? value.deepCopy() : JsonUtils.getMapper().createObjectNode();
        }
    }
}
