package com.claudecode.tools.web;

import com.claudecode.core.engine.PermissionUpdate;
import com.claudecode.core.engine.StreamingClient;
import com.claudecode.core.engine.ToolExecutionContext;
import com.claudecode.core.engine.ToolResult;
import com.claudecode.core.engine.WebSearchGate;
import com.claudecode.core.message.ServerToolResultBlock;
import com.claudecode.core.message.WebSearchToolResultBlock;
import com.claudecode.core.model.ModelNames;
import com.claudecode.core.process.SubprocessEnvironment;
import com.claudecode.permissions.PermissionDecision;
import com.claudecode.permissions.ToolPermissionContext;
import com.claudecode.tools.AnnotatedTool;
import com.claudecode.tools.BuiltInTool;
import com.claudecode.tools.ToolCallResult;
import com.claudecode.tools.ToolTexts;
import com.claudecode.tools.ValidationResult;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.IDN;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;

/**
 * WebSearchTool — protocol-native server-side web search aligned with Claude Code 2.1.311.
 *
 * <p>Dispatches a side-query carrying the canonical {@code web_search_20250305} server tool,
 * which the API adapters project onto Anthropic {@code web_search_20250305}, OpenAI Responses
 * {@code web_search}, or Google Gemini {@code google_search} grounding.
 */
@BuiltInTool(
    name = "WebSearch",
    shouldDefer = true,
    readOnly = true,
    concurrencySafe = true
)
public class WebSearchTool extends AnnotatedTool<JsonNode, String> {

    private static final String SIDE_QUERY_SYSTEM_PROMPT =
        "You run a web search for another Claude model, which is waiting on the result "
            + "and can search again. Search once, then reply with a brief summary of the results.";
    private static final String GEMINI_GROUNDING_REDIRECT_HOST = "vertexaisearch.cloud.google.com";

    private static final JsonNode SCHEMA = buildSchema();
    private static final Pattern MONTH_YEAR_LINE = Pattern.compile(
        "(?m)(The current month is )[^.]+(?=\\. You MUST use this year)");

    private static final Pattern STREAMED_QUERY = Pattern.compile(
        "\"query\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"");
    private static final DateTimeFormatter MONTH_YEAR_FORMAT =
        DateTimeFormatter.ofPattern("MMMM uuuu", Locale.US);

    private final StreamingClient llmClient;

    private static final class InvocationCapture {
        private SearchInvocation invocation;
    }

    private record SearchInvocation(String query, List<Object> results,
                                    double durationSeconds) {}

    public WebSearchTool() {
        this(null);
    }

    public WebSearchTool(StreamingClient llmClient) {
        this.llmClient = llmClient;
    }

    @Override
    public String description() {
        String template = ToolTexts.description("WebSearch");
        return renderDescription(template, Instant.now(), ZoneId.systemDefault(),
            SubprocessEnvironment.get("CLAUDE_CODE_OVERRIDE_DATE"));
    }

    @Override
    public String description(JsonNode input, ToolExecutionContext context) {
        String query = input == null ? "" : input.path("query").asText("");
        return StringUtils.isBlank(query) ? description() : "Claude wants to search the web for: " + query;
    }

    @Override
    public String searchHint() {
        return "search the web for current information";
    }

    @Override
    public String prompt(ToolExecutionContext context) {
        String monthYear = localMonthYear(Instant.now(), ZoneId.systemDefault(),
            SubprocessEnvironment.get("CLAUDE_CODE_OVERRIDE_DATE"));
        return ToolTexts.render(ToolTexts.prompt("WebSearch", "template"),
            Map.of("MONTH_YEAR", monthYear));
    }

    @Override
    public boolean isEnabled() {
        return isEnabled(null);
    }

    @Override
    public boolean isEnabled(String currentModel) {
        if (llmClient == null && StringUtils.isBlank(currentModel)) {
            return true;
        }
        String effectiveModel = resolveActiveModel(currentModel);
        String provider = llmClient != null ? llmClient.provider(effectiveModel) : null;
        return WebSearchGate.isSupported(effectiveModel, provider);
    }

    @Override
    public boolean isModelUnsupported(String currentModel) {
        return (llmClient != null || StringUtils.isNotBlank(currentModel)) && !isEnabled(currentModel);
    }

    @Override
    public ValidationResult validateInput(JsonNode input, ToolExecutionContext context) {
        String currentModel = context != null ? context.currentModel() : null;
        if ((llmClient != null || StringUtils.isNotBlank(currentModel)) && !isEnabled(currentModel)) {
            String effectiveModel = resolveActiveModel(currentModel);
            String suffix = StringUtils.isNotBlank(effectiveModel) ? " (" + effectiveModel + ")" : "";
            return ValidationResult.invalid(
                "WebSearch is not supported for the current model/endpoint" + suffix
                    + ". Continue without WebSearch or use an available MCP search tool.");
        }
        return ValidationResult.valid();
    }

    private String resolveActiveModel(String currentModel) {
        String candidate = StringUtils.isNotBlank(currentModel)
            ? currentModel
            : (llmClient != null ? llmClient.getModel() : null);
        if (StringUtils.isBlank(candidate)) {
            return candidate;
        }
        String parsed = ModelNames.parseUserSpecifiedModel(candidate.trim());
        String stripped = ModelNames.normalizeModelStringForApi(parsed);
        return ModelNames.parseUserSpecifiedModel(stripped);
    }

    static String renderDescription(String template, Instant now, ZoneId zone,
                                    String overrideDate) {
        String monthYear = localMonthYear(now, zone, overrideDate);
        return MONTH_YEAR_LINE.matcher(template)
            .replaceFirst(match -> match.group(1) + monthYear);
    }

    static String localMonthYear(Instant now, ZoneId zone, String overrideDate) {
        ZonedDateTime date = now.atZone(zone);
        if (StringUtils.isNotBlank(overrideDate)) {
            try {
                // ECMAScript parses a bare YYYY-MM-DD at UTC midnight before
                // formatting it in the local zone; preserve that edge behavior.
                date = LocalDate.parse(overrideDate).atStartOfDay(ZoneOffset.UTC)
                    .toInstant().atZone(zone);
            } catch (RuntimeException _) {
                try {
                    date = Instant.parse(overrideDate).atZone(zone);
                } catch (RuntimeException _) {
                    return "Invalid Date";
                }
            }
        }
        return MONTH_YEAR_FORMAT.format(date);
    }

    @Override
    public JsonNode inputSchema() {
        return SCHEMA;
    }

    @Override
    public String call(JsonNode input, ToolExecutionContext context) {
        return callWithResult(input, context).rawResult();
    }

    @Override
    public ToolCallResult<String> callWithResult(JsonNode input, ToolExecutionContext context) {
        InvocationCapture capture = new InvocationCapture();
        Instant started = Instant.now();
        if (context != null) {
            String initialQuery = input == null ? "" : input.path("query").asText("");
            context.reportProgress(ToolExecutionContext.ProgressUpdate.webSearch(
                "query_update", initialQuery, null, "Searching: " + initialQuery));
        }
        if (input == null) {
            return mapped("Error: Missing query",
                new SearchInvocation("", List.of("Error: Missing query"), 0.0));
        }
        String query = input.has("query") ? input.get("query").asText("") : "";
        if (StringUtils.isBlank(query)) {
            return mapped("Error: Missing query",
                new SearchInvocation(query, List.of("Error: Missing query"), 0.0));
        }

        if (query.length() < 2) {
            return mapped("Error: Query must be at least 2 characters",
                new SearchInvocation(query, List.of("Error: Query must be at least 2 characters"), 0.0));
        }

        List<String> denyDomains = extractDeniedDomains(input);
        List<String> allowedDomains = extractAllowedDomains(input);

        if (!allowedDomains.isEmpty() && !denyDomains.isEmpty()) {
            String error = "Error: Cannot specify both allowed_domains and blocked_domains in the same request";
            return mapped(error, new SearchInvocation(query, List.of(error), 0.0));
        }

        String invalidAllowed = findInvalidDomainEntry(allowedDomains);
        if (invalidAllowed != null) {
            String error = "Error: Invalid domain in allowed_domains: " + invalidAllowed;
            return mapped(error, new SearchInvocation(query, List.of(error), 0.0));
        }

        String invalidDenied = findInvalidDomainEntry(denyDomains);
        if (invalidDenied != null) {
            String error = "Error: Invalid domain in blocked_domains: " + invalidDenied;
            return mapped(error, new SearchInvocation(query, List.of(error), 0.0));
        }

        String output = searchWithNativeApi(query, denyDomains, allowedDomains, context, capture);
        if (capture.invocation == null) {
            capture.invocation = new SearchInvocation(query, List.of(output),
                Duration.between(started, Instant.now()).toNanos() / 1_000_000_000.0);
        }
        return mapped(output, capture.invocation);
    }

    @Override
    public PermissionDecision checkPermissions(JsonNode input, ToolPermissionContext permCtx) {
        PermissionUpdate suggestion = new PermissionUpdate.AddRules(
            List.of(new PermissionUpdate.RuleValue(name(), null)),
            PermissionUpdate.Behavior.ALLOW,
            PermissionUpdate.Destination.LOCAL_SETTINGS);
        return new PermissionDecision.Ask(
            null, null,
            "WebSearchTool requires permission.",
            null, null, List.of(suggestion));
    }

    private String searchWithNativeApi(String query, List<String> denyDomains, List<String> allowedDomains,
                                       ToolExecutionContext context, InvocationCapture capture) {
        if (llmClient == null) {
            return "Web search not configured. Query was: " + query + ". "
                + "Configure a model endpoint that supports native web search.";
        }
        String activeModel = resolveActiveModel(context != null ? context.currentModel() : null);
        if (!WebSearchGate.isSupported(activeModel, llmClient.provider(activeModel))) {
            return "Web search is not supported for model \"" + activeModel
                + "\" on this endpoint. Continue without WebSearch or use an available MCP search tool.";
        }
        return executeNativeWebSearch(activeModel, query, denyDomains, allowedDomains, context, capture);
    }

    private String executeNativeWebSearch(String activeModel, String query, List<String> denyDomains,
                                          List<String> allowedDomains, ToolExecutionContext context,
                                          InvocationCapture capture) {
        Instant started = Instant.now();
        List<String> normalizedAllowed = normalizeDomainList(allowedDomains);
        List<String> normalizedDenied = normalizeDomainList(denyDomains);
        StreamingClient.StreamRequest.ToolDef webSearchTool = StreamingClient.StreamRequest.ToolDef.serverTool(
            "web_search_20250305", "web_search", 8,
            normalizedAllowed.isEmpty() ? null : normalizedAllowed,
            normalizedDenied.isEmpty() ? null : normalizedDenied);

        StreamingClient.StreamRequest request = new StreamingClient.StreamRequest(
            activeModel,
            4096,
            SIDE_QUERY_SYSTEM_PROMPT,
            List.of(new StreamingClient.StreamRequest.RequestMessage(
                "user", "Perform a web search for the query: " + query)),
            true,
            List.of(webSearchTool),
            null, null, null, null, null, "web_search", null,
            false,
            context != null ? context.sessionId() : null,
            context != null ? context.agentId() : null,
            true,
            "web_search_tool",
            context != null ? context.abortController() : null,
            null, false, null, null);

        // Keyed by content_block index so the final text/result ordering
        // matches the order the provider streamed them in.
        Map<Integer, StringBuilder> textBlocks = new TreeMap<>();
        Map<Integer, WebSearchToolResultBlock> searchResults = new TreeMap<>();
        List<Integer> fallbackResultIndices = new ArrayList<>();
        Map<String, StringBuilder> serverToolInputs = new HashMap<>();
        Map<Integer, String> serverToolIdsByIndex = new HashMap<>();
        Map<String, String> toolUseQueries = new HashMap<>();

        String midStreamSystemError = null;
        boolean sawMessageStart = false;
        try {
            Iterator<StreamingClient.StreamingEvent> events = llmClient.createStream(request);
            while (events.hasNext()) {
                if (context != null && context.abortController() != null
                        && context.abortController().isAborted()) {
                    break;
                }
                StreamingClient.StreamingEvent event = events.next();
                if (event instanceof StreamingClient.StreamingEvent.MessageStartEvent) {
                    if (sawMessageStart) {
                        textBlocks.clear();
                        searchResults.clear();
                        fallbackResultIndices.clear();
                        serverToolInputs.clear();
                        serverToolIdsByIndex.clear();
                        toolUseQueries.clear();
                        midStreamSystemError = null;
                    }
                    sawMessageStart = true;
                } else if (event instanceof StreamingClient.StreamingEvent.ContentBlockStartEvent start) {
                    if (Strings.CS.equals("text", start.type())) {
                        textBlocks.put(start.index(), new StringBuilder());
                    } else if (Strings.CS.equals("server_tool_use", start.type())
                            && start.id() != null) {
                        serverToolInputs.put(start.id(), new StringBuilder());
                        serverToolIdsByIndex.put(start.index(), start.id());
                    } else if (Strings.CS.equals("web_search_tool_result", start.type())
                            && start.block() instanceof WebSearchToolResultBlock result) {
                        WebSearchToolResultBlock filtered = filterResultBlock(
                            result, normalizedAllowed, normalizedDenied);
                        Integer targetIndex = null;
                        boolean alreadyReported = false;
                        if (!fallbackResultIndices.isEmpty()) {
                            List<Integer> retainedFallbacks = new ArrayList<>();
                            for (int fallbackIdx : fallbackResultIndices) {
                                WebSearchToolResultBlock existing = searchResults.get(fallbackIdx);
                                boolean sameToolUse = existing != null
                                    && result.toolUseId() != null
                                    && Strings.CS.equals(result.toolUseId(), existing.toolUseId());
                                if (sameToolUse) {
                                    targetIndex = fallbackIdx;
                                    int existingCount = existing.content() == null ? 0 : existing.content().size();
                                    int filteredCount = filtered.content() == null ? 0 : filtered.content().size();
                                    boolean existingWasReported = existingCount > 0 || existing.errorCode() != null;
                                    alreadyReported = existingWasReported
                                        && existingCount == filteredCount
                                        && Strings.CS.equals(existing.errorCode(), filtered.errorCode());
                                    searchResults.remove(fallbackIdx);
                                } else if (existing == null || existing.errorCode() == null) {
                                    searchResults.remove(fallbackIdx);
                                } else {
                                    retainedFallbacks.add(fallbackIdx);
                                }
                            }
                            fallbackResultIndices.clear();
                            fallbackResultIndices.addAll(retainedFallbacks);
                        }
                        searchResults.put(targetIndex != null ? targetIndex : start.index(), filtered);
                        if (!alreadyReported) {
                            reportResultsReceived(context, filtered, toolUseQueries, query);
                        }
                    } else if (Strings.CS.equals("server_tool_result", start.type())
                            && start.block() instanceof ServerToolResultBlock serverResult) {
                        WebSearchToolResultBlock converted = convertHostedWebSearchResult(serverResult);
                        if (converted != null && (converted.toolUseId() == null
                                || !hasResultForToolUseId(searchResults, converted.toolUseId()))) {
                            WebSearchToolResultBlock filtered =
                                filterResultBlock(converted, normalizedAllowed, normalizedDenied);
                            searchResults.put(start.index(), filtered);
                            fallbackResultIndices.add(start.index());
                            boolean hasHits = filtered.content() != null && !filtered.content().isEmpty();
                            if (hasHits || filtered.errorCode() != null) {
                                reportResultsReceived(context, filtered, toolUseQueries, query);
                            }
                        }
                    }
                } else if (event instanceof StreamingClient.StreamingEvent.ContentBlockDeltaEvent delta) {
                    if (Strings.CS.equals("text_delta", delta.deltaType())) {
                        StringBuilder sb = textBlocks.get(delta.index());
                        if (sb != null) sb.append(delta.deltaText());
                    } else if (Strings.CS.equals("input_json_delta", delta.deltaType())) {
                        String serverId = serverToolIdsByIndex.get(delta.index());
                        if (serverId != null) {
                            StringBuilder json = serverToolInputs.get(serverId);
                            json.append(delta.deltaText() == null ? "" : delta.deltaText());
                            Matcher matcher = STREAMED_QUERY.matcher(json);
                            if (matcher.find()) {
                                String actualQuery = unescapeJsonString(matcher.group(1));
                                if (!StringUtils.isBlank(actualQuery)
                                        && !actualQuery.equals(toolUseQueries.get(serverId))) {
                                    toolUseQueries.put(serverId, actualQuery);
                                    if (context != null) {
                                        context.reportProgress(ToolExecutionContext.ProgressUpdate.webSearch(
                                            "query_update", actualQuery, null,
                                            "Searching: " + actualQuery));
                                    }
                                }
                            }
                        }
                    }
                } else if (event instanceof StreamingClient.StreamingEvent.FallbackBeganEvent) {
                    textBlocks.clear();
                    searchResults.clear();
                    fallbackResultIndices.clear();
                    serverToolInputs.clear();
                    serverToolIdsByIndex.clear();
                    toolUseQueries.clear();
                    midStreamSystemError = null;
                    sawMessageStart = false;
                } else if (event instanceof StreamingClient.StreamingEvent.ErrorEvent(var exception, _)) {
                    return handleNativeSearchFailure(activeModel, exception, exception.getMessage());
                } else if (event instanceof StreamingClient.StreamingEvent.SystemApiErrorEvent(var content, _, var error)) {
                    midStreamSystemError = StringUtils.defaultIfBlank(content, error);
                }
            }
        } catch (Exception e) {
            return handleNativeSearchFailure(activeModel, e, e.getMessage());
        }

        boolean hasAnyHits = searchResults.values().stream()
            .anyMatch(r -> r.content() != null && !r.content().isEmpty());
        boolean hasAnyText = textBlocks.values().stream()
            .anyMatch(sb -> sb != null && !StringUtils.isBlank(sb.toString()));
        if (midStreamSystemError != null && !hasAnyHits && !hasAnyText) {
            return handleNativeSearchFailure(activeModel, null, midStreamSystemError);
        }

        if (!fallbackResultIndices.isEmpty()) {
            List<Integer> emptyNonErrorFallbacks = new ArrayList<>();
            for (int fallbackIdx : fallbackResultIndices) {
                WebSearchToolResultBlock r = searchResults.get(fallbackIdx);
                if (r != null && r.errorCode() == null
                        && (r.content() == null || r.content().isEmpty())) {
                    emptyNonErrorFallbacks.add(fallbackIdx);
                }
            }
            int limit = hasAnyHits
                ? emptyNonErrorFallbacks.size()
                : Math.max(0, emptyNonErrorFallbacks.size() - 1);
            for (int i = 0; i < limit; i++) {
                searchResults.remove(emptyNonErrorFallbacks.get(i));
            }
        }

        List<Object> results = new ArrayList<>();
        TreeSet<Integer> indices = new TreeSet<>();
        indices.addAll(textBlocks.keySet());
        indices.addAll(searchResults.keySet());
        for (int index : indices) {
            WebSearchToolResultBlock result = searchResults.get(index);
            if (result != null) {
                if (result.errorCode() != null) {
                    results.add("Web search error: " + result.errorCode());
                } else {
                    ObjectNode item = mapper().createObjectNode();
                    item.put("tool_use_id", result.toolUseId());
                    ArrayNode content = item.putArray("content");
                    if (result.content() != null) {
                        for (WebSearchToolResultBlock.Hit hit : result.content()) {
                            ObjectNode link = content.addObject();
                            link.put("title", hit.title());
                            link.put("url", hit.url());
                        }
                    }
                    results.add(item);
                }
            }
            StringBuilder text = textBlocks.get(index);
            if (text != null && !StringUtils.isBlank(text.toString())) {
                results.add(text.toString().trim());
            }
        }
        capture.invocation = new SearchInvocation(query, List.copyOf(results),
            Duration.between(started, Instant.now()).toNanos() / 1_000_000_000.0);
        return formatAnthropicSearchResults(query, textBlocks, searchResults);
    }

    private String handleNativeSearchFailure(String activeModel, Throwable failure, String message) {
        if (failure != null && WebSearchGate.isUnsupportedWebSearchError(failure)) {
            WebSearchGate.markUnsupported(activeModel, llmClient.provider(activeModel));
            return "Web search is not supported by this endpoint (" + message
                + "). Do not retry WebSearch; continue with available tools or existing knowledge.";
        }
        return "Web search failed: " + message;
    }

    private static void reportResultsReceived(
            ToolExecutionContext context,
            WebSearchToolResultBlock result,
            Map<String, String> toolUseQueries,
            String fallbackQuery) {
        if (context == null) return;
        String actualQuery = toolUseQueries.getOrDefault(result.toolUseId(), fallbackQuery);
        int count = result.content() == null ? 0 : result.content().size();
        context.reportProgress(ToolExecutionContext.ProgressUpdate.webSearch(
            "search_results_received", actualQuery, (long) count,
            "Found " + count + " results for \"" + actualQuery + "\""));
    }

    private static boolean hasResultForToolUseId(
            Map<Integer, WebSearchToolResultBlock> results, String toolUseId) {
        for (WebSearchToolResultBlock existing : results.values()) {
            if (Strings.CS.equals(toolUseId, existing.toolUseId())) {
                return true;
            }
        }
        return false;
    }

    private static WebSearchToolResultBlock convertHostedWebSearchResult(ServerToolResultBlock block) {
        if (block == null) return null;
        boolean isWebSearch = Strings.CS.equals("web_search_call", block.providerType())
            || Strings.CS.equals("web_search_preview_call", block.providerType())
            || Strings.CS.equals("web_search", block.name())
            || Strings.CS.equals("web_search_preview", block.name());
        if (!isWebSearch) return null;
        JsonNode payload = block.content();
        boolean statusFailed = payload != null && payload.isObject()
            && Strings.CS.equals("failed", payload.path("status").asText());
        if (block.isError() || statusFailed) {
            String err = extractHostedErrorText(payload);
            return new WebSearchToolResultBlock(block.toolUseId(), null, err);
        }
        Map<String, WebSearchToolResultBlock.Hit> hits = new LinkedHashMap<>();
        if (payload != null && payload.isObject()) {
            collectHitNodes(payload.get("citations"), hits);
            collectHitNodes(payload.path("action").get("sources"), hits);
        }
        return new WebSearchToolResultBlock(block.toolUseId(), List.copyOf(hits.values()), null);
    }

    private static String extractHostedErrorText(JsonNode payload) {
        if (payload != null && payload.isObject() && payload.hasNonNull("error")) {
            JsonNode err = payload.get("error");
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
        }
        if (payload != null && payload.isObject()
                && Strings.CS.equals("failed", payload.path("status").asText())) {
            return "web_search_failed";
        }
        return "web_search_error";
    }

    private static void collectHitNodes(JsonNode array, Map<String, WebSearchToolResultBlock.Hit> hits) {
        if (array == null || !array.isArray()) return;
        for (JsonNode entry : array) {
            String url = entry.path("url").asText("");
            if (StringUtils.isBlank(url)) continue;
            String title = entry.path("title").asText("");
            if (StringUtils.isBlank(title)) title = url;
            hits.putIfAbsent(url, new WebSearchToolResultBlock.Hit(title, url));
        }
    }

    private static WebSearchToolResultBlock filterResultBlock(
            WebSearchToolResultBlock block, List<String> allowedDomains, List<String> denyDomains) {
        if (block == null || block.errorCode() != null || block.content() == null) {
            return block;
        }
        boolean hasAllowed = allowedDomains != null && !allowedDomains.isEmpty();
        boolean hasDenied = denyDomains != null && !denyDomains.isEmpty();
        if (!hasAllowed && !hasDenied) {
            return block;
        }
        List<WebSearchToolResultBlock.Hit> filtered = new ArrayList<>();
        for (WebSearchToolResultBlock.Hit hit : block.content()) {
            if (hit == null || StringUtils.isBlank(hit.url())) continue;
            String effectiveHost = resolveEffectiveHitHost(hit);
            if (StringUtils.isBlank(effectiveHost)) continue;
            if (hasAllowed && !matchesHostAgainstDomains(effectiveHost, allowedDomains)) continue;
            if (hasDenied && matchesHostAgainstDomains(effectiveHost, denyDomains)) continue;
            filtered.add(hit);
        }
        return new WebSearchToolResultBlock(block.toolUseId(), List.copyOf(filtered), null);
    }

    private static String resolveEffectiveHitHost(WebSearchToolResultBlock.Hit hit) {
        String host = extractDomain(hit.url());
        if (Strings.CI.equals(GEMINI_GROUNDING_REDIRECT_HOST, host)) {
            return extractBareHostname(hit.title());
        }
        return host;
    }

    private static boolean matchesHostAgainstDomains(String effectiveHost, List<String> domains) {
        if (StringUtils.isBlank(effectiveHost)) {
            return false;
        }
        for (String rawDomain : domains) {
            String domain = normalizeDomainCandidate(rawDomain);
            if (StringUtils.isBlank(domain)) continue;
            if (hostMatches(effectiveHost, domain)) {
                return true;
            }
        }
        return false;
    }

    private static String extractBareHostname(String value) {
        if (StringUtils.isBlank(value)) return "";
        String trimmed = value.trim().toLowerCase(Locale.ROOT);
        while (Strings.CS.endsWith(trimmed, ".")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        if (StringUtils.isBlank(trimmed) || !Strings.CS.contains(trimmed, ".")) {
            return "";
        }
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (Character.isWhitespace(c) || c < 0x20 || c == 0x7F
                    || c == '\u2024' || c == '\u3002' || c == '\uFE52' || c == '\uFF0E' || c == '\uFF61'
                    || c == '/' || c == '\\' || c == ':' || c == '?' || c == '#' || c == '@') {
                return "";
            }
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
        return looksLikeBareHostname(trimmed) ? trimmed : "";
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

    private static boolean looksLikeBareHostname(String value) {
        if (StringUtils.isBlank(value) || !Strings.CS.contains(value, ".")) {
            return false;
        }
        if (value.charAt(0) == '.' || value.charAt(value.length() - 1) == '.'
                || value.charAt(0) == '-' || value.charAt(value.length() - 1) == '-') {
            return false;
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            boolean valid = (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '.' || c == '-';
            if (!valid) {
                return false;
            }
        }
        return !Strings.CS.contains(value, "..");
    }

    private static boolean hostMatches(String candidate, String domain) {
        if (StringUtils.isBlank(candidate) || StringUtils.isBlank(domain)) return false;
        return Strings.CI.equals(candidate, domain) || Strings.CI.endsWith(candidate, "." + domain);
    }

    private static List<String> normalizeDomainList(List<String> rawDomains) {
        if (rawDomains == null || rawDomains.isEmpty()) {
            return List.of();
        }
        Set<String> normalized = new LinkedHashSet<>();
        for (String raw : rawDomains) {
            String clean = normalizeDomainCandidate(raw);
            if (StringUtils.isNotBlank(clean)) {
                normalized.add(clean);
            }
        }
        return List.copyOf(normalized);
    }

    private static String normalizeDomainCandidate(String value) {
        if (StringUtils.isBlank(value)) return "";
        String trimmed = value.trim().toLowerCase(Locale.ROOT);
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
        return looksLikeBareHostname(trimmed) ? trimmed : "";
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

    private static String unescapeJsonString(String value) {
        try {
            return mapper().readTree("\"" + value + "\"").asText();
        } catch (Exception _) {
            return value.replace("\\\"", "\"").replace("\\\\", "\\");
        }
    }

    private ToolCallResult<String> mapped(String text, SearchInvocation invocation) {
        ObjectNode data = mapper().createObjectNode();
        data.put("query", invocation.query());
        ArrayNode results = data.putArray("results");
        for (Object result : invocation.results()) {
            results.add(mapper().valueToTree(result));
        }
        data.put("durationSeconds", invocation.durationSeconds());
        return new ToolCallResult<>(text,
            ToolResult.success(text).withToolUseResult(data));
    }

    String formatAnthropicSearchResults(String query, Map<Integer, StringBuilder> textBlocks,
                                        Map<Integer, WebSearchToolResultBlock> searchResults) {
        StringBuilder sb = new StringBuilder();
        sb.append("Web search results for query: \"").append(query).append("\"\n\n");
        TreeSet<Integer> indices = new TreeSet<>();
        indices.addAll(textBlocks.keySet());
        indices.addAll(searchResults.keySet());

        for (int index : indices) {
            WebSearchToolResultBlock result = searchResults.get(index);
            if (result != null) {
                if (result.errorCode() != null) {
                    sb.append("Web search error: ").append(result.errorCode()).append("\n\n");
                } else if (result.content() != null && !result.content().isEmpty()) {
                    ArrayNode links = mapper().createArrayNode();
                    for (WebSearchToolResultBlock.Hit hit : result.content()) {
                        ObjectNode link = mapper().createObjectNode();
                        link.put("title", hit.title());
                        link.put("url", hit.url());
                        links.add(link);
                    }
                    sb.append("Links: ").append(links.toString()).append("\n\n");
                } else {
                    sb.append("No links found.\n\n");
                }
            }
            StringBuilder text = textBlocks.get(index);
            if (text != null && !StringUtils.isBlank(text.toString())) {
                sb.append(text.toString().trim()).append("\n\n");
            }
        }

        sb.append(SOURCES_REMINDER);
        return sb.toString().trim();
    }

    private static final String SOURCES_REMINDER =
        """


            REMINDER: You MUST include the sources above in your response to the \
            user using markdown hyperlinks.""";

    private static String findInvalidDomainEntry(List<String> rawDomains) {
        if (rawDomains == null || rawDomains.isEmpty()) {
            return null;
        }
        for (String raw : rawDomains) {
            if (StringUtils.isBlank(raw) || StringUtils.isBlank(normalizeDomainCandidate(raw))) {
                return raw == null ? "" : raw;
            }
        }
        return null;
    }

    private List<String> extractDeniedDomains(JsonNode input) {
        List<String> domains = new ArrayList<>();
        if (input.has("blocked_domains") && input.get("blocked_domains").isArray()) {
            for (JsonNode node : input.get("blocked_domains")) {
                domains.add(node.isTextual() ? node.asText() : "");
            }
        }
        return domains;
    }

    private List<String> extractAllowedDomains(JsonNode input) {
        List<String> domains = new ArrayList<>();
        if (input.has("allowed_domains") && input.get("allowed_domains").isArray()) {
            for (JsonNode node : input.get("allowed_domains")) {
                domains.add(node.isTextual() ? node.asText() : "");
            }
        }
        return domains;
    }

    private static String extractDomain(String url) {
        if (StringUtils.isBlank(url)) {
            return "";
        }
        String trimmed = url.trim();
        String host = null;
        try {
            URI uri = URI.create(trimmed);
            host = uri.getHost();
        } catch (Exception _) {
            // Fall through to lenient authority extraction for real-world URLs carrying unencoded
            // query/path characters such as '|', '[', ']', spaces, or Unicode.
        }
        if (StringUtils.isBlank(host)) {
            host = extractAuthorityHostLenient(trimmed);
        }
        if (StringUtils.isBlank(host)) {
            return "";
        }
        boolean ipv6Literal = Strings.CS.contains(host, ":");
        if (!ipv6Literal) {
            try {
                host = IDN.toASCII(host, IDN.ALLOW_UNASSIGNED | IDN.USE_STD3_ASCII_RULES);
            } catch (IllegalArgumentException _) {
                return "";
            }
            while (Strings.CS.endsWith(host, ".")) {
                host = host.substring(0, host.length() - 1);
            }
            if (StringUtils.isBlank(host)) {
                return "";
            }
        }
        String lower = host.toLowerCase(Locale.ROOT);
        if (!ipv6Literal && Strings.CS.startsWith(lower, "www.")) {
            lower = lower.substring(4);
        }
        for (int i = 0; i < lower.length(); i++) {
            char c = lower.charAt(i);
            boolean valid = ipv6Literal
                ? ((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || c == ':' || c == '.' || c == '[' || c == ']')
                : ((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '.' || c == '-');
            if (!valid) {
                return "";
            }
        }
        if (!ipv6Literal && (lower.isEmpty() || lower.charAt(0) == '.' || Strings.CS.contains(lower, ".."))) {
            return "";
        }
        return lower;
    }

    private static String extractAuthorityHostLenient(String trimmed) {
        String rest;
        if (Strings.CI.startsWith(trimmed, "http://")) {
            rest = trimmed.substring("http://".length());
        } else if (Strings.CI.startsWith(trimmed, "https://")) {
            rest = trimmed.substring("https://".length());
        } else {
            return "";
        }
        int end = rest.length();
        for (char sep : new char[] {'/', '?', '#', '\\'}) {
            int idx = rest.indexOf(sep);
            if (idx >= 0 && idx < end) {
                end = idx;
            }
        }
        String authority = rest.substring(0, end);
        int at = authority.lastIndexOf('@');
        if (at >= 0) {
            authority = authority.substring(at + 1);
        }
        if (Strings.CS.startsWith(authority, "[")) {
            int close = authority.indexOf(']');
            return close > 1 ? authority.substring(0, close + 1) : "";
        }
        int colon = authority.indexOf(':');
        if (colon >= 0) {
            authority = authority.substring(0, colon);
        }
        return authority;
    }

    @Override
    public Object toAutoClassifierInput(JsonNode input) {
        return input == null ? "" : input.path("query").asText("");
    }

    private static JsonNode buildSchema() {
        ObjectNode schema = mapper().createObjectNode();
        schema.put("type", "object");
        ObjectNode properties = schema.putObject("properties");

        properties.putObject("query")
            .put("type", "string")
            .put("minLength", 2)
            .put("description", "The search query to use");

        ObjectNode allowed = properties.putObject("allowed_domains");
        allowed.put("type", "array");
        allowed.putObject("items").put("type", "string");
        allowed.put("description", "Only include search results from these domains");

        ObjectNode blocked = properties.putObject("blocked_domains");
        blocked.put("type", "array");
        blocked.putObject("items").put("type", "string");
        blocked.put("description", "Never include search results from these domains");

        schema.putArray("required").add("query");
        schema.put("additionalProperties", false);
        return schema;
    }
}
