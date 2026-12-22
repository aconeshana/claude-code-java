package com.claudecode.core.engine;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.claudecode.core.message.FriendlyApiError;
import com.claudecode.core.model.ModelApiProtocol;
import com.claudecode.core.model.ModelNames;
import com.claudecode.core.process.SubprocessEnvironment;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class WebSearchGateTest {

    @BeforeEach
    @AfterEach
    void resetGate() {
        WebSearchGate.resetForTests();
    }

    @Test
    void supportsAnthropicResponsesAndGeminiIncludingSubscriptionReverseProxies() {
        Map<String, ModelApiProtocol> protocols = Map.of(
            "claude-sonnet-4-5", ModelApiProtocol.ANTHROPIC,
            "claude-sub-proxy", ModelApiProtocol.ANTHROPIC,
            "gpt-5-codex", ModelApiProtocol.OPENAI_RESPONSES,
            "codex-sub-proxy", ModelApiProtocol.OPENAI_RESPONSES,
            "gemini-2.5-pro", ModelApiProtocol.GEMINI,
            "gemini-sub-proxy", ModelApiProtocol.GEMINI
        );
        Map<String, String> baseUrls = Map.of(
            "claude-sonnet-4-5", "https://api.anthropic.com",
            "claude-sub-proxy", "https://my-claude-sub-proxy.example.com",
            "gpt-5-codex", "https://api.openai.com/v1",
            "codex-sub-proxy", "https://codex-proxy.example.com/v1",
            "gemini-2.5-pro", "https://generativelanguage.googleapis.com",
            "gemini-sub-proxy", "https://gemini-proxy.example.com"
        );
        WebSearchGate.configureProtocolResolver(protocols::get);
        WebSearchGate.configureBaseUrlResolver(baseUrls::get);

        assertTrue(WebSearchGate.isSupported("claude-sonnet-4-5", "firstParty"));
        assertTrue(WebSearchGate.isSupported("claude-sub-proxy", "firstParty"),
            "Claude subscription reverse proxy with custom baseUrl must stay enabled");
        assertTrue(WebSearchGate.isSupported("gpt-5-codex", "openai_responses"));
        assertTrue(WebSearchGate.isSupported("codex-sub-proxy", "openai_responses"),
            "OpenAI Responses subscription reverse proxy must stay enabled");
        assertTrue(WebSearchGate.isSupported("gemini-2.5-pro", "gemini"));
        assertTrue(WebSearchGate.isSupported("gemini-sub-proxy", "gemini"),
            "Gemini subscription reverse proxy must stay enabled");
    }

    @Test
    void disablesOpenAiChatBedrockUnsupportedVertexModelsAndKnownAnthropicShimHosts() {
        Map<String, ModelApiProtocol> protocols = Map.of(
            "gpt-4o-chat", ModelApiProtocol.OPENAI_CHAT,
            "deepseek-chat", ModelApiProtocol.ANTHROPIC,
            "kimi-k2", ModelApiProtocol.ANTHROPIC,
            "claude-opus-4-0", ModelApiProtocol.ANTHROPIC,
            "claude-3-5-sonnet-20241022", ModelApiProtocol.ANTHROPIC,
            "claude-sonnet-4-5", ModelApiProtocol.ANTHROPIC
        );
        Map<String, String> baseUrls = Map.of(
            "deepseek-chat", "https://api.deepseek.com/anthropic",
            "kimi-k2", "https://api.moonshot.cn/anthropic"
        );
        WebSearchGate.configureProtocolResolver(protocols::get);
        WebSearchGate.configureBaseUrlResolver(baseUrls::get);

        assertFalse(WebSearchGate.isSupported("gpt-4o-chat", "openai"),
            "OpenAI Chat Completions lacks protocol-native web search");
        assertFalse(WebSearchGate.isSupported("claude-sonnet-4-5", "bedrock"),
            "Bedrock is disabled matching 2.1.311");
        assertFalse(WebSearchGate.isSupported("claude-opus-4-0", "vertex"),
            "Vertex disables claude-opus-4-0 matching 2.1.311");
        assertFalse(WebSearchGate.isSupported("claude-3-5-sonnet-20241022", "vertex"),
            "Vertex disables Claude 3 models");
        assertTrue(WebSearchGate.isSupported("claude-sonnet-4-5", "vertex"),
            "Vertex supports Claude 4+ models");
        assertFalse(WebSearchGate.isSupported("deepseek-chat", "firstParty"),
            "Known non-Claude Anthropic shim host api.deepseek.com must be gated off");
        assertFalse(WebSearchGate.isSupported("kimi-k2", "firstParty"),
            "Known non-Claude Anthropic shim host api.moonshot.cn must be gated off");
    }

    @Test
    void runtimeMarkUnsupportedDisablesOnlyTheFailingEndpoint() {
        Map<String, ModelApiProtocol> protocols = Map.of(
            "proxy-a", ModelApiProtocol.ANTHROPIC,
            "proxy-b", ModelApiProtocol.ANTHROPIC
        );
        Map<String, String> baseUrls = Map.of(
            "proxy-a", "https://relay-a.example.com/v1",
            "proxy-b", "https://relay-b.example.com/v1"
        );
        WebSearchGate.configureProtocolResolver(protocols::get);
        WebSearchGate.configureBaseUrlResolver(baseUrls::get);

        assertTrue(WebSearchGate.isSupported("proxy-a", "firstParty"));
        assertTrue(WebSearchGate.isSupported("proxy-b", "firstParty"));

        WebSearchGate.markUnsupported("proxy-a", "firstParty");

        assertFalse(WebSearchGate.isSupported("proxy-a", "firstParty"),
            "Endpoint rejected at runtime must become unsupported on subsequent turns");
        assertTrue(WebSearchGate.isSupported("proxy-b", "firstParty"),
            "Other endpoints must remain enabled");
    }

    @Test
    void classifiesUnsupportedServerToolErrorMessages() {
        assertTrue(WebSearchGate.isUnsupportedWebSearchError(
            "400 invalid_request_error: tools.0.type: Input should be 'custom'; web_search_20250305 is not supported"));
        assertTrue(WebSearchGate.isUnsupportedWebSearchError(
            "OpenAI Responses API error: 400 - Unknown tool type 'web_search'"));
        assertTrue(WebSearchGate.isUnsupportedWebSearchError(
            "Gemini API error: 400 - google_search is not available for this deployment"));
        assertFalse(WebSearchGate.isUnsupportedWebSearchError("Read timed out"));
        assertFalse(WebSearchGate.isUnsupportedWebSearchError("429 rate_limit_exceeded"));
    }

    @Test
    void bareHostWithoutSchemeAndParameterErrorsAreHandledSafely() {
        WebSearchGate.configureProtocolResolver(_ -> ModelApiProtocol.ANTHROPIC);
        WebSearchGate.configureBaseUrlResolver(_ -> "api.deepseek.com/anthropic");

        assertFalse(WebSearchGate.isSupported("deepseek-bare", "firstParty"),
            "Bare Anthropic shim host without URL scheme must be gated off");

        assertFalse(WebSearchGate.isUnsupportedWebSearchError(
                "OpenAI Responses API error: 400 - Invalid value for 'tool_choice': forced web_search tool_choice is not supported for reasoning models"),
            "tool_choice refusal must not permanently disable WebSearch");
        assertFalse(WebSearchGate.isUnsupportedWebSearchError(
                "OpenAI Responses API error: 400 - Invalid parameter 'tools[0].filters.allowed_domains' for web_search"),
            "filters/allowed_domains parameter error must not permanently disable WebSearch");
        assertFalse(WebSearchGate.isUnsupportedWebSearchError(
                "400 invalid_request_error: blocked_domains is not supported for web_search"),
            "blocked_domains parameter error must not permanently disable WebSearch");
        assertTrue(WebSearchGate.isUnsupportedWebSearchError(
                "OpenAI Responses API error: 400 - Unknown tool type 'web_search'"),
            "Genuine unknown web_search tool error must still be classified as unsupported");
    }

    @Test
    void resolvesBuiltInModelAliasesAndHandlesEchoedMaxUses422() {
        for (String alias : List.of("sonnet", "opus", "haiku", "fable", "opusplan", "best")) {
            assertTrue(WebSearchGate.isSupported(alias, "vertex"),
                "Vertex must resolve built-in alias '" + alias + "' before model family gating");
        }

        Map<String, ModelApiProtocol> protocols = Map.of(
            "gpt-5.6-sol", ModelApiProtocol.OPENAI_CHAT,
            "gpt-5.6-luna", ModelApiProtocol.OPENAI_RESPONSES
        );
        WebSearchGate.configureProtocolResolver(protocols::get);
        assertFalse(WebSearchGate.isSupported("sol", "firstParty"),
            "sol alias must resolve to gpt-5.6-sol (OPENAI_CHAT -> unsupported)");
        assertTrue(WebSearchGate.isSupported("luna", "firstParty"),
            "luna alias must resolve to gpt-5.6-luna (OPENAI_RESPONSES -> supported)");

        WebSearchGate.configureProtocolResolver(_ -> ModelApiProtocol.ANTHROPIC);
        WebSearchGate.markUnsupported("sonnet", "firstParty");
        assertFalse(WebSearchGate.isSupported(ModelNames.parseUserSpecifiedModel("sonnet"), "firstParty"),
            "markUnsupported on alias must disable the resolved concrete model ID too");

        assertTrue(WebSearchGate.isUnsupportedWebSearchError(
                "API request failed: 422 [{\"loc\":[\"body\",\"tools\",0,\"input_schema\"],\"msg\":\"Field required\"},"
                    + "{\"loc\":[\"body\",\"tools\",0,\"max_uses\"],\"msg\":\"Extra inputs are not permitted\","
                    + "\"input\":{\"type\":\"web_search_20250305\",\"max_uses\":8}}]"),
            "FastAPI/Pydantic 422 rejecting web_search_20250305 while echoing max_uses must be classified as unsupported");
        assertTrue(WebSearchGate.isUnsupportedWebSearchError(
                "OpenAI Responses API error: 400 - Unknown tool type 'web_search' (request contained filters.allowed_domains)"),
            "Explicit unknown tool type rejection must still be classified as unsupported even when echoing filters");
    }

    @Test
    void vertexDisablesOpus40DatedIdsAndParameterExtraInputsDoNotPoisonGate() {
        assertFalse(WebSearchGate.isSupported("claude-opus-4@20250514", "vertex"),
            "Vertex Opus 4.0 ID claude-opus-4@20250514 must be disabled");
        assertFalse(WebSearchGate.isSupported("claude-opus-4-20250514", "vertex"),
            "Dated Opus 4.0 ID claude-opus-4-20250514 on Vertex must be disabled");
        assertTrue(WebSearchGate.isSupported("claude-opus-4-1@20250805", "vertex"),
            "Vertex Opus 4.1 must remain enabled");
        assertTrue(WebSearchGate.isSupported("claude-opus-4-5", "vertex"),
            "Vertex Opus 4.5 must remain enabled");

        assertFalse(WebSearchGate.isUnsupportedWebSearchError(
                "API request failed: 422 [{\"loc\":[\"body\",\"tools\",0,\"filters\"],\"msg\":\"Extra inputs are not permitted\"}]"),
            "Parameter-level filters 422 must not permanently disable WebSearch");
        assertFalse(WebSearchGate.isUnsupportedWebSearchError(
                "400 invalid_request_error: tools.0.blocked_domains: Extra inputs are not permitted"),
            "Parameter-level blocked_domains 400 must not permanently disable WebSearch");
        assertTrue(WebSearchGate.isUnsupportedWebSearchError(
                "API request failed: 422 [{\"loc\":[\"body\",\"tools\",0,\"max_uses\"],\"msg\":\"Extra inputs are not permitted\"}]"),
            "Non-parameter max_uses schema rejection must still classify endpoint as unsupported");
    }

    @Test
    void oneArgGateHonorsEnvBedrockVertexAndThrowableChecksWrappedCauseMessage() {
        try {
            SubprocessEnvironment.updateRuntime(Map.of("CLAUDE_CODE_USE_BEDROCK", "1"));
            assertFalse(WebSearchGate.isSupported("claude-sonnet-4-5"),
                "1-arg isSupported(model) must not shadow CLAUDE_CODE_USE_BEDROCK env var with firstParty");

            SubprocessEnvironment.updateRuntime(Map.of("CLAUDE_CODE_USE_BEDROCK", "", "CLAUDE_CODE_USE_VERTEX", "1"));
            assertFalse(WebSearchGate.isSupported("claude-opus-4@20250514"),
                "1-arg isSupported(model) must honor CLAUDE_CODE_USE_VERTEX env var");
        } finally {
            SubprocessEnvironment.updateRuntime(Map.of("CLAUDE_CODE_USE_BEDROCK", "", "CLAUDE_CODE_USE_VERTEX", ""));
        }

        RuntimeException inner400 = new WrappedStatusException(
            "OpenAI Responses API error: 400 - Unknown tool type 'web_search'", 400);
        RuntimeException wrapped = new RuntimeException("Side query failed", inner400);
        assertTrue(WebSearchGate.isUnsupportedWebSearchError(wrapped),
            "Wrapped 400 FriendlyApiError must inspect the unwrapped cause message");
    }

    @Test
    void classifiesSpacedPydanticToolsZeroResponsesFieldRequiredAndStrippedToolsErrors() {
        assertTrue(WebSearchGate.isUnsupportedWebSearchError(
                "422 Unprocessable Entity: {\"detail\": [{\"loc\": [\"body\", \"tools\", 0, \"input_schema\"], \"msg\": \"Field required\"}]}"),
            "Pretty-printed Pydantic 422 with spaced '\"tools\", 0' must be classified as unsupported");
        assertTrue(WebSearchGate.isUnsupportedWebSearchError(
                "OpenAI Responses API error: 400 - tools[0].name: Field required"),
            "Function-only Responses shim rejecting tools[0] with Field required must be classified as unsupported");
        assertTrue(WebSearchGate.isUnsupportedWebSearchError(
                "400 invalid_request_error: Invalid 'tool_choice': tool 'web_search' was not found in 'tools'."),
            "Shim dropping web_search from tools[] and failing on tool_choice must be classified as unsupported");
        assertTrue(WebSearchGate.isUnsupportedWebSearchError(
                "400 invalid_request_error: 'tool_choice' is only allowed when 'tools' are specified."),
            "Shim dropping web_search leaving empty tools[] must be classified as unsupported");
        assertFalse(WebSearchGate.isUnsupportedWebSearchError(
                "OpenAI Responses API error: 400 - Invalid value for 'tool_choice': forced web_search tool_choice is not supported for reasoning models"),
            "Reasoning model refusal of forced tool_choice must still NOT permanently disable WebSearch");
    }

    @Test
    void handlesUnsupportedToolChoicePhrasesAndRejectsNon400Throwables() {
        assertFalse(WebSearchGate.isUnsupportedWebSearchError(
                "OpenAI Responses API error: 400 - Unsupported tool choice: 'web_search' is only allowed with non-reasoning models"),
            "'Unsupported tool choice' with space must NOT poison WebSearchGate");
        assertFalse(WebSearchGate.isUnsupportedWebSearchError(
                "OpenAI Responses API error: 400 - Unsupported tool_choice value 'web_search' for this model"),
            "'Unsupported tool_choice' must NOT poison WebSearchGate via 'unsupported tool' prefix");
        assertFalse(WebSearchGate.isUnsupportedWebSearchError(
                new RuntimeException("HTTP 403 Forbidden: web_search is not permitted")),
            "403 Forbidden without 400/422 must NOT permanently disable WebSearch");
        assertFalse(WebSearchGate.isUnsupportedWebSearchError(
                new RuntimeException("HTTP 529: web_search is not available")),
            "529 Overloaded without 400/422 must NOT permanently disable WebSearch");
        assertFalse(WebSearchGate.isUnsupportedWebSearchError(
                new RuntimeException("Stream failed: invalid web_search payload")),
            "Statusless RuntimeException must NOT permanently disable WebSearch");
        assertTrue(WebSearchGate.isUnsupportedWebSearchError(
                new RuntimeException("400 invalid_request_error: web_search_20250305 is not supported")),
            "400 RuntimeException rejecting web_search_20250305 must still be classified as unsupported");
    }

    @Test
    void avoidsFalsePositiveGatePoisoningCrossProviderCollisionsAndSol1mBypass() {
        // Issue #1: tool_choice, query, parameter, and non-HTTP-status false positives.
        assertFalse(WebSearchGate.isUnsupportedWebSearchError(
                "OpenAI Responses API error: 400 - Unsupported tool type 'web_search' in tool_choice"),
            "tool_choice refusal phrasing must not poison WebSearchGate");
        assertFalse(WebSearchGate.isUnsupportedWebSearchError(
                "400 - Unsupported tool name 'web_search' for tool_choice"),
            "tool_choice tool-name refusal must not poison WebSearchGate");
        assertFalse(WebSearchGate.isUnsupportedWebSearchError(
                "400 invalid_request_error: Invalid query for web_search"),
            "Invalid query error must not permanently disable WebSearch");
        assertFalse(WebSearchGate.isUnsupportedWebSearchError(
                "400 - Invalid 'tools[0].max_uses': must be <= 5"),
            "max_uses value range error must not permanently disable WebSearch");
        assertFalse(WebSearchGate.isUnsupportedWebSearchError(
                "400 invalid_request_error: user_location is not supported for web_search"),
            "user_location parameter error must not permanently disable WebSearch");
        assertFalse(WebSearchGate.isUnsupportedWebSearchError(
                "400 invalid_request_error: cache_control is not supported on web_search tool"),
            "cache_control parameter error must not permanently disable WebSearch");
        assertFalse(WebSearchGate.isUnsupportedWebSearchError(
                new RuntimeException("HTTP 502: web_search returned invalid JSON (400 bytes)")),
            "502 payload containing '400 bytes' must not trigger client-rejection status");
        assertTrue(WebSearchGate.isUnsupportedWebSearchError(
                "400 invalid_request_error: Invalid tool type 'web_search_20250305'"),
            "Explicit invalid tool type rejection must still classify as unsupported");

        // Issue #2: endpointKey provider isolation + trailing-slash normalization.
        WebSearchGate.markUnsupported("claude-sonnet-4-5", "vertex");
        assertFalse(WebSearchGate.isSupported("claude-sonnet-4-5", "vertex"),
            "Marked vertex model must be disabled");
        assertTrue(WebSearchGate.isSupported("claude-sonnet-4-5", "firstParty"),
            "Blank-baseUrl vertex markUnsupported must NOT poison firstParty");

        AtomicReference<String> urlRef = new AtomicReference<>("https://slash-proxy.example.com/v1/");
        WebSearchGate.configureBaseUrlResolver(_ -> urlRef.get());
        WebSearchGate.markUnsupported("proxy-m", "firstParty");
        urlRef.set("https://slash-proxy.example.com/v1");
        assertFalse(WebSearchGate.isSupported("proxy-m", "firstParty"),
            "Trailing slash difference in baseUrl must share the same endpointKey");

        // Issue #3: sol[1m] and luna[1m] must canonicalize to gpt-5.6-sol / gpt-5.6-luna.
        WebSearchGate.resetForTests();
        Map<String, ModelApiProtocol> protocols = Map.of(
            "gpt-5.6-sol", ModelApiProtocol.OPENAI_CHAT,
            "gpt-5.6-luna", ModelApiProtocol.OPENAI_RESPONSES
        );
        WebSearchGate.configureProtocolResolver(protocols::get);
        assertFalse(WebSearchGate.isSupported("sol[1m]", "firstParty"),
            "sol[1m] must resolve to gpt-5.6-sol (OPENAI_CHAT -> unsupported)");
        assertTrue(WebSearchGate.isSupported("luna[1m]", "firstParty"),
            "luna[1m] must resolve to gpt-5.6-luna (OPENAI_RESPONSES -> supported)");
        WebSearchGate.markUnsupported("luna", "firstParty");
        assertFalse(WebSearchGate.isSupported("luna[1m]", "firstParty"),
            "markUnsupported('luna') must also disable 'luna[1m]'");

        // Round 8 #2 & #4: guard 'not found'/unknown/unexpected false positives and align stripped-tool phrases.
        assertFalse(WebSearchGate.isUnsupportedWebSearchError(
                "400 invalid_request_error: Search query for web_search not found"),
            "Query 'not found' must not poison WebSearchGate");
        assertFalse(WebSearchGate.isUnsupportedWebSearchError(
                "400 invalid_request_error: Invalid parameter 'tools[0].filters.allowed_domains': foo.com not found for web_search"),
            "Filter 'not found' must not poison WebSearchGate");
        assertFalse(WebSearchGate.isUnsupportedWebSearchError(
                "400 invalid_request_error: Unexpected error during web_search"),
            "Generic 'Unexpected error' must not poison WebSearchGate");
        assertFalse(WebSearchGate.isUnsupportedWebSearchError(
                "400 invalid_request_error: unknown error in web_search"),
            "Generic 'unknown error' must not poison WebSearchGate");
        assertTrue(WebSearchGate.isUnsupportedWebSearchError(
                "400 invalid_request_error: Invalid 'tool_choice': tool 'web_search' is not defined in tools"),
            "Stripped tool 'not defined' with tool_choice must classify as unsupported");
        assertTrue(WebSearchGate.isUnsupportedWebSearchError(
                "400 invalid_request_error: 'tool_choice' cannot be used without tools"),
            "Stripped tool 'without tools' with tool_choice must classify as unsupported");
        assertTrue(WebSearchGate.isUnsupportedWebSearchError(
                "400 invalid_request_error: 'tool_choice' cannot be used when no tools are specified"),
            "Stripped tool 'no tools' with tool_choice must classify as unsupported");
        assertTrue(WebSearchGate.isUnsupportedWebSearchError(
                "Gemini API error: 400 - Invalid JSON payload received. Unknown name \"google_search\" at 'tools[0]': Cannot find field."),
            "Canonical Gemini Protobuf unknown-field 400 for google_search must classify as unsupported");

        // Round 10 #2: avoid false positives on invalid tool input/call/arguments, unexpected input, unknown value.
        assertFalse(WebSearchGate.isUnsupportedWebSearchError(
                "400 invalid_request_error: Invalid tool input for web_search"),
            "Invalid tool input must not poison WebSearchGate");
        assertFalse(WebSearchGate.isUnsupportedWebSearchError(
                "400 invalid_request_error: Invalid tool call for web_search"),
            "Invalid tool call must not poison WebSearchGate");
        assertFalse(WebSearchGate.isUnsupportedWebSearchError(
                "400 invalid_request_error: Your request has invalid tool arguments for web_search"),
            "Invalid tool arguments must not poison WebSearchGate");
        assertFalse(WebSearchGate.isUnsupportedWebSearchError(
                "400 invalid_request_error: web_search: unexpected input format"),
            "Unexpected input format must not poison WebSearchGate");
        assertFalse(WebSearchGate.isUnsupportedWebSearchError(
                "400 invalid_request_error: web_search received unknown value for locale"),
            "Unknown value for locale must not poison WebSearchGate");

        // Round 10 #3: echoed prompt '(query: ...)' must not suppress stripped-tool or max_uses 422 detection.
        assertTrue(WebSearchGate.isUnsupportedWebSearchError(
                "400 invalid_request_error: 'tool_choice' is only allowed when 'tools' are specified (query: test)"),
            "Echoed '(query: test)' must not suppress stripped-tool error");
        assertTrue(WebSearchGate.isUnsupportedWebSearchError(
                "400 invalid_request_error: Invalid 'tool_choice': tool 'web_search' was not found in 'tools'. (query: test)"),
            "Echoed '(query: test)' must not suppress tool not found in tools");
        assertTrue(WebSearchGate.isUnsupportedWebSearchError(
                "422 Unprocessable Entity: [{\"loc\":[\"body\",\"messages\",0,\"content\"],\"input\":\"Perform a web search for the query: test\"},"
                    + "{\"loc\":[\"body\",\"tools\",0,\"max_uses\"],\"msg\":\"Extra inputs are not permitted\"}]"),
            "Echoed prompt text containing 'query:' must not suppress max_uses extra-inputs 422");

        // Round 10 #4 & #5: trailing-dot shim host + dot-separated Vertex claude-opus-4.0.
        WebSearchGate.resetForTests();
        WebSearchGate.configureProtocolResolver(_ -> ModelApiProtocol.ANTHROPIC);
        WebSearchGate.configureBaseUrlResolver(_ -> "https://api.deepseek.com./anthropic");
        assertFalse(WebSearchGate.isSupported("deepseek-dot", "firstParty"),
            "Trailing-dot FQDN on known Anthropic shim host api.deepseek.com. must be gated off");
        WebSearchGate.resetForTests();
        assertFalse(WebSearchGate.isSupported("claude-opus-4.0", "vertex"),
            "Dot-separated Vertex claude-opus-4.0 must be disabled");
        assertFalse(WebSearchGate.isSupported("claude-opus-4.0@20250514", "vertex"),
            "Dot-separated Vertex claude-opus-4.0@20250514 must be disabled");

        // Round 11 #1, #2, #3, #4: unknown/unrecognized tool in tool_choice, echoed keywords, empty tools, Unicode full-stop shim host.
        assertTrue(WebSearchGate.isUnsupportedWebSearchError(
                "400 - Invalid value for 'tool_choice': unknown tool 'web_search'"),
            "unknown tool 'web_search' in tool_choice must classify as unsupported");
        assertTrue(WebSearchGate.isUnsupportedWebSearchError(
                "400 - Invalid value for 'tool_choice': unrecognized tool 'web_search'"),
            "unrecognized tool 'web_search' in tool_choice must classify as unsupported");
        assertTrue(WebSearchGate.isUnsupportedWebSearchError(
                "400 invalid_request_error: 'tool_choice' is only allowed when 'tools' are specified (query: thinking in java)"),
            "Echoed 'thinking' in query must not suppress unambiguous stripped-tools error");
        assertTrue(WebSearchGate.isUnsupportedWebSearchError(
                "400 invalid_request_error: Invalid 'tool_choice': tool 'web_search' was not found in 'tools'. (query: reasoning models)"),
            "Echoed 'reasoning' in query must not suppress unambiguous not-found-in-tools error");
        assertTrue(WebSearchGate.isUnsupportedWebSearchError(
                "400 invalid_request_error: tool_choice is not allowed with empty tools"),
            "'empty tools' with tool_choice must classify as unsupported");
        WebSearchGate.resetForTests();
        WebSearchGate.configureProtocolResolver(_ -> ModelApiProtocol.ANTHROPIC);
        WebSearchGate.configureBaseUrlResolver(_ -> "https://api.deepseek.com\u3002/anthropic");
        assertFalse(WebSearchGate.isSupported("deepseek-udot", "firstParty"),
            "Unicode full-stop host on known Anthropic shim api.deepseek.com\\u3002 must be gated off");

        // Round 12 #1, #3, #4: unknown/unrecognized tool_choice, parameter not found/defined, echoed query prompt.
        assertFalse(WebSearchGate.isUnsupportedWebSearchError(
                "OpenAI Responses API error: 400 - Invalid value for 'tool_choice': unknown tool_choice 'web_search'"),
            "unknown tool_choice must NOT poison WebSearchGate");
        assertFalse(WebSearchGate.isUnsupportedWebSearchError(
                "400 - Invalid 'tool_choice': unrecognized tool choice 'web_search'"),
            "unrecognized tool choice must NOT poison WebSearchGate");
        assertFalse(WebSearchGate.isUnsupportedWebSearchError(
                "400 invalid_request_error: Invalid 'tool_choice': tool 'web_search' failed because allowed_domains entry 'foo.com' was not found"),
            "allowed_domains not found with tool_choice must NOT poison WebSearchGate");
        assertFalse(WebSearchGate.isUnsupportedWebSearchError(
                "400 invalid_request_error: Invalid 'tool_choice': tool 'web_search' references filters.allowed_domains which is not defined"),
            "filters.allowed_domains not defined with tool_choice must NOT poison WebSearchGate");
        assertTrue(WebSearchGate.isUnsupportedWebSearchError(
                "422 Unprocessable Entity: [{\"loc\":[\"body\",\"messages\",0,\"content\"],\"input\":\"Perform a web search for the query: unsupported media type\"},"
                    + "{\"loc\":[\"body\",\"tools\",0,\"type\"],\"msg\":\"Unsupported value 'web_search_20250305'\"}]"),
            "Echoed 'Perform a web search for the query: unsupported...' must NOT suppress unsupported tool type 422");

        // Round 13 #1, #2, #4: NFKC fullwidth delimiter injection, full echoed-prompt stripping (with escaped quotes),
        // and 'field required: query' parameter rejection.
        WebSearchGate.resetForTests();
        WebSearchGate.configureProtocolResolver(_ -> ModelApiProtocol.ANTHROPIC);
        WebSearchGate.configureBaseUrlResolver(_ -> "https://evil.com\uff0f.api.deepseek.com/anthropic");
        assertTrue(WebSearchGate.isSupported("non-shim-fullwidth", "firstParty"),
            "NFKC fullwidth slash before .api.deepseek.com must NOT falsely match shim host");

        assertTrue(WebSearchGate.isUnsupportedWebSearchError(
                "422 Unprocessable Entity: [{\"loc\":[\"body\",\"messages\",0,\"content\"],\"input\":\"Perform a web search for the query: reasoning models\"},"
                    + "{\"loc\":[\"body\",\"tools\",0,\"max_uses\"],\"msg\":\"Extra inputs are not permitted\"}]"),
            "Echoed 'reasoning models' in prompt must not suppress max_uses 422");
        assertTrue(WebSearchGate.isUnsupportedWebSearchError(
                "422 Unprocessable Entity: [{\"loc\":[\"body\",\"messages\",0,\"content\"],\"input\":\"Perform a web search for the query: css filters\"},"
                    + "{\"loc\":[\"body\",\"tools\",0,\"max_uses\"],\"msg\":\"Extra inputs are not permitted\"}]"),
            "Echoed 'css filters' in prompt must not suppress max_uses 422");
        assertTrue(WebSearchGate.isUnsupportedWebSearchError(
                "422 Unprocessable Entity: [{\"loc\":[\"body\",\"messages\",0,\"content\"],\"input\":\"Perform a web search for the query: \\\"thinking\\\" mode\"},"
                    + "{\"loc\":[\"body\",\"tools\",0,\"type\"],\"msg\":\"Unsupported value 'web_search_20250305'\"}]"),
            "Escaped quotes around 'thinking' in echoed prompt must not leak past ECHOED_QUERY_PROMPT");
        assertTrue(WebSearchGate.isUnsupportedWebSearchError(
                "422 Unprocessable Entity: [{\"loc\":[\"body\",\"tools\",0,\"type\"],\"msg\":\"type 'web_search' is not supported\"},"
                    + "{\"loc\":[\"body\",\"messages\",0,\"content\"],\"input\":\"Perform a web search for the query: reasoning models\"}]"),
            "Echoed 'reasoning models' must not suppress 'type web_search is not supported'");
        assertTrue(WebSearchGate.isUnsupportedWebSearchError(
                "400 invalid_request_error: Invalid 'tool_choice': tool 'web_search' was not found (query: css filters)"),
            "Echoed '(query: css filters)' must not suppress tool_choice not found");
        assertFalse(WebSearchGate.isUnsupportedWebSearchError(
                "400 invalid_request_error: web_search: field required: query"),
            "'field required: query' is a query-validation error and must not permanently disable WebSearch");

        // Round 14 #5 & #6: nested parentheses in (query: ...), incidental 'this query (invalid request)', and INVALID_TOOL_TYPE precedence.
        assertTrue(WebSearchGate.isUnsupportedWebSearchError(
                "400 invalid_request_error: Invalid 'tool_choice': tool 'web_search' was not found (query: css (v3) filters)"),
            "Nested parentheses in '(query: css (v3) filters)' must not leak 'filters' past stripEchoedQueryPrompt");
        assertTrue(WebSearchGate.isUnsupportedWebSearchError(
                "400 invalid_request_error: web_search_20250305 is not supported for this query (invalid request)"),
            "Incidental 'this query (invalid request)' prose must not suppress web_search_20250305 rejection");
        assertTrue(WebSearchGate.isUnsupportedWebSearchError(
                "400 invalid_request_error: Invalid tool type 'web_search_20250305' for query: invalid"),
            "Explicit 'Invalid tool type' rejection must take precedence over query parameter check");

        // Round 15 #2 & #4: single-quoted prompt repr, quoted/escaped parens & unmatched '(' in (query: ...),
        // unknown/unrecognized tool in/for tool_choice, and reasoning-model qualifier 'for gpt-5'.
        assertTrue(WebSearchGate.isUnsupportedWebSearchError(
                "422 Unprocessable Entity: {'input': 'Perform a web search for the query: java 25', 'loc': ['body', 'tools', 0, 'type'], 'msg': 'web_search_20250305 is not supported'}"),
            "Single-quoted Python dict repr must stop stripping at closing single quote");
        assertTrue(WebSearchGate.isUnsupportedWebSearchError(
                "400 invalid_request_error: Invalid 'tool_choice': tool 'web_search' was not found (query: \"a) filters\")"),
            "Quoted ')' inside (query: \"a) filters\") must not leak 'filters'");
        assertTrue(WebSearchGate.isUnsupportedWebSearchError(
                "400 invalid_request_error: Invalid 'tool_choice': tool 'web_search' was not found (query: foo \\) filters)"),
            "Escaped '\\)' inside (query: ...) must not leak 'filters'");
        assertTrue(WebSearchGate.isUnsupportedWebSearchError(
                "400 invalid_request_error: (query: unmatched (paren) and tools[0].type web_search_20250305 is not supported"),
            "Unmatched '(' in (query: ...) must not discard the rest of the error message");
        assertFalse(WebSearchGate.isUnsupportedWebSearchError(
                "OpenAI Responses API error: 400 - Unknown tool type 'web_search' in tool_choice"),
            "Unknown tool type in tool_choice belongs to ProtocolFallbackPolicy, not WebSearchGate");
        assertFalse(WebSearchGate.isUnsupportedWebSearchError(
                "400 - Unrecognized tool name 'web_search' for tool_choice"),
            "Unrecognized tool name for tool_choice belongs to ProtocolFallbackPolicy, not WebSearchGate");
        assertFalse(WebSearchGate.isUnsupportedWebSearchError(
                "400 invalid_request_error: Invalid value for 'tool_choice': type 'web_search' is not supported for gpt-5"),
            "Reasoning-model qualifier 'for gpt-5' on tool_choice refusal must not poison WebSearchGate");

        // Round 16 #1, #2, #3, #5: escaped-JSON closing \", contractions in (query: ...), request-level params, and quoted 'tools' is empty.
        assertTrue(WebSearchGate.isUnsupportedWebSearchError(
                "422 Unprocessable Entity: \"{\\\"detail\\\":[{\\\"loc\\\":[\\\"body\\\",\\\"messages\\\",0,\\\"content\\\"],"
                    + "\\\"input\\\":\\\"Perform a web search for the query: java 25\\\"},"
                    + "{\\\"loc\\\":[\\\"body\\\",\\\"tools\\\",0,\\\"type\\\"],\\\"msg\\\":\\\"Unsupported value 'web_search_20250305'\\\"}]}\""),
            "Escaped-JSON echoed prompt must stop at closing \\\" instead of erasing tools[0].type error");
        assertTrue(WebSearchGate.isUnsupportedWebSearchError(
                "400 invalid_request_error: Invalid 'tool_choice': tool 'web_search' was not found (query: don't use filters)"),
            "Apostrophe contraction inside (query: don't use filters) must not leak 'filters'");
        assertFalse(WebSearchGate.isUnsupportedWebSearchError(
                "400 invalid_request_error: Unsupported parameter: 'temperature' is not supported with web_search"),
            "Request-level 'temperature' parameter rejection must not permanently disable WebSearch");
        assertFalse(WebSearchGate.isUnsupportedWebSearchError(
                "400 invalid_request_error: Unsupported parameter: 'stream' is not supported with web_search"),
            "Request-level 'stream' parameter rejection must not permanently disable WebSearch");
        assertTrue(WebSearchGate.isUnsupportedWebSearchError(
                "400 invalid_request_error: stream error: web_search_20250305 is not supported"),
            "Wrapper phrase 'stream error' must still classify genuine web_search_20250305 rejection");
        assertTrue(WebSearchGate.isUnsupportedWebSearchError(
                "400 - Invalid value for 'tool_choice': tool 'web_search' is not allowed when 'tools' is empty"),
            "Quoted 'tools' is empty with tool_choice must classify as unsupported");

        // Round 17 #1, #2, #3: backslash-terminated prompts, shared empty-tools phrasings, and max_uses unsupported parameter.
        assertTrue(WebSearchGate.isUnsupportedWebSearchError(
                "422 Unprocessable Entity: \"Perform a web search for the query: c:\\\\\" - web_search_20250305 is not supported"),
            "Backslash-terminated double-quoted prompt (c:\\\\\") must not swallow trailing error text");
        assertTrue(WebSearchGate.isUnsupportedWebSearchError(
                "422 {\"detail\": \"Prompt 'Perform a web search for the query: c:\\\\' rejected because web_search_20250305 is not supported\"}"),
            "Backslash-terminated single-quoted prompt (c:\\\\') must not swallow trailing error text");
        assertTrue(WebSearchGate.isUnsupportedWebSearchError(
                "422 \"Prompt \\\"Perform a web search for the query: c:\\\\\\\\\\\" rejected: web_search_20250305 is not supported\""),
            "1-level escaped JSON backslash-terminated prompt (c:\\\\\\\\\\\") must not swallow trailing error text");
        assertTrue(WebSearchGate.isUnsupportedWebSearchError(
                "400 - 'tool_choice' is only allowed when 'tools' is not empty"),
            "'tools' is not empty must classify as stripped-tools unsupported error");
        assertTrue(WebSearchGate.isUnsupportedWebSearchError(
                "400 - 'tool_choice' cannot be used when 'tools' are not provided"),
            "'tools' are not provided must classify as stripped-tools unsupported error");
        assertTrue(WebSearchGate.isUnsupportedWebSearchError(
                "400 - 'tool_choice' cannot be used when 'tools' is not specified"),
            "'tools' is not specified must classify as stripped-tools unsupported error");
        assertTrue(WebSearchGate.isUnsupportedWebSearchError(
                "400 - 'tool_choice' cannot be used without specifying 'tools'"),
            "without specifying 'tools' must classify as stripped-tools unsupported error");
        assertTrue(WebSearchGate.isUnsupportedWebSearchError(
                "400 invalid_request_error: Unsupported parameter: 'max_uses' is not supported for web_search"),
            "Unsupported parameter 'max_uses' (hardcoded on every side-query) must classify as unsupported");

        // Round 18 #1, #2, #3: non-exclusive 'when tools are provided/specified/non-empty', tool_choice+max_uses unsupported,
        // and clause-scoped max_uses unsupported field (must not match unrelated metadata/foo field errors).
        assertFalse(WebSearchGate.isUnsupportedWebSearchError(
                "OpenAI Responses API error: 400 - Invalid value for 'tool_choice': forced tool_choice is not supported when tools are provided for reasoning models"),
            "Non-exclusive 'when tools are provided' must NOT be treated as empty tools");
        assertFalse(WebSearchGate.isUnsupportedWebSearchError(
                "400 invalid_request_error: 'tool_choice' cannot be set to 'web_search' when tools are specified on this model"),
            "Non-exclusive 'when tools are specified' must NOT be treated as empty tools");
        assertFalse(WebSearchGate.isUnsupportedWebSearchError(
                "400 - 'tool_choice' is invalid when 'tools' is non-empty for this model"),
            "Non-exclusive 'when tools is non-empty' must NOT be treated as empty tools");
        assertTrue(WebSearchGate.isUnsupportedWebSearchError(
                "400 - 'tool_choice' cannot be used unless 'tools' are provided"),
            "Standalone 'unless tools are provided' must still classify as empty tools");
        assertTrue(WebSearchGate.isUnsupportedWebSearchError(
                "400 invalid_request_error: Invalid 'tool_choice': tool 'web_search' is not supported because 'max_uses' is not supported"),
            "Unsupported 'max_uses' alongside tool_choice must classify as unsupported web_search");
        assertTrue(WebSearchGate.isUnsupportedWebSearchError(
                "400 invalid_request_error: tool_choice 'web_search' cannot be used because 'max_uses' is not permitted"),
            "'max_uses' not permitted alongside tool_choice must classify as unsupported web_search");
        assertFalse(WebSearchGate.isUnsupportedWebSearchError(
                "422 Unprocessable Entity: [{\"loc\":[\"body\",\"tools\",0,\"max_uses\"],\"msg\":\"Input should be less than or equal to 5\"},"
                    + "{\"loc\":[\"body\",\"metadata\"],\"msg\":\"Extra inputs are not permitted\"}]"),
            "Unrelated metadata 'Extra inputs are not permitted' must NOT turn max_uses range error into unsupported field");
        assertFalse(WebSearchGate.isUnsupportedWebSearchError(
                "400 invalid_request_error: Invalid 'max_uses': must be <= 5. Unknown field 'foo' was ignored."),
            "Unrelated sentence 'Unknown field foo' must NOT turn max_uses range error into unsupported field");
        assertFalse(WebSearchGate.isUnsupportedWebSearchError(
                "400 invalid_request_error: Invalid 'max_uses': must be <= 5, unknown field 'foo' was ignored"),
            "Unrelated clause 'unknown field foo' must NOT turn max_uses range error into unsupported field");
        assertFalse(WebSearchGate.isUnsupportedWebSearchError(
                "400 invalid_request_error: Unsupported parameter: 'temperature' (tools[0].max_uses=8)"),
            "Unsupported 'temperature' mentioning max_uses=8 must NOT classify as unsupported max_uses");

        // Round 19 #1, #2, #3, #4 + combined input_schema/tool_choice guard.
        assertTrue(WebSearchGate.isUnsupportedWebSearchError(
                "400 - Invalid value for 'tool_choice': unsupported tool 'web_search'"),
            "Prefix 'for tool_choice: unsupported tool web_search' must classify as unsupported (no dead zone)");
        assertTrue(WebSearchGate.isUnsupportedWebSearchError(
                "400 - Invalid value for 'tool_choice': unsupported tool type 'web_search'"),
            "Prefix 'for tool_choice: unsupported tool type web_search' must classify as unsupported");
        assertFalse(WebSearchGate.isUnsupportedWebSearchError(
                "400 invalid_request_error: 'max_uses' is not supported with 'allowed_domains'"),
            "Coexistence error between max_uses and allowed_domains must NOT permanently disable WebSearch");
        assertFalse(WebSearchGate.isUnsupportedWebSearchError(
                "400 invalid_request_error: 'max_uses' is not supported when 'blocked_domains' is provided"),
            "Coexistence error between max_uses and blocked_domains must NOT permanently disable WebSearch");
        assertFalse(WebSearchGate.isUnsupportedWebSearchError(
                "400 invalid_request_error: 'max_uses' is not allowed to exceed 5"),
            "max_uses upper-bound error must NOT permanently disable WebSearch");
        assertFalse(WebSearchGate.isUnsupportedWebSearchError(
                "400 invalid_request_error: 'max_uses': unsupported value 8"),
            "max_uses unsupported value error must NOT permanently disable WebSearch");
        assertFalse(WebSearchGate.isUnsupportedWebSearchError(
                "400 invalid_request_error: Invalid 'tool_choice': tool 'web_search' is not supported; 'max_uses' is not allowed with 'allowed_domains'"),
            "tool_choice + max_uses/allowed_domains coexistence error must NOT permanently disable WebSearch");
        assertTrue(WebSearchGate.isUnsupportedWebSearchError(
                "400 invalid_request_error: Invalid 'tool_choice': tool 'web_search' is not in \"tools\""),
            "Double-quoted not in \"tools\" must classify as stripped-tool unsupported error");
        assertTrue(WebSearchGate.isUnsupportedWebSearchError(
                "400 invalid_request_error: Invalid 'tool_choice': tool 'web_search' is not in 'request.tools'"),
            "Quoted not in 'request.tools' must classify as stripped-tool unsupported error");
        assertTrue(WebSearchGate.isUnsupportedWebSearchError(
                "400 invalid_request_error: Invalid 'tool_choice': tool 'web_search' is not present in 'tools'"),
            "not present in 'tools' must classify as stripped-tool unsupported error");
        assertTrue(WebSearchGate.isUnsupportedWebSearchError(
                "400 invalid_request_error: Invalid 'tool_choice': tool 'web_search' was not found (query: \\\"a) filters\\\")"),
            "1-level escaped JSON quotes inside (query: \\\"a) filters\\\") must NOT leak 'filters'");
        assertTrue(WebSearchGate.isUnsupportedWebSearchError(
                "422 Unprocessable Entity: [{\"loc\":[\"body\",\"tools\",0,\"input_schema\"],\"msg\":\"Field required\"},"
                    + "{\"loc\":[\"body\",\"tool_choice\"],\"msg\":\"Invalid tool_choice\"}]"),
            "Function-only input_schema required alongside tool_choice must still classify as unsupported");

        // Round 20 #1, #2, #4, #5: parameter/call/input nouns in UNSUPPORTED_TOOL_KIND, function-only tools[0] Field required + tool_choice,
        // Throwable status check after prompt stripping, and backslash-preceded quotes inside (query: ...).
        assertFalse(WebSearchGate.isUnsupportedWebSearchError(
                "400 invalid_request_error: Unsupported tool parameter 'allowed_domains' for web_search"),
            "Unsupported tool parameter 'allowed_domains' must NOT permanently disable WebSearch");
        assertFalse(WebSearchGate.isUnsupportedWebSearchError(
                "400 invalid_request_error: Unknown tool argument 'query' for web_search"),
            "Unknown tool argument 'query' must NOT permanently disable WebSearch");
        assertFalse(WebSearchGate.isUnsupportedWebSearchError(
                "400 invalid_request_error: Unsupported tool call for web_search"),
            "Unsupported tool call must NOT permanently disable WebSearch");
        assertFalse(WebSearchGate.isUnsupportedWebSearchError(
                "400 invalid_request_error: Unknown tool input for web_search"),
            "Unknown tool input must NOT permanently disable WebSearch");
        assertFalse(WebSearchGate.isUnsupportedWebSearchError(
                "400 invalid_request_error: Invalid 'tool_choice': unsupported tool parameter 'allowed_domains' for web_search"),
            "tool_choice + unsupported tool parameter 'allowed_domains' must NOT permanently disable WebSearch");
        assertTrue(WebSearchGate.isUnsupportedWebSearchError(
                "422 Unprocessable Entity: [{\"loc\":[\"body\",\"tools\",0,\"name\"],\"msg\":\"Field required\"},"
                    + "{\"loc\":[\"body\",\"tool_choice\"],\"msg\":\"Invalid tool_choice\"}]"),
            "Responses function-only tools[0].name Field required alongside tool_choice must classify as unsupported");
        assertTrue(WebSearchGate.isUnsupportedWebSearchError(new RuntimeException(
                "422 Unprocessable Entity: [{\"loc\":[\"body\",\"messages\",0,\"content\"],\"input\":\"Perform a web search for the query: http 404 error\"},"
                    + "{\"loc\":[\"body\",\"tools\",0,\"type\"],\"msg\":\"web_search_20250305 is not supported\"}]")),
            "Echoed 'http 404' inside user query must NOT mask 422 status on statusless Throwable");
        assertTrue(WebSearchGate.isUnsupportedWebSearchError(new RuntimeException(
                "400 invalid_request_error: web_search_20250305 is not supported (query: error 500)")),
            "Echoed '(query: error 500)' must NOT mask 400 status on statusless Throwable");
        assertTrue(WebSearchGate.isUnsupportedWebSearchError(
                "400 invalid_request_error: Invalid 'tool_choice': tool 'web_search' was not found (query: c:\\\\\"a) filters\")"),
            "Even-backslash literal prefix before quote inside (query: c:\\\\\"a) filters\") must NOT leak 'filters'");
        assertTrue(WebSearchGate.isUnsupportedWebSearchError(
                "400 invalid_request_error: Invalid 'tool_choice': tool 'web_search' was not found (query: c:\\\\\\\"a) filters\\\")"),
            "1-level escaped JSON backslash-preceded quote inside (query: c:\\\\\\\"a) filters\\\") must NOT leak 'filters'");

        // Round 21 #1: hasParamOrQueryError must also guard isUnsupportedToolKindOutsideToolChoice under tool_choice.
        assertFalse(WebSearchGate.isUnsupportedWebSearchError(
                "400 invalid_request_error: Invalid 'tool_choice': unsupported tool 'web_search' because 'allowed_domains' is not supported"),
            "tool_choice + unsupported tool 'web_search' with allowed_domains parameter error must NOT blacklist WebSearch");
        assertFalse(WebSearchGate.isUnsupportedWebSearchError(
                "400 invalid_request_error: Invalid 'tool_choice': unsupported tool 'web_search' (max_uses must be <= 5)"),
            "tool_choice + unsupported tool 'web_search' with max_uses range error must NOT blacklist WebSearch");

        // Round 22 #1, #2, #3, #4: reasoning-model qualifier on unsupported/unknown tool in tool_choice,
        // 'for parameter tool_choice' / 'when using tool_choice', REQUEST_LEVEL_PARAM_ERROR under tool_choice,
        // and unescaped intra-word apostrophe inside single-quoted echoed prompt.
        assertFalse(WebSearchGate.isUnsupportedWebSearchError(
                "OpenAI Responses API error: 400 - Invalid value for 'tool_choice': unsupported tool 'web_search' for gpt-5"),
            "Reasoning-model qualifier 'for gpt-5' on unsupported tool must relax to auto, not blacklist WebSearch");
        assertFalse(WebSearchGate.isUnsupportedWebSearchError(
                "OpenAI Responses API error: 400 - Invalid value for 'tool_choice': unsupported tool type 'web_search' for reasoning models"),
            "Reasoning-model qualifier 'for reasoning models' must relax to auto, not blacklist WebSearch");
        assertFalse(WebSearchGate.isUnsupportedWebSearchError(
                "OpenAI Responses API error: 400 - Invalid value for 'tool_choice': unsupported tool 'web_search' for o3-mini"),
            "Reasoning-model qualifier 'for o3-mini' must relax to auto, not blacklist WebSearch");
        assertFalse(WebSearchGate.isUnsupportedWebSearchError(
                "400 invalid_request_error: Invalid value for 'tool_choice': unknown tool 'web_search' for gpt-5"),
            "Reasoning-model qualifier 'for gpt-5' on unknown tool must relax to auto, not blacklist WebSearch");
        assertFalse(WebSearchGate.isUnsupportedWebSearchError(
                "400 invalid_request_error: Unsupported tool 'web_search' for parameter 'tool_choice'"),
            "Unsupported tool for parameter 'tool_choice' belongs to ProtocolFallbackPolicy");
        assertFalse(WebSearchGate.isUnsupportedWebSearchError(
                "400 invalid_request_error: Unsupported tool type 'web_search' for parameter 'tool_choice'"),
            "Unsupported tool type for parameter 'tool_choice' belongs to ProtocolFallbackPolicy");
        assertFalse(WebSearchGate.isUnsupportedWebSearchError(
                "OpenAI Responses API error: 400 - Unsupported tool 'web_search' when using tool_choice"),
            "Unsupported tool when using tool_choice belongs to ProtocolFallbackPolicy");
        assertFalse(WebSearchGate.isUnsupportedWebSearchError(
                "400 invalid_request_error: Invalid 'tool_choice': unsupported tool 'web_search' (unsupported parameter: 'temperature')"),
            "Request-level temperature error with tool_choice + unsupported tool must NOT blacklist WebSearch");
        assertFalse(WebSearchGate.isUnsupportedWebSearchError(
                "400 invalid_request_error: Unsupported parameter: 'temperature' with tool_choice 'web_search' (not found)"),
            "Request-level temperature error with tool_choice + not found must NOT blacklist WebSearch");
        assertFalse(WebSearchGate.isUnsupportedWebSearchError(
                "400 invalid_request_error: Unsupported parameter: 'stream' is not supported with tool_choice 'web_search' (unknown tool)"),
            "Request-level stream error with tool_choice + unknown tool must NOT blacklist WebSearch");
        assertTrue(WebSearchGate.isUnsupportedWebSearchError(
                "422 Unprocessable Entity: \"Prompt 'Perform a web search for the query: it's about filters' rejected: web_search_20250305 is not supported\""),
            "Intra-word apostrophe inside single-quoted echoed prompt must NOT leak 'filters'");

        // Round 23 #1, #2, #3: explicit request-level param rejection in isWebSearchParameterOrQueryError,
        // escaped single-quote intra-word apostrophe in stripPerformQueryPrompts, and single-quoted intra-word apostrophe in (query: ...).
        assertTrue(WebSearchGate.isWebSearchParameterOrQueryError(
                "400 invalid_request_error: Invalid 'tool_choice': unsupported tool 'web_search' for gpt-5 (unsupported parameter: 'temperature')"),
            "Explicit unsupported parameter 'temperature' must classify as parameter error");
        assertFalse(WebSearchGate.isWebSearchParameterOrQueryError(
                "400 invalid_request_error: Forced tool_choice is not supported when reasoning_effort is set"),
            "Condition 'when reasoning_effort is set' must NOT misclassify as parameter rejection");
        assertTrue(WebSearchGate.isUnsupportedWebSearchError(
                "422 Unprocessable Entity: \"Prompt \\'Perform a web search for the query: it\\'s about filters\\' rejected: web_search_20250305 is not supported\""),
            "Escaped single-quoted prompt with intra-word it\\'s must NOT leak 'filters'");
        assertTrue(WebSearchGate.isUnsupportedWebSearchError(
                "400 invalid_request_error: Invalid 'tool_choice': tool 'web_search' was not found (query: 'it's a) filters')"),
            "Single-quoted (query: 'it's a) filters') must NOT leak 'filters'");
        assertTrue(WebSearchGate.isUnsupportedWebSearchError(
                "400 invalid_request_error: Invalid 'tool_choice': tool 'web_search' was not found (query: \\'it\\'s a) filters\\')"),
            "Escaped single-quoted (query: \\'it\\'s a) filters\\') must NOT leak 'filters'");

        // Round 24 #1, #2, #3: symmetric stream/param rejection forms, 0-backslash inner quote inside escaped prompt/query,
        // and word-boundary non-negated reasoning qualifier (excluding reasoning_effort and non-reasoning).
        assertTrue(WebSearchGate.isWebSearchParameterOrQueryError(
                "400 invalid_request_error: With tool_choice 'StructuredOutput', 'stream' parameter is not supported"),
            "'stream' parameter is not supported must classify as parameter error");
        assertTrue(WebSearchGate.isWebSearchParameterOrQueryError(
                "400 invalid_request_error: With tool_choice 'web_search', 'stream' cannot be used"),
            "'stream' cannot be used must classify as parameter error");
        assertTrue(WebSearchGate.isWebSearchParameterOrQueryError(
                "400 invalid_request_error: With tool_choice 'web_search', stream cannot be used"),
            "stream cannot be used must classify as parameter error");
        assertTrue(WebSearchGate.isWebSearchParameterOrQueryError(
                "400 invalid_request_error: Invalid 'tool_choice': unsupported tool 'web_search' for gpt-5 (unsupported 'temperature' parameter)"),
            "unsupported 'temperature' parameter must classify as parameter error");
        assertTrue(WebSearchGate.isWebSearchParameterOrQueryError(
                "400 invalid_request_error: Invalid 'tool_choice': unsupported tool 'web_search' (invalid reasoning_effort='bogus')"),
            "invalid reasoning_effort must classify as parameter error");
        assertTrue(WebSearchGate.isUnsupportedWebSearchError(
                "422 Unprocessable Entity: \"Prompt \\'Perform a web search for the query: say 'hi' filters\\' rejected: web_search_20250305 is not supported\""),
            "Raw single quotes inside \\'...\\' escaped prompt must NOT close early and leak 'filters'");
        assertTrue(WebSearchGate.isUnsupportedWebSearchError(
                "400 invalid_request_error: Invalid 'tool_choice': tool 'web_search' was not found (query: \\'say 'hi) filters'\\')"),
            "Raw single quotes inside \\'...\\' escaped (query: ...) must NOT close early and leak 'filters'");
        assertTrue(WebSearchGate.isUnsupportedWebSearchError(
                "400 invalid_request_error: Invalid value for 'tool_choice': type 'web_search' is not supported for non-reasoning models"),
            "'non-reasoning models' must NOT trigger reasoning-model qualifier suppression");

        // Round 25 #1 & #2: unquoted stream rejection alignment and even/odd backslash normalization in stripPerformQueryPrompts.
        assertFalse(WebSearchGate.isUnsupportedWebSearchError(
                "400 invalid_request_error: Invalid 'tool_choice': unsupported tool 'web_search' (stream cannot be used)"),
            "Unquoted 'stream cannot be used' with tool_choice must NOT blacklist WebSearch");
        assertFalse(WebSearchGate.isUnsupportedWebSearchError(
                "400 invalid_request_error: stream is unsupported for web_search"),
            "Unquoted 'stream is unsupported' must NOT blacklist WebSearch");
        assertFalse(WebSearchGate.isUnsupportedWebSearchError(
                "400 invalid_request_error: stream is not permitted for web_search"),
            "Unquoted 'stream is not permitted' must NOT blacklist WebSearch");
        assertFalse(WebSearchGate.isUnsupportedWebSearchError(
                "400 invalid_request_error: stream: not supported for web_search"),
            "Colon-delimited 'stream: not supported' must NOT blacklist WebSearch");
        assertTrue(WebSearchGate.isWebSearchParameterOrQueryError(
                "400 invalid_request_error: With tool_choice 'StructuredOutput', stream parameter is invalid"),
            "Unquoted 'stream parameter is invalid' must classify as parameter error");
        assertTrue(WebSearchGate.isUnsupportedWebSearchError(
                "422 Unprocessable Entity: c:\\\\\"Perform a web search for the query: java 25\" - web_search_20250305 is not supported"),
            "Even-backslash prefix c:\\\\\"Perform...\" must normalize openerBackslashes to 0");
        assertTrue(WebSearchGate.isUnsupportedWebSearchError(
                "422 Unprocessable Entity: c:\\\\'Perform a web search for the query: java 25' - web_search_20250305 is not supported"),
            "Even-backslash prefix c:\\\\'Perform...' must normalize openerBackslashes to 0");
        assertTrue(WebSearchGate.isUnsupportedWebSearchError(
                "422 Unprocessable Entity: c:\\\\\\\"Perform a web search for the query: java 25\\\" - web_search_20250305 is not supported"),
            "1-level escaped JSON c:\\\\\\\"Perform...\\\" must fall back from depth 3 to depth 1");

        // Round 26 #1 & #2: transposed 'parameter/field/option stream is invalid' and arbitrary halving backslash depth (7 -> 3 -> 1).
        assertTrue(WebSearchGate.isWebSearchParameterOrQueryError(
                "400 invalid_request_error: With tool_choice 'StructuredOutput', parameter stream is invalid"),
            "Transposed 'parameter stream is invalid' must classify as parameter error");
        assertTrue(WebSearchGate.isWebSearchParameterOrQueryError(
                "400 invalid_request_error: With tool_choice 'StructuredOutput', field stream is invalid"),
            "Transposed 'field stream is invalid' must classify as parameter error");
        assertTrue(WebSearchGate.isWebSearchParameterOrQueryError(
                "400 invalid_request_error: With tool_choice 'StructuredOutput', option stream is invalid"),
            "Transposed 'option stream is invalid' must classify as parameter error");
        assertFalse(WebSearchGate.isUnsupportedWebSearchError(
                "400 invalid_request_error: Invalid 'tool_choice': unsupported tool 'web_search' (field stream is invalid)"),
            "Transposed 'field stream is invalid' with tool_choice must NOT blacklist WebSearch");
        assertTrue(WebSearchGate.isUnsupportedWebSearchError(
                "422 Unprocessable Entity: c:\\\\\\\\\\\\\\\"Perform a web search for the query: java 25\\\\\\\" - web_search_20250305 is not supported"),
            "2-level escaped JSON backslash-prefixed prompt (7 backslashes -> depth 3 closer) must NOT swallow trailing error");
        assertTrue(WebSearchGate.isUnsupportedWebSearchError(
                "400 invalid_request_error: Invalid 'tool_choice': tool 'web_search' was not found (query: c:\\\\\\\\\\\\\\\"a) filters\\\\\\\")"),
            "2-level escaped JSON backslash-prefixed (query: ...) (7 -> 3) must NOT leak 'filters'");

        // Round 27 #1, #2, #3: colon-delimited field/parameter: stream is invalid, 'invalid value for parameter',
        // '<param> must be ...', parenthesized '(Perform a web search...)', and non-greedy depth fallback on inner \\\"hi\\\".
        assertTrue(WebSearchGate.isWebSearchParameterOrQueryError(
                "400 invalid_request_error: With tool_choice 'StructuredOutput', field: stream is invalid"),
            "Colon-delimited 'field: stream is invalid' must classify as parameter error");
        assertTrue(WebSearchGate.isWebSearchParameterOrQueryError(
                "400 invalid_request_error: Invalid 'tool_choice': unsupported tool 'web_search' for gpt-5 (parameter: stream is invalid)"),
            "Colon-delimited 'parameter: stream is invalid' must classify as parameter error");
        assertTrue(WebSearchGate.isWebSearchParameterOrQueryError(
                "400 invalid_request_error: Invalid 'tool_choice': unsupported tool 'web_search' for gpt-5 (invalid value for parameter 'temperature')"),
            "Two-token 'invalid value for parameter temperature' must classify as parameter error");
        assertTrue(WebSearchGate.isWebSearchParameterOrQueryError(
                "400 invalid_request_error: Invalid 'tool_choice' request: invalid value for parameter 'stream'"),
            "Two-token 'invalid value for parameter stream' must classify as parameter error");
        assertTrue(WebSearchGate.isWebSearchParameterOrQueryError(
                "400 invalid_request_error: Invalid 'tool_choice': unsupported tool 'web_search' for gpt-5 (max_tokens must be <= 4096)"),
            "Constraint 'max_tokens must be <= 4096' must classify as parameter error");
        assertTrue(WebSearchGate.isWebSearchParameterOrQueryError(
                "400 invalid_request_error: Invalid 'tool_choice' request: temperature must be 1 with thinking"),
            "Constraint 'temperature must be 1 with thinking' must classify as parameter error");
        assertTrue(WebSearchGate.isUnsupportedWebSearchError(
                "422 Unprocessable Entity: Invalid prompt (Perform a web search for the query: java 25) - web_search_20250305 is not supported"),
            "Parenthesized unquoted '(Perform a web search...)' must stop at matching ')' instead of swallowing trailing error");
        assertTrue(WebSearchGate.isUnsupportedWebSearchError(
                "422 Unprocessable Entity: \"Prompt c:\\\\\\\"Perform a web search for the query: say \\\\\\\"hi\\\\\\\" allowed_domains\\\" rejected: web_search_20250305 is not supported\""),
            "1-level escaped JSON c:\\\\\\\"Perform... say \\\\\\\"hi\\\\\\\" allowed_domains\\\" must fall back to depth 1 and not leak allowed_domains");

        // Round 28 #1, #2, #3, #4: findBalancedParenEnd closing boundary, line-parity depth resolution on foo\\\",
        // MAX_USES_SOFT_REJECTION value/for-values lookahead, and invalid parameter value / must not exceed.
        assertTrue(WebSearchGate.isUnsupportedWebSearchError(
                "400 invalid_request_error: Invalid 'tool_choice': tool 'web_search' was not found (query: c:\\\\\\\"say \\\\\\\"hi) filters\\\")"),
            "findBalancedParenEnd must apply isClosingQuoteBoundary and fall back to depth 1 on inner \\\\\\\"hi)");
        assertTrue(WebSearchGate.isUnsupportedWebSearchError(
                "422 Unprocessable Entity: \"Prompt c:\\\\\\\"Perform a web search for the query: foo\\\\\\\", allowed_domains\\\" rejected: web_search_20250305 is not supported\""),
            "Line-parity depth resolution must detect unmatched depth-1 closer after foo\\\\\\\", allowed_domains\\\"");
        assertTrue(WebSearchGate.isUnsupportedWebSearchError(
                "422 Unprocessable Entity: \"Prompt c:\\\\\\\"Perform a web search for the query: say \\\\\\\" hi \\\\\\\" allowed_domains\\\" rejected: web_search_20250305 is not supported\""),
            "Line-parity depth resolution must handle spaced inner \\\\\\\" hi \\\\\\\" before depth-1 closer");
        assertFalse(WebSearchGate.isUnsupportedWebSearchError(
                "400 invalid_request_error: 'max_uses' is not allowed: value 8 exceeds 5"),
            "'max_uses' is not allowed: value 8 exceeds 5 must NOT permanently disable WebSearch");
        assertFalse(WebSearchGate.isUnsupportedWebSearchError(
                "400 invalid_request_error: 'max_uses' is not supported: value must be <= 5"),
            "'max_uses' is not supported: value must be <= 5 must NOT permanently disable WebSearch");
        assertFalse(WebSearchGate.isUnsupportedWebSearchError(
                "400 invalid_request_error: 'max_uses' is not supported for values above 5"),
            "'max_uses' is not supported for values above 5 must NOT permanently disable WebSearch");
        assertTrue(WebSearchGate.isWebSearchParameterOrQueryError(
                "400 invalid_request_error: Invalid 'tool_choice': unsupported tool 'web_search' for gpt-5 (invalid parameter value for 'temperature')"),
            "'invalid parameter value for temperature' must classify as parameter error");
        assertTrue(WebSearchGate.isWebSearchParameterOrQueryError(
                "400 invalid_request_error: Forced tool_choice is not supported (invalid parameter value for 'stream')"),
            "'invalid parameter value for stream' must classify as parameter error");
        assertTrue(WebSearchGate.isWebSearchParameterOrQueryError(
                "400 invalid_request_error: Invalid 'tool_choice': unsupported tool 'web_search' for gpt-5 (max_tokens must not exceed 4096)"),
            "'max_tokens must not exceed 4096' must classify as parameter error");
        assertTrue(WebSearchGate.isUnsupportedWebSearchError(
                "422 Unprocessable Entity: \"{\\\"input\\\":\\\"Prompt: Perform a web search for the query: java 25\\\",\\\"msg\\\":\\\"web_search_20250305 is not supported\\\"}\""),
            "Prefixed 1-level escaped JSON prompt ('Prompt: Perform ...') must stop at closing \\\" instead of swallowing msg");

        // Round 29 #1, #2, #3, #4: prefix-parity depth resolution inside JSON envelopes, innermost enclosing quote order,
        // colon-delimited parameter value forms, and numeric value after ':' in MAX_USES_SOFT_REJECTION.
        assertTrue(WebSearchGate.isUnsupportedWebSearchError(
                "422 Unprocessable Entity: \"{\\\"input\\\":\\\"Prompt c:\\\\\\\"Perform a web search for the query: say \\\\\\\" hi \\\\\\\" allowed_domains\\\",\\\"msg\\\":\\\"web_search_20250305 is not supported\\\"}\""),
            "1-level escaped JSON envelope with c:\\\\\\\"Perform... say \\\\\\\" hi \\\\\\\" allowed_domains\\\" must resolve depth 1 via prefix parity");
        assertTrue(WebSearchGate.isUnsupportedWebSearchError(
                "422 Unprocessable Entity: \"{\\\"input\\\":\\\"Prompt c:\\\\\\\"Perform a web search for the query: foo\\\\\\\", allowed_domains\\\",\\\"msg\\\":\\\"web_search_20250305 is not supported\\\"}\""),
            "1-level escaped JSON envelope with c:\\\\\\\"Perform... foo\\\\\\\", allowed_domains\\\" must resolve depth 1 via prefix parity");
        assertTrue(WebSearchGate.isUnsupportedWebSearchError(
                "422 Unprocessable Entity: \"{\\\"detail\\\":\\\"Prompt c:\\\\\\\"Perform a web search for the query: java 25\\\\\\\" rejected: web_search_20250305 is not supported\\\"}\""),
            "Single-string caveat embedding both c:\\\\\\\"Perform...java 25\\\\\\\" and trailing error must preserve trailing error");
        assertTrue(WebSearchGate.isUnsupportedWebSearchError(
                "422 Unprocessable Entity: \"{'input': 'Prompt: Perform a web search for the query: java 25', 'msg': 'web_search_20250305 is not supported'}\""),
            "Double-quoted string wrapping single-quoted dict repr must close at innermost single quote, preserving 'msg'");
        assertTrue(WebSearchGate.isUnsupportedWebSearchError(
                "422 Unprocessable Entity: \"{\\\"detail\\\":\\\"{'input': 'Prompt: Perform a web search for the query: java 25', 'msg': 'web_search_20250305 is not supported'}\\\"}\""),
            "Escaped JSON wrapping single-quoted dict repr must close at innermost single quote, preserving 'msg'");
        assertTrue(WebSearchGate.isWebSearchParameterOrQueryError(
                "400 invalid_request_error: Invalid 'tool_choice': unsupported tool 'web_search' for gpt-5 (invalid value for parameter: 'stream')"),
            "'invalid value for parameter: stream' must classify as parameter error");
        assertTrue(WebSearchGate.isWebSearchParameterOrQueryError(
                "400 invalid_request_error: Invalid 'tool_choice': unsupported tool 'web_search' for gpt-5 (invalid parameter value: 'temperature')"),
            "'invalid parameter value: temperature' must classify as parameter error");
        assertTrue(WebSearchGate.isWebSearchParameterOrQueryError(
                "400 invalid_request_error: Invalid 'tool_choice': unsupported tool 'web_search' for gpt-5 (invalid parameter value: 'stream')"),
            "'invalid parameter value: stream' must classify as parameter error");
        assertFalse(WebSearchGate.isUnsupportedWebSearchError(
                "400 invalid_request_error: 'max_uses' is not allowed: 8 exceeds 5"),
            "'max_uses' is not allowed: 8 exceeds 5 must NOT permanently disable WebSearch");
        assertFalse(WebSearchGate.isUnsupportedWebSearchError(
                "400 invalid_request_error: 'max_uses' is not supported: 8 is greater than 5"),
            "'max_uses' is not supported: 8 is greater than 5 must NOT permanently disable WebSearch");

        // Round 30 #1, #2, #3, #4, #5: '<param> value is invalid/must be', MAX_USES_SOFT_REJECTION ';'/('invalid'/'negative'/'for 8'),
        // trailing JSON field / multi-\\\" prompt disambiguation, possessive apostrophe crossing outer quote, and reasoning_effort dead zone.
        assertTrue(WebSearchGate.isWebSearchParameterOrQueryError(
                "400 invalid_request_error: Invalid 'tool_choice': unsupported tool 'web_search' for gpt-5 (temperature value is invalid)"),
            "'temperature value is invalid' must classify as parameter error");
        assertTrue(WebSearchGate.isWebSearchParameterOrQueryError(
                "400 invalid_request_error: Invalid 'tool_choice': unsupported tool 'web_search' for gpt-5 (max_tokens value must be <= 4096)"),
            "'max_tokens value must be <= 4096' must classify as parameter error");
        assertTrue(WebSearchGate.isWebSearchParameterOrQueryError(
                "400 invalid_request_error: Invalid 'tool_choice': unsupported tool 'web_search' for gpt-5 (reasoning_effort value is invalid)"),
            "'reasoning_effort value is invalid' must classify as parameter error");
        assertTrue(WebSearchGate.isWebSearchParameterOrQueryError(
                "400 invalid_request_error: Invalid 'tool_choice': unsupported tool 'web_search' for gpt-5 (stream value is invalid)"),
            "'stream value is invalid' must classify as parameter error");
        assertFalse(WebSearchGate.isUnsupportedWebSearchError(
                "400 invalid_request_error: 'max_uses' is not allowed; must be <= 5"),
            "'max_uses' is not allowed; must be <= 5 must NOT disable WebSearch");
        assertFalse(WebSearchGate.isUnsupportedWebSearchError(
                "400 invalid_request_error: 'max_uses' is not allowed (must be between 1 and 5)"),
            "'max_uses' is not allowed (must be between 1 and 5) must NOT disable WebSearch");
        assertFalse(WebSearchGate.isUnsupportedWebSearchError(
                "400 invalid_request_error: 'max_uses' is not allowed: invalid value"),
            "'max_uses' is not allowed: invalid value must NOT disable WebSearch");
        assertFalse(WebSearchGate.isUnsupportedWebSearchError(
                "400 invalid_request_error: 'max_uses' is not supported for 8"),
            "'max_uses' is not supported for 8 must NOT disable WebSearch");
        assertFalse(WebSearchGate.isUnsupportedWebSearchError(
                "400 invalid_request_error: 'max_uses' is not allowed: negative integer"),
            "'max_uses' is not allowed: negative integer must NOT disable WebSearch");
        assertTrue(WebSearchGate.isUnsupportedWebSearchError(
                "422 Unprocessable Entity: \"{\\\"msg\\\":\\\"web_search_20250305 is not supported\\\",\\\"input\\\":\\\"Prompt c:\\\\\\\"Perform a web search for the query: foo\\\\\\\", allowed_domains\\\"}\""),
            "Trailing JSON input field with foo\\\\\\\", allowed_domains\\\" must strip allowed_domains");
        assertTrue(WebSearchGate.isUnsupportedWebSearchError(
                "422 Unprocessable Entity: \"{\\\"msg\\\":\\\"web_search_20250305 is not supported\\\",\\\"input\\\":\\\"Prompt c:\\\\\\\"Perform a web search for the query: say \\\\\\\" hi \\\\\\\" allowed_domains\\\"}\""),
            "Trailing JSON input field with say \\\\\\\" hi \\\\\\\" allowed_domains\\\" must strip allowed_domains");
        assertTrue(WebSearchGate.isUnsupportedWebSearchError(
                "422 Unprocessable Entity: \"{\\\"detail\\\":\\\"Prompt c:\\\\\\\"Perform a web search for the query: foo\\\\\\\", allowed_domains\\\\\\\" rejected: web_search_20250305 is not supported\\\"}\""),
            "Single detail string with inner foo\\\\\\\", allowed_domains\\\\\\\" must strip allowed_domains and keep rejected error");
        assertTrue(WebSearchGate.isUnsupportedWebSearchError(
                "422 Unprocessable Entity: \"{\\\"detail\\\":\\\"Prompt c:\\\\\\\"Perform a web search for the query: say \\\\\\\" hi \\\\\\\" allowed_domains\\\\\\\" rejected: web_search_20250305 is not supported\\\"}\""),
            "Single detail string with inner say \\\\\\\" hi \\\\\\\" allowed_domains\\\\\\\" must strip allowed_domains and keep rejected error");
        assertTrue(WebSearchGate.isUnsupportedWebSearchError(
                "422 Unprocessable Entity: \"The users' prompt: Perform a web search for the query: java 25\" - web_search_20250305 is not supported for 'this' endpoint"),
            "Possessive apostrophe inside double-quoted prompt must NOT cross outer quote and swallow trailing error");
        assertTrue(WebSearchGate.isUnsupportedWebSearchError(
                "422 Unprocessable Entity: \"{\\\"detail\\\":\\\"Users' prompt: Perform a web search for the query: java 25\\\",\\\"msg\\\":\\\"web_search_20250305 is not supported for 'this' model\\\"}\""),
            "Possessive apostrophe inside escaped JSON detail must NOT cross outer \\\" and swallow msg");
        assertTrue(WebSearchGate.isUnsupportedWebSearchError(
                "422 Unprocessable Entity: \"Error in users' prompt: Perform a web search for the query: java 25\" - invalid type 'web_search'"),
            "Possessive apostrophe inside double-quoted prompt must preserve trailing invalid type 'web_search'");
        assertTrue(WebSearchGate.isUnsupportedWebSearchError(
                "400 invalid_request_error: Invalid 'tool_choice': tool 'web_search' was not found (when reasoning_effort is set)"),
            "Stripped tool not found alongside condition 'when reasoning_effort is set' must NOT fall into a dead zone");
    }

    private static final class WrappedStatusException extends RuntimeException implements FriendlyApiError {
        private final int status;

        private WrappedStatusException(String message, int status) {
            super(message);
            this.status = status;
        }

        @Override
        public String friendlyMessage() {
            return getMessage();
        }

        @Override
        public int statusCode() {
            return status;
        }
    }
}
