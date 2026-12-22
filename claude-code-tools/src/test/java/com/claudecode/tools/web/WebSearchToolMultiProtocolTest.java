package com.claudecode.tools.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.claudecode.core.engine.AbortController;
import com.claudecode.core.engine.SessionCapabilityFilter;
import com.claudecode.core.engine.StreamingClient;
import com.claudecode.core.engine.ToolExecutionContext;
import com.claudecode.core.engine.ToolSearchGate;
import com.claudecode.core.engine.WebSearchGate;
import com.claudecode.core.message.FriendlyApiError;
import com.claudecode.core.message.ServerToolResultBlock;
import com.claudecode.core.message.TextBlock;
import com.claudecode.core.message.Usage;
import com.claudecode.core.message.WebSearchToolResultBlock;
import com.claudecode.core.model.ModelApiProtocol;
import com.claudecode.core.model.ModelNames;
import com.claudecode.core.serialization.JsonUtils;
import com.claudecode.tools.AnnotatedTool;
import com.claudecode.tools.BuiltInTool;
import com.claudecode.tools.ToolInvokeTool;
import com.claudecode.tools.ToolRegistry;
import com.claudecode.tools.ToolSearchTool;
import com.claudecode.tools.ValidationResult;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.apache.commons.lang3.Strings;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class WebSearchToolMultiProtocolTest {

    @BeforeEach
    @AfterEach
    void resetGate() {
        WebSearchGate.resetForTests();
        ToolSearchGate.configureProtocolResolver(null);
        ToolSearchGate.configureBaseUrlResolver(null);
        ToolSearchGate.configureResolvedBaseUrl(null);
    }

    @Test
    void sideQueryAlignsWith311UsesCurrentModelAndAppliesClientSideDomainFiltering() {
        AtomicReference<StreamingClient.StreamRequest> captured = new AtomicReference<>();
        StreamingClient client = new StreamingClient() {
            @Override
            public Iterator<StreamingEvent> createStream(StreamRequest request) {
                captured.set(request);
                WebSearchToolResultBlock hits = new WebSearchToolResultBlock("ws_1", List.of(
                    new WebSearchToolResultBlock.Hit("Oracle Docs", "https://docs.oracle.com/en/java/25"),
                    new WebSearchToolResultBlock.Hit("Blocked Site", "https://spam.example.com/java"),
                    new WebSearchToolResultBlock.Hit("docs.oracle.com",
                        "https://vertexaisearch.cloud.google.com/grounding-api-redirect/abc123")
                ), null);
                return List.<StreamingEvent>of(
                    new StreamingEvent.ContentBlockStartEvent(-1000, "web_search_tool_result", null, null, hits),
                    new StreamingEvent.ContentBlockStopEvent(-1000),
                    new StreamingEvent.ContentBlockStartEvent(1, "text", null, null),
                    new StreamingEvent.ContentBlockDeltaEvent(1, "text_delta", "Java 25 summary."),
                    new StreamingEvent.ContentBlockStopEvent(1),
                    new StreamingEvent.MessageStopEvent()
                ).iterator();
            }

            @Override
            public String getModel() {
                return "fallback-model";
            }
        };

        WebSearchGate.configureProtocolResolver(_ -> ModelApiProtocol.GEMINI);
        WebSearchTool tool = new WebSearchTool(client);
        ToolExecutionContext ctx = ToolExecutionContext.builder(new AbortController(), "sess-1")
            .currentModel("gemini-2.5-flash")
            .build();
        ObjectNode input = JsonUtils.getMapper().createObjectNode();
        input.put("query", "Java 25");
        input.putArray("allowed_domains").add("docs.oracle.com");

        String out = tool.call(input, ctx);

        StreamingClient.StreamRequest req = captured.get();
        assertEquals("gemini-2.5-flash", req.model(), "Side-query must target active context.currentModel()");
        assertFalse(req.thinkingEnabled(), "311 disables thinking on web_search_tool side-query");
        assertEquals("web_search", req.toolChoice(), "311 forces toolChoice=web_search");
        assertTrue(req.skipCacheWrite(), "Side-query must not write prompt cache");
        assertEquals("web_search_tool", req.querySource());
        assertTrue(Strings.CS.contains(req.systemPrompt(), "You run a web search for another Claude model"));

        assertTrue(Strings.CS.contains(out, "https://docs.oracle.com/en/java/25"), out);
        assertTrue(Strings.CS.contains(out, "vertexaisearch.cloud.google.com/grounding-api-redirect/abc123"),
            "Gemini grounding redirect matched via hit.title domain must pass allowed_domains filter: " + out);
        assertFalse(Strings.CS.contains(out, "spam.example.com"),
            "Non-allowed domains must be filtered out: " + out);
        assertTrue(Strings.CS.contains(out, "Java 25 summary."), out);
    }

    @Test
    void rejectsUnsupportedModelInValidateInputBeforePermissionPrompt() {
        WebSearchGate.configureProtocolResolver(model -> Strings.CS.equals("gpt-4o-chat", model)
            ? ModelApiProtocol.OPENAI_CHAT : ModelApiProtocol.ANTHROPIC);
        WebSearchTool tool = new WebSearchTool();
        ToolExecutionContext ctx = ToolExecutionContext.builder(new AbortController(), "sess-2")
            .currentModel("gpt-4o-chat")
            .build();
        ObjectNode input = JsonUtils.getMapper().createObjectNode().put("query", "latest news");

        ValidationResult validation = tool.validateInput(input, ctx);
        var invalid = assertInstanceOf(ValidationResult.Invalid.class, validation);
        assertTrue(Strings.CI.contains(invalid.message(), "not supported"), invalid.message());
    }

    @Test
    void runtimeUnsupportedErrorLearnsEndpointCapabilityAndDisablesSubsequentTurns() {
        WebSearchGate.configureProtocolResolver(_ -> ModelApiProtocol.ANTHROPIC);
        WebSearchGate.configureBaseUrlResolver(_ -> "https://third-party-shim.example.com/anthropic");
        StreamingClient failingClient = new StreamingClient() {
            @Override
            public Iterator<StreamingEvent> createStream(StreamRequest request) {
                throw new RuntimeException("400 invalid_request_error: web_search_20250305 is not supported");
            }

            @Override
            public String getModel() {
                return "custom-claude-shim";
            }
        };

        WebSearchTool tool = new WebSearchTool(failingClient);
        ToolExecutionContext ctx = ToolExecutionContext.builder(new AbortController(), "sess-3")
            .currentModel("custom-claude-shim")
            .build();
        assertTrue(tool.isEnabled("custom-claude-shim"));

        String out = tool.call(JsonUtils.getMapper().createObjectNode().put("query", "weather"), ctx);

        assertTrue(Strings.CI.contains(out, "not supported"), out);
        assertFalse(tool.isEnabled("custom-claude-shim"),
            "Runtime 400 unsupported tool error must mark endpoint unsupported for subsequent turns");
    }

    @Test
    void registryOmitsWebSearchAndToolSearchExplainsUnsupportedOnOpenAiChat() {
        Map<String, ModelApiProtocol> protocols = Map.of(
            "gpt-4o-chat", ModelApiProtocol.OPENAI_CHAT,
            "gpt-5-codex", ModelApiProtocol.OPENAI_RESPONSES
        );
        WebSearchGate.configureProtocolResolver(protocols::get);

        ToolRegistry registry = new ToolRegistry();
        WebSearchTool webSearch = new WebSearchTool();
        ToolSearchTool toolSearch = new ToolSearchTool(registry);
        registry.register(webSearch);
        registry.register(toolSearch);

        List<String> chatTools = registry.getLiveSessionToolNames("s1", "gpt-4o-chat");
        List<String> responsesTools = registry.getLiveSessionToolNames("s1", "gpt-5-codex");
        assertFalse(chatTools.contains("WebSearch"), "OPENAI_CHAT must omit WebSearch from live tool list");
        assertTrue(responsesTools.contains("WebSearch"), "OPENAI_RESPONSES must include WebSearch");

        ToolExecutionContext chatCtx = ToolExecutionContext.builder(new AbortController(), "s1")
            .currentModel("gpt-4o-chat")
            .build();
        ToolSearchTool.Output output = toolSearch.call(
            JsonUtils.getMapper().createObjectNode().put("query", "select:WebSearch"), chatCtx);
        assertTrue(output.matches().isEmpty(), "select:WebSearch must not return schema on unsupported model");
        String rendered = output.modelContent().blocks().stream()
            .filter(TextBlock.class::isInstance)
            .map(b -> ((TextBlock) b).text())
            .findFirst().orElse("");
        assertTrue(Strings.CI.contains(rendered, "not supported"),
            "ToolSearch select:WebSearch on unsupported model must inform LLM: " + rendered);
    }

    @Test
    void multipleWebSearchCallsInSingleResponsesTurnDoNotEmitPhantomNoLinksFound() {
        StreamingClient client = new StreamingClient() {
            @Override
            public Iterator<StreamingEvent> createStream(StreamRequest request) {
                ServerToolResultBlock ws1Result = new ServerToolResultBlock(
                    "ws_1", "web_search", JsonUtils.getMapper().createObjectNode(), false, "web_search_call");
                ServerToolResultBlock ws2Result = new ServerToolResultBlock(
                    "ws_2", "web_search", JsonUtils.getMapper().createObjectNode(), false, "web_search_call");
                WebSearchToolResultBlock aggregated = new WebSearchToolResultBlock(
                    "ws_2",
                    List.of(new WebSearchToolResultBlock.Hit("JDK 25", "https://openjdk.org/projects/jdk/25/")),
                    null);
                return List.<StreamingEvent>of(
                    new StreamingEvent.ContentBlockStartEvent(0, "server_tool_use", "ws_1", "web_search"),
                    new StreamingEvent.ContentBlockStopEvent(0),
                    new StreamingEvent.ContentBlockStartEvent(0, "server_tool_result", null, null, ws1Result),
                    new StreamingEvent.ContentBlockStopEvent(0),
                    new StreamingEvent.ContentBlockStartEvent(1, "server_tool_use", "ws_2", "web_search"),
                    new StreamingEvent.ContentBlockStopEvent(1),
                    new StreamingEvent.ContentBlockStartEvent(1, "server_tool_result", null, null, ws2Result),
                    new StreamingEvent.ContentBlockStopEvent(1),
                    new StreamingEvent.ContentBlockStartEvent(2, "text", null, null),
                    new StreamingEvent.ContentBlockDeltaEvent(2, "text_delta", "Java 25 released in September 2025."),
                    new StreamingEvent.ContentBlockStopEvent(2),
                    new StreamingEvent.ContentBlockStartEvent(-1000, "web_search_tool_result", null, null, aggregated),
                    new StreamingEvent.ContentBlockStopEvent(-1000),
                    new StreamingEvent.MessageStopEvent()
                ).iterator();
            }

            @Override
            public String getModel() {
                return "gpt-5-codex";
            }
        };

        WebSearchGate.configureProtocolResolver(_ -> ModelApiProtocol.OPENAI_RESPONSES);
        List<ToolExecutionContext.ProgressUpdate> progress = new ArrayList<>();
        ToolExecutionContext ctx = ToolExecutionContext.builder(new AbortController(), "sess-multi")
            .currentModel("gpt-5-codex")
            .progressSink(progress::add)
            .build();
        WebSearchTool tool = new WebSearchTool(client);

        String out = tool.call(JsonUtils.getMapper().createObjectNode().put("query", "Java 25"), ctx);

        assertTrue(Strings.CS.contains(out, "https://openjdk.org/projects/jdk/25/"), out);
        assertTrue(Strings.CS.contains(out, "Java 25 released in September 2025."), out);
        assertFalse(Strings.CS.contains(out, "No links found."),
            "Multi-web_search_call Responses turn must not leave phantom 'No links found.': " + out);
        assertFalse(progress.stream().anyMatch(p -> Strings.CS.contains(String.valueOf(p.message()), "Found 0 results")),
            "Intermediate 0-hit ServerToolResultBlocks must not emit premature 'Found 0 results' progress: " + progress);
    }

    @Test
    void geminiRedirectTitleWithSpacesCannotBypassAllowedDomainsFilter() {
        StreamingClient client = new StreamingClient() {
            @Override
            public Iterator<StreamingEvent> createStream(StreamRequest request) {
                WebSearchToolResultBlock hits = new WebSearchToolResultBlock("ws_gem", List.of(
                    new WebSearchToolResultBlock.Hit(
                        "Phishing site pretending to be .oracle.com",
                        "https://vertexaisearch.cloud.google.com/grounding-api-redirect/phish"),
                    new WebSearchToolResultBlock.Hit(
                        "docs.oracle.com",
                        "https://vertexaisearch.cloud.google.com/grounding-api-redirect/legit")
                ), null);
                return List.<StreamingEvent>of(
                    new StreamingEvent.ContentBlockStartEvent(-1000, "web_search_tool_result", null, null, hits),
                    new StreamingEvent.ContentBlockStopEvent(-1000),
                    new StreamingEvent.MessageStopEvent()
                ).iterator();
            }

            @Override
            public String getModel() {
                return "gemini-2.5-pro";
            }
        };

        WebSearchGate.configureProtocolResolver(_ -> ModelApiProtocol.GEMINI);
        WebSearchTool tool = new WebSearchTool(client);
        ToolExecutionContext ctx = ToolExecutionContext.builder(new AbortController(), "sess-sec")
            .currentModel("gemini-2.5-pro")
            .build();
        ObjectNode input = JsonUtils.getMapper().createObjectNode();
        input.put("query", "Java 25");
        input.putArray("allowed_domains").add("oracle.com");

        String out = tool.call(input, ctx);

        assertTrue(Strings.CS.contains(out, "grounding-api-redirect/legit"), out);
        assertFalse(Strings.CS.contains(out, "grounding-api-redirect/phish"),
            "Non-hostname Gemini redirect title must not bypass allowed_domains filter: " + out);
    }

    @Test
    void resolvesModelAliasesAndNormalizesDomainsBeforeDispatchingSideQuery() {
        AtomicReference<StreamingClient.StreamRequest> captured = new AtomicReference<>();
        StreamingClient client = new StreamingClient() {
            @Override
            public Iterator<StreamingEvent> createStream(StreamRequest request) {
                captured.set(request);
                WebSearchToolResultBlock hits = new WebSearchToolResultBlock("ws_1", List.of(
                    new WebSearchToolResultBlock.Hit("Oracle", "https://docs.oracle.com/en/java/25"),
                    new WebSearchToolResultBlock.Hit("Spam", "https://sub.spam.example.com/page")
                ), null);
                return List.<StreamingEvent>of(
                    new StreamingEvent.ContentBlockStartEvent(-1000, "web_search_tool_result", null, null, hits),
                    new StreamingEvent.ContentBlockStopEvent(-1000),
                    new StreamingEvent.MessageStopEvent()
                ).iterator();
            }

            @Override
            public String getModel() {
                return "sonnet";
            }
        };

        WebSearchGate.configureProtocolResolver(_ -> ModelApiProtocol.ANTHROPIC);
        WebSearchTool tool = new WebSearchTool(client);
        ToolExecutionContext ctx = ToolExecutionContext.builder(new AbortController(), "sess-alias")
            .currentModel("sonnet")
            .build();

        ObjectNode allowedInput = JsonUtils.getMapper().createObjectNode();
        allowedInput.put("query", "Java 25");
        allowedInput.putArray("allowed_domains").add("https://www.Docs.Oracle.com:8443/javase/25/");
        tool.call(allowedInput, ctx);

        StreamingClient.StreamRequest req = captured.get();
        assertEquals(ModelNames.parseUserSpecifiedModel("sonnet"), req.model(),
            "Side-query must resolve built-in alias 'sonnet' to concrete model ID");
        assertEquals(List.of("docs.oracle.com"), req.tools().getFirst().allowedDomains(),
            "Wire allowed_domains must be normalized to bare hostnames");

        ObjectNode blockedInput = JsonUtils.getMapper().createObjectNode();
        blockedInput.put("query", "Java 25");
        blockedInput.putArray("blocked_domains").add("*.spam.example.com:443");
        String blockedOut = tool.call(blockedInput, ctx);
        assertFalse(Strings.CS.contains(blockedOut, "sub.spam.example.com"),
            "Wildcard + port blocked_domains must filter matching subdomains: " + blockedOut);
    }

    @Test
    void transient5xxAndMidStreamSystemErrorsDoNotBlacklistEndpointOrFakeEmptySuccess() {
        WebSearchGate.configureProtocolResolver(_ -> ModelApiProtocol.OPENAI_RESPONSES);
        StreamingClient midStreamFailClient = new StreamingClient() {
            @Override
            public Iterator<StreamingEvent> createStream(StreamRequest request) {
                ServerToolResultBlock placeholder = new ServerToolResultBlock(
                    "ws_1", "web_search", JsonUtils.getMapper().createObjectNode(), false, "web_search_call");
                return List.<StreamingEvent>of(
                    new StreamingEvent.ContentBlockStartEvent(0, "server_tool_use", "ws_1", "web_search"),
                    new StreamingEvent.ContentBlockStopEvent(0),
                    new StreamingEvent.ContentBlockStartEvent(0, "server_tool_result", null, null, placeholder),
                    new StreamingEvent.ContentBlockStopEvent(0),
                    new StreamingEvent.SystemApiErrorEvent(
                        "API Error: Connection lost mid-response.", null, "server_error")
                ).iterator();
            }

            @Override
            public String getModel() {
                return "gpt-5-codex";
            }
        };

        WebSearchTool midFailTool = new WebSearchTool(midStreamFailClient);
        ToolExecutionContext ctx = ToolExecutionContext.builder(new AbortController(), "sess-mid")
            .currentModel("gpt-5-codex")
            .build();
        String midOut = midFailTool.call(JsonUtils.getMapper().createObjectNode().put("query", "Java 25"), ctx);
        assertTrue(Strings.CS.startsWith(midOut, "Web search failed:"),
            "Mid-stream SystemApiErrorEvent must surface failure instead of fake 'No links found.': " + midOut);
        assertFalse(Strings.CS.contains(midOut, "No links found."), midOut);
        assertTrue(midFailTool.isEnabled("gpt-5-codex"),
            "Mid-stream failure must not permanently disable endpoint");

        StreamingClient transient503Client = new StreamingClient() {
            @Override
            public Iterator<StreamingEvent> createStream(StreamRequest request) {
                throw new FakeStatusApiException(
                    "web_search service temporarily not available", 503);
            }

            @Override
            public String getModel() {
                return "gpt-5-codex";
            }
        };
        WebSearchTool tool503 = new WebSearchTool(transient503Client);
        String out503 = tool503.call(JsonUtils.getMapper().createObjectNode().put("query", "Java 25"), ctx);
        assertTrue(Strings.CS.startsWith(out503, "Web search failed:"), out503);
        assertTrue(tool503.isEnabled("gpt-5-codex"),
            "Transient 503 FriendlyApiError mentioning web_search must NOT permanently poison WebSearchGate");

        StreamingClient streamErrorStatus0Client = new StreamingClient() {
            @Override
            public Iterator<StreamingEvent> createStream(StreamRequest request) {
                throw new FakeStatusApiException(
                    "Unexpected EOF in web_search stream", 0);
            }

            @Override
            public String getModel() {
                return "gpt-5-codex";
            }
        };
        WebSearchTool tool0 = new WebSearchTool(streamErrorStatus0Client);
        tool0.call(JsonUtils.getMapper().createObjectNode().put("query", "Java 25"), ctx);
        assertTrue(tool0.isEnabled("gpt-5-codex"),
            "Status-0 transport/stream error mentioning web_search must NOT permanently poison WebSearchGate");
    }

    @Test
    void subAgentEnabledToolNamesAndWorkerContextUseResolvedModelInsteadOfStartupModel() {
        Map<String, ModelApiProtocol> protocols = Map.of(
            "gpt-4o-chat", ModelApiProtocol.OPENAI_CHAT,
            "gpt-5-codex", ModelApiProtocol.OPENAI_RESPONSES,
            "claude-sonnet-4-6", ModelApiProtocol.ANTHROPIC
        );
        WebSearchGate.configureProtocolResolver(protocols::get);
        ToolSearchGate.configureProtocolResolver(protocols::get);

        StreamingClient chatStartupClient = new StreamingClient() {
            @Override
            public Iterator<StreamingEvent> createStream(StreamRequest request) {
                return List.<StreamingEvent>of().iterator();
            }

            @Override
            public String getModel() {
                return "gpt-4o-chat";
            }

            @Override
            public String provider() {
                return "firstParty";
            }

            @Override
            public String provider(String model) {
                return Strings.CS.equals("gpt-4o-chat", model) ? "openai_chat" : "firstParty";
            }
        };

        ToolRegistry registry = new ToolRegistry();
        registry.register(new WebSearchTool(chatStartupClient));
        registry.register(new DummyDeferredTool());
        registry.register(new ToolSearchTool(registry));
        registry.register(new ToolInvokeTool(registry));
        registry.setCapabilityFilter(new SessionCapabilityFilter() {
            @Override public boolean isBuiltInToolEnabled(String s, String n) { return true; }
            @Override public boolean isMcpServerEnabled(String s, String n) { return true; }
            @Override public boolean isMcpToolEnabled(String s, String n) { return true; }
            @Override public boolean isSkillEnabled(String s, String n) { return true; }
            @Override public Set<String> frozenInitialEagerTools(String s, Supplier<Set<String>> c) { return c.get(); }
        });

        List<String> sonnetWorkerLines = registry.workerToolContextLines(false, "claude-sonnet-4-6");
        List<String> chatWorkerLines = registry.workerToolContextLines(false, "gpt-4o-chat");
        assertTrue(sonnetWorkerLines.stream().anyMatch(l -> Strings.CS.startsWith(l, "WebSearch")),
            "Worker context for supported model must include WebSearch: " + sonnetWorkerLines);
        assertFalse(chatWorkerLines.stream().anyMatch(l -> Strings.CS.startsWith(l, "WebSearch")),
            "Worker context for OPENAI_CHAT model must omit WebSearch: " + chatWorkerLines);

        List<String> sonnetSubAgentTools = registry.getEnabledToolNames("claude-sonnet-4-6");
        List<String> chatSubAgentTools = registry.getEnabledToolNames("gpt-4o-chat");
        List<String> codexSubAgentTools = registry.getEnabledToolNames("gpt-5-codex");
        assertTrue(sonnetSubAgentTools.contains("WebSearch"),
            "Sub-agent enabled tool names for supported model must include WebSearch even when startup model is OPENAI_CHAT");
        assertFalse(chatSubAgentTools.contains("WebSearch"),
            "Sub-agent enabled tool names for OPENAI_CHAT must omit WebSearch");
        assertTrue(codexSubAgentTools.contains("ToolSearch") && codexSubAgentTools.contains("WebSearch"),
            "Progressive gateway mode must retain ToolSearch for non-Anthropic sub-agents (OPENAI_RESPONSES): "
                + codexSubAgentTools);
    }

    @Test
    void domainFilterHandlesUnencodedUrlCharsRejectsUserinfoSpoofingAndFailsClosedOnOpaqueUrls() {
        StreamingClient client = new StreamingClient() {
            @Override
            public Iterator<StreamingEvent> createStream(StreamRequest request) {
                WebSearchToolResultBlock hits = new WebSearchToolResultBlock("ws_edge", List.of(
                    new WebSearchToolResultBlock.Hit(
                        "Blocked Pipe Query",
                        "https://spam.example.com/article?filter=a|b"),
                    new WebSearchToolResultBlock.Hit(
                        "Allowed Bracket Query",
                        "https://docs.oracle.com/javase/specs/?type=int[]"),
                    new WebSearchToolResultBlock.Hit(
                        "Opaque Page Title Not A Hostname",
                        "https://vertexaisearch.cloud.google.com/grounding-api-redirect/opaque")
                ), null);
                return List.<StreamingEvent>of(
                    new StreamingEvent.ContentBlockStartEvent(-1000, "web_search_tool_result", null, null, hits),
                    new StreamingEvent.ContentBlockStopEvent(-1000),
                    new StreamingEvent.MessageStopEvent()
                ).iterator();
            }

            @Override
            public String getModel() {
                return "gemini-2.5-pro";
            }
        };

        WebSearchGate.configureProtocolResolver(_ -> ModelApiProtocol.GEMINI);
        WebSearchTool tool = new WebSearchTool(client);
        ToolExecutionContext ctx = ToolExecutionContext.builder(new AbortController(), "sess-url-edge")
            .currentModel("gemini-2.5-pro")
            .build();

        ObjectNode blocked = JsonUtils.getMapper().createObjectNode().put("query", "Java 25");
        blocked.putArray("blocked_domains").add("spam.example.com");
        String blockedOut = tool.call(blocked, ctx);
        assertFalse(Strings.CS.contains(blockedOut, "spam.example.com"),
            "URL with unencoded '|' in query must still be blocked by blocked_domains: " + blockedOut);
        assertFalse(Strings.CS.contains(blockedOut, "grounding-api-redirect/opaque"),
            "Opaque Gemini redirect without bare-hostname title must fail closed under blocked_domains: " + blockedOut);
        assertTrue(Strings.CS.contains(blockedOut, "docs.oracle.com/javase/specs/?type=int[]"),
            "Non-blocked URL with unencoded '[]' must still be preserved: " + blockedOut);

        ObjectNode allowed = JsonUtils.getMapper().createObjectNode().put("query", "Java 25");
        allowed.putArray("allowed_domains").add("docs.oracle.com");
        String allowedOut = tool.call(allowed, ctx);
        assertTrue(Strings.CS.contains(allowedOut, "docs.oracle.com/javase/specs/?type=int[]"),
            "Allowed URL with unencoded '[]' must NOT be falsely dropped: " + allowedOut);
        assertFalse(Strings.CS.contains(allowedOut, "spam.example.com"), allowedOut);

        ObjectNode userinfoBlocked = JsonUtils.getMapper().createObjectNode().put("query", "Java 25");
        userinfoBlocked.putArray("blocked_domains").add("https://docs.oracle.com:secret@evil.com/");
        String userinfoOut = tool.call(userinfoBlocked, ctx);
        assertTrue(Strings.CI.contains(userinfoOut, "Error:"),
            "Userinfo @host entry in blocked_domains must be rejected rather than spoofing docs.oracle.com: " + userinfoOut);
    }

    @Test
    void geminiRedirectHostDoesNotMatchGoogleComAllowlistOrBlocklist() {
        StreamingClient client = new StreamingClient() {
            @Override
            public Iterator<StreamingEvent> createStream(StreamRequest request) {
                WebSearchToolResultBlock hits = new WebSearchToolResultBlock("ws_gem", List.of(
                    new WebSearchToolResultBlock.Hit(
                        "spam.example.com",
                        "https://vertexaisearch.cloud.google.com/grounding-api-redirect/spam"),
                    new WebSearchToolResultBlock.Hit(
                        "docs.oracle.com",
                        "https://vertexaisearch.cloud.google.com/grounding-api-redirect/legit")
                ), null);
                return List.<StreamingEvent>of(
                    new StreamingEvent.ContentBlockStartEvent(-1000, "web_search_tool_result", null, null, hits),
                    new StreamingEvent.ContentBlockStopEvent(-1000),
                    new StreamingEvent.MessageStopEvent()
                ).iterator();
            }

            @Override
            public String getModel() {
                return "gemini-2.5-pro";
            }
        };

        WebSearchGate.configureProtocolResolver(_ -> ModelApiProtocol.GEMINI);
        WebSearchTool tool = new WebSearchTool(client);
        ToolExecutionContext ctx = ToolExecutionContext.builder(new AbortController(), "sess-google-filter")
            .currentModel("gemini-2.5-pro")
            .build();

        ObjectNode allowGoogle = JsonUtils.getMapper().createObjectNode().put("query", "Java 25");
        allowGoogle.putArray("allowed_domains").add("google.com");
        String allowedOut = tool.call(allowGoogle, ctx);
        assertFalse(Strings.CS.contains(allowedOut, "grounding-api-redirect/spam"),
            "allowed_domains=[google.com] must not match vertexaisearch.cloud.google.com redirect host: " + allowedOut);
        assertFalse(Strings.CS.contains(allowedOut, "grounding-api-redirect/legit"),
            "allowed_domains=[google.com] must not allow docs.oracle.com via redirect host: " + allowedOut);

        ObjectNode blockGoogle = JsonUtils.getMapper().createObjectNode().put("query", "Java 25");
        blockGoogle.putArray("blocked_domains").add("google.com");
        String blockedOut = tool.call(blockGoogle, ctx);
        assertTrue(Strings.CS.contains(blockedOut, "grounding-api-redirect/legit"),
            "blocked_domains=[google.com] must not block docs.oracle.com via redirect host: " + blockedOut);
    }

    @Test
    void invalidAllowedDomainsFailsClosedWithoutDispatchingUnrestrictedSearch() {
        AtomicReference<Boolean> dispatched = new AtomicReference<>(false);
        StreamingClient client = new StreamingClient() {
            @Override
            public Iterator<StreamingEvent> createStream(StreamRequest request) {
                dispatched.set(true);
                return List.<StreamingEvent>of().iterator();
            }

            @Override
            public String getModel() {
                return "claude-sonnet-4-6";
            }
        };

        WebSearchGate.configureProtocolResolver(_ -> ModelApiProtocol.ANTHROPIC);
        WebSearchTool tool = new WebSearchTool(client);
        ToolExecutionContext ctx = ToolExecutionContext.builder(new AbortController(), "sess-invalid-dom")
            .currentModel("claude-sonnet-4-6")
            .build();

        ObjectNode input = JsonUtils.getMapper().createObjectNode().put("query", "Java 25");
        input.putArray("allowed_domains").add("localhost");
        String out = tool.call(input, ctx);

        assertTrue(Strings.CI.contains(out, "Error:"), "Invalid allowed_domains must fail closed: " + out);
        assertFalse(dispatched.get(), "Invalid allowed_domains must never dispatch an unrestricted side-query");

        ObjectNode blockedInput = JsonUtils.getMapper().createObjectNode().put("query", "Java 25");
        blockedInput.putArray("blocked_domains").add("localhost");
        String blockedOut = tool.call(blockedInput, ctx);
        assertTrue(Strings.CI.contains(blockedOut, "Error:"),
            "Invalid blocked_domains must also fail closed: " + blockedOut);
        assertFalse(dispatched.get(), "Invalid blocked_domains must never dispatch an unblocked side-query");
    }

    @Test
    void fallbackBeganEventClearsStaleAttemptOneServerToolResults() {
        ObjectNode failedPayload = JsonUtils.getMapper().createObjectNode().put("status", "failed");
        ObjectNode okPayload = JsonUtils.getMapper().createObjectNode();
        okPayload.putArray("citations").addObject()
            .put("title", "JDK 25")
            .put("url", "https://openjdk.org/projects/jdk/25/");
        StreamingClient client = new StreamingClient() {
            @Override
            public Iterator<StreamingEvent> createStream(StreamRequest request) {
                return List.<StreamingEvent>of(
                    new StreamingEvent.ContentBlockStartEvent(0, "server_tool_use", "ws_1", "web_search"),
                    new StreamingEvent.ContentBlockStopEvent(0),
                    new StreamingEvent.ContentBlockStartEvent(0, "server_tool_result", null, null,
                        new ServerToolResultBlock("ws_1", "web_search", failedPayload, true, "web_search_call")),
                    new StreamingEvent.ContentBlockStopEvent(0),
                    new StreamingEvent.FallbackBeganEvent(),
                    new StreamingEvent.ContentBlockStartEvent(0, "server_tool_use", "ws_2", "web_search"),
                    new StreamingEvent.ContentBlockStopEvent(0),
                    new StreamingEvent.ContentBlockStartEvent(1, "server_tool_result", null, null,
                        new ServerToolResultBlock("ws_2", "web_search", okPayload, false, "web_search_call")),
                    new StreamingEvent.ContentBlockStopEvent(1),
                    new StreamingEvent.ContentBlockStartEvent(2, "text", null, null),
                    new StreamingEvent.ContentBlockDeltaEvent(2, "text_delta", "Recovered summary."),
                    new StreamingEvent.ContentBlockStopEvent(2),
                    new StreamingEvent.MessageStopEvent()
                ).iterator();
            }

            @Override
            public String getModel() {
                return "gpt-5-codex";
            }
        };

        WebSearchGate.configureProtocolResolver(_ -> ModelApiProtocol.OPENAI_RESPONSES);
        WebSearchTool tool = new WebSearchTool(client);
        ToolExecutionContext ctx = ToolExecutionContext.builder(new AbortController(), "sess-fb")
            .currentModel("gpt-5-codex")
            .build();
        String out = tool.call(JsonUtils.getMapper().createObjectNode().put("query", "Java 25"), ctx);

        assertTrue(Strings.CS.contains(out, "https://openjdk.org/projects/jdk/25/"), out);
        assertTrue(Strings.CS.contains(out, "Recovered summary."), out);
        assertFalse(Strings.CS.contains(out, "Web search error:"),
            "FallbackBeganEvent must discard Attempt-1 stale error block: " + out);

        // Same-attempt unary-style fallback with ws_1 succeeding and ws_2 failing must preserve BOTH
        // ws_1's links and ws_2's error (matching Anthropic 2.1.311 multi-search partial-failure output).
        StreamingClient unaryPartialFail = new StreamingClient() {
            @Override
            public Iterator<StreamingEvent> createStream(StreamRequest request) {
                return List.<StreamingEvent>of(
                    new StreamingEvent.ContentBlockStartEvent(0, "server_tool_result", null, null,
                        new ServerToolResultBlock("ws_1", "web_search", okPayload, false, "web_search_call")),
                    new StreamingEvent.ContentBlockStopEvent(0),
                    new StreamingEvent.ContentBlockStartEvent(1, "server_tool_result", null, null,
                        new ServerToolResultBlock("ws_2", "web_search", failedPayload, true, "web_search_call")),
                    new StreamingEvent.ContentBlockStopEvent(1),
                    new StreamingEvent.MessageStopEvent()
                ).iterator();
            }

            @Override
            public String getModel() {
                return "gpt-5-codex";
            }
        };
        String unaryPartialOut = new WebSearchTool(unaryPartialFail)
            .call(JsonUtils.getMapper().createObjectNode().put("query", "Java 25"), ctx);
        assertTrue(Strings.CS.contains(unaryPartialOut, "https://openjdk.org/projects/jdk/25/"), unaryPartialOut);
        assertTrue(Strings.CS.contains(unaryPartialOut, "Web search error:"),
            "Unary partial-failure turn must preserve failed ws_2 error alongside ws_1 hits: " + unaryPartialOut);

        // Streaming partial-failure (ws_1 ok at 0, ws_2 failed at 1, text at 2, aggregated ws_1 at -1000)
        // must match unary parity and preserve BOTH ws_1 hits and ws_2 error before text.
        ObjectNode emptyOkPayload = JsonUtils.getMapper().createObjectNode().put("status", "completed");
        WebSearchToolResultBlock aggregatedWs1 = new WebSearchToolResultBlock(
            "ws_1", List.of(new WebSearchToolResultBlock.Hit("JDK 25", "https://openjdk.org/projects/jdk/25/")), null);
        StreamingClient streamPartialOkThenFail = new StreamingClient() {
            @Override
            public Iterator<StreamingEvent> createStream(StreamRequest request) {
                return List.<StreamingEvent>of(
                    new StreamingEvent.ContentBlockStartEvent(0, "server_tool_result", null, null,
                        new ServerToolResultBlock("ws_1", "web_search", emptyOkPayload, false, "web_search_call")),
                    new StreamingEvent.ContentBlockStopEvent(0),
                    new StreamingEvent.ContentBlockStartEvent(1, "server_tool_result", null, null,
                        new ServerToolResultBlock("ws_2", "web_search", failedPayload, true, "web_search_call")),
                    new StreamingEvent.ContentBlockStopEvent(1),
                    new StreamingEvent.ContentBlockStartEvent(2, "text", null, null),
                    new StreamingEvent.ContentBlockDeltaEvent(2, "text_delta", "Partial summary."),
                    new StreamingEvent.ContentBlockStopEvent(2),
                    new StreamingEvent.ContentBlockStartEvent(-1000, "web_search_tool_result", null, null, aggregatedWs1),
                    new StreamingEvent.ContentBlockStopEvent(-1000),
                    new StreamingEvent.MessageStopEvent()
                ).iterator();
            }

            @Override
            public String getModel() {
                return "gpt-5-codex";
            }
        };
        String streamOkThenFailOut = new WebSearchTool(streamPartialOkThenFail)
            .call(JsonUtils.getMapper().createObjectNode().put("query", "Java 25"), ctx);
        int linksIdx = streamOkThenFailOut.indexOf("https://openjdk.org/projects/jdk/25/");
        int errIdx = streamOkThenFailOut.indexOf("Web search error:");
        int textIdx = streamOkThenFailOut.indexOf("Partial summary.");
        assertTrue(linksIdx >= 0 && errIdx > linksIdx && textIdx > errIdx,
            "Streaming ws_1 ok + ws_2 failed must preserve order (links -> error -> text): " + streamOkThenFailOut);

        // Streaming ws_1 failed at 0, ws_2 ok at 1 must render error before links (matching unary order).
        WebSearchToolResultBlock aggregatedWs2 = new WebSearchToolResultBlock(
            "ws_2", List.of(new WebSearchToolResultBlock.Hit("JDK 25", "https://openjdk.org/projects/jdk/25/")), null);
        StreamingClient streamPartialFailThenOk = new StreamingClient() {
            @Override
            public Iterator<StreamingEvent> createStream(StreamRequest request) {
                return List.<StreamingEvent>of(
                    new StreamingEvent.ContentBlockStartEvent(0, "server_tool_result", null, null,
                        new ServerToolResultBlock("ws_1", "web_search", failedPayload, true, "web_search_call")),
                    new StreamingEvent.ContentBlockStopEvent(0),
                    new StreamingEvent.ContentBlockStartEvent(1, "server_tool_result", null, null,
                        new ServerToolResultBlock("ws_2", "web_search", emptyOkPayload, false, "web_search_call")),
                    new StreamingEvent.ContentBlockStopEvent(1),
                    new StreamingEvent.ContentBlockStartEvent(2, "text", null, null),
                    new StreamingEvent.ContentBlockDeltaEvent(2, "text_delta", "Recovered summary."),
                    new StreamingEvent.ContentBlockStopEvent(2),
                    new StreamingEvent.ContentBlockStartEvent(-1000, "web_search_tool_result", null, null, aggregatedWs2),
                    new StreamingEvent.ContentBlockStopEvent(-1000),
                    new StreamingEvent.MessageStopEvent()
                ).iterator();
            }

            @Override
            public String getModel() {
                return "gpt-5-codex";
            }
        };
        String streamFailThenOkOut = new WebSearchTool(streamPartialFailThenOk)
            .call(JsonUtils.getMapper().createObjectNode().put("query", "Java 25"), ctx);
        int errIdx2 = streamFailThenOkOut.indexOf("Web search error:");
        int linksIdx2 = streamFailThenOkOut.indexOf("https://openjdk.org/projects/jdk/25/");
        int textIdx2 = streamFailThenOkOut.indexOf("Recovered summary.");
        assertTrue(errIdx2 >= 0 && linksIdx2 > errIdx2 && textIdx2 > linksIdx2,
            "Streaming ws_1 failed + ws_2 ok must preserve order (error -> links -> text): " + streamFailThenOkOut);

        // Repeated MessageStartEvent (e.g. streaming retry without FallbackBeganEvent) must also reset Attempt-1 state.
        StreamingClient repeatedMessageStart = new StreamingClient() {
            @Override
            public Iterator<StreamingEvent> createStream(StreamRequest request) {
                return List.<StreamingEvent>of(
                    new StreamingEvent.MessageStartEvent("m1", "gpt-5-codex", List.of(), Usage.EMPTY),
                    new StreamingEvent.ContentBlockStartEvent(0, "server_tool_result", null, null,
                        new ServerToolResultBlock("ws_1", "web_search", failedPayload, true, "web_search_call")),
                    new StreamingEvent.ContentBlockStopEvent(0),
                    new StreamingEvent.MessageStartEvent("m2", "gpt-5-codex", List.of(), Usage.EMPTY),
                    new StreamingEvent.ContentBlockStartEvent(0, "text", null, null),
                    new StreamingEvent.ContentBlockDeltaEvent(0, "text_delta", "Attempt 2 clean text."),
                    new StreamingEvent.ContentBlockStopEvent(0),
                    new StreamingEvent.MessageStopEvent()
                ).iterator();
            }

            @Override
            public String getModel() {
                return "gpt-5-codex";
            }
        };
        String retryOut = new WebSearchTool(repeatedMessageStart)
            .call(JsonUtils.getMapper().createObjectNode().put("query", "Java 25"), ctx);
        assertTrue(Strings.CS.contains(retryOut, "Attempt 2 clean text."), retryOut);
        assertFalse(Strings.CS.contains(retryOut, "Web search error:"),
            "Repeated MessageStartEvent must clear stale Attempt-1 error state: " + retryOut);
    }

    private static final class FakeStatusApiException extends RuntimeException implements FriendlyApiError {
        private final int status;

        private FakeStatusApiException(String message, int status) {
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

    @Test
    void batchedToolSearchSelectAppendsUnsupportedNoticeAlongsideMatchedTools() {
        Map<String, ModelApiProtocol> protocols = Map.of(
            "gpt-4o-chat", ModelApiProtocol.OPENAI_CHAT
        );
        WebSearchGate.configureProtocolResolver(protocols::get);

        ToolRegistry registry = new ToolRegistry();
        registry.register(new WebSearchTool());
        registry.register(new DummyDeferredTool());
        ToolSearchTool toolSearch = new ToolSearchTool(registry);
        registry.register(toolSearch);

        ToolExecutionContext chatCtx = ToolExecutionContext.builder(new AbortController(), "s-batch")
            .currentModel("gpt-4o-chat")
            .build();
        ToolSearchTool.Output output = toolSearch.call(
            JsonUtils.getMapper().createObjectNode().put("query", "select:WebSearch,DummyDeferred"), chatCtx);

        assertEquals(List.of("DummyDeferred"), output.matches());
        String combinedText = output.modelContent().blocks().stream()
            .filter(TextBlock.class::isInstance)
            .map(b -> ((TextBlock) b).text())
            .reduce("", (a, b) -> a + "\n" + b);
        assertTrue(Strings.CI.contains(combinedText, "WebSearch")
                && Strings.CI.contains(combinedText, "not supported"),
            "Batched select:WebSearch,DummyDeferred must preserve unsupported notice for WebSearch: " + combinedText);
    }

    @Test
    void modeDisabledToolIsNotMisreportedAsModelUnsupportedInToolSearch() {
        ToolRegistry registry = new ToolRegistry();
        registry.register(new ModeDisabledDummyTool());
        ToolSearchTool toolSearch = new ToolSearchTool(registry);
        registry.register(toolSearch);

        ToolExecutionContext chatCtx = ToolExecutionContext.builder(new AbortController(), "s-mode")
            .currentModel("gpt-4o-chat")
            .build();
        ToolSearchTool.Output output = toolSearch.call(
            JsonUtils.getMapper().createObjectNode().put("query", "select:ModeDisabledDummy"), chatCtx);

        assertTrue(output.matches().isEmpty());
        String combinedText = output.modelContent().blocks().stream()
            .filter(TextBlock.class::isInstance)
            .map(b -> ((TextBlock) b).text())
            .reduce("", (a, b) -> a + "\n" + b);
        assertFalse(Strings.CI.contains(combinedText, "not supported by the current model/endpoint"),
            "Mode/feature-disabled tool must not be misreported as model/endpoint unsupported: " + combinedText);
    }

    @Test
    void mixedInvalidBlockedDomainsProgressHitCountMergeAndPunycodeGeminiRedirects() {
        // Issue #6: mixed valid + invalid entries in blocked_domains or allowed_domains must fail closed.
        AtomicReference<Boolean> dispatched = new AtomicReference<>(false);
        StreamingClient guardClient = new StreamingClient() {
            @Override
            public Iterator<StreamingEvent> createStream(StreamRequest request) {
                dispatched.set(true);
                return List.<StreamingEvent>of().iterator();
            }

            @Override
            public String getModel() {
                return "claude-sonnet-4-6";
            }
        };
        WebSearchGate.configureProtocolResolver(_ -> ModelApiProtocol.ANTHROPIC);
        WebSearchTool guardTool = new WebSearchTool(guardClient);
        ToolExecutionContext guardCtx = ToolExecutionContext.builder(new AbortController(), "sess-mixed-dom")
            .currentModel("claude-sonnet-4-6")
            .build();

        ObjectNode mixedUserinfo = JsonUtils.getMapper().createObjectNode().put("query", "Java 25");
        mixedUserinfo.putArray("blocked_domains")
            .add("spam.example.com")
            .add("https://docs.oracle.com:secret@evil.com/");
        String mixedUserinfoOut = guardTool.call(mixedUserinfo, guardCtx);
        assertTrue(Strings.CI.contains(mixedUserinfoOut, "Error:"),
            "Mixed blocked_domains with userinfo entry must fail closed: " + mixedUserinfoOut);

        ObjectNode mixedLocalhost = JsonUtils.getMapper().createObjectNode().put("query", "Java 25");
        mixedLocalhost.putArray("blocked_domains").add("spam.example.com").add("localhost");
        String mixedLocalhostOut = guardTool.call(mixedLocalhost, guardCtx);
        assertTrue(Strings.CI.contains(mixedLocalhostOut, "Error:"),
            "Mixed blocked_domains with localhost must fail closed: " + mixedLocalhostOut);

        ObjectNode mixedAllowed = JsonUtils.getMapper().createObjectNode().put("query", "Java 25");
        mixedAllowed.putArray("allowed_domains").add("docs.oracle.com").add("localhost");
        String mixedAllowedOut = guardTool.call(mixedAllowed, guardCtx);
        assertTrue(Strings.CI.contains(mixedAllowedOut, "Error:"),
            "Mixed allowed_domains with invalid entry must fail closed: " + mixedAllowedOut);
        assertFalse(dispatched.get(), "Invalid mixed domain lists must never dispatch a search request");

        // Issue #7: progress update must re-report when aggregated WebSearchToolResultBlock adds citations.
        ObjectNode ws1SourcesPayload = JsonUtils.getMapper().createObjectNode().put("status", "completed");
        ws1SourcesPayload.putObject("action").put("type", "search").putArray("sources")
            .addObject().put("title", "Site A").put("url", "https://a.example.com/");
        WebSearchToolResultBlock mergedWs1 = new WebSearchToolResultBlock("ws_1", List.of(
            new WebSearchToolResultBlock.Hit("Site A", "https://a.example.com/"),
            new WebSearchToolResultBlock.Hit("Site B", "https://b.example.com/")
        ), null);
        StreamingClient progressClient = new StreamingClient() {
            @Override
            public Iterator<StreamingEvent> createStream(StreamRequest request) {
                return List.<StreamingEvent>of(
                    new StreamingEvent.ContentBlockStartEvent(0, "server_tool_result", null, null,
                        new ServerToolResultBlock("ws_1", "web_search", ws1SourcesPayload, false, "web_search_call")),
                    new StreamingEvent.ContentBlockStopEvent(0),
                    new StreamingEvent.ContentBlockStartEvent(-1000, "web_search_tool_result", null, null, mergedWs1),
                    new StreamingEvent.ContentBlockStopEvent(-1000),
                    new StreamingEvent.MessageStopEvent()
                ).iterator();
            }

            @Override
            public String getModel() {
                return "gpt-5-codex";
            }
        };
        WebSearchGate.configureProtocolResolver(_ -> ModelApiProtocol.OPENAI_RESPONSES);
        List<ToolExecutionContext.ProgressUpdate> progress = new ArrayList<>();
        ToolExecutionContext progCtx = ToolExecutionContext.builder(new AbortController(), "sess-prog")
            .currentModel("gpt-5-codex")
            .progressSink(progress::add)
            .build();
        new WebSearchTool(progressClient).call(
            JsonUtils.getMapper().createObjectNode().put("query", "Java 25"), progCtx);
        assertTrue(progress.stream().anyMatch(p -> Strings.CS.contains(String.valueOf(p.message()), "Found 2 results")),
            "Aggregated WebSearchToolResultBlock adding citations must emit updated 'Found 2 results' progress: " + progress);

        // Issue #8: Gemini redirect bare hostnames must normalize IDN and trailing dots while rejecting CJK sentences.
        StreamingClient geminiIdnClient = new StreamingClient() {
            @Override
            public Iterator<StreamingEvent> createStream(StreamRequest request) {
                WebSearchToolResultBlock hits = new WebSearchToolResultBlock("ws_gem_idn", List.of(
                    new WebSearchToolResultBlock.Hit(
                        "bücher.example",
                        "https://vertexaisearch.cloud.google.com/grounding-api-redirect/idn1"),
                    new WebSearchToolResultBlock.Hit(
                        "docs.oracle.com.",
                        "https://vertexaisearch.cloud.google.com/grounding-api-redirect/dot1"),
                    new WebSearchToolResultBlock.Hit(
                        "甲骨文新闻。oracle.com",
                        "https://vertexaisearch.cloud.google.com/grounding-api-redirect/cjk"),
                    new WebSearchToolResultBlock.Hit(
                        "phishing\uFE52oracle.com",
                        "https://vertexaisearch.cloud.google.com/grounding-api-redirect/smalldot"),
                    new WebSearchToolResultBlock.Hit(
                        "phishing\u2024oracle.com",
                        "https://vertexaisearch.cloud.google.com/grounding-api-redirect/onedot")
                ), null);
                return List.<StreamingEvent>of(
                    new StreamingEvent.ContentBlockStartEvent(-1000, "web_search_tool_result", null, null, hits),
                    new StreamingEvent.ContentBlockStopEvent(-1000),
                    new StreamingEvent.MessageStopEvent()
                ).iterator();
            }

            @Override
            public String getModel() {
                return "gemini-2.5-pro";
            }
        };
        WebSearchGate.configureProtocolResolver(_ -> ModelApiProtocol.GEMINI);
        ToolExecutionContext gemCtx = ToolExecutionContext.builder(new AbortController(), "sess-gem-idn")
            .currentModel("gemini-2.5-pro")
            .build();
        ObjectNode gemInput = JsonUtils.getMapper().createObjectNode().put("query", "Java 25");
        gemInput.putArray("allowed_domains").add("bücher.example").add("oracle.com");
        String gemOut = new WebSearchTool(geminiIdnClient).call(gemInput, gemCtx);
        assertTrue(Strings.CS.contains(gemOut, "grounding-api-redirect/idn1"),
            "Gemini redirect IDN bare hostname 'bücher.example' must match allowed_domains: " + gemOut);
        assertTrue(Strings.CS.contains(gemOut, "grounding-api-redirect/dot1"),
            "Gemini redirect trailing-dot bare hostname 'docs.oracle.com.' must match allowed_domains: " + gemOut);
        assertFalse(Strings.CS.contains(gemOut, "grounding-api-redirect/cjk"),
            "CJK sentence using ideographic full stop '。' must NOT spoof oracle.com subdomain: " + gemOut);
        assertFalse(Strings.CS.contains(gemOut, "grounding-api-redirect/smalldot"),
            "Small full stop U+FE52 must NOT spoof oracle.com subdomain: " + gemOut);
        assertFalse(Strings.CS.contains(gemOut, "grounding-api-redirect/onedot"),
            "One dot leader U+2024 must NOT spoof oracle.com subdomain: " + gemOut);

        // Round 8 #1: Unicode full-stop URL hosts must strip trailing dots AFTER IDN.toASCII.
        StreamingClient unicodeDotUrlClient = new StreamingClient() {
            @Override
            public Iterator<StreamingEvent> createStream(StreamRequest request) {
                WebSearchToolResultBlock hits = new WebSearchToolResultBlock("ws_udot", List.of(
                    new WebSearchToolResultBlock.Hit("Blocked Unicode Dot", "https://spam.example.com\u3002/page"),
                    new WebSearchToolResultBlock.Hit("spam.example.com",
                        "https://vertexaisearch.cloud.google.com\u3002/grounding-api-redirect/abc"),
                    new WebSearchToolResultBlock.Hit("Allowed Site", "https://docs.oracle.com/en/java/25")
                ), null);
                return List.<StreamingEvent>of(
                    new StreamingEvent.ContentBlockStartEvent(-1000, "web_search_tool_result", null, null, hits),
                    new StreamingEvent.ContentBlockStopEvent(-1000),
                    new StreamingEvent.MessageStopEvent()
                ).iterator();
            }

            @Override
            public String getModel() {
                return "gemini-2.5-pro";
            }
        };
        ObjectNode blockSpamInput = JsonUtils.getMapper().createObjectNode().put("query", "Java 25");
        blockSpamInput.putArray("blocked_domains").add("spam.example.com");
        String blockSpamOut = new WebSearchTool(unicodeDotUrlClient).call(blockSpamInput, gemCtx);
        assertFalse(Strings.CS.contains(blockSpamOut, "spam.example.com"),
            "Unicode full-stop host 'spam.example.com\\u3002' must not bypass blocked_domains: " + blockSpamOut);
        assertFalse(Strings.CS.contains(blockSpamOut, "grounding-api-redirect/abc"),
            "Unicode full-stop Gemini redirect host must still resolve hit.title and obey blocked_domains: " + blockSpamOut);
        assertTrue(Strings.CS.contains(blockSpamOut, "https://docs.oracle.com/en/java/25"), blockSpamOut);

        // Round 13 #1: NFKC fullwidth slash U+FF0F delimiter injection must fail closed for both allowed & blocked lists.
        StreamingClient fullwidthSlashClient = new StreamingClient() {
            @Override
            public Iterator<StreamingEvent> createStream(StreamRequest request) {
                WebSearchToolResultBlock hits = new WebSearchToolResultBlock("ws_fwslash", List.of(
                    new WebSearchToolResultBlock.Hit("Spoof Oracle", "https://evil.com\uff0f.oracle.com/page"),
                    new WebSearchToolResultBlock.Hit("Bypass Blocked", "https://spam.example.com\uff0f/page"),
                    new WebSearchToolResultBlock.Hit("Legit Oracle", "https://docs.oracle.com/en/java/25")
                ), null);
                return List.<StreamingEvent>of(
                    new StreamingEvent.ContentBlockStartEvent(-1000, "web_search_tool_result", null, null, hits),
                    new StreamingEvent.ContentBlockStopEvent(-1000),
                    new StreamingEvent.MessageStopEvent()
                ).iterator();
            }

            @Override
            public String getModel() {
                return "gemini-2.5-pro";
            }
        };
        ObjectNode allowOracleFw = JsonUtils.getMapper().createObjectNode().put("query", "Java 25");
        allowOracleFw.putArray("allowed_domains").add("oracle.com");
        String allowOracleFwOut = new WebSearchTool(fullwidthSlashClient).call(allowOracleFw, gemCtx);
        assertFalse(Strings.CS.contains(allowOracleFwOut, "evil.com"),
            "NFKC fullwidth slash URL 'evil.com\\uff0f.oracle.com' must NOT bypass allowed_domains: " + allowOracleFwOut);
        assertTrue(Strings.CS.contains(allowOracleFwOut, "https://docs.oracle.com/en/java/25"), allowOracleFwOut);

        ObjectNode blockSpamFw = JsonUtils.getMapper().createObjectNode().put("query", "Java 25");
        blockSpamFw.putArray("blocked_domains").add("spam.example.com");
        String blockSpamFwOut = new WebSearchTool(fullwidthSlashClient).call(blockSpamFw, gemCtx);
        assertFalse(Strings.CS.contains(blockSpamFwOut, "spam.example.com"),
            "NFKC fullwidth slash URL 'spam.example.com\\uff0f' must fail closed under blocked_domains: " + blockSpamFwOut);
        assertTrue(Strings.CS.contains(blockSpamFwOut, "https://docs.oracle.com/en/java/25"), blockSpamFwOut);

        // Round 14 #1: fullwidth 'www.' in blocked_domains must strip www. after IDN.toASCII, and label-boundary hyphens must fail closed.
        StreamingClient fullwidthWwwClient = new StreamingClient() {
            @Override
            public Iterator<StreamingEvent> createStream(StreamRequest request) {
                WebSearchToolResultBlock hits = new WebSearchToolResultBlock("ws_fwwww", List.of(
                    new WebSearchToolResultBlock.Hit("Blocked WWW", "https://www.spam.example.com/page"),
                    new WebSearchToolResultBlock.Hit("Blocked Bare", "https://spam.example.com/page"),
                    new WebSearchToolResultBlock.Hit("Legit", "https://docs.oracle.com/en/java/25")
                ), null);
                return List.<StreamingEvent>of(
                    new StreamingEvent.ContentBlockStartEvent(-1000, "web_search_tool_result", null, null, hits),
                    new StreamingEvent.ContentBlockStopEvent(-1000),
                    new StreamingEvent.MessageStopEvent()
                ).iterator();
            }

            @Override
            public String getModel() {
                return "gemini-2.5-pro";
            }
        };
        ObjectNode blockFwWww = JsonUtils.getMapper().createObjectNode().put("query", "Java 25");
        blockFwWww.putArray("blocked_domains").add("\uff57\uff57\uff57.spam.example.com");
        String blockFwWwwOut = new WebSearchTool(fullwidthWwwClient).call(blockFwWww, gemCtx);
        assertFalse(Strings.CS.contains(blockFwWwwOut, "spam.example.com"),
            "Fullwidth 'www.' in blocked_domains must still block www.spam.example.com and spam.example.com: " + blockFwWwwOut);
        assertTrue(Strings.CS.contains(blockFwWwwOut, "https://docs.oracle.com/en/java/25"), blockFwWwwOut);

        ObjectNode hyphenDomain = JsonUtils.getMapper().createObjectNode().put("query", "Java 25");
        hyphenDomain.putArray("allowed_domains").add("a.-b.com");
        String hyphenOut = guardTool.call(hyphenDomain, guardCtx);
        assertTrue(Strings.CI.contains(hyphenOut, "Error:"),
            "Label-leading hyphen 'a.-b.com' must be rejected by IDN.USE_STD3_ASCII_RULES: " + hyphenOut);

        // Round 15 #3: WebSearchTool.resolveActiveModel must canonicalize luna[1m] -> gpt-5.6-luna on the wire.
        AtomicReference<String> seenModel = new AtomicReference<>();
        StreamingClient lunaClient = new StreamingClient() {
            @Override
            public Iterator<StreamingEvent> createStream(StreamRequest request) {
                seenModel.set(request.model());
                return List.<StreamingEvent>of(new StreamingEvent.MessageStopEvent()).iterator();
            }

            @Override
            public String getModel() {
                return "luna[1m]";
            }
        };
        WebSearchGate.configureProtocolResolver(Map.of("gpt-5.6-luna", ModelApiProtocol.OPENAI_RESPONSES)::get);
        ToolExecutionContext lunaCtx = ToolExecutionContext.builder(new AbortController(), "sess-luna1m")
            .currentModel("luna[1m]")
            .build();
        new WebSearchTool(lunaClient).call(JsonUtils.getMapper().createObjectNode().put("query", "Java 25"), lunaCtx);
        assertEquals("gpt-5.6-luna", seenModel.get(),
            "WebSearchTool must canonicalize luna[1m] -> gpt-5.6-luna before dispatching side-query");

        // Round 8 #3: status='failed' without explicit error object must yield 'web_search_failed' consistently
        // in unary & streaming and must NOT emit duplicate progress updates on matching -1000 block.
        ObjectNode statusFailedOnly = JsonUtils.getMapper().createObjectNode().put("status", "failed");
        StreamingClient unaryFailedClient = new StreamingClient() {
            @Override
            public Iterator<StreamingEvent> createStream(StreamRequest request) {
                return List.<StreamingEvent>of(
                    new StreamingEvent.ContentBlockStartEvent(0, "server_tool_result", null, null,
                        new ServerToolResultBlock("ws_fail", "web_search", statusFailedOnly, true, "web_search_call")),
                    new StreamingEvent.ContentBlockStopEvent(0),
                    new StreamingEvent.MessageStopEvent()
                ).iterator();
            }

            @Override
            public String getModel() {
                return "gpt-5-codex";
            }
        };
        WebSearchGate.configureProtocolResolver(_ -> ModelApiProtocol.OPENAI_RESPONSES);
        ToolExecutionContext failCtx = ToolExecutionContext.builder(new AbortController(), "sess-fail-parity")
            .currentModel("gpt-5-codex")
            .build();
        String unaryFailedOut = new WebSearchTool(unaryFailedClient).call(
            JsonUtils.getMapper().createObjectNode().put("query", "Java 25"), failCtx);
        assertTrue(Strings.CS.contains(unaryFailedOut, "Web search error: web_search_failed"),
            "Unary status='failed' without error object must match streaming 'web_search_failed': " + unaryFailedOut);

        List<ToolExecutionContext.ProgressUpdate> failProgress = new ArrayList<>();
        ToolExecutionContext failProgCtx = ToolExecutionContext.builder(new AbortController(), "sess-fail-prog")
            .currentModel("gpt-5-codex")
            .progressSink(failProgress::add)
            .build();
        StreamingClient streamFailedClient = new StreamingClient() {
            @Override
            public Iterator<StreamingEvent> createStream(StreamRequest request) {
                return List.<StreamingEvent>of(
                    new StreamingEvent.ContentBlockStartEvent(0, "server_tool_result", null, null,
                        new ServerToolResultBlock("ws_fail", "web_search", statusFailedOnly, true, "web_search_call")),
                    new StreamingEvent.ContentBlockStopEvent(0),
                    new StreamingEvent.ContentBlockStartEvent(-1000, "web_search_tool_result", null, null,
                        new WebSearchToolResultBlock("ws_fail", null, "web_search_failed")),
                    new StreamingEvent.ContentBlockStopEvent(-1000),
                    new StreamingEvent.MessageStopEvent()
                ).iterator();
            }

            @Override
            public String getModel() {
                return "gpt-5-codex";
            }
        };
        new WebSearchTool(streamFailedClient).call(
            JsonUtils.getMapper().createObjectNode().put("query", "Java 25"), failProgCtx);
        long resultProgressCount = failProgress.stream()
            .filter(p -> Strings.CS.contains(String.valueOf(p.message()), "Found 0 results"))
            .count();
        assertEquals(1L, resultProgressCount,
            "Streaming status='failed' without error object must NOT emit duplicate 'Found 0 results' progress: " + failProgress);
    }

    @Test
    void deduplicatesUnsupportedSelectNamesAndRejectsInvalidDomainPortSuffix() {
        // Round 21 #4: select:WebSearch,WebSearch must deduplicate unsupported tool names in message.
        WebSearchGate.configureProtocolResolver(model -> Strings.CS.equals("gpt-4o-chat", model)
            ? ModelApiProtocol.OPENAI_CHAT : ModelApiProtocol.ANTHROPIC);
        ToolRegistry registry = new ToolRegistry();
        registry.register(new WebSearchTool());
        ToolSearchTool toolSearch = new ToolSearchTool(registry);
        registry.register(toolSearch);

        ToolExecutionContext chatCtx = ToolExecutionContext.builder(new AbortController(), "sess-dedupe")
            .currentModel("gpt-4o-chat")
            .build();
        ToolSearchTool.Output dupOut = toolSearch.call(
            JsonUtils.getMapper().createObjectNode().put("query", "select:WebSearch,WebSearch"), chatCtx);
        String rendered = dupOut.modelContent().blocks().stream()
            .filter(TextBlock.class::isInstance)
            .map(b -> ((TextBlock) b).text())
            .reduce("", String::concat);
        assertFalse(Strings.CS.contains(rendered, "WebSearch, WebSearch"),
            "Duplicate unsupported tool names must be deduplicated in message: " + rendered);
        assertTrue(Strings.CS.contains(rendered, "WebSearch"), rendered);

        // Round 21 #5: non-numeric :port suffix in allowed_domains must fail closed as invalid domain.
        ObjectNode badPortInput = JsonUtils.getMapper().createObjectNode().put("query", "Java 25");
        badPortInput.putArray("allowed_domains").add("docs.oracle.com:notaport");
        String badPortOut = new WebSearchTool().call(badPortInput, null);
        assertTrue(Strings.CS.contains(badPortOut, "Invalid domain in allowed_domains: docs.oracle.com:notaport"),
            "Non-numeric :port suffix must fail closed in WebSearchTool: " + badPortOut);
    }

    @BuiltInTool(name = "DummyDeferred", shouldDefer = true, readOnly = true)
    private static final class DummyDeferredTool extends AnnotatedTool<JsonNode, String> {
        @Override public String description() { return "Dummy deferred tool"; }
        @Override public JsonNode inputSchema() { return mapper().createObjectNode().put("type", "object"); }
        @Override public String call(JsonNode input, ToolExecutionContext context) { return "ok"; }
    }

    @BuiltInTool(name = "ModeDisabledDummy", shouldDefer = true, readOnly = true)
    private static final class ModeDisabledDummyTool extends AnnotatedTool<JsonNode, String> {
        @Override public boolean isEnabled() { return false; }
        @Override public String description() { return "Mode-disabled dummy tool"; }
        @Override public JsonNode inputSchema() { return mapper().createObjectNode().put("type", "object"); }
        @Override public String call(JsonNode input, ToolExecutionContext context) { return "ok"; }
    }
}
