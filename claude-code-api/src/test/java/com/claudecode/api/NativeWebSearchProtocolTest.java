package com.claudecode.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.claudecode.core.message.ContentBlock;
import com.claudecode.core.message.ServerToolResultBlock;
import com.claudecode.core.message.ServerToolUseBlock;
import com.claudecode.core.message.TextBlock;
import com.claudecode.core.message.ThinkingBlock;
import com.claudecode.core.message.Usage;
import com.claudecode.core.message.WebSearchToolResultBlock;
import com.claudecode.core.model.CustomModelConfig;
import com.claudecode.core.model.ModelApiProtocol;
import com.claudecode.core.serialization.JsonUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import mockwebserver3.MockResponse;
import mockwebserver3.MockWebServer;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;
import org.junit.jupiter.api.Test;

class NativeWebSearchProtocolTest {

    @Test
    void openAiResponsesSerializesNativeWebSearchToolAndToolChoice() {
        CreateMessageRequest nonReasoningReq = CreateMessageRequest.builder()
            .model("gpt-4.1")
            .maxTokens(4096)
            .systemPrompt("Search once.")
            .messages(List.of(new CreateMessageRequest.RequestMessage("user", "Perform a web search for: Java 25")))
            .tools(List.of(CreateMessageRequest.ToolDefinition.serverTool(
                "web_search_20250305", "web_search", 8, List.of("docs.oracle.com"), null)))
            .toolChoice(CreateMessageRequest.ToolChoice.forTool("web_search"))
            .thinking(CreateMessageRequest.ThinkingConfig.disabled())
            .stream(true)
            .build();

        ObjectNode nonReasoningBody = OpenAiResponsesClient.buildResponsesRequestNode(
            nonReasoningReq, "gpt-4.1", true, "https://codex-proxy.example.com/v1", false);

        JsonNode tools = nonReasoningBody.path("tools");
        assertTrue(tools.isArray() && tools.size() == 1, "Expected hosted web_search tool: " + nonReasoningBody);
        assertEquals("web_search", tools.get(0).path("type").asText());
        assertEquals("docs.oracle.com",
            tools.get(0).path("filters").path("allowed_domains").get(0).asText());

        JsonNode nonReasoningChoice = nonReasoningBody.path("tool_choice");
        assertEquals("web_search", nonReasoningChoice.path("type").asText(),
            "Non-reasoning hosted web_search must use {\"type\":\"web_search\"} tool_choice: " + nonReasoningBody);
        assertFalse(nonReasoningChoice.has("name"),
            "Hosted web_search tool_choice must not set function name: " + nonReasoningBody);

        for (String reasoningModel : List.of("gpt-5-codex", "o3")) {
            CreateMessageRequest reasoningReq = CreateMessageRequest.builder()
                .model(reasoningModel)
                .maxTokens(4096)
                .systemPrompt("Search once.")
                .messages(List.of(new CreateMessageRequest.RequestMessage("user", "Perform a web search for: Java 25")))
                .tools(List.of(CreateMessageRequest.ToolDefinition.serverTool(
                    "web_search_20250305", "web_search", 8, null, null)))
                .toolChoice(CreateMessageRequest.ToolChoice.forTool("web_search"))
                .thinking(CreateMessageRequest.ThinkingConfig.disabled())
                .stream(true)
                .build();
            ObjectNode reasoningBody = OpenAiResponsesClient.buildResponsesRequestNode(
                reasoningReq, reasoningModel, true, "https://api.openai.com/v1", false);
            assertEquals("auto", reasoningBody.path("tool_choice").asText(),
                "Reasoning model " + reasoningModel + " must emit tool_choice=\"auto\" instead of forced object: "
                    + reasoningBody);
        }
    }

    @Test
    void openAiResponsesUnaryAttachesCitationsOnlyToFinalWebSearchCall() throws Exception {
        String unaryJson = """
            {
              "id": "resp_multi_ws",
              "model": "gpt-5-codex",
              "status": "completed",
              "output": [
                {"type": "web_search_call", "id": "ws_1", "status": "completed", "action": {"type": "search", "query": "java 25"}},
                {"type": "web_search_call", "id": "ws_2", "status": "completed", "action": {"type": "search", "query": "java 25 release date"}},
                {"type": "message", "role": "assistant", "content": [
                  {"type": "output_text", "text": "Java 25 is LTS.", "annotations": [
                    {"type": "url_citation", "url": "https://openjdk.org/projects/jdk/25/", "title": "JDK 25"}
                  ]}
                ]}
              ],
              "usage": {"input_tokens": 10, "output_tokens": 8}
            }
            """;

        ApiMessage msg = OpenAiResponsesClient.parseResponsesBodyStatic(unaryJson, "gpt-5-codex", Set.of());
        List<ServerToolResultBlock> results = msg.content().stream()
            .filter(ServerToolResultBlock.class::isInstance)
            .map(ServerToolResultBlock.class::cast)
            .toList();
        assertEquals(2, results.size(), "Expected two ServerToolResultBlocks: " + results);
        assertFalse(results.getFirst().content().has("citations"),
            "Earlier web_search_call must not duplicate message-level citations: " + results.getFirst().content());
        assertEquals(1, results.get(1).content().path("citations").size(),
            "Only the final web_search_call must carry message-level citations: " + results.get(1).content());
        assertEquals("https://openjdk.org/projects/jdk/25/",
            results.get(1).content().path("citations").get(0).path("url").asText());
    }

    @Test
    void openAiResponsesStreamEmitsWebSearchResultBlockWithUrlCitations() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(new MockResponse.Builder().code(200)
                .addHeader("Content-Type", "text/event-stream")
                .body("""
                    event: response.created
                    data: {"type":"response.created","response":{"id":"resp_ws","model":"gpt-5-codex"}}

                    event: response.output_item.done
                    data: {"type":"response.output_item.done","output_index":0,"item":{"type":"web_search_call","id":"ws_1","status":"completed","action":{"type":"search","query":"java 25 release"}}}

                    event: response.output_text.delta
                    data: {"type":"response.output_text.delta","output_index":1,"delta":"Java 25 is an LTS release."}

                    event: response.output_text.annotation.added
                    data: {"type":"response.output_text.annotation.added","output_index":1,"annotation":{"type":"url_citation","url":"https://openjdk.org/projects/jdk/25/","title":"JDK 25"}}

                    event: response.output_item.done
                    data: {"type":"response.output_item.done","output_index":1,"item":{"type":"message","role":"assistant","content":[{"type":"output_text","text":"Java 25 is an LTS release.","annotations":[{"type":"url_citation","url":"https://openjdk.org/projects/jdk/25/","title":"JDK 25"}]}]}}

                    event: response.completed
                    data: {"type":"response.completed","response":{"id":"resp_ws","model":"gpt-5-codex","status":"completed","usage":{"input_tokens":10,"output_tokens":8}}}

                    """).build());
            server.start();

            OpenAiResponsesClient client = new OpenAiResponsesClient(new ApiConfig.OpenAiConfig(
                "sk-test", "gpt-5-codex", server.url("/v1").toString(), ModelApiProtocol.OPENAI_RESPONSES, Map.of()));

            List<StreamEvent> events = new ArrayList<>();
            client.createMessageStream(CreateMessageRequest.builder()
                .model("gpt-5-codex")
                .messages(List.of(new CreateMessageRequest.RequestMessage("user", "java 25")))
                .tools(List.of(CreateMessageRequest.ToolDefinition.serverTool(
                    "web_search_20250305", "web_search", 8, null, null)))
                .toolChoice(CreateMessageRequest.ToolChoice.forTool("web_search"))
                .stream(true)
                .build()).forEachRemaining(events::add);

            WebSearchToolResultBlock wsResult = events.stream()
                .filter(StreamEvent.ContentBlockStart.class::isInstance)
                .map(e -> ((StreamEvent.ContentBlockStart) e).contentBlock())
                .filter(WebSearchToolResultBlock.class::isInstance)
                .map(WebSearchToolResultBlock.class::cast)
                .findFirst()
                .orElseThrow(() -> new AssertionError("Expected WebSearchToolResultBlock in events: " + events));

            assertEquals("ws_1", wsResult.toolUseId());
            assertEquals(1, wsResult.content().size());
            assertEquals("JDK 25", wsResult.content().getFirst().title());
            assertEquals("https://openjdk.org/projects/jdk/25/", wsResult.content().getFirst().url());
        }
    }

    @Test
    void geminiSerializesNativeGoogleSearchWithoutFunctionDeclarationsOrFunctionCallingConfig() {
        CreateMessageRequest request = CreateMessageRequest.builder()
            .model("gemini-2.5-flash")
            .maxTokens(4096)
            .systemPrompt("Search once.")
            .messages(List.of(new CreateMessageRequest.RequestMessage("user", "Perform a web search for: Java 25")))
            .tools(List.of(CreateMessageRequest.ToolDefinition.serverTool(
                "web_search_20250305", "web_search", 8, null, null)))
            .toolChoice(CreateMessageRequest.ToolChoice.forTool("web_search"))
            .thinking(CreateMessageRequest.ThinkingConfig.disabled())
            .stream(true)
            .build();

        ObjectNode body = GeminiClient.buildGeminiRequestBody(request, "gemini-2.5-flash");

        JsonNode tools = body.path("tools");
        assertTrue(tools.isArray() && tools.size() == 1, "Expected single google_search tool entry: " + body);
        assertTrue(tools.get(0).has("google_search"), "Expected {\"google_search\":{}}: " + body);
        assertFalse(tools.get(0).has("functionDeclarations"), "Must not emit empty functionDeclarations: " + body);
        assertFalse(body.has("toolConfig"),
            "Must omit functionCallingConfig when only google_search grounding is present: " + body);
    }

    @Test
    void geminiUnaryAndStreamingDecodeGroundingMetadataIntoWebSearchBlocks() throws Exception {
        String unaryBody = """
            {
              "responseId": "gem_1",
              "modelVersion": "gemini-2.5-flash",
              "candidates": [{
                "content": {
                  "role": "model",
                  "parts": [{"text": "Java 25 arrived in September 2025."}]
                },
                "finishReason": "STOP",
                "groundingMetadata": {
                  "webSearchQueries": ["Java 25 release date"],
                  "groundingChunks": [
                    {"web": {"uri": "https://openjdk.org/projects/jdk/25/", "title": "JDK 25"}},
                    {"web": {"uri": "https://docs.oracle.com/en/java/javase/25/", "title": "Oracle Java 25 Docs"}}
                  ]
                }
              }],
              "usageMetadata": {"promptTokenCount": 12, "candidatesTokenCount": 9}
            }
            """;

        ApiMessage unary = GeminiClient.parseUnaryResponse(unaryBody, "gemini-2.5-flash", Set.of());
        List<ContentBlock> blocks = unary.content();
        assertTrue(blocks.size() >= 3, "Expected ServerToolUseBlock, WebSearchToolResultBlock, TextBlock: " + blocks);
        var call = assertInstanceOf(ServerToolUseBlock.class, blocks.getFirst());
        assertEquals("web_search", call.name());
        assertEquals("Java 25 release date", call.input().path("query").asText());
        var result = assertInstanceOf(WebSearchToolResultBlock.class, blocks.get(1));
        assertEquals(2, result.content().size());
        assertEquals("https://openjdk.org/projects/jdk/25/", result.content().getFirst().url());
        assertInstanceOf(TextBlock.class, blocks.get(2));

        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(new MockResponse.Builder().code(200)
                .addHeader("Content-Type", "text/event-stream")
                .body("data: " + unaryBody.replace("\n", " ") + "\n\ndata: [DONE]\n\n")
                .build());
            server.start();

            GeminiClient client = new GeminiClient(new ApiConfig.OpenAiConfig(
                "gem-key", "gemini-2.5-flash", server.url("").toString(), ModelApiProtocol.GEMINI, Map.of()));
            List<StreamEvent> events = new ArrayList<>();
            client.createMessageStream(CreateMessageRequest.builder()
                .model("gemini-2.5-flash")
                .messages(List.of(new CreateMessageRequest.RequestMessage("user", "Java 25")))
                .tools(List.of(CreateMessageRequest.ToolDefinition.serverTool(
                    "web_search_20250305", "web_search", 8, null, null)))
                .stream(true)
                .build()).forEachRemaining(events::add);

            WebSearchToolResultBlock streamedResult = events.stream()
                .filter(StreamEvent.ContentBlockStart.class::isInstance)
                .map(e -> ((StreamEvent.ContentBlockStart) e).contentBlock())
                .filter(WebSearchToolResultBlock.class::isInstance)
                .map(WebSearchToolResultBlock.class::cast)
                .findFirst()
                .orElseThrow(() -> new AssertionError("Expected WebSearchToolResultBlock in Gemini stream: " + events));
            assertEquals(2, streamedResult.content().size());
            assertTrue(events.stream().anyMatch(e -> e instanceof StreamEvent.ContentBlockDelta d
                && d.delta() instanceof Delta.TextDelta td
                && Strings.CS.contains(td.text(), "September 2025")));
        }
    }

    @Test
    void geminiProAndGen3OmitZeroThinkingBudgetWhenThinkingDisabled() {
        CreateMessageRequest disabledReq = CreateMessageRequest.builder()
            .model("gemini-2.5-flash")
            .maxTokens(4096)
            .messages(List.of(new CreateMessageRequest.RequestMessage("user", "Java 25")))
            .tools(List.of(CreateMessageRequest.ToolDefinition.serverTool(
                "web_search_20250305", "web_search", 8, null, null)))
            .thinking(CreateMessageRequest.ThinkingConfig.disabled())
            .build();

        ObjectNode flashBody = GeminiClient.buildGeminiRequestBody(disabledReq, "gemini-2.5-flash");
        assertEquals(0, flashBody.path("generationConfig").path("thinkingConfig").path("thinkingBudget").asInt(-1),
            "gemini-2.5-flash may disable thinking with thinkingBudget=0: " + flashBody);

        ObjectNode proBody = GeminiClient.buildGeminiRequestBody(disabledReq, "gemini-2.5-pro");
        assertFalse(proBody.path("generationConfig").has("thinkingConfig"),
            "gemini-2.5-pro must omit thinkingConfig rather than sending thinkingBudget=0: " + proBody);

        ObjectNode gen3Body = GeminiClient.buildGeminiRequestBody(disabledReq, "gemini-3-pro-preview");
        assertFalse(gen3Body.path("generationConfig").has("thinkingConfig"),
            "gemini-3+ must omit thinkingConfig rather than sending thinkingBudget=0: " + gen3Body);

        assertTrue(ProtocolFallbackPolicy.isThinkingOffRefusal(
            new ApiException("Gemini API error: 400 - Budget 0 is invalid. This model only works in thinking mode.", 400),
            disabledReq));
        assertTrue(ProtocolFallbackPolicy.isThinkingOffRefusal(
            new ApiException("Gemini API error: 400 - Thinking budget is not supported for this model.", 400),
            disabledReq));
    }

    @Test
    void customModelRoutingClientRetriesToolChoiceRefusalWithAuto() {
        CustomModelConfig codexCfg = new CustomModelConfig(
            "my-codex", ModelApiProtocol.OPENAI_RESPONSES, "https://proxy.example.com/v1", "sk-test", Map.of());
        List<CreateMessageRequest.ToolChoice> seenToolChoices = new ArrayList<>();
        AtomicInteger calls = new AtomicInteger();

        LlmClient delegate = new LlmClient() {
            @Override
            public ApiMessage createMessage(CreateMessageRequest request) {
                calls.incrementAndGet();
                seenToolChoices.add(request.toolChoice());
                if (request.toolChoice() != null && Strings.CS.equals("tool", request.toolChoice().type())) {
                    throw new ApiException(
                        "OpenAI Responses API error: 400 - tool_choice is not supported for this model", 400);
                }
                return new ApiMessage("msg_1", "message", "assistant",
                    List.of(new TextBlock("ok")), "my-codex", "end_turn", null, Usage.EMPTY);
            }

            @Override
            public Iterator<StreamEvent> createMessageStream(CreateMessageRequest request) {
                return List.<StreamEvent>of().iterator();
            }

            @Override
            public String getModel() {
                return "my-codex";
            }
        };

        CustomModelRoutingClient routingClient = new CustomModelRoutingClient(
            delegate,
            name -> Strings.CS.equals("my-codex", name) ? Optional.of(codexCfg) : Optional.empty(),
            _ -> delegate);

        CreateMessageRequest req = CreateMessageRequest.builder()
            .model("my-codex[1m]")
            .messages(List.of(new CreateMessageRequest.RequestMessage("user", "search")))
            .tools(List.of(CreateMessageRequest.ToolDefinition.serverTool(
                "web_search_20250305", "web_search", 8, null, null)))
            .toolChoice(CreateMessageRequest.ToolChoice.forTool("web_search"))
            .build();

        ApiMessage response = routingClient.createMessage(req);
        assertEquals("msg_1", response.id());
        assertEquals(2, calls.get(), "Expected initial forced-tool attempt + auto retry");
        assertEquals("tool", seenToolChoices.getFirst().type());
        assertEquals("auto", seenToolChoices.get(1).type());

        // Subsequent request must remember toolChoice refusal and start with auto immediately.
        routingClient.createMessage(req);
        assertEquals(3, calls.get(), "Learned tool_choice refusal must avoid failing again");
        assertEquals("auto", seenToolChoices.get(2).type());

        // Forced function tool_choice (e.g. StructuredOutput) must NOT be poisoned by web_search relaxation.
        CreateMessageRequest structuredReq = CreateMessageRequest.builder()
            .model("my-codex[1m]")
            .messages(List.of(new CreateMessageRequest.RequestMessage("user", "extract json")))
            .tools(List.of(new CreateMessageRequest.ToolDefinition(
                "StructuredOutput", "Emit structured JSON",
                JsonUtils.getMapper().createObjectNode().put("type", "object"))))
            .toolChoice(CreateMessageRequest.ToolChoice.forTool("StructuredOutput"))
            .build();
        LlmClient structuredDelegate = new LlmClient() {
            @Override
            public ApiMessage createMessage(CreateMessageRequest request) {
                seenToolChoices.add(request.toolChoice());
                return new ApiMessage("msg_so", "message", "assistant",
                    List.of(new TextBlock("ok")), "my-codex", "end_turn", null, Usage.EMPTY);
            }
            @Override public Iterator<StreamEvent> createMessageStream(CreateMessageRequest r) { return List.<StreamEvent>of().iterator(); }
            @Override public String getModel() { return "my-codex"; }
        };
        CustomModelRoutingClient scopedRouter = new CustomModelRoutingClient(
            delegate,
            name -> Strings.CS.equals("my-codex", name) ? Optional.of(codexCfg) : Optional.empty(),
            _ -> new LlmClient() {
                @Override
                public ApiMessage createMessage(CreateMessageRequest request) {
                    if (request.toolChoice() != null && Strings.CS.equals("StructuredOutput", request.toolChoice().name())) {
                        return structuredDelegate.createMessage(request);
                    }
                    return delegate.createMessage(request);
                }
                @Override public Iterator<StreamEvent> createMessageStream(CreateMessageRequest r) { return List.<StreamEvent>of().iterator(); }
                @Override public String getModel() { return "my-codex"; }
            });
        scopedRouter.createMessage(req);
        scopedRouter.createMessage(structuredReq);
        CreateMessageRequest.ToolChoice lastChoice = seenToolChoices.getLast();
        assertEquals("tool", lastChoice.type(),
            "web_search tool_choice relaxation must not downgrade normal function tool_choice (StructuredOutput)");
        assertEquals("StructuredOutput", lastChoice.name());

        // Missing/dropped tool errors must NOT trigger tool_choice auto-relaxation.
        assertFalse(ProtocolFallbackPolicy.isToolChoiceRefusal(
            new ApiException("400 - Invalid 'tool_choice': tool 'web_search' was not found in 'tools'", 400), req));
        assertFalse(ProtocolFallbackPolicy.isToolChoiceRefusal(
            new ApiException("400 - 'tool_choice' is only allowed when 'tools' are specified", 400), req));
        assertFalse(ProtocolFallbackPolicy.isToolChoiceRefusal(
            new ApiException("400 - Invalid value for 'tool_choice': type 'web_search' is not supported", 400), req));
        assertTrue(ProtocolFallbackPolicy.isToolChoiceRefusal(
            new ApiException("OpenAI Responses API error: 400 - Unsupported tool_choice value 'web_search' for this model", 400), req),
            "'Unsupported tool_choice' must trigger tool_choice auto-fallback rather than being blocked by 'unsupported tool'");
        assertTrue(ProtocolFallbackPolicy.isToolChoiceRefusal(
            new ApiException("OpenAI Responses API error: 400 - Unsupported tool choice: 'web_search' is only allowed with non-reasoning models", 400), req),
            "'Unsupported tool choice' (with space) must trigger tool_choice auto-fallback");
        assertFalse(ProtocolFallbackPolicy.isToolChoiceRefusal(
            new ApiException("400 - Invalid schema in tool 'StructuredOutput' when using forced tool_choice", 400), structuredReq),
            "Unrelated tool schema error mentioning forced tool_choice must NOT poison toolChoiceUnsupported");
        assertFalse(ProtocolFallbackPolicy.isToolChoiceRefusal(
            new ApiException("OpenAI Responses API error: 400 - Invalid parameter 'tools[0].filters': 'allowed_domains' cannot be used with tool_choice", 400), req),
            "Unrelated filters/allowed_domains error mentioning tool_choice must NOT poison webSearchToolChoiceUnsupported");
        assertTrue(ProtocolFallbackPolicy.isToolChoiceRefusal(
            new ApiException("400 invalid_request_error: Forced tool_choice is not supported with web_search_20250305", 400), req),
            "Forced tool_choice refusal echoing web_search_20250305 must still trigger auto-relaxation");
        assertTrue(ProtocolFallbackPolicy.isToolChoiceRefusal(
            new ApiException("400 invalid_request_error: Invalid value for 'tool_choice': type 'web_search' is not supported with reasoning models", 400), req),
            "Reasoning-model refusal of forced web_search tool_choice must trigger auto-relaxation instead of dead-zoning");

        // Round 11 #1 & #4: eliminate dead zones on unsupported tool type/name in tool_choice and block parameter/empty-tools poisoning.
        assertTrue(ProtocolFallbackPolicy.isToolChoiceRefusal(
            new ApiException("OpenAI Responses API error: 400 - Unsupported tool type 'web_search' in tool_choice", 400), req),
            "Unsupported tool type in tool_choice must trigger tool_choice auto-relaxation");
        assertTrue(ProtocolFallbackPolicy.isToolChoiceRefusal(
            new ApiException("400 - Unsupported tool name 'web_search' for tool_choice", 400), req),
            "Unsupported tool name for tool_choice must trigger tool_choice auto-relaxation");
        assertFalse(ProtocolFallbackPolicy.isToolChoiceRefusal(
            new ApiException("400 - Invalid value for 'tool_choice': unknown tool 'web_search'", 400), req),
            "unknown tool 'web_search' belongs to WebSearchGate, not tool_choice auto-relaxation");
        assertFalse(ProtocolFallbackPolicy.isToolChoiceRefusal(
            new ApiException("400 - Invalid 'tool_choice': 'web_search' is invalid because the search query is empty", 400), req),
            "Empty search query error must not poison webSearchToolChoiceUnsupported");
        assertFalse(ProtocolFallbackPolicy.isToolChoiceRefusal(
            new ApiException("400 - Invalid 'tool_choice': tool 'web_search' is not allowed because max_uses must be <= 5", 400), req),
            "max_uses range error must not poison webSearchToolChoiceUnsupported");
        assertFalse(ProtocolFallbackPolicy.isToolChoiceRefusal(
            new ApiException("400 - Invalid 'tool_choice': tool 'web_search' is not allowed because cache_control is unsupported", 400), req),
            "cache_control error must not poison webSearchToolChoiceUnsupported");
        assertFalse(ProtocolFallbackPolicy.isToolChoiceRefusal(
            new ApiException("400 invalid_request_error: tool_choice is not allowed with empty tools", 400), req),
            "empty tools stripped-tool error belongs to WebSearchGate, not tool_choice auto-relaxation");

        // Round 12 #1, #2, #4: unknown/unrecognized tool_choice, unsupported tool in tool_choice, echoed (query: ...).
        assertTrue(ProtocolFallbackPolicy.isToolChoiceRefusal(
            new ApiException("OpenAI Responses API error: 400 - Invalid value for 'tool_choice': unknown tool_choice 'web_search'", 400), req),
            "unknown tool_choice must trigger tool_choice auto-relaxation");
        assertTrue(ProtocolFallbackPolicy.isToolChoiceRefusal(
            new ApiException("400 - Invalid 'tool_choice': unrecognized tool choice 'web_search'", 400), req),
            "unrecognized tool choice must trigger tool_choice auto-relaxation");
        assertTrue(ProtocolFallbackPolicy.isToolChoiceRefusal(
            new ApiException("OpenAI Responses API error: 400 - Unsupported tool 'web_search' in tool_choice", 400), req),
            "Unsupported tool 'web_search' in tool_choice must trigger tool_choice auto-relaxation");
        assertTrue(ProtocolFallbackPolicy.isToolChoiceRefusal(
            new ApiException("400 invalid_request_error: Forced tool_choice is not supported for this model (query: invalid json in java)", 400), req),
            "Echoed '(query: invalid ...)' must not block forced tool_choice auto-relaxation");

        // Round 13 #2: echoed '(query: css filters / json schema / max_uses limit)' must not suppress tool_choice fallback.
        assertTrue(ProtocolFallbackPolicy.isToolChoiceRefusal(
            new ApiException("400 invalid_request_error: Forced tool_choice is not supported for this model (query: css filters)", 400), req),
            "Echoed '(query: css filters)' must not block tool_choice auto-relaxation");
        assertTrue(ProtocolFallbackPolicy.isToolChoiceRefusal(
            new ApiException("400 invalid_request_error: Forced tool_choice is not supported for this model (query: json schema)", 400), req),
            "Echoed '(query: json schema)' must not block tool_choice auto-relaxation");
        assertTrue(ProtocolFallbackPolicy.isToolChoiceRefusal(
            new ApiException("400 invalid_request_error: Forced tool_choice is not supported for this model (query: foo (bar) allowed_domains)", 400), req),
            "Nested parens inside '(query: foo (bar) allowed_domains)' must not leak allowed_domains");
        assertTrue(ProtocolFallbackPolicy.isToolChoiceRefusal(
            new ApiException("OpenAI Responses API error: 400 - Unknown tool type 'web_search' in tool_choice", 400), req),
            "Unknown tool type in tool_choice must trigger tool_choice auto-relaxation");
        assertTrue(ProtocolFallbackPolicy.isToolChoiceRefusal(
            new ApiException("400 - Unrecognized tool name 'web_search' for tool_choice", 400), req),
            "Unrecognized tool name for tool_choice must trigger tool_choice auto-relaxation");
        assertTrue(ProtocolFallbackPolicy.isToolChoiceRefusal(
            new ApiException("400 invalid_request_error: Invalid value for 'tool_choice': type 'web_search' is not supported for gpt-5", 400), req),
            "Reasoning-model qualifier 'for gpt-5' on tool_choice refusal must trigger auto-relaxation");

        // Round 16 #2, #4, #5: contractions in (query: ...), colon-delimited tool_choice errors, and quoted 'tools' is empty.
        assertTrue(ProtocolFallbackPolicy.isToolChoiceRefusal(
            new ApiException("400 invalid_request_error: Forced tool_choice is not supported for this model (query: o'reilly allowed_domains)", 400), req),
            "Contraction/possessive in (query: o'reilly allowed_domains) must not leak allowed_domains");
        assertTrue(ProtocolFallbackPolicy.isToolChoiceRefusal(
            new ApiException("OpenAI Responses API error: 400 - Unsupported parameter: 'tool_choice'", 400), req),
            "Colon-delimited 'Unsupported parameter: tool_choice' must trigger auto-relaxation");
        assertTrue(ProtocolFallbackPolicy.isToolChoiceRefusal(
            new ApiException("OpenAI Responses API error: 400 - Unknown parameter: 'tool_choice'", 400), req),
            "Colon-delimited 'Unknown parameter: tool_choice' must trigger auto-relaxation");
        assertTrue(ProtocolFallbackPolicy.isToolChoiceRefusal(
            new ApiException("400 - Invalid value: 'tool_choice'", 400), req),
            "Colon-delimited 'Invalid value: tool_choice' must trigger auto-relaxation");
        assertFalse(ProtocolFallbackPolicy.isToolChoiceRefusal(
            new ApiException("400 - Invalid value for 'tool_choice': tool 'web_search' is not allowed when 'tools' is empty", 400), req),
            "Quoted 'tools' is empty belongs to WebSearchGate, not tool_choice auto-relaxation");

        // Round 17 #2: shared empty-tools phrasings must NOT cross-route to ProtocolFallbackPolicy.
        assertFalse(ProtocolFallbackPolicy.isToolChoiceRefusal(
            new ApiException("400 - 'tool_choice' is only allowed when 'tools' is not empty", 400), req),
            "'tools' is not empty must not poison webSearchToolChoiceUnsupported");
        assertFalse(ProtocolFallbackPolicy.isToolChoiceRefusal(
            new ApiException("400 - 'tool_choice' cannot be used when 'tools' are not provided", 400), req),
            "'tools' are not provided must not poison webSearchToolChoiceUnsupported");
        assertFalse(ProtocolFallbackPolicy.isToolChoiceRefusal(
            new ApiException("400 - 'tool_choice' cannot be used when 'tools' is not specified", 400), req),
            "'tools' is not specified must not poison webSearchToolChoiceUnsupported");
        assertFalse(ProtocolFallbackPolicy.isToolChoiceRefusal(
            new ApiException("400 - 'tool_choice' cannot be used without specifying 'tools'", 400), req),
            "without specifying 'tools' must not poison webSearchToolChoiceUnsupported");

        // Round 18 #1 & #2: non-exclusive 'when tools are provided/non-empty' must still allow tool_choice relaxation,
        // while unsupported 'max_uses' with tool_choice must NOT poison webSearchToolChoiceUnsupported.
        assertTrue(ProtocolFallbackPolicy.isToolChoiceRefusal(
            new ApiException("OpenAI Responses API error: 400 - Invalid value for 'tool_choice': forced tool_choice is not supported when tools are provided for reasoning models", 400), req),
            "Forced tool_choice refusal saying 'when tools are provided' must still trigger auto-relaxation");
        assertTrue(ProtocolFallbackPolicy.isToolChoiceRefusal(
            new ApiException("400 - 'tool_choice' is invalid when 'tools' is non-empty for this model", 400), req),
            "Forced tool_choice refusal saying 'when tools is non-empty' must still trigger auto-relaxation");
        assertFalse(ProtocolFallbackPolicy.isToolChoiceRefusal(
            new ApiException("400 invalid_request_error: Invalid 'tool_choice': tool 'web_search' is not supported because 'max_uses' is not supported", 400), req),
            "Unsupported 'max_uses' with tool_choice belongs to WebSearchGate, not tool_choice auto-relaxation");
        assertFalse(ProtocolFallbackPolicy.isToolChoiceRefusal(
            new ApiException("400 invalid_request_error: tool_choice 'web_search' cannot be used because 'max_uses' is not permitted", 400), req),
            "'max_uses' not permitted with tool_choice belongs to WebSearchGate, not tool_choice auto-relaxation");

        // Round 19 #1, #2, #3, #4: no dead zone/misrouting on unsupported tool prefix, max_uses+allowed_domains,
        // not-in-tools variants, and escaped JSON quotes inside (query: ...).
        assertFalse(ProtocolFallbackPolicy.isToolChoiceRefusal(
            new ApiException("400 - Invalid value for 'tool_choice': unsupported tool 'web_search'", 400), req),
            "Prefix 'for tool_choice: unsupported tool' belongs to WebSearchGate, not tool_choice auto-relaxation");
        assertFalse(ProtocolFallbackPolicy.isToolChoiceRefusal(
            new ApiException("400 invalid_request_error: Invalid 'tool_choice': tool 'web_search' is not supported; 'max_uses' is not allowed with 'allowed_domains'", 400), req),
            "max_uses + allowed_domains coexistence error must NOT poison webSearchToolChoiceUnsupported");
        assertFalse(ProtocolFallbackPolicy.isToolChoiceRefusal(
            new ApiException("400 invalid_request_error: Invalid 'tool_choice': tool 'web_search' is not in \"tools\"", 400), req),
            "Double-quoted not in \"tools\" must NOT poison webSearchToolChoiceUnsupported");
        assertFalse(ProtocolFallbackPolicy.isToolChoiceRefusal(
            new ApiException("400 invalid_request_error: Invalid 'tool_choice': tool 'web_search' is not in 'request.tools'", 400), req),
            "Quoted not in 'request.tools' must NOT poison webSearchToolChoiceUnsupported");
        assertFalse(ProtocolFallbackPolicy.isToolChoiceRefusal(
            new ApiException("400 invalid_request_error: Invalid 'tool_choice': tool 'web_search' is not present in 'tools'", 400), req),
            "not present in 'tools' must NOT poison webSearchToolChoiceUnsupported");
        assertTrue(ProtocolFallbackPolicy.isToolChoiceRefusal(
            new ApiException("400 invalid_request_error: Forced tool_choice is not supported for this model (query: \\\"a) allowed_domains\\\")", 400), req),
            "1-level escaped JSON quotes inside (query: \\\"a) allowed_domains\\\") must NOT leak allowed_domains");

        // Round 20 #2 & #5: function-only 422s with tool_choice must NOT double-classify into ProtocolFallbackPolicy,
        // and backslash-preceded quotes inside (query: ...) must NOT leak allowed_domains.
        assertFalse(ProtocolFallbackPolicy.isToolChoiceRefusal(
            new ApiException("422 Unprocessable Entity: [{\"loc\":[\"body\",\"tools\",0,\"type\"],\"msg\":\"Input should be 'function'\"},"
                + "{\"loc\":[\"body\",\"tool_choice\"],\"msg\":\"Invalid tool_choice\"}]", 422), req),
            "Input should be 'function' alongside tool_choice must NOT poison webSearchToolChoiceUnsupported");
        assertFalse(ProtocolFallbackPolicy.isToolChoiceRefusal(
            new ApiException("422 Unprocessable Entity: [{\"loc\":[\"body\",\"tools\",0,\"name\"],\"msg\":\"Field required\"},"
                + "{\"loc\":[\"body\",\"tool_choice\"],\"msg\":\"Invalid tool_choice\"}]", 422), req),
            "tools[0].name Field required alongside tool_choice must NOT poison webSearchToolChoiceUnsupported");
        assertTrue(ProtocolFallbackPolicy.isToolChoiceRefusal(
            new ApiException("400 invalid_request_error: Forced tool_choice is not supported for this model (query: c:\\\\\\\"a) allowed_domains\\\")", 400), req),
            "1-level escaped JSON backslash-preceded quote inside (query: c:\\\\\\\"a) allowed_domains\\\") must NOT leak allowed_domains");
        assertTrue(ProtocolFallbackPolicy.isToolChoiceRefusal(
            new ApiException("400 invalid_request_error: Forced tool_choice is not supported for this model (query: c:\\\\\"a) allowed_domains\")", 400), req),
            "Even-backslash literal prefix before quote inside (query: c:\\\\\"a) allowed_domains\") must NOT leak allowed_domains");

        // Round 22 #1 & #2: reasoning-model-qualified unsupported/unknown tool & 'for parameter tool_choice'/'when using tool_choice' must relax to auto.
        assertTrue(ProtocolFallbackPolicy.isToolChoiceRefusal(
            new ApiException("OpenAI Responses API error: 400 - Invalid value for 'tool_choice': unsupported tool 'web_search' for gpt-5", 400), req),
            "Reasoning-model qualifier 'for gpt-5' on unsupported tool must trigger tool_choice auto-relaxation");
        assertTrue(ProtocolFallbackPolicy.isToolChoiceRefusal(
            new ApiException("OpenAI Responses API error: 400 - Invalid value for 'tool_choice': unsupported tool type 'web_search' for reasoning models", 400), req),
            "Reasoning-model qualifier 'for reasoning models' must trigger tool_choice auto-relaxation");
        assertTrue(ProtocolFallbackPolicy.isToolChoiceRefusal(
            new ApiException("400 invalid_request_error: Unsupported tool 'web_search' for parameter 'tool_choice'", 400), req),
            "Unsupported tool for parameter 'tool_choice' must trigger tool_choice auto-relaxation");
        assertTrue(ProtocolFallbackPolicy.isToolChoiceRefusal(
            new ApiException("OpenAI Responses API error: 400 - Unsupported tool 'web_search' when using tool_choice", 400), req),
            "Unsupported tool when using tool_choice must trigger tool_choice auto-relaxation");

        // Round 23 #1 & #3: explicit request-level parameter rejections with tool_choice must NOT trigger auto-relaxation,
        // while single-quoted intra-word apostrophes inside (query: ...) must NOT leak allowed_domains.
        assertFalse(ProtocolFallbackPolicy.isToolChoiceRefusal(
            new ApiException("400 invalid_request_error: Invalid 'tool_choice': unsupported tool 'web_search' for gpt-5 (unsupported parameter: 'temperature')", 400), req),
            "Explicit unsupported parameter 'temperature' with tool_choice + gpt-5 must NOT poison webSearchToolChoiceUnsupported");
        assertFalse(ProtocolFallbackPolicy.isToolChoiceRefusal(
            new ApiException("400 invalid_request_error: With tool_choice 'web_search', parameter 'temperature' is not supported", 400), req),
            "Parameter 'temperature' not supported with tool_choice must NOT poison webSearchToolChoiceUnsupported");
        assertFalse(ProtocolFallbackPolicy.isToolChoiceRefusal(
            new ApiException("400 invalid_request_error: With tool_choice 'StructuredOutput', parameter 'temperature' is not supported", 400), structuredReq),
            "Parameter 'temperature' not supported with StructuredOutput tool_choice must NOT poison toolChoiceUnsupported");
        assertTrue(ProtocolFallbackPolicy.isToolChoiceRefusal(
            new ApiException("400 invalid_request_error: Forced tool_choice is not supported when reasoning_effort is set", 400), req),
            "Genuine tool_choice refusal conditioned on reasoning_effort must still trigger auto-relaxation");
        assertTrue(ProtocolFallbackPolicy.isToolChoiceRefusal(
            new ApiException("400 invalid_request_error: Forced tool_choice is not supported for this model (query: 'it's a) allowed_domains')", 400), req),
            "Single-quoted (query: 'it's a) allowed_domains') must NOT leak allowed_domains");
        assertTrue(ProtocolFallbackPolicy.isToolChoiceRefusal(
            new ApiException("400 invalid_request_error: Forced tool_choice is not supported for this model (query: \\'it\\'s a) allowed_domains\\')", 400), req),
            "Escaped single-quoted (query: \\'it\\'s a) allowed_domains\\') must NOT leak allowed_domains");

        // Round 24 #1, #2, #3: symmetric stream/param rejection forms, inner raw quotes inside \'...\', and non-reasoning / reasoning_effort.
        assertFalse(ProtocolFallbackPolicy.isToolChoiceRefusal(
            new ApiException("400 invalid_request_error: With tool_choice 'StructuredOutput', 'stream' parameter is not supported", 400), structuredReq),
            "'stream' parameter is not supported must NOT poison toolChoiceUnsupported");
        assertFalse(ProtocolFallbackPolicy.isToolChoiceRefusal(
            new ApiException("400 invalid_request_error: With tool_choice 'web_search', 'stream' cannot be used", 400), req),
            "'stream' cannot be used must NOT poison webSearchToolChoiceUnsupported");
        assertFalse(ProtocolFallbackPolicy.isToolChoiceRefusal(
            new ApiException("400 invalid_request_error: With tool_choice 'web_search', stream cannot be used", 400), req),
            "stream cannot be used must NOT poison webSearchToolChoiceUnsupported");
        assertFalse(ProtocolFallbackPolicy.isToolChoiceRefusal(
            new ApiException("400 invalid_request_error: Invalid 'tool_choice': unsupported tool 'web_search' for gpt-5 (unsupported 'temperature' parameter)", 400), req),
            "unsupported 'temperature' parameter must NOT poison webSearchToolChoiceUnsupported");
        assertFalse(ProtocolFallbackPolicy.isToolChoiceRefusal(
            new ApiException("400 invalid_request_error: Invalid 'tool_choice': unsupported tool 'web_search' (invalid reasoning_effort='bogus')", 400), req),
            "invalid reasoning_effort must NOT poison webSearchToolChoiceUnsupported");
        assertFalse(ProtocolFallbackPolicy.isToolChoiceRefusal(
            new ApiException("400 invalid_request_error: Invalid value for 'tool_choice': type 'web_search' is not supported for non-reasoning models", 400), req),
            "type 'web_search' not supported for non-reasoning models belongs to WebSearchGate, not tool_choice relaxation");
        assertTrue(ProtocolFallbackPolicy.isToolChoiceRefusal(
            new ApiException("400 invalid_request_error: Forced tool_choice is not supported for this model (query: \\'say 'hi) allowed_domains'\\')", 400), req),
            "Raw single quotes inside \\'...\\' escaped (query: ...) must NOT leak allowed_domains");

        // Round 25 #1: unquoted 'stream parameter is invalid' & 'stream: not supported' must NOT poison toolChoiceUnsupported.
        assertFalse(ProtocolFallbackPolicy.isToolChoiceRefusal(
            new ApiException("400 invalid_request_error: With tool_choice 'StructuredOutput', stream parameter is invalid", 400), structuredReq),
            "Unquoted 'stream parameter is invalid' must NOT poison toolChoiceUnsupported");
        assertFalse(ProtocolFallbackPolicy.isToolChoiceRefusal(
            new ApiException("400 invalid_request_error: With tool_choice 'web_search', stream: not supported", 400), req),
            "Colon-delimited 'stream: not supported' must NOT poison webSearchToolChoiceUnsupported");

        // Round 26 #1 & #2: transposed 'parameter/field/option stream is invalid' and 7 -> 3 backslash depth fallback in (query: ...).
        assertFalse(ProtocolFallbackPolicy.isToolChoiceRefusal(
            new ApiException("400 invalid_request_error: With tool_choice 'StructuredOutput', parameter stream is invalid", 400), structuredReq),
            "Transposed 'parameter stream is invalid' must NOT poison toolChoiceUnsupported");
        assertFalse(ProtocolFallbackPolicy.isToolChoiceRefusal(
            new ApiException("400 invalid_request_error: Invalid 'tool_choice': unsupported tool 'web_search' (parameter stream is invalid)", 400), req),
            "Transposed 'parameter stream is invalid' with tool_choice must NOT poison webSearchToolChoiceUnsupported");
        assertTrue(ProtocolFallbackPolicy.isToolChoiceRefusal(
            new ApiException("400 invalid_request_error: Forced tool_choice is not supported for this model (query: c:\\\\\\\\\\\\\\\"a) allowed_domains\\\\\\\")", 400), req),
            "2-level escaped JSON backslash-prefixed (query: ...) (7 -> 3) must NOT leak allowed_domains");

        // Round 27 #1: colon-delimited field/parameter: stream is invalid, 'invalid value for parameter', and '<param> must be ...'.
        assertFalse(ProtocolFallbackPolicy.isToolChoiceRefusal(
            new ApiException("400 invalid_request_error: With tool_choice 'StructuredOutput', field: stream is invalid", 400), structuredReq),
            "Colon-delimited 'field: stream is invalid' must NOT poison toolChoiceUnsupported");
        assertFalse(ProtocolFallbackPolicy.isToolChoiceRefusal(
            new ApiException("400 invalid_request_error: Invalid 'tool_choice': unsupported tool 'web_search' for gpt-5 (parameter: stream is invalid)", 400), req),
            "Colon-delimited 'parameter: stream is invalid' must NOT poison webSearchToolChoiceUnsupported");
        assertFalse(ProtocolFallbackPolicy.isToolChoiceRefusal(
            new ApiException("400 invalid_request_error: Invalid 'tool_choice': unsupported tool 'web_search' for gpt-5 (invalid value for parameter 'temperature')", 400), req),
            "Two-token 'invalid value for parameter temperature' must NOT poison webSearchToolChoiceUnsupported");
        assertFalse(ProtocolFallbackPolicy.isToolChoiceRefusal(
            new ApiException("400 invalid_request_error: Invalid 'tool_choice' request: invalid value for parameter 'stream'", 400), req),
            "Two-token 'invalid value for parameter stream' must NOT poison webSearchToolChoiceUnsupported");
        assertFalse(ProtocolFallbackPolicy.isToolChoiceRefusal(
            new ApiException("400 invalid_request_error: Invalid 'tool_choice': unsupported tool 'web_search' for gpt-5 (max_tokens must be <= 4096)", 400), req),
            "'max_tokens must be <= 4096' must NOT poison webSearchToolChoiceUnsupported");
        assertFalse(ProtocolFallbackPolicy.isToolChoiceRefusal(
            new ApiException("400 invalid_request_error: Invalid 'tool_choice' request: temperature must be 1 with thinking", 400), req),
            "'temperature must be 1 with thinking' must NOT poison webSearchToolChoiceUnsupported");

        // Round 28 #1 & #4: findBalancedParenEnd closing boundary and invalid parameter value / must not exceed.
        assertTrue(ProtocolFallbackPolicy.isToolChoiceRefusal(
            new ApiException("400 invalid_request_error: Forced tool_choice is not supported for this model (query: c:\\\\\\\"say \\\\\\\"hi) allowed_domains\\\")", 400), req),
            "findBalancedParenEnd closing boundary must prevent leaking allowed_domains on inner \\\\\\\"hi)");
        assertFalse(ProtocolFallbackPolicy.isToolChoiceRefusal(
            new ApiException("400 invalid_request_error: Invalid 'tool_choice': unsupported tool 'web_search' for gpt-5 (invalid parameter value for 'temperature')", 400), req),
            "'invalid parameter value for temperature' must NOT poison webSearchToolChoiceUnsupported");
        assertFalse(ProtocolFallbackPolicy.isToolChoiceRefusal(
            new ApiException("400 invalid_request_error: Forced tool_choice is not supported (invalid parameter value for 'stream')", 400), req),
            "'invalid parameter value for stream' must NOT poison webSearchToolChoiceUnsupported");
        assertFalse(ProtocolFallbackPolicy.isToolChoiceRefusal(
            new ApiException("400 invalid_request_error: Invalid 'tool_choice': unsupported tool 'web_search' for gpt-5 (max_tokens must not exceed 4096)", 400), req),
            "'max_tokens must not exceed 4096' must NOT poison webSearchToolChoiceUnsupported");

        // Round 29 #3: colon-delimited 'invalid value for parameter: stream' and 'invalid parameter value: temperature|stream'.
        assertFalse(ProtocolFallbackPolicy.isToolChoiceRefusal(
            new ApiException("400 invalid_request_error: Invalid 'tool_choice': unsupported tool 'web_search' for gpt-5 (invalid value for parameter: 'stream')", 400), req),
            "'invalid value for parameter: stream' must NOT poison webSearchToolChoiceUnsupported");
        assertFalse(ProtocolFallbackPolicy.isToolChoiceRefusal(
            new ApiException("400 invalid_request_error: Invalid 'tool_choice': unsupported tool 'web_search' for gpt-5 (invalid parameter value: 'temperature')", 400), req),
            "'invalid parameter value: temperature' must NOT poison webSearchToolChoiceUnsupported");
        assertFalse(ProtocolFallbackPolicy.isToolChoiceRefusal(
            new ApiException("400 invalid_request_error: Invalid 'tool_choice': unsupported tool 'web_search' for gpt-5 (invalid parameter value: 'stream')", 400), req),
            "'invalid parameter value: stream' must NOT poison webSearchToolChoiceUnsupported");

        // Round 30 #1: '<param> value is invalid / must be ...' must NOT poison toolChoiceUnsupported / webSearchToolChoiceUnsupported.
        assertFalse(ProtocolFallbackPolicy.isToolChoiceRefusal(
            new ApiException("400 invalid_request_error: Invalid 'tool_choice': unsupported tool 'web_search' for gpt-5 (temperature value is invalid)", 400), req),
            "'temperature value is invalid' must NOT poison webSearchToolChoiceUnsupported");
        assertFalse(ProtocolFallbackPolicy.isToolChoiceRefusal(
            new ApiException("400 invalid_request_error: Invalid 'tool_choice': unsupported tool 'web_search' for gpt-5 (max_tokens value must be <= 4096)", 400), req),
            "'max_tokens value must be <= 4096' must NOT poison webSearchToolChoiceUnsupported");
        assertFalse(ProtocolFallbackPolicy.isToolChoiceRefusal(
            new ApiException("400 invalid_request_error: Invalid 'tool_choice': unsupported tool 'web_search' for gpt-5 (reasoning_effort value is invalid)", 400), req),
            "'reasoning_effort value is invalid' must NOT poison webSearchToolChoiceUnsupported");
        assertFalse(ProtocolFallbackPolicy.isToolChoiceRefusal(
            new ApiException("400 invalid_request_error: Invalid 'tool_choice': unsupported tool 'web_search' for gpt-5 (stream value is invalid)", 400), req),
            "'stream value is invalid' must NOT poison webSearchToolChoiceUnsupported");
        assertFalse(ProtocolFallbackPolicy.isToolChoiceRefusal(
            new ApiException("400 invalid_request_error: Invalid 'tool_choice': unsupported tool 'StructuredOutput' for gpt-5 (temperature value is invalid)", 400), structuredReq),
            "'temperature value is invalid' with StructuredOutput must NOT poison toolChoiceUnsupported");

        // Round 20 #3: Primary loop must NOT permanently commit webSearchToolChoiceUnsupported when relaxed retry also fails.
        CustomModelConfig unverifiedCfg = new CustomModelConfig(
            "my-unverified-tc", ModelApiProtocol.OPENAI_RESPONSES, "https://proxy.example.com/v1", "sk-test", Map.of());
        AtomicInteger unverifiedCallCount = new AtomicInteger();
        List<CreateMessageRequest.ToolChoice> unverifiedChoices = new ArrayList<>();
        LlmClient unverifiedClient = new LlmClient() {
            @Override
            public ApiMessage createMessage(CreateMessageRequest request) {
                unverifiedChoices.add(request.toolChoice());
                int callNo = unverifiedCallCount.incrementAndGet();
                if (callNo == 1) {
                    throw new ApiException("400 - forced tool_choice is not supported on this request", 400);
                }
                if (callNo == 2) {
                    throw new ApiException("400 - upstream request failed even with tool_choice=auto", 400);
                }
                return new ApiMessage("msg_unverified_ok", "message", "assistant",
                    List.of(new TextBlock("ok")), "my-unverified-tc", "end_turn", null, Usage.EMPTY);
            }
            @Override public Iterator<StreamEvent> createMessageStream(CreateMessageRequest r) { return List.<StreamEvent>of().iterator(); }
            @Override public String getModel() { return "my-unverified-tc"; }
        };
        CustomModelRoutingClient unverifiedRouter = new CustomModelRoutingClient(
            unverifiedClient,
            name -> Strings.CS.equals("my-unverified-tc", name) ? Optional.of(unverifiedCfg) : Optional.empty(),
            _ -> unverifiedClient);
        CreateMessageRequest unverifiedReq = CreateMessageRequest.builder()
            .model("my-unverified-tc")
            .messages(List.of(new CreateMessageRequest.RequestMessage("user", "search")))
            .tools(List.of(CreateMessageRequest.ToolDefinition.serverTool(
                "web_search_20250305", "web_search", 8, null, null)))
            .toolChoice(CreateMessageRequest.ToolChoice.forTool("web_search"))
            .build();
        assertThrows(ApiException.class, () -> unverifiedRouter.createMessage(unverifiedReq));
        assertEquals("msg_unverified_ok", unverifiedRouter.createMessage(unverifiedReq).id());
        assertEquals(3, unverifiedChoices.size());
        assertEquals("tool", unverifiedChoices.get(2).type(),
            "Failed auto-retry must NOT permanently poison webSearchToolChoiceUnsupported for subsequent calls");
    }

    @Test
    void customModelRoutingClientExposesNormalizedAndLearnedProtocolAfterWrongEndpointFallback() {
        CustomModelConfig chatCfg = new CustomModelConfig(
            "my-codex", ModelApiProtocol.OPENAI_CHAT, "https://proxy.example.com/v1", "sk-test", Map.of());

        LlmClient chatClient = new LlmClient() {
            @Override
            public ApiMessage createMessage(CreateMessageRequest request) {
                throw new ApiException(
                    "OpenAI API error: 400 - This model is only supported in /v1/responses", 400);
            }

            @Override
            public Iterator<StreamEvent> createMessageStream(CreateMessageRequest request) {
                return List.<StreamEvent>of().iterator();
            }

            @Override
            public String getModel() {
                return "my-codex";
            }
        };
        LlmClient responsesClient = new LlmClient() {
            @Override
            public ApiMessage createMessage(CreateMessageRequest request) {
                return new ApiMessage("msg_resp", "message", "assistant",
                    List.of(new TextBlock("ok")), "my-codex", "end_turn", null, Usage.EMPTY);
            }

            @Override
            public Iterator<StreamEvent> createMessageStream(CreateMessageRequest request) {
                return List.<StreamEvent>of().iterator();
            }

            @Override
            public String getModel() {
                return "my-codex";
            }
        };

        CustomModelRoutingClient routingClient = new CustomModelRoutingClient(
            chatClient,
            name -> Strings.CS.equals("my-codex", name) ? Optional.of(chatCfg) : Optional.empty(),
            cfg -> cfg.protocol() == ModelApiProtocol.OPENAI_RESPONSES ? responsesClient : chatClient);

        assertEquals(Optional.of(ModelApiProtocol.OPENAI_CHAT),
            routingClient.resolveEffectiveProtocol("my-codex[1m]"),
            "Should strip [1m] suffix when resolving configured protocol");
        assertEquals(Optional.of("https://proxy.example.com/v1"),
            routingClient.resolveEffectiveBaseUrl("my-codex[1m]"),
            "Should strip [1m] suffix when resolving configured baseUrl");

        ApiMessage response = routingClient.createMessage(CreateMessageRequest.builder()
            .model("my-codex[1m]")
            .messages(List.of(new CreateMessageRequest.RequestMessage("user", "hello")))
            .build());
        assertEquals("msg_resp", response.id());

        assertEquals(Optional.of(ModelApiProtocol.OPENAI_RESPONSES),
            routingClient.resolveEffectiveProtocol("my-codex[1m]"),
            "After WrongEndpoint fallback, resolveEffectiveProtocol must reflect learned OPENAI_RESPONSES");

        CustomModelConfig solCfg = new CustomModelConfig(
            "gpt-5.6-sol", ModelApiProtocol.OPENAI_RESPONSES, "https://proxy.example.com/v1", "sk-test", Map.of());
        CustomModelRoutingClient solRouter = new CustomModelRoutingClient(
            chatClient,
            name -> Strings.CS.equals("gpt-5.6-sol", name) ? Optional.of(solCfg) : Optional.empty(),
            _ -> responsesClient);
        assertEquals(Optional.of(ModelApiProtocol.OPENAI_RESPONSES),
            solRouter.resolveEffectiveProtocol("sol"),
            "Built-in alias 'sol' must resolve to gpt-5.6-sol in CustomModelRoutingClient");
        assertEquals(Optional.of(ModelApiProtocol.OPENAI_RESPONSES),
            solRouter.resolveEffectiveProtocol("sol[1m]"),
            "Context-tagged alias 'sol[1m]' must also resolve to gpt-5.6-sol in CustomModelRoutingClient");

        // Round 12 #5: WrongEndpoint fallback to Responses followed by tool_choice refusal must retry with auto and learn protocol.
        CustomModelConfig wrongProtoCfg = new CustomModelConfig(
            "my-reasoning", ModelApiProtocol.ANTHROPIC, "https://proxy.example.com/v1", "sk-test", Map.of());
        List<CreateMessageRequest.ToolChoice> altChoices = new ArrayList<>();
        LlmClient wrongProtoAnthropic = new LlmClient() {
            @Override
            public ApiMessage createMessage(CreateMessageRequest request) {
                throw new ApiException("400 - This model is only supported in /v1/responses", 400);
            }
            @Override public Iterator<StreamEvent> createMessageStream(CreateMessageRequest r) { return List.<StreamEvent>of().iterator(); }
            @Override public String getModel() { return "my-reasoning"; }
        };
        LlmClient altResponses = new LlmClient() {
            @Override
            public ApiMessage createMessage(CreateMessageRequest request) {
                altChoices.add(request.toolChoice());
                if (request.toolChoice() != null && Strings.CS.equals("tool", request.toolChoice().type())) {
                    throw new ApiException("OpenAI Responses API error: 400 - tool_choice is not supported for this model", 400);
                }
                return new ApiMessage("msg_cross_proto_ok", "message", "assistant",
                    List.of(new TextBlock("ok")), "my-reasoning", "end_turn", null, Usage.EMPTY);
            }
            @Override public Iterator<StreamEvent> createMessageStream(CreateMessageRequest r) { return List.<StreamEvent>of().iterator(); }
            @Override public String getModel() { return "my-reasoning"; }
        };
        CustomModelRoutingClient crossProtoRouter = new CustomModelRoutingClient(
            wrongProtoAnthropic,
            name -> Strings.CS.equals("my-reasoning", name) ? Optional.of(wrongProtoCfg) : Optional.empty(),
            cfg -> cfg.protocol() == ModelApiProtocol.OPENAI_RESPONSES ? altResponses : wrongProtoAnthropic);
        ApiMessage crossResp = crossProtoRouter.createMessage(CreateMessageRequest.builder()
            .model("my-reasoning")
            .messages(List.of(new CreateMessageRequest.RequestMessage("user", "search")))
            .tools(List.of(CreateMessageRequest.ToolDefinition.serverTool(
                "web_search_20250305", "web_search", 8, null, null)))
            .toolChoice(CreateMessageRequest.ToolChoice.forTool("web_search"))
            .build());
        assertEquals("msg_cross_proto_ok", crossResp.id());
        assertEquals(2, altChoices.size(), "Expected forced-tool attempt + auto retry on fallback protocol");
        assertEquals("auto", altChoices.getLast().type());
        assertEquals(Optional.of(ModelApiProtocol.OPENAI_RESPONSES),
            crossProtoRouter.resolveEffectiveProtocol("my-reasoning"),
            "Protocol fallback recovered via tool_choice auto-relaxation must still learn OPENAI_RESPONSES");

        // Round 13 #3: Abandoned fallback protocol refusing tool_choice must NOT poison capability set of final winning protocol.
        CustomModelConfig abandonedCfg = new CustomModelConfig(
            "my-fallback-clean", ModelApiProtocol.ANTHROPIC, "https://proxy.example.com/v1", "sk-test", Map.of());
        List<CreateMessageRequest.ToolChoice> chatSeenChoices = new ArrayList<>();
        LlmClient abandonedAnthropic = new LlmClient() {
            @Override
            public ApiMessage createMessage(CreateMessageRequest request) {
                throw new ApiException("400 - does not support this protocol", 400);
            }
            @Override public Iterator<StreamEvent> createMessageStream(CreateMessageRequest r) { return List.<StreamEvent>of().iterator(); }
            @Override public String getModel() { return "my-fallback-clean"; }
        };
        LlmClient abandonedResponses = new LlmClient() {
            @Override
            public ApiMessage createMessage(CreateMessageRequest request) {
                if (request.toolChoice() != null && Strings.CS.equals("tool", request.toolChoice().type())) {
                    throw new ApiException("400 - tool_choice is not supported for this model", 400);
                }
                throw new ApiException("400 - use /v1/chat/completions", 400);
            }
            @Override public Iterator<StreamEvent> createMessageStream(CreateMessageRequest r) { return List.<StreamEvent>of().iterator(); }
            @Override public String getModel() { return "my-fallback-clean"; }
        };
        LlmClient winningChat = new LlmClient() {
            @Override
            public ApiMessage createMessage(CreateMessageRequest request) {
                chatSeenChoices.add(request.toolChoice());
                return new ApiMessage("msg_chat_win", "message", "assistant",
                    List.of(new TextBlock("ok")), "my-fallback-clean", "end_turn", null, Usage.EMPTY);
            }
            @Override public Iterator<StreamEvent> createMessageStream(CreateMessageRequest r) { return List.<StreamEvent>of().iterator(); }
            @Override public String getModel() { return "my-fallback-clean"; }
        };
        CustomModelRoutingClient abandonedRouter = new CustomModelRoutingClient(
            abandonedAnthropic,
            name -> Strings.CS.equals("my-fallback-clean", name) ? Optional.of(abandonedCfg) : Optional.empty(),
            cfg -> switch (cfg.protocol()) {
                case OPENAI_RESPONSES -> abandonedResponses;
                case OPENAI_CHAT -> winningChat;
                default -> abandonedAnthropic;
            });
        CreateMessageRequest forcedFnReq = CreateMessageRequest.builder()
            .model("my-fallback-clean")
            .messages(List.of(new CreateMessageRequest.RequestMessage("user", "extract")))
            .tools(List.of(new CreateMessageRequest.ToolDefinition(
                "StructuredOutput", "Emit JSON", JsonUtils.getMapper().createObjectNode().put("type", "object"))))
            .toolChoice(CreateMessageRequest.ToolChoice.forTool("StructuredOutput"))
            .build();
        assertEquals("msg_chat_win", abandonedRouter.createMessage(forcedFnReq).id());
        abandonedRouter.createMessage(forcedFnReq);
        assertEquals(2, chatSeenChoices.size());
        assertEquals("tool", chatSeenChoices.getFirst().type(),
            "Abandoned OPENAI_RESPONSES tool_choice refusal must NOT poison winning OPENAI_CHAT protocol");
        assertEquals("tool", chatSeenChoices.getLast().type(),
            "Subsequent call on learned OPENAI_CHAT protocol must retain forced tool_choice");

        // Round 14 #4: Attempt-0 tool_choice refusal on misconfigured ANTHROPIC must NOT poison fallback OPENAI_RESPONSES.
        CustomModelConfig misconfiguredCfg = new CustomModelConfig(
            "my-proto-scoped", ModelApiProtocol.ANTHROPIC, "https://proxy.example.com/v1", "sk-test", Map.of());
        List<CreateMessageRequest.ToolChoice> responsesSeenChoices = new ArrayList<>();
        LlmClient misconfiguredAnthropic = new LlmClient() {
            @Override
            public ApiMessage createMessage(CreateMessageRequest request) {
                if (request.toolChoice() != null && Strings.CS.equals("tool", request.toolChoice().type())) {
                    throw new ApiException("400 - forced tool_choice is not supported on this endpoint", 400);
                }
                throw new ApiException("400 - does not support this protocol; use /v1/responses", 400);
            }
            @Override public Iterator<StreamEvent> createMessageStream(CreateMessageRequest r) { return List.<StreamEvent>of().iterator(); }
            @Override public String getModel() { return "my-proto-scoped"; }
        };
        LlmClient cleanResponses = new LlmClient() {
            @Override
            public ApiMessage createMessage(CreateMessageRequest request) {
                responsesSeenChoices.add(request.toolChoice());
                return new ApiMessage("msg_resp_clean", "message", "assistant",
                    List.of(new TextBlock("ok")), "my-proto-scoped", "end_turn", null, Usage.EMPTY);
            }
            @Override public Iterator<StreamEvent> createMessageStream(CreateMessageRequest r) { return List.<StreamEvent>of().iterator(); }
            @Override public String getModel() { return "my-proto-scoped"; }
        };
        CustomModelRoutingClient scopedProtoRouter = new CustomModelRoutingClient(
            misconfiguredAnthropic,
            name -> Strings.CS.equals("my-proto-scoped", name) ? Optional.of(misconfiguredCfg) : Optional.empty(),
            cfg -> cfg.protocol() == ModelApiProtocol.OPENAI_RESPONSES ? cleanResponses : misconfiguredAnthropic);
        CreateMessageRequest scopedForcedReq = CreateMessageRequest.builder()
            .model("my-proto-scoped")
            .messages(List.of(new CreateMessageRequest.RequestMessage("user", "extract")))
            .tools(List.of(new CreateMessageRequest.ToolDefinition(
                "StructuredOutput", "Emit JSON", JsonUtils.getMapper().createObjectNode().put("type", "object"))))
            .toolChoice(CreateMessageRequest.ToolChoice.forTool("StructuredOutput"))
            .build();
        assertEquals("msg_resp_clean", scopedProtoRouter.createMessage(scopedForcedReq).id());
        assertEquals("tool", responsesSeenChoices.getFirst().type(),
            "Attempt-0 tool_choice refusal on misconfigured ANTHROPIC must NOT downgrade fallback OPENAI_RESPONSES");
    }

    @Test
    void openAiResponsesNormalizesUrlFormattedAllowedDomainsAndCapsAt100() {
        List<String> rawDomains = new ArrayList<>();
        rawDomains.add("https://docs.oracle.com:secret@evil.com/");
        rawDomains.add("https://www.Docs.Oracle.com:443/en/java/");
        rawDomains.add("*.openjdk.org.");
        rawDomains.add("docs.oracle.com");
        for (int i = 0; i < 110; i++) {
            rawDomains.add("site" + i + ".example.org");
        }
        CreateMessageRequest req = CreateMessageRequest.builder()
            .model("gpt-4.1")
            .maxTokens(4096)
            .messages(List.of(new CreateMessageRequest.RequestMessage("user", "Java 25")))
            .tools(List.of(CreateMessageRequest.ToolDefinition.serverTool(
                "web_search_20250305", "web_search", 8, rawDomains, null)))
            .build();

        ObjectNode body = OpenAiResponsesClient.buildResponsesRequestNode(
            req, "gpt-4.1", true, "https://api.openai.com/v1", false);
        JsonNode allowed = body.path("tools").get(0).path("filters").path("allowed_domains");
        assertEquals(100, allowed.size(), "OpenAI Responses filters.allowed_domains must cap at 100 entries");
        assertEquals("docs.oracle.com", allowed.get(0).asText(), "Must strip scheme, www., port, and path");
        assertEquals("openjdk.org", allowed.get(1).asText(), "Must strip leading wildcard *. and trailing dot");
        assertEquals("site0.example.org", allowed.get(2).asText(), "Must deduplicate normalized domains");
        assertEquals("", OpenAiResponsesClient.normalizeFilterDomain("https://docs.oracle.com:secret@evil.com/"),
            "Userinfo @host URL must be rejected instead of spoofing userinfo as domain");
        assertEquals("oracle.com", OpenAiResponsesClient.normalizeFilterDomain("\uff57\uff57\uff57.oracle.com"),
            "Fullwidth www. prefix must be stripped after IDN.toASCII");
        assertEquals("", OpenAiResponsesClient.normalizeFilterDomain("a.-b.com"),
            "IDN.USE_STD3_ASCII_RULES must reject label-leading hyphen");
        assertEquals("", OpenAiResponsesClient.normalizeFilterDomain("a.b-.com"),
            "IDN.USE_STD3_ASCII_RULES must reject label-trailing hyphen");
        // Round 21 #5: non-numeric or out-of-range :port suffixes must fail closed.
        assertEquals("", OpenAiResponsesClient.normalizeFilterDomain("docs.oracle.com:notaport"),
            "Non-numeric :port suffix must fail closed instead of stripping");
        assertEquals("", OpenAiResponsesClient.normalizeFilterDomain("docs.oracle.com:"),
            "Empty :port suffix must fail closed");
        assertEquals("", OpenAiResponsesClient.normalizeFilterDomain("docs.oracle.com:0"),
            "Port 0 must fail closed");
        assertEquals("", OpenAiResponsesClient.normalizeFilterDomain("docs.oracle.com:65536"),
            "Port > 65535 must fail closed");
    }

    @Test
    void openAiResponsesResetsErrorAcrossCallsHandlesStatusFailedAndPreviewUnaryCitations() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(new MockResponse.Builder().code(200)
                .addHeader("Content-Type", "text/event-stream")
                .body("""
                    event: response.created
                    data: {"type":"response.created","response":{"id":"resp_recover","model":"gpt-5-codex"}}

                    event: response.output_item.done
                    data: {"type":"response.output_item.done","output_index":0,"item":{"type":"web_search_call","id":"ws_1","status":"failed","error":{"code":"search_unavailable","message":"transient"}}}

                    event: response.output_item.done
                    data: {"type":"response.output_item.done","output_index":1,"item":{"type":"web_search_call","id":"ws_2","status":"completed","action":{"type":"search","query":"java 25"}}}

                    event: response.output_text.annotation.added
                    data: {"type":"response.output_text.annotation.added","output_index":2,"annotation":{"type":"url_citation","url":"https://openjdk.org/projects/jdk/25/","title":"JDK 25"}}

                    event: response.completed
                    data: {"type":"response.completed","response":{"id":"resp_recover","model":"gpt-5-codex","status":"completed","usage":{"input_tokens":10,"output_tokens":8}}}

                    """).build());
            server.enqueue(new MockResponse.Builder().code(200)
                .addHeader("Content-Type", "text/event-stream")
                .body("""
                    event: response.created
                    data: {"type":"response.created","response":{"id":"resp_fail","model":"gpt-5-codex"}}

                    event: response.output_item.done
                    data: {"type":"response.output_item.done","output_index":0,"item":{"type":"web_search_call","id":"ws_fail","status":"failed"}}

                    event: response.completed
                    data: {"type":"response.completed","response":{"id":"resp_fail","model":"gpt-5-codex","status":"completed","usage":{"input_tokens":10,"output_tokens":2}}}

                    """).build());
            server.start();

            OpenAiResponsesClient client = new OpenAiResponsesClient(new ApiConfig.OpenAiConfig(
                "sk-test", "gpt-5-codex", server.url("/v1").toString(), ModelApiProtocol.OPENAI_RESPONSES, Map.of()));
            CreateMessageRequest req = CreateMessageRequest.builder()
                .model("gpt-5-codex")
                .messages(List.of(new CreateMessageRequest.RequestMessage("user", "java 25")))
                .tools(List.of(CreateMessageRequest.ToolDefinition.serverTool(
                    "web_search_20250305", "web_search", 8, null, null)))
                .stream(true)
                .build();

            List<StreamEvent> recovered = new ArrayList<>();
            client.createMessageStream(req).forEachRemaining(recovered::add);
            WebSearchToolResultBlock wsOk = recovered.stream()
                .filter(StreamEvent.ContentBlockStart.class::isInstance)
                .map(e -> ((StreamEvent.ContentBlockStart) e).contentBlock())
                .filter(WebSearchToolResultBlock.class::isInstance)
                .map(WebSearchToolResultBlock.class::cast)
                .findFirst().orElseThrow();
            assertEquals("ws_2", wsOk.toolUseId());
            assertNull(wsOk.errorCode(), "Subsequent successful web_search_call must clear prior error");
            assertEquals(1, wsOk.content().size());

            List<StreamEvent> failed = new ArrayList<>();
            client.createMessageStream(req).forEachRemaining(failed::add);
            WebSearchToolResultBlock wsErr = failed.stream()
                .filter(StreamEvent.ContentBlockStart.class::isInstance)
                .map(e -> ((StreamEvent.ContentBlockStart) e).contentBlock())
                .filter(WebSearchToolResultBlock.class::isInstance)
                .map(WebSearchToolResultBlock.class::cast)
                .findFirst().orElseThrow();
            assertTrue(StringUtils.isNotBlank(wsErr.errorCode()),
                "status=failed web_search_call without explicit error field must produce errorCode");
        }

        String previewUnary = """
            {
              "id": "resp_preview",
              "model": "gpt-4.1",
              "status": "completed",
              "output": [
                {"type": "web_search_preview_call", "id": "wsp_1", "status": "completed", "action": {"type": "search", "query": "java 25"}},
                {"type": "message", "role": "assistant", "content": [
                  {"type": "output_text", "text": "Java 25", "annotations": [
                    {"type": "url_citation", "url": "https://openjdk.org/projects/jdk/25/", "title": "JDK 25"}
                  ]}
                ]}
              ]
            }
            """;
        ApiMessage msg = OpenAiResponsesClient.parseResponsesBodyStatic(previewUnary, "gpt-4.1", Set.of());
        ServerToolResultBlock previewResult = msg.content().stream()
            .filter(ServerToolResultBlock.class::isInstance)
            .map(ServerToolResultBlock.class::cast)
            .findFirst().orElseThrow();
        assertEquals(1, previewResult.content().path("citations").size(),
            "Unary web_search_preview_call must also retain message-level url_citations");
    }

    @Test
    void geminiMixedGoogleSearchAndFunctionDeclarationsSetsIncludeServerSideToolInvocations() {
        ObjectNode readSchema = JsonUtils.getMapper().createObjectNode()
            .put("type", "object");
        CreateMessageRequest req = CreateMessageRequest.builder()
            .model("gemini-2.5-pro")
            .maxTokens(4096)
            .messages(List.of(new CreateMessageRequest.RequestMessage("user", "Check file and web")))
            .tools(List.of(
                CreateMessageRequest.ToolDefinition.serverTool("web_search_20250305", "web_search", 8, null, null),
                CreateMessageRequest.ToolDefinition.serverTool("code_execution_20250522", "code_execution", null, null, null),
                new CreateMessageRequest.ToolDefinition("Read", "Read file", readSchema)))
            .build();

        ObjectNode body = GeminiClient.buildGeminiRequestBody(req, "gemini-2.5-pro");
        JsonNode tools = body.path("tools");
        assertEquals(2, tools.size(), "Expected google_search + functionDeclarations only: " + body);
        assertTrue(tools.get(0).has("google_search"));
        assertEquals(1, tools.get(1).path("functionDeclarations").size(),
            "Schema-less non-search server tool must be skipped: " + body);
        assertTrue(body.path("toolConfig").path("includeServerSideToolInvocations").asBoolean(false),
            "Mixed google_search + functionDeclarations must enable toolConfig.includeServerSideToolInvocations: " + body);
        assertEquals(1, GeminiClient.countFunctionDeclarations(body),
            "Gemini trace tools_count must count functionDeclarations across all tools[] entries, not just index 0");
    }

    @Test
    void openAiResponsesPreservesCitationsWhenLaterWebSearchCallFails() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(new MockResponse.Builder().code(200)
                .addHeader("Content-Type", "text/event-stream")
                .body("""
                    event: response.created
                    data: {"type":"response.created","response":{"id":"resp_partial_fail","model":"gpt-5-codex"}}

                    event: response.output_item.done
                    data: {"type":"response.output_item.done","output_index":0,"item":{"type":"web_search_call","id":"ws_1","status":"completed","action":{"type":"search","query":"java 25"}}}

                    event: response.output_item.done
                    data: {"type":"response.output_item.done","output_index":1,"item":{"type":"web_search_call","id":"ws_2","status":"failed","error":{"code":"rate_limit","message":"quota"}}}

                    event: response.output_text.annotation.added
                    data: {"type":"response.output_text.annotation.added","output_index":2,"annotation":{"type":"url_citation","url":"https://openjdk.org/projects/jdk/25/","title":"JDK 25"}}

                    event: response.completed
                    data: {"type":"response.completed","response":{"id":"resp_partial_fail","model":"gpt-5-codex","status":"completed","usage":{"input_tokens":10,"output_tokens":8}}}

                    """).build());
            server.start();

            OpenAiResponsesClient client = new OpenAiResponsesClient(new ApiConfig.OpenAiConfig(
                "sk-test", "gpt-5-codex", server.url("/v1").toString(), ModelApiProtocol.OPENAI_RESPONSES, Map.of()));
            List<StreamEvent> events = new ArrayList<>();
            client.createMessageStream(CreateMessageRequest.builder()
                .model("gpt-5-codex")
                .messages(List.of(new CreateMessageRequest.RequestMessage("user", "java 25")))
                .tools(List.of(CreateMessageRequest.ToolDefinition.serverTool(
                    "web_search_20250305", "web_search", 8, null, null)))
                .stream(true)
                .build()).forEachRemaining(events::add);

            WebSearchToolResultBlock ws = events.stream()
                .filter(StreamEvent.ContentBlockStart.class::isInstance)
                .map(e -> ((StreamEvent.ContentBlockStart) e).contentBlock())
                .filter(WebSearchToolResultBlock.class::isInstance)
                .map(WebSearchToolResultBlock.class::cast)
                .findFirst().orElseThrow();
            assertEquals("ws_1", ws.toolUseId(),
                "When valid citations exist, WebSearchToolResultBlock must anchor to the successful call");
            assertNull(ws.errorCode(),
                "Valid citations from ws_1 must not be masked by a later failed ws_2");
            assertEquals(1, ws.content().size());
        }

        String unaryJson = """
            {
              "id": "resp_unary_partial_fail",
              "model": "gpt-5-codex",
              "status": "completed",
              "output": [
                {"type": "web_search_call", "id": "ws_1", "status": "completed", "action": {"type": "search", "query": "java 25"}},
                {"type": "web_search_call", "id": "ws_2", "status": "failed", "error": {"code": "rate_limit", "message": "quota"}},
                {"type": "message", "role": "assistant", "content": [
                  {"type": "output_text", "text": "Java 25", "annotations": [
                    {"type": "url_citation", "url": "https://openjdk.org/projects/jdk/25/", "title": "JDK 25"}
                  ]}
                ]}
              ]
            }
            """;
        ApiMessage msg = OpenAiResponsesClient.parseResponsesBodyStatic(unaryJson, "gpt-5-codex", Set.of());
        List<ServerToolResultBlock> results = msg.content().stream()
            .filter(ServerToolResultBlock.class::isInstance)
            .map(ServerToolResultBlock.class::cast)
            .toList();
        assertEquals(2, results.size());
        assertEquals(1, results.getFirst().content().path("citations").size(),
            "Unary response must attach message citations to the last non-failed web_search_call (ws_1)");
        assertFalse(results.get(1).content().has("citations"),
            "Failed ws_2 must not steal citations from successful ws_1");
    }

    @Test
    void openAiResponsesDoesNotEmitBogusCitationsWhenAllWebSearchCallsFail() throws Exception {
        String allFailedUnary = """
            {
              "id": "resp_all_fail_unary",
              "model": "gpt-5-codex",
              "status": "completed",
              "output": [
                {"type": "web_search_call", "id": "ws_fail", "status": "failed", "error": {"code": "search_unavailable", "message": "down"}},
                {"type": "message", "role": "assistant", "content": [
                  {"type": "output_text", "text": "Fallback answer", "annotations": [
                    {"type": "url_citation", "url": "https://example.com/", "title": "Example"}
                  ]}
                ]}
              ]
            }
            """;
        ApiMessage msg = OpenAiResponsesClient.parseResponsesBodyStatic(allFailedUnary, "gpt-5-codex", Set.of());
        ServerToolResultBlock unaryResult = msg.content().stream()
            .filter(ServerToolResultBlock.class::isInstance)
            .map(ServerToolResultBlock.class::cast)
            .findFirst().orElseThrow();
        assertTrue(unaryResult.isError(), "Failed web_search_call must remain isError=true");
        assertFalse(unaryResult.content().has("citations"),
            "Unary response must not attach stray url_citations when all web_search_call items failed");

        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(new MockResponse.Builder().code(200)
                .addHeader("Content-Type", "text/event-stream")
                .body("""
                    event: response.created
                    data: {"type":"response.created","response":{"id":"resp_all_fail_stream","model":"gpt-5-codex"}}

                    event: response.output_item.done
                    data: {"type":"response.output_item.done","output_index":0,"item":{"type":"web_search_call","id":"ws_fail","status":"failed","error":{"code":"search_unavailable","message":"down"}}}

                    event: response.output_text.annotation.added
                    data: {"type":"response.output_text.annotation.added","output_index":1,"annotation":{"type":"url_citation","url":"https://example.com/","title":"Example"}}

                    event: response.completed
                    data: {"type":"response.completed","response":{"id":"resp_all_fail_stream","model":"gpt-5-codex","status":"completed","usage":{"input_tokens":10,"output_tokens":4}}}

                    """).build());
            server.start();

            OpenAiResponsesClient client = new OpenAiResponsesClient(new ApiConfig.OpenAiConfig(
                "sk-test", "gpt-5-codex", server.url("/v1").toString(), ModelApiProtocol.OPENAI_RESPONSES, Map.of()));
            List<StreamEvent> events = new ArrayList<>();
            client.createMessageStream(CreateMessageRequest.builder()
                .model("gpt-5-codex")
                .messages(List.of(new CreateMessageRequest.RequestMessage("user", "java 25")))
                .tools(List.of(CreateMessageRequest.ToolDefinition.serverTool(
                    "web_search_20250305", "web_search", 8, null, null)))
                .stream(true)
                .build()).forEachRemaining(events::add);

            WebSearchToolResultBlock streamed = events.stream()
                .filter(StreamEvent.ContentBlockStart.class::isInstance)
                .map(e -> ((StreamEvent.ContentBlockStart) e).contentBlock())
                .filter(WebSearchToolResultBlock.class::isInstance)
                .map(WebSearchToolResultBlock.class::cast)
                .findFirst().orElseThrow();
            assertEquals("ws_fail", streamed.toolUseId());
            assertTrue(StringUtils.isNotBlank(streamed.errorCode()),
                "Streaming must preserve errorCode when all web_search_call items failed: " + streamed);
            assertNull(streamed.content(),
                "Streaming must not emit stray citations when all web_search_call items failed: " + streamed);
        }
    }

    @Test
    void openAiResponsesDeduplicatesMultiSearchActionSourcesAndIgnoresFailedCallSources() throws Exception {
        String multiOkUnary = """
            {
              "id": "resp_multi_ok",
              "model": "gpt-5-codex",
              "status": "completed",
              "output": [
                {"type": "web_search_call", "id": "ws_1", "status": "completed",
                 "action": {"type": "search", "query": "q1", "sources": [{"url": "https://a.example.com/", "title": "A"}]}},
                {"type": "web_search_call", "id": "ws_2", "status": "completed",
                 "action": {"type": "search", "query": "q2", "sources": [{"url": "https://b.example.com/", "title": "B"}]}},
                {"type": "message", "role": "assistant", "content": [{"type": "output_text", "text": "Summary"}]}
              ]
            }
            """;
        ApiMessage multiOkMsg = OpenAiResponsesClient.parseResponsesBodyStatic(multiOkUnary, "gpt-5-codex", Set.of());
        List<ServerToolResultBlock> multiOkResults = multiOkMsg.content().stream()
            .filter(ServerToolResultBlock.class::isInstance)
            .map(ServerToolResultBlock.class::cast)
            .toList();
        assertEquals(2, multiOkResults.size());
        assertTrue(multiOkResults.getFirst().content().path("action").path("sources").isMissingNode(),
            "Earlier completed web_search_call must strip duplicated action.sources once aggregated into ws_2: "
                + multiOkResults.getFirst().content());
        assertFalse(multiOkResults.getFirst().content().has("citations"));
        assertEquals(2, multiOkResults.get(1).content().path("citations").size(),
            "Final completed web_search_call must hold deduplicated aggregated citations [A, B]");

        String failedSourcesUnary = """
            {
              "id": "resp_failed_sources",
              "model": "gpt-5-codex",
              "status": "completed",
              "output": [
                {"type": "web_search_call", "id": "ws_1", "status": "failed",
                 "error": {"code": "search_failed", "message": "upstream err"},
                 "action": {"type": "search", "query": "bad", "sources": [{"url": "https://bad.example.com/", "title": "Bad"}]}},
                {"type": "web_search_call", "id": "ws_2", "status": "completed",
                 "action": {"type": "search", "query": "good", "sources": [{"url": "https://good.example.com/", "title": "Good"}]}},
                {"type": "message", "role": "assistant", "content": [{"type": "output_text", "text": "Good summary"}]}
              ]
            }
            """;
        ApiMessage failedSourcesMsg = OpenAiResponsesClient.parseResponsesBodyStatic(
            failedSourcesUnary, "gpt-5-codex", Set.of());
        List<ServerToolResultBlock> failedSourcesResults = failedSourcesMsg.content().stream()
            .filter(ServerToolResultBlock.class::isInstance)
            .map(ServerToolResultBlock.class::cast)
            .toList();
        JsonNode unaryCitations = failedSourcesResults.get(1).content().path("citations");
        assertEquals(1, unaryCitations.size(),
            "Unary citations must exclude action.sources from failed ws_1: " + unaryCitations);
        assertEquals("https://good.example.com/", unaryCitations.get(0).path("url").asText());

        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(new MockResponse.Builder().code(200)
                .addHeader("Content-Type", "text/event-stream")
                .body("""
                    event: response.created
                    data: {"type":"response.created","response":{"id":"resp_failed_sources_sse","model":"gpt-5-codex"}}

                    event: response.output_item.done
                    data: {"type":"response.output_item.done","output_index":0,"item":{"type":"web_search_call","id":"ws_1","status":"failed","error":{"code":"search_failed","message":"upstream err"},"action":{"type":"search","query":"bad","sources":[{"url":"https://bad.example.com/","title":"Bad"}]}}}

                    event: response.output_item.done
                    data: {"type":"response.output_item.done","output_index":1,"item":{"type":"web_search_call","id":"ws_2","status":"completed","action":{"type":"search","query":"good","sources":[{"url":"https://good.example.com/","title":"Good"}]}}}

                    event: response.completed
                    data: {"type":"response.completed","response":{"id":"resp_failed_sources_sse","model":"gpt-5-codex","status":"completed","usage":{"input_tokens":10,"output_tokens":4}}}

                    """).build());
            server.start();

            OpenAiResponsesClient client = new OpenAiResponsesClient(new ApiConfig.OpenAiConfig(
                "sk-test", "gpt-5-codex", server.url("/v1").toString(), ModelApiProtocol.OPENAI_RESPONSES, Map.of()));
            List<StreamEvent> events = new ArrayList<>();
            client.createMessageStream(CreateMessageRequest.builder()
                .model("gpt-5-codex")
                .messages(List.of(new CreateMessageRequest.RequestMessage("user", "java 25")))
                .tools(List.of(CreateMessageRequest.ToolDefinition.serverTool(
                    "web_search_20250305", "web_search", 8, null, null)))
                .stream(true)
                .build()).forEachRemaining(events::add);

            WebSearchToolResultBlock streamed = events.stream()
                .filter(StreamEvent.ContentBlockStart.class::isInstance)
                .map(e -> ((StreamEvent.ContentBlockStart) e).contentBlock())
                .filter(WebSearchToolResultBlock.class::isInstance)
                .map(WebSearchToolResultBlock.class::cast)
                .findFirst().orElseThrow();
            assertEquals("ws_2", streamed.toolUseId());
            assertEquals(1, streamed.content().size(),
                "Streaming citations must exclude action.sources from failed ws_1: " + streamed);
            assertEquals("https://good.example.com/", streamed.content().getFirst().url());
        }

        // Round 9 #1: status="failed" with empty error object {} must emit "web_search_failed" in streaming too.
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(new MockResponse.Builder().code(200)
                .addHeader("Content-Type", "text/event-stream")
                .body("""
                    event: response.created
                    data: {"type":"response.created","response":{"id":"resp_empty_err","model":"gpt-5-codex"}}

                    event: response.output_item.done
                    data: {"type":"response.output_item.done","output_index":0,"item":{"type":"web_search_call","id":"ws_empty_err","status":"failed","error":{}}}

                    event: response.completed
                    data: {"type":"response.completed","response":{"id":"resp_empty_err","model":"gpt-5-codex","status":"completed","usage":{"input_tokens":10,"output_tokens":2}}}

                    """).build());
            server.start();

            OpenAiResponsesClient client = new OpenAiResponsesClient(new ApiConfig.OpenAiConfig(
                "sk-test", "gpt-5-codex", server.url("/v1").toString(), ModelApiProtocol.OPENAI_RESPONSES, Map.of()));
            List<StreamEvent> events = new ArrayList<>();
            client.createMessageStream(CreateMessageRequest.builder()
                .model("gpt-5-codex")
                .messages(List.of(new CreateMessageRequest.RequestMessage("user", "java 25")))
                .tools(List.of(CreateMessageRequest.ToolDefinition.serverTool(
                    "web_search_20250305", "web_search", 8, null, null)))
                .stream(true)
                .build()).forEachRemaining(events::add);

            WebSearchToolResultBlock streamed = events.stream()
                .filter(StreamEvent.ContentBlockStart.class::isInstance)
                .map(e -> ((StreamEvent.ContentBlockStart) e).contentBlock())
                .filter(WebSearchToolResultBlock.class::isInstance)
                .map(WebSearchToolResultBlock.class::cast)
                .findFirst().orElseThrow();
            assertEquals("web_search_failed", streamed.errorCode(),
                "status='failed' with empty error {} must emit 'web_search_failed' matching unary: " + streamed);
        }

        // Round 9 #2: Unary parseResponsesBodyStatic must ignore id-less web_search_call so ws_1 keeps citations.
        String idlessTrailingUnary = """
            {
              "id": "resp_idless_ws",
              "model": "gpt-5-codex",
              "status": "completed",
              "output": [
                {"type": "web_search_call", "id": "ws_1", "status": "completed",
                 "action": {"type": "search", "query": "q1", "sources": [{"url": "https://a.example.com/", "title": "A"}]}},
                {"type": "web_search_call", "status": "completed",
                 "action": {"type": "search", "query": "q2"}},
                {"type": "message", "role": "assistant", "content": [
                  {"type": "output_text", "text": "Summary", "annotations": [
                    {"type": "url_citation", "url": "https://b.example.com/", "title": "B"}
                  ]}
                ]}
              ]
            }
            """;
        ApiMessage idlessMsg = OpenAiResponsesClient.parseResponsesBodyStatic(
            idlessTrailingUnary, "gpt-5-codex", Set.of());
        List<ServerToolResultBlock> idlessResults = idlessMsg.content().stream()
            .filter(ServerToolResultBlock.class::isInstance)
            .map(ServerToolResultBlock.class::cast)
            .toList();
        assertEquals(1, idlessResults.size());
        assertEquals(2, idlessResults.getFirst().content().path("citations").size(),
            "Id-less trailing web_search_call must not steal/drop citations from valid ws_1: "
                + idlessResults.getFirst().content());

        // Round 14 #3: response.completed carrying web_search_call without prior response.output_item.done must still emit WebSearchToolResultBlock.
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(new MockResponse.Builder().code(200)
                .addHeader("Content-Type", "text/event-stream")
                .body("""
                    event: response.created
                    data: {"type":"response.created","response":{"id":"resp_no_item_done","model":"gpt-5-codex"}}

                    event: response.output_text.delta
                    data: {"type":"response.output_text.delta","output_index":1,"delta":"Java 25 is out."}

                    event: response.completed
                    data: {"type":"response.completed","response":{"id":"resp_no_item_done","model":"gpt-5-codex","status":"completed","output":[{"type":"web_search_call","id":"ws_only_completed","status":"completed","action":{"type":"search","sources":[{"url":"https://openjdk.org/projects/jdk/25/","title":"JDK 25"}]}}],"usage":{"input_tokens":10,"output_tokens":6}}}

                    """).build());
            server.start();

            OpenAiResponsesClient client = new OpenAiResponsesClient(new ApiConfig.OpenAiConfig(
                "sk-test", "gpt-5-codex", server.url("/v1").toString(), ModelApiProtocol.OPENAI_RESPONSES, Map.of()));
            List<StreamEvent> events = new ArrayList<>();
            client.createMessageStream(CreateMessageRequest.builder()
                .model("gpt-5-codex")
                .messages(List.of(new CreateMessageRequest.RequestMessage("user", "java 25")))
                .tools(List.of(CreateMessageRequest.ToolDefinition.serverTool(
                    "web_search_20250305", "web_search", 8, null, null)))
                .stream(true)
                .build()).forEachRemaining(events::add);

            WebSearchToolResultBlock streamed = events.stream()
                .filter(StreamEvent.ContentBlockStart.class::isInstance)
                .map(e -> ((StreamEvent.ContentBlockStart) e).contentBlock())
                .filter(WebSearchToolResultBlock.class::isInstance)
                .map(WebSearchToolResultBlock.class::cast)
                .findFirst().orElseThrow(() -> new AssertionError(
                    "Expected WebSearchToolResultBlock when web_search_call appears only in response.completed: " + events));
            assertEquals("ws_only_completed", streamed.toolUseId());
            assertNull(streamed.errorCode());
            assertEquals(1, streamed.content().size());
            assertEquals("https://openjdk.org/projects/jdk/25/", streamed.content().getFirst().url());

            // Round 16 #6: ws_only_completed at output[0] must keep index 0 (< text at output_index 1) for unary parity.
            int wsStartIdx = events.stream()
                .filter(StreamEvent.ContentBlockStart.class::isInstance)
                .map(StreamEvent.ContentBlockStart.class::cast)
                .filter(s -> s.contentBlock() instanceof ServerToolResultBlock r
                    && Strings.CS.equals("ws_only_completed", r.toolUseId()))
                .mapToInt(StreamEvent.ContentBlockStart::index)
                .findFirst().orElse(-999);
            assertEquals(0, wsStartIdx,
                "Un-emitted output[0] web_search_call must use unoccupied array index 0 (< text index 1): " + events);
        }

        // Round 17 #4: Buffered textRescue delta at output_index 1 must preserve lastTextIndex=1 so output[0] ws_only_completed stays at index 0.
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(new MockResponse.Builder().code(200)
                .addHeader("Content-Type", "text/event-stream")
                .body("""
                    event: response.created
                    data: {"type":"response.created","response":{"id":"resp_rescue_idx","model":"gpt-5-codex"}}

                    event: response.output_text.delta
                    data: {"type":"response.output_text.delta","output_index":1,"delta":"<tool"}

                    event: response.completed
                    data: {"type":"response.completed","response":{"id":"resp_rescue_idx","model":"gpt-5-codex","status":"completed","output":[{"type":"web_search_call","id":"ws_rescue_0","status":"completed","action":{"type":"search","sources":[{"url":"https://openjdk.org/projects/jdk/25/","title":"JDK 25"}]}},{"type":"message","role":"assistant","content":[{"type":"output_text","text":"<tool"}]}],"usage":{"input_tokens":10,"output_tokens":4}}}

                    """).build());
            server.start();

            OpenAiResponsesClient client = new OpenAiResponsesClient(new ApiConfig.OpenAiConfig(
                "sk-test", "gpt-5-codex", server.url("/v1").toString(), ModelApiProtocol.OPENAI_RESPONSES, Map.of()));
            List<StreamEvent> events = new ArrayList<>();
            client.createMessageStream(CreateMessageRequest.builder()
                .model("gpt-5-codex")
                .messages(List.of(new CreateMessageRequest.RequestMessage("user", "java 25")))
                .tools(List.of(CreateMessageRequest.ToolDefinition.serverTool(
                    "web_search_20250305", "web_search", 8, null, null)))
                .stream(true)
                .build()).forEachRemaining(events::add);

            int textIdx = events.stream()
                .filter(StreamEvent.ContentBlockStart.class::isInstance)
                .map(StreamEvent.ContentBlockStart.class::cast)
                .filter(s -> s.contentBlock() instanceof TextBlock)
                .mapToInt(StreamEvent.ContentBlockStart::index)
                .findFirst().orElse(-999);
            int wsIdx = events.stream()
                .filter(StreamEvent.ContentBlockStart.class::isInstance)
                .map(StreamEvent.ContentBlockStart.class::cast)
                .filter(s -> s.contentBlock() instanceof ServerToolResultBlock r
                    && Strings.CS.equals("ws_rescue_0", r.toolUseId()))
                .mapToInt(StreamEvent.ContentBlockStart::index)
                .findFirst().orElse(-999);
            assertEquals(1, textIdx, "Buffered text delta at output_index 1 must still emit TextBlock at index 1: " + events);
            assertEquals(0, wsIdx, "Un-emitted output[0] web_search_call must stay at index 0 (< text index 1): " + events);
        }

        // Round 15 #1: omitted response.output_item.done with partial failure (ws_1 ok + ws_2 failed) must emit ws_2's ServerToolResultBlock error too.
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(new MockResponse.Builder().code(200)
                .addHeader("Content-Type", "text/event-stream")
                .body("""
                    event: response.created
                    data: {"type":"response.created","response":{"id":"resp_partial_no_done","model":"gpt-5-codex"}}

                    event: response.completed
                    data: {"type":"response.completed","response":{"id":"resp_partial_no_done","model":"gpt-5-codex","status":"completed","output":[{"type":"web_search_call","id":"ws_1","status":"completed","action":{"type":"search","sources":[{"url":"https://a.example.com/","title":"A"}]}},{"type":"web_search_call","id":"ws_2","status":"failed","error":{"code":"rate_limit","message":"quota"}}],"usage":{"input_tokens":10,"output_tokens":6}}}

                    """).build());
            server.start();

            OpenAiResponsesClient client = new OpenAiResponsesClient(new ApiConfig.OpenAiConfig(
                "sk-test", "gpt-5-codex", server.url("/v1").toString(), ModelApiProtocol.OPENAI_RESPONSES, Map.of()));
            List<StreamEvent> events = new ArrayList<>();
            client.createMessageStream(CreateMessageRequest.builder()
                .model("gpt-5-codex")
                .messages(List.of(new CreateMessageRequest.RequestMessage("user", "java 25")))
                .tools(List.of(CreateMessageRequest.ToolDefinition.serverTool(
                    "web_search_20250305", "web_search", 8, null, null)))
                .stream(true)
                .build()).forEachRemaining(events::add);

            List<ServerToolResultBlock> serverResults = events.stream()
                .filter(StreamEvent.ContentBlockStart.class::isInstance)
                .map(e -> ((StreamEvent.ContentBlockStart) e).contentBlock())
                .filter(ServerToolResultBlock.class::isInstance)
                .map(ServerToolResultBlock.class::cast)
                .toList();
            assertTrue(serverResults.stream().anyMatch(r -> Strings.CS.equals("ws_2", r.toolUseId()) && r.isError()),
                "Partial failure in response.completed without output_item.done must emit ws_2 failed ServerToolResultBlock: " + events);
        }
    }

    @Test
    void geminiStreamingDoesNotSplitActiveTextBlockWhenGroundingArrivesMidStream() throws Exception {
        String chunk1 = """
            {"responseId":"gem_split","modelVersion":"gemini-2.5-pro","candidates":[{"content":{"role":"model","parts":[{"text":"Java 25 is an "}]},"groundingMetadata":{"webSearchQueries":["java 25"],"groundingChunks":[{"web":{"uri":"https://openjdk.org/projects/jdk/25/","title":"JDK 25"}}]}}]}
            """.strip();
        String chunk2 = """
            {"responseId":"gem_split","modelVersion":"gemini-2.5-pro","candidates":[{"content":{"role":"model","parts":[{"text":"LTS release."}]},"finishReason":"STOP"}],"usageMetadata":{"promptTokenCount":10,"candidatesTokenCount":6}}
            """.strip();

        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(new MockResponse.Builder().code(200)
                .addHeader("Content-Type", "text/event-stream")
                .body("data: " + chunk1 + "\n\ndata: " + chunk2 + "\n\ndata: [DONE]\n\n")
                .build());
            server.start();

            GeminiClient client = new GeminiClient(new ApiConfig.OpenAiConfig(
                "gem-key", "gemini-2.5-pro", server.url("").toString(), ModelApiProtocol.GEMINI, Map.of()));
            List<StreamEvent> events = new ArrayList<>();
            client.createMessageStream(CreateMessageRequest.builder()
                .model("gemini-2.5-pro")
                .messages(List.of(new CreateMessageRequest.RequestMessage("user", "java 25")))
                .tools(List.of(CreateMessageRequest.ToolDefinition.serverTool(
                    "web_search_20250305", "web_search", 8, null, null)))
                .stream(true)
                .build()).forEachRemaining(events::add);

            long textBlockStarts = events.stream()
                .filter(StreamEvent.ContentBlockStart.class::isInstance)
                .map(e -> ((StreamEvent.ContentBlockStart) e).contentBlock())
                .filter(TextBlock.class::isInstance)
                .count();
            assertEquals(1L, textBlockStarts,
                "Mid-stream groundingMetadata must not close and split the active TextBlock: " + events);
            assertTrue(events.stream()
                .filter(StreamEvent.ContentBlockStart.class::isInstance)
                .map(e -> ((StreamEvent.ContentBlockStart) e).contentBlock())
                .anyMatch(WebSearchToolResultBlock.class::isInstance));
        }

        // Round 15 #5: Mid-thought groundingMetadata must NOT split an active ThinkingBlock either.
        String thinkChunk1 = """
            {"responseId":"gem_think_split","modelVersion":"gemini-2.5-pro","candidates":[{"content":{"role":"model","parts":[{"thought":true,"text":"Let me search..."}]},"groundingMetadata":{"webSearchQueries":["java 25"],"groundingChunks":[{"web":{"uri":"https://openjdk.org/projects/jdk/25/","title":"JDK 25"}}]}}]}
            """.strip();
        String thinkChunk2 = """
            {"responseId":"gem_think_split","modelVersion":"gemini-2.5-pro","candidates":[{"content":{"role":"model","parts":[{"thought":true,"text":"Found JDK 25."},{"text":"Java 25 is LTS."}]},"finishReason":"STOP"}],"usageMetadata":{"promptTokenCount":10,"candidatesTokenCount":6}}
            """.strip();
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(new MockResponse.Builder().code(200)
                .addHeader("Content-Type", "text/event-stream")
                .body("data: " + thinkChunk1 + "\n\ndata: " + thinkChunk2 + "\n\ndata: [DONE]\n\n")
                .build());
            server.start();

            GeminiClient client = new GeminiClient(new ApiConfig.OpenAiConfig(
                "gem-key", "gemini-2.5-pro", server.url("").toString(), ModelApiProtocol.GEMINI, Map.of()));
            List<StreamEvent> events = new ArrayList<>();
            client.createMessageStream(CreateMessageRequest.builder()
                .model("gemini-2.5-pro")
                .messages(List.of(new CreateMessageRequest.RequestMessage("user", "java 25")))
                .tools(List.of(CreateMessageRequest.ToolDefinition.serverTool(
                    "web_search_20250305", "web_search", 8, null, null)))
                .stream(true)
                .build()).forEachRemaining(events::add);

            long thinkingBlockStarts = events.stream()
                .filter(StreamEvent.ContentBlockStart.class::isInstance)
                .map(e -> ((StreamEvent.ContentBlockStart) e).contentBlock())
                .filter(ThinkingBlock.class::isInstance)
                .count();
            assertEquals(1L, thinkingBlockStarts,
                "Mid-thought groundingMetadata must NOT split active ThinkingBlock: " + events);
        }

        // Round 21 #3: explicit JSON null camelCase webSearchQueries/groundingChunks must fall back to snake_case fields.
        String nullCamelFallback = """
            {"responseId":"gem_null_camel","modelVersion":"gemini-2.5-pro","candidates":[{"content":{"role":"model","parts":[{"text":"Java 25"}]},"groundingMetadata":{"webSearchQueries":null,"web_search_queries":["java 25"],"groundingChunks":null,"grounding_chunks":[{"web":{"uri":"https://openjdk.org/projects/jdk/25/","title":"JDK 25"}}]},"finishReason":"STOP"}],"usageMetadata":{"promptTokenCount":10,"candidatesTokenCount":4}}
            """.strip();
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(new MockResponse.Builder().code(200)
                .addHeader("Content-Type", "text/event-stream")
                .body("data: " + nullCamelFallback + "\n\ndata: [DONE]\n\n")
                .build());
            server.start();

            GeminiClient client = new GeminiClient(new ApiConfig.OpenAiConfig(
                "gem-key", "gemini-2.5-pro", server.url("").toString(), ModelApiProtocol.GEMINI, Map.of()));
            List<StreamEvent> events = new ArrayList<>();
            client.createMessageStream(CreateMessageRequest.builder()
                .model("gemini-2.5-pro")
                .messages(List.of(new CreateMessageRequest.RequestMessage("user", "java 25")))
                .tools(List.of(CreateMessageRequest.ToolDefinition.serverTool(
                    "web_search_20250305", "web_search", 8, null, null)))
                .stream(true)
                .build()).forEachRemaining(events::add);

            WebSearchToolResultBlock ws = events.stream()
                .filter(StreamEvent.ContentBlockStart.class::isInstance)
                .map(e -> ((StreamEvent.ContentBlockStart) e).contentBlock())
                .filter(WebSearchToolResultBlock.class::isInstance)
                .map(WebSearchToolResultBlock.class::cast)
                .findFirst().orElseThrow(() -> new AssertionError(
                    "Explicit null camelCase grounding fields must fall back to snake_case fields: " + events));
            assertEquals(1, ws.content().size());
            assertEquals("https://openjdk.org/projects/jdk/25/", ws.content().getFirst().url());
        }
    }
}
