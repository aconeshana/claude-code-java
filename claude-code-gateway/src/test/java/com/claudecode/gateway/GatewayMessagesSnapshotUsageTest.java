package com.claudecode.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import com.claudecode.core.message.AssistantContent;
import com.claudecode.core.message.AssistantMessage;
import com.claudecode.core.message.Message;
import com.claudecode.core.message.MessageContent;
import com.claudecode.core.message.TextBlock;
import com.claudecode.core.message.ToolUseBlock;
import com.claudecode.core.message.Usage;
import com.claudecode.core.message.UserMessage;
import com.claudecode.core.serialization.JsonUtils;
import com.claudecode.runtime.sessionhost.SessionHostInfo;
import com.claudecode.runtime.sessionhost.SessionHostRegistry;
import com.claudecode.runtime.sessionhost.SessionHostSession;
import com.claudecode.runtime.sessionhost.SessionOpenRequest;
import com.fasterxml.jackson.databind.JsonNode;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;

final class GatewayMessagesSnapshotUsageTest {

    private static final String TOKEN =
        "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

    @Test
    void omitsTurnUsageWhenAssistantStepCarriesZeroTokens() throws Exception {
        String sessionId = "sess-zero-usage";
        Instant now = Instant.now();
        List<Message> rows = List.of(
            new UserMessage("u1", MessageContent.ofText("hello")),
            new AssistantMessage(
                "a-zero",
                new AssistantContent("ks-llm-v2", List.of(new TextBlock("intermediate")), Usage.EMPTY),
                false, null, now),
            new AssistantMessage(
                "a-real",
                new AssistantContent("ks-llm-v2", List.of(new TextBlock("done")),
                    new Usage(100, 50, 0, 200)),
                false, null, now));

        GatewaySessionMessagesPort messagesPort = new GatewaySessionMessagesPort() {
            @Override
            public Optional<List<Message>> messages(String id, String headlessSessionId) {
                return sessionId.equals(id) ? Optional.of(rows) : Optional.empty();
            }
        };

        SessionHostRegistry registry = new SessionHostRegistry(new SessionHostRegistry.Activator() {
            @Override
            public CompletableFuture<SessionHostSession> activate(SessionOpenRequest request) {
                return CompletableFuture.failedFuture(new UnsupportedOperationException("unused"));
            }

            @Override
            public List<SessionHostInfo> list() {
                return List.of();
            }
        });

        try (GatewayServer server = GatewayServer.builder(
                new GatewayServer.Config("127.0.0.1", 0), TOKEN, registry)
                .sessionMessages(messagesPort)
                .build()) {
            server.start();
            HttpClient client = HttpClient.newHttpClient();
            HttpResponse<String> response = client.send(HttpRequest.newBuilder(
                    URI.create("http://127.0.0.1:" + server.port() + "/api/sessions/" + sessionId + "/messages"))
                .header("Authorization", "Bearer " + TOKEN)
                .GET().build(), HttpResponse.BodyHandlers.ofString());

            assertThat(response.statusCode()).isEqualTo(200);
            JsonNode messages = JsonUtils.parseTree(response.body()).path("messages");
            assertThat(messages.size()).isEqualTo(3);

            JsonNode zeroStep = messages.get(1);
            assertThat(zeroStep.path("id").asText()).isEqualTo("a-zero");
            assertThat(zeroStep.has("turn_usage")).isFalse();

            JsonNode realStep = messages.get(2);
            assertThat(realStep.path("id").asText()).isEqualTo("a-real");
            assertThat(realStep.path("turn_usage").path("total_tokens").asLong()).isEqualTo(350L);
        }
    }

    @Test
    void unpairedToolUseBecomesFailedWhenSessionIsIdle() throws Exception {
        String sessionId = "sess-unpaired-tool";
        Instant now = Instant.now();
        List<Message> rows = List.of(
            new UserMessage("u1", MessageContent.ofText("run bash")),
            new AssistantMessage(
                "a-tool",
                new AssistantContent("ks-llm-v2", List.of(
                    new ToolUseBlock("tu-orphan", "Bash",
                        JsonUtils.getMapper().createObjectNode().put("command", "sleep 60"))),
                    new Usage(10, 5, 0, 0)),
                false, null, now));

        GatewaySessionMessagesPort messagesPort = new GatewaySessionMessagesPort() {
            @Override
            public Optional<List<Message>> messages(String id, String headlessSessionId) {
                return sessionId.equals(id) ? Optional.of(rows) : Optional.empty();
            }
        };

        SessionHostRegistry registry = new SessionHostRegistry(new SessionHostRegistry.Activator() {
            @Override
            public CompletableFuture<SessionHostSession> activate(SessionOpenRequest request) {
                return CompletableFuture.failedFuture(new UnsupportedOperationException("unused"));
            }

            @Override
            public List<SessionHostInfo> list() {
                return List.of();
            }
        });

        try (GatewayServer server = GatewayServer.builder(
                new GatewayServer.Config("127.0.0.1", 0), TOKEN, registry)
                .sessionMessages(messagesPort)
                .build()) {
            server.start();
            HttpClient client = HttpClient.newHttpClient();
            HttpResponse<String> response = client.send(HttpRequest.newBuilder(
                    URI.create("http://127.0.0.1:" + server.port() + "/api/sessions/" + sessionId + "/messages"))
                .header("Authorization", "Bearer " + TOKEN)
                .GET().build(), HttpResponse.BodyHandlers.ofString());

            assertThat(response.statusCode()).isEqualTo(200);
            JsonNode tool = JsonUtils.parseTree(response.body())
                .path("messages").get(1).path("content").get(0).path("tool");
            assertThat(tool.path("status").asText()).isEqualTo("failed");
            assertThat(tool.path("ready").asBoolean()).isTrue();
        }
    }
}
