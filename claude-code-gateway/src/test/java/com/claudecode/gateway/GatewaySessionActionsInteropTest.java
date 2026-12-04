package com.claudecode.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import com.claudecode.core.message.SDKMessage;
import com.claudecode.core.serialization.JsonUtils;
import com.claudecode.runtime.sessionhost.SessionHostInfo;
import com.claudecode.runtime.sessionhost.SessionHostRegistry;
import com.claudecode.runtime.sessionhost.SessionHostSession;
import com.claudecode.runtime.sessionhost.SessionOpenRequest;
import com.claudecode.runtime.turn.SessionEventHub;
import com.claudecode.runtime.turn.SessionSink;
import com.claudecode.runtime.turn.TurnOutcome;
import com.claudecode.runtime.turn.UserInput;
import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The session row menu's mutating routes over loopback HTTP, covering the two
 * properties their status codes carry.
 */
class GatewaySessionActionsInteropTest {

    private static final String TOKEN = "c".repeat(48);
    private static final MediaType JSON = MediaType.get("application/json");

    private final String activeSessionId = UUID.randomUUID().toString();
    private final String sessionId = UUID.randomUUID().toString();
    private final SessionEventHub hub = new SessionEventHub(new SessionSink() {
        @Override public void onTurnStart(UserInput input) {}
        @Override public void onMessage(SDKMessage msg) {}
        @Override public void onError(Throwable error, boolean userCancel) {}
        @Override public void onTurnComplete(TurnOutcome outcome) {}
        @Override public void onIdle() {}
    }, _ -> {});
    private final SessionHostRegistry registry = new SessionHostRegistry(
        new SessionHostRegistry.Activator() {
            @Override public CompletableFuture<SessionHostSession> activate(
                    SessionOpenRequest request) {
                throw new UnsupportedOperationException("not used by these tests");
            }
            @Override public List<SessionHostInfo> list() {
                return List.of();
            }
        });
    private final OkHttpClient client = new OkHttpClient.Builder()

        .retryOnConnectionFailure(false)
        .readTimeout(Duration.ofSeconds(30)).build();
    private GatewayServer server;

    @AfterEach
    void tearDown() {
        if (server != null) server.close();
        client.dispatcher().executorService().shutdown();
        client.connectionPool().evictAll();
    }

    @Test
    @Timeout(20)
    void anAsyncHandlerThrowingAnExceptionStillWritesA500Body() throws Exception {
        startServer(new FakeActions(), new GatewaySessionCatalogPort() {
            @Override public List<ProjectEntry> listProjects(int perProjectLimit) {
                throw new IllegalStateException("project index unreadable");
            }
        });

        try (Response response = client.newCall(new Request.Builder()
                .url(url("/api/sessions?token=" + TOKEN)).build()).execute()) {
            assertThat(response.code()).isEqualTo(500);
            String body = response.body().string();
            assertThat(body).isNotEmpty();
            JsonNode error = JsonUtils.getMapper().readTree(body).path("error");
            assertThat(error.path("type").asText()).isEqualTo("api_error");
            assertThat(error.path("message").asText()).contains("project index unreadable");
        }
    }

    @Test
    @Timeout(20)
    void anAsyncHandlerThrowingAnErrorStillProducesAResponseOnEveryAction() throws Exception {
        FakeActions actions = new FakeActions();
        actions.failure = new Error("cannot reflectively instantiate the array class");
        startServer(actions);

        for (Request request : List.of(
                new Request.Builder().url(url("/api/sessions/" + sessionId + "/rename?token=" + TOKEN))
                    .post(RequestBody.create("{\"title\":\"renamed\"}", JSON)).build(),
                new Request.Builder().url(url("/api/sessions/" + sessionId + "/fork?token=" + TOKEN))
                    .post(RequestBody.create("{}", JSON)).build(),
                new Request.Builder().url(url("/api/sessions/" + sessionId + "/archive?token=" + TOKEN))
                    .post(RequestBody.create("", JSON)).build(),
                new Request.Builder().url(url("/api/sessions/" + sessionId + "?token=" + TOKEN))
                    .delete().build())) {
            try (Response response = client.newCall(request).execute()) {
                assertThat(response.code()).as(request.url().encodedPath()).isEqualTo(500);
                JsonNode error = JsonUtils.getMapper()
                    .readTree(response.body().string()).path("error");
                assertThat(error.path("type").asText()).isEqualTo("api_error");
                assertThat(error.path("message").asText())
                    .contains("cannot reflectively instantiate the array class");
            }
        }
    }

    @Test
    @Timeout(20)
    void aWriteFailureOnAnExistingSessionIsA500NotA404() throws Exception {
        FakeActions actions = new FakeActions();
        actions.failure = new UncheckedIOException(
            new IOException("No space left on device"));
        startServer(actions);

        try (Response response = client.newCall(new Request.Builder()
                .url(url("/api/sessions/" + sessionId + "/rename?token=" + TOKEN))
                .post(RequestBody.create("{\"title\":\"renamed\"}", JSON)).build()).execute()) {
            assertThat(response.code()).isEqualTo(500);
            JsonNode error = JsonUtils.getMapper()
                .readTree(response.body().string()).path("error");
            assertThat(error.path("type").asText()).isEqualTo("api_error");
            assertThat(error.path("message").asText()).contains("No space left on device");
            assertThat(error.path("message").asText()).doesNotContain("unknown session");
        }
        try (Response response = client.newCall(new Request.Builder()
                .url(url("/api/sessions/" + sessionId + "/archive?token=" + TOKEN))
                .post(RequestBody.create("", JSON)).build()).execute()) {
            assertThat(response.code()).isEqualTo(500);
            assertThat(JsonUtils.getMapper().readTree(response.body().string())
                .path("error").path("message").asText()).contains("No space left on device");
        }
        try (Response response = client.newCall(new Request.Builder()
                .url(url("/api/sessions/" + sessionId + "/fork?token=" + TOKEN))
                .post(RequestBody.create("{}", JSON)).build()).execute()) {
            assertThat(response.code()).isEqualTo(500);
            assertThat(JsonUtils.getMapper().readTree(response.body().string())
                .path("error").path("message").asText()).contains("No space left on device");
        }
    }

    @Test
    @Timeout(20)
    void anUnknownSessionIsA404OnEveryAction() throws Exception {
        FakeActions actions = new FakeActions();
        actions.failure = new GatewaySessionActionsPort.UnknownSessionException(
            "Session " + sessionId + " not found in any project directory");
        startServer(actions);

        for (Request request : List.of(
                new Request.Builder().url(url("/api/sessions/" + sessionId + "/rename?token=" + TOKEN))
                    .post(RequestBody.create("{\"title\":\"renamed\"}", JSON)).build(),
                new Request.Builder().url(url("/api/sessions/" + sessionId + "/fork?token=" + TOKEN))
                    .post(RequestBody.create("{}", JSON)).build(),
                new Request.Builder().url(url("/api/sessions/" + sessionId + "/archive?token=" + TOKEN))
                    .post(RequestBody.create("", JSON)).build(),
                new Request.Builder().url(url("/api/sessions/" + sessionId + "?token=" + TOKEN))
                    .delete().build())) {
            try (Response response = client.newCall(request).execute()) {
                assertThat(response.code()).as(request.url().encodedPath()).isEqualTo(404);
                JsonNode error = JsonUtils.getMapper()
                    .readTree(response.body().string()).path("error");
                assertThat(error.path("type").asText()).isEqualTo("not_found");
                assertThat(error.path("message").asText()).contains(sessionId);
            }
        }
    }

    @Test
    @Timeout(20)
    void deletingAnAbsentSessionIs404NotAnErrorBanner() throws Exception {
        FakeActions actions = new FakeActions();
        actions.deleted = false;
        startServer(actions);

        try (Response response = client.newCall(new Request.Builder()
                .url(url("/api/sessions/" + sessionId + "?token=" + TOKEN))
                .delete().build()).execute()) {
            assertThat(response.code()).isEqualTo(404);
            JsonNode error = JsonUtils.getMapper()
                .readTree(response.body().string()).path("error");
            assertThat(error.path("type").asText()).isEqualTo("not_found");
            assertThat(error.path("message").asText()).contains(sessionId);
        }
    }

    @Test
    @Timeout(20)
    void successfulActionsAnswerTheirDocumentedBodies() throws Exception {
        startServer(new FakeActions());

        try (Response response = client.newCall(new Request.Builder()
                .url(url("/api/sessions/" + sessionId + "/rename?token=" + TOKEN))
                .post(RequestBody.create("{\"title\":\"renamed\"}", JSON)).build()).execute()) {
            assertThat(response.code()).isEqualTo(200);
            JsonNode body = JsonUtils.getMapper().readTree(response.body().string());
            assertThat(body.path("session_id").asText()).isEqualTo(sessionId);
            assertThat(body.path("custom_title").asText()).isEqualTo("renamed");
        }
        try (Response response = client.newCall(new Request.Builder()
                .url(url("/api/sessions/" + sessionId + "?token=" + TOKEN))
                .delete().build()).execute()) {
            assertThat(response.code()).isEqualTo(200);
            JsonNode body = JsonUtils.getMapper().readTree(response.body().string());
            assertThat(body.path("session_id").asText()).isEqualTo(sessionId);
            assertThat(body.path("deleted").asBoolean()).isTrue();
        }
    }

    @Test
    @Timeout(20)
    void anInvalidSessionIdIsA400OnEveryAction() throws Exception {
        FakeActions actions = new FakeActions();
        actions.failure = new IllegalArgumentException("Invalid sessionId: not-a-uuid");
        startServer(actions);

        for (Request request : List.of(
                new Request.Builder().url(url("/api/sessions/not-a-uuid/rename?token=" + TOKEN))
                    .post(RequestBody.create("{\"title\":\"renamed\"}", JSON)).build(),
                new Request.Builder().url(url("/api/sessions/not-a-uuid/archive?token=" + TOKEN))
                    .post(RequestBody.create("", JSON)).build(),
                new Request.Builder().url(url("/api/sessions/not-a-uuid?token=" + TOKEN))
                    .delete().build())) {
            try (Response response = client.newCall(request).execute()) {
                assertThat(response.code()).as(request.url().encodedPath()).isEqualTo(400);
                assertThat(JsonUtils.getMapper().readTree(response.body().string())
                    .path("error").path("type").asText()).isEqualTo("invalid_request");
            }
        }
    }

    // ------------------------------------------------------------- fixtures

    private static final class FakeActions implements GatewaySessionActionsPort {
        Throwable failure;
        boolean deleted = true;

        private void maybeFail() {
            if (failure instanceof RuntimeException runtime) throw runtime;
            if (failure instanceof Error error) throw error;
        }

        @Override public void rename(String sessionId, String title) {
            maybeFail();
        }

        @Override public ForkResult fork(String sessionId, String title) {
            maybeFail();
            return new ForkResult(UUID.randomUUID().toString());
        }

        @Override public void archive(String sessionId) {
            maybeFail();
        }

        @Override public boolean delete(String sessionId) {
            maybeFail();
            return deleted;
        }
    }

    private void startServer(GatewaySessionActionsPort actions) throws IOException {
        startServer(actions, new GatewaySessionCatalogPort() {});
    }

    private void startServer(GatewaySessionActionsPort actions,
            GatewaySessionCatalogPort catalog) throws IOException {
        server = GatewayServer.builder(new GatewayServer.Config("127.0.0.1", 0), TOKEN, registry)
            .catalog(catalog)
            .headless(new GatewayHeadlessSessions() {})
            .actions(actions)
            .build();
        server.start();
        SessionHostSession session = new SessionHostSession(
            new SessionHostInfo(activeSessionId, "/work", "a session", 3, Instant.now(), "main"),
            hub, _ -> CompletableFuture.completedFuture(null));
        registry.activateLocal(session);
    }

    private String url(String path) {
        return "http://127.0.0.1:" + server.port() + path;
    }
}
