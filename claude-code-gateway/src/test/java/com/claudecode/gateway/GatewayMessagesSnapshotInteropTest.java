package com.claudecode.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import com.claudecode.core.diff.FileChangeResult;
import com.claudecode.core.message.AssistantContent;
import com.claudecode.core.message.AssistantMessage;
import com.claudecode.core.message.CompactMetadata;
import com.claudecode.core.message.ImageBlock;
import com.claudecode.core.message.Message;
import com.claudecode.core.message.MessageConstants;
import com.claudecode.core.message.MessageContent;
import com.claudecode.core.message.MessageOrigin;
import com.claudecode.core.message.SystemMessage;
import com.claudecode.core.message.TextBlock;
import com.claudecode.core.message.ThinkingBlock;
import com.claudecode.core.message.ToolResultBlock;
import com.claudecode.core.message.ToolUseBlock;
import com.claudecode.core.message.UserMessage;
import com.claudecode.core.serialization.JsonUtils;
import com.claudecode.runtime.sessionhost.SessionHostInfo;
import com.claudecode.runtime.sessionhost.SessionHostRegistry;
import com.claudecode.runtime.sessionhost.SessionHostSession;
import com.claudecode.runtime.sessionhost.SessionOpenRequest;
import com.claudecode.runtime.turn.SessionEventHub;
import com.claudecode.runtime.turn.SessionSink;
import com.claudecode.core.message.SDKMessage;
import com.claudecode.runtime.turn.TurnOutcome;
import com.claudecode.runtime.turn.UserInput;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Interop tests for the message snapshot endpoint: the authoritative
 * current message list of one session, with typed tool_call entries paired
 * by tool use id — the snapshot half of the snapshot-first model.
 */
class GatewayMessagesSnapshotInteropTest {

    private static final String TOKEN = "c".repeat(48);

    private final String sessionId = UUID.randomUUID().toString();
    private final SessionEventHub hub = new SessionEventHub(new NoopSink(), _ -> {});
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

    private GatewayServer server;
    private final OkHttpClient client = new OkHttpClient.Builder()
        .readTimeout(Duration.ofSeconds(30)).build();

    @AfterEach
    void tearDown() {
        if (server != null) server.close();
        client.dispatcher().executorService().shutdown();
        client.connectionPool().evictAll();
    }

    @Test
    @Timeout(20)
    void snapshotProjectsTypedToolCallEntriesPairedByToolUseId() throws Exception {
        List<Message> conversation = List.of(
            userText("please list the files"),
            new AssistantMessage(UUID.randomUUID().toString(), new AssistantContent(
                "msg_a", List.of(
                    new TextBlock("let me check"),
                    new ThinkingBlock("thinking about it"),
                    new ToolUseBlock("toolu_1", "Bash",
                        JsonUtils.getMapper().createObjectNode()
                            .put("command", "ls -la")),
                    // A second call whose result never arrived stays pending.
                    new ToolUseBlock("toolu_2", "Read", null)), null)),
            new UserMessage(UUID.randomUUID().toString(),
                MessageContent.ofBlocks(List.of(
                    new ToolResultBlock("toolu_1",
                        List.of(new TextBlock("file-a\nfile-b")), false))),
                false, false, null, MessageOrigin.USER, null, null, null, null, null,
                null, null, null, null, null, null, null),
            new AssistantMessage(UUID.randomUUID().toString(), new AssistantContent(
                "msg_b", List.of(new TextBlock("there are two files")), null)));
        startServer(new GatewaySessionMessagesPort() {
            @Override public Optional<List<Message>> messages(
                    String id, String headlessId) {
                return Optional.of(conversation);
            }
        });

        try (Response response = client.newCall(new Request.Builder()
                .url(url("/api/sessions/" + sessionId + "/messages?token=" + TOKEN))
                .build()).execute()) {
            assertThat(response.code()).isEqualTo(200);
            String body = response.body().string();
            assertThat(body).contains("\"session_id\":\"" + sessionId + "\"");
            // User text row.
            assertThat(body).contains("\"role\":\"user\"")
                .contains("please list the files");
            // Assistant content[] entries: text, thinking, and the paired
            // tool_call with the executed result.
            assertThat(body).contains("\"type\":\"text\",\"text\":\"let me check\"");
            assertThat(body).contains(
                "\"type\":\"thinking\",\"thinking\":\"thinking about it\"");
            assertThat(body).contains("\"tool_use_id\":\"toolu_1\"")
                .contains("\"name\":\"Bash\"")
                .contains("\"status\":\"executed\"")
                .contains("\"ready\":true")
                .contains("\"type\":\"execute_command_tool_result\"")
                .contains("\"data\":\"file-a\\nfile-b\"");
            // The unmatched call in an idle session settles as failed so it never spins forever.
            assertThat(body).contains("\"tool_use_id\":\"toolu_2\"")
                .contains("\"status\":\"failed\"")
                .contains("\"ready\":true");
            assertThat(body).contains("there are two files");
        }
    }

    @Test
    @Timeout(20)
    void snapshotStripsTheImageChipTokenNowCarriedAsARealThumbnail() throws Exception {

        var source = JsonUtils.getMapper().createObjectNode()
            .put("type", "base64").put("data", "aGVsbG8=").put("media_type", "image/png");
        UserMessage withImage = new UserMessage(UUID.randomUUID().toString(),
            MessageContent.ofBlocks(List.of(
                new TextBlock("what is in this screenshot? [Image #1]"),
                new ImageBlock(source))),
            false, false, null, MessageOrigin.USER, null, Instant.now(), null, null);
        List<Message> conversation = List.of(withImage);
        startServer(fixedMessages(conversation));

        try (Response response = client.newCall(new Request.Builder()
                .url(url("/api/sessions/" + sessionId + "/messages?token=" + TOKEN))
                .build()).execute()) {
            assertThat(response.code()).isEqualTo(200);
            String body = response.body().string();
            assertThat(body).contains("\"text\":\"what is in this screenshot?\"")
                .doesNotContain("[Image #1]")
                .contains("\"data\":\"aGVsbG8=\"");
        }
    }

    @Test
    @Timeout(20)
    void failedToolResultProjectsErrorFields() throws Exception {
        List<Message> conversation = List.of(
            new AssistantMessage(UUID.randomUUID().toString(), new AssistantContent(
                "msg_c", List.of(new ToolUseBlock("toolu_err", "Read", null)), null)),
            new UserMessage(UUID.randomUUID().toString(),
                MessageContent.ofBlocks(List.of(
                    new ToolResultBlock("toolu_err",
                        List.of(new TextBlock("File not found")), true))),
                false, false, null, MessageOrigin.USER, null, null, null, null, null,
                null, null, null, null, null, null, null));
        startServer(fixedMessages(conversation));

        try (Response response = client.newCall(new Request.Builder()
                .url(url("/api/sessions/" + sessionId + "/messages?token=" + TOKEN))
                .build()).execute()) {
            assertThat(response.code()).isEqualTo(200);
            String body = response.body().string();
            assertThat(body).contains("\"status\":\"failed\"")
                .contains("\"type\":\"read_file_tool_result\"")
                .contains("\"errorMessage\":\"File not found\"")
                .contains("\"errorCode\":\"tool_error\"");
        }
    }

    @Test
    @Timeout(20)
    void snapshotProjectsLocationsForFileProducingTools() throws Exception {
        List<Message> conversation = List.of(
            new AssistantMessage(UUID.randomUUID().toString(), new AssistantContent(
                "msg_d", List.of(
                    new ToolUseBlock("toolu_write_1", "Write", null),
                    new ToolUseBlock("toolu_bash_1", "Bash", null)), null)),
            new UserMessage(UUID.randomUUID().toString(),
                MessageContent.ofBlocks(List.of(
                    new ToolResultBlock("toolu_write_1",
                        List.of(new TextBlock("File created successfully")), false))),
                false, false, FileChangeResult.created("/work/new-file.txt", "hello"),
                MessageOrigin.USER, null, null, null, null, null,
                null, null, null, null, null, null, null),
            new UserMessage(UUID.randomUUID().toString(),
                MessageContent.ofBlocks(List.of(
                    new ToolResultBlock("toolu_bash_1",
                        List.of(new TextBlock("ok")), false))),
                false, false, null, MessageOrigin.USER, null, null, null, null, null,
                null, null, null, null, null, null, null));
        startServer(fixedMessages(conversation));

        try (Response response = client.newCall(new Request.Builder()
                .url(url("/api/sessions/" + sessionId + "/messages?token=" + TOKEN))
                .build()).execute()) {
            assertThat(response.code()).isEqualTo(200);
            String body = response.body().string();
            assertThat(body).contains("\"tool_use_id\":\"toolu_write_1\"")
                .contains("\"locations\":[\"/work/new-file.txt\"]");
            // toolu_bash_1's result carries no locations field at all.
            String bashSegment = body.substring(body.indexOf("\"toolu_bash_1\""));
            assertThat(bashSegment).doesNotContain("\"locations\"");
        }
    }

    @Test
    @Timeout(20)
    void unknownSessionIs404AndMissingTokenIs401() throws Exception {
        // The port answers empty (unknown id) — not the active session — so
        // the handler must surface 404 even though a session is active.
        startServer(new GatewaySessionMessagesPort() {});
        try (Response anonymous = client.newCall(new Request.Builder()
                .url(url("/api/sessions/" + sessionId + "/messages")).build()).execute()) {
            assertThat(anonymous.code()).isEqualTo(401);
        }
        try (Response unknown = client.newCall(new Request.Builder()
                .url(url("/api/sessions/no-such-session/messages?token=" + TOKEN))
                .build()).execute()) {
            assertThat(unknown.code()).isEqualTo(404);
            assertThat(unknown.body().string()).contains("unknown session");
        }
    }

    private void startServer(GatewaySessionMessagesPort messages) throws IOException {
        server = GatewayServer.builder(new GatewayServer.Config("127.0.0.1", 0), TOKEN, registry)
            .headless(new GatewayHeadlessSessions() {})
            .sessionMessages(messages)
            .build();
        server.start();
        SessionHostSession session = new SessionHostSession(
            new SessionHostInfo(sessionId, "/work", "a session", 3,
                Instant.now(), "main"),
            hub, _ -> CompletableFuture.completedFuture(null));
        registry.activateLocal(session);
    }

    private static GatewaySessionMessagesPort fixedMessages(List<Message> rows) {
        return new GatewaySessionMessagesPort() {
            @Override public Optional<List<Message>> messages(
                    String id, String headlessId) {
                return Optional.of(rows);
            }
        };
    }

    private String url(String path) {
        return "http://127.0.0.1:" + server.port() + path;
    }

    private static UserMessage userText(String text) {
        return new UserMessage(UUID.randomUUID().toString(),
            MessageContent.ofText(text));
    }

    @Test
    @Timeout(20)
    void snapshotStampsEpochTimeOnUserAndAssistantRows() throws Exception {
        // Both row kinds carry the durable transcript timestamp as epoch ms
        // — the clock label fact the turn-tail and user-row chrome consume.
        Instant userTime = Instant.ofEpochMilli(1_700_000_000_000L);
        Instant assistantTime = Instant.ofEpochMilli(1_700_000_005_000L);
        List<Message> conversation = List.of(
            new UserMessage(UUID.randomUUID().toString(),
                MessageContent.ofText("when did I ask"),
                false, false, null, MessageOrigin.USER, null, userTime, null, null),
            new AssistantMessage(UUID.randomUUID().toString(), new AssistantContent(
                "msg_t", List.of(new TextBlock("just now")), null),
                false, null, assistantTime));
        startServer(fixedMessages(conversation));

        try (Response response = client.newCall(new Request.Builder()
                .url(url("/api/sessions/" + sessionId + "/messages?token=" + TOKEN))
                .build()).execute()) {
            assertThat(response.code()).isEqualTo(200);
            String body = response.body().string();
            // The user row's leading clock fact and the assistant row's
            // trailing one: durable transcript time as epoch ms.
            assertThat(body).contains("\"role\":\"user\"")
                .contains("\"time\":1700000000000");
            assertThat(body).contains("\"time\":1700000005000")
                .contains("\"turn\":1");
        }
    }

    @Test
    @Timeout(20)
    void snapshotCarriesRunningSinceOnlyWhileATurnRuns() throws Exception {
        // A web client opening mid-turn has no turn.started frame to reduce:
        // the snapshot itself reports the running turn and its clock origin.
        startServer(fixedMessages(List.of(userText("still working?"))));
        assertThat(snapshotBody()).doesNotContain("running_since");

        long before = System.currentTimeMillis();
        hub.onTurnStart(UserInput.of("still working?", "still working?", null, "default"));
        String running = snapshotBody();
        assertThat(running).contains("\"running_since\":");
        long since = JsonUtils.getMapper().readTree(running).get("running_since").asLong();
        assertThat(since).isBetween(before, System.currentTimeMillis());

        hub.onTurnComplete(new TurnOutcome(
            false, false, false, false, false, 5L, null, null, null, null));
        assertThat(snapshotBody()).doesNotContain("running_since");
    }

    @Test
    @Timeout(20)
    void snapshotCarriesTheStreamingDraftOnlyWhileABlockStreams() throws Exception {
        // The messages hold only settled blocks; a client opening mid-block
        // seeds its draft from `streaming` so the next delta offsets line up.
        startServer(fixedMessages(List.of(userText("explain"))));
        hub.onTurnStart(UserInput.of("explain", "explain", null, "default"));
        assertThat(snapshotBody()).doesNotContain("\"streaming\"");

        hub.onMessage(new SDKMessage.StreamEvent("thinking_delta", "let me "));
        hub.onMessage(new SDKMessage.StreamEvent("thinking_delta", "think"));
        var streaming = JsonUtils.getMapper().readTree(snapshotBody()).get("streaming");
        assertThat(streaming.get("kind").asText()).isEqualTo("thinking");
        assertThat(streaming.get("content").asText()).isEqualTo("let me think");

        // The settled block replaces the draft.
        hub.onMessage(new SDKMessage.Assistant(new AssistantMessage(UUID.randomUUID().toString(),
            new AssistantContent(null, List.of(new ThinkingBlock("let me think", null)), null)),
            null, "glm-4.7"));
        assertThat(snapshotBody()).doesNotContain("\"streaming\"");

        // A turn that ends mid-block drops its draft too.
        hub.onMessage(new SDKMessage.StreamEvent("content_block_delta", "partial"));
        assertThat(snapshotBody()).contains("\"streaming\":{\"kind\":\"text\"");
        hub.onTurnComplete(new TurnOutcome(
            false, false, false, false, false, 5L, null, null, null, null));
        assertThat(snapshotBody()).doesNotContain("\"streaming\"");
    }

    private String snapshotBody() throws IOException {
        try (Response response = client.newCall(new Request.Builder()
                .url(url("/api/sessions/" + sessionId + "/messages?token=" + TOKEN))
                .build()).execute()) {
            assertThat(response.code()).isEqualTo(200);
            return response.body().string();
        }
    }

    @Test
    @Timeout(20)
    void snapshotHidesMetaRowsAndCollapsesCompactSummaryRows() throws Exception {

        String injectedPrompt = "This session is being continued from a previous "
            + "conversation that ran out of context. " + "filler ".repeat(500);
        UserMessage compactSummary = new UserMessage(UUID.randomUUID().toString(),
            MessageContent.ofText(injectedPrompt),
            false, true, null, MessageOrigin.USER, null, Instant.now(),
            null, null, null, null, null, null, null, null, null, null);
        UserMessage metaRow = new UserMessage(UUID.randomUUID().toString(),
            MessageContent.ofText("<system-reminder>internal bookkeeping</system-reminder>"),
            true, false, null, MessageOrigin.USER, null, Instant.now(), null, null);
        List<Message> conversation = List.of(
            compactSummary,
            metaRow,
            userText("what changed while I was away?"));
        startServer(fixedMessages(conversation));

        try (Response response = client.newCall(new Request.Builder()
                .url(url("/api/sessions/" + sessionId + "/messages?token=" + TOKEN))
                .build()).execute()) {
            assertThat(response.code()).isEqualTo(200);
            String body = response.body().string();
            assertThat(body).doesNotContain(injectedPrompt)
                .doesNotContain("filler")
                .contains("Compact summary");
            assertThat(body).doesNotContain("system-reminder")
                .doesNotContain("internal bookkeeping");
            assertThat(body).contains("what changed while I was away?");
        }
    }

    @Test
    @Timeout(20)
    void snapshotHidesAutoCompactContinuationEntirelyLikeTheTuiDoes() throws Exception {

        String injectedPrompt = "This session is being continued from a previous "
            + "conversation that ran out of context. " + "filler ".repeat(500);
        UserMessage autoCompactContinuation = new UserMessage(UUID.randomUUID().toString(),
            MessageContent.ofText(injectedPrompt),
            false, true, null, MessageOrigin.USER, null, Instant.now(),
            null, null, null, null, null, null, null, true);
        List<Message> conversation = List.of(
            autoCompactContinuation,
            userText("what changed while I was away?"));
        startServer(fixedMessages(conversation));

        try (Response response = client.newCall(new Request.Builder()
                .url(url("/api/sessions/" + sessionId + "/messages?token=" + TOKEN))
                .build()).execute()) {
            assertThat(response.code()).isEqualTo(200);
            String body = response.body().string();
            assertThat(body).doesNotContain(injectedPrompt)
                .doesNotContain("filler")
                .doesNotContain("Compact summary");
            assertThat(body).contains("what changed while I was away?");
        }
    }

    @Test
    @Timeout(20)
    void snapshotProjectsLocalCommandNoticesCompactBoundaryAndFormattedSlashTags() throws Exception {
        SystemMessage compactBoundary = new SystemMessage(
            UUID.randomUUID().toString(),
            "compact_boundary",
            "info",
            "Conversation compacted",
            null,
            Instant.now(),
            new CompactMetadata("manual", 282_000L).withCompletion(4_200L, 17_800L, 264_200L));
        UserMessage commandInput = userText(
            "<command-message>compact</command-message>\n<command-name>/compact</command-name>\n<command-args>focus on tests</command-args>");
        UserMessage commandStdout = userText(
            "<local-command-stdout>Compacted (ctrl+o to see full summary)</local-command-stdout>");
        SystemMessage localCommandError = new SystemMessage(
            UUID.randomUUID().toString(),
            "local_command",
            "info",
            "Error during compaction: API Error: upstream timeout");

        startServer(fixedMessages(List.of(
            compactBoundary,
            commandInput,
            commandStdout,
            localCommandError)));

        try (Response response = client.newCall(new Request.Builder()
                .url(url("/api/sessions/" + sessionId + "/messages?token=" + TOKEN))
                .build()).execute()) {
            assertThat(response.code()).isEqualTo(200);
            String body = response.body().string();
            assertThat(body)
                .contains("Conversation compacted")
                .contains("282.0k")
                .contains("17.8k")
                .contains("\"synthetic\":true")
                .contains("\"/compact focus on tests\"")
                .doesNotContain("<command-name>")
                .doesNotContain("<local-command-stdout>")
                .contains("Compacted (ctrl+o to see full summary)")
                .contains("Error during compaction: API Error: upstream timeout");
        }
    }

    @Test
    @Timeout(20)
    void snapshotProjectsInterruptMarkerAsStoppedAssistantWithoutUserBubbleOrExtraTurn() throws Exception {
        UserMessage firstPrompt = userText("先提交代码吧");
        UserMessage interruptBeforeOutput = new UserMessage(
            UUID.randomUUID().toString(),
            MessageContent.ofBlocks(List.of(new TextBlock(MessageConstants.INTERRUPT_MESSAGE))),
            false, false, null, null, null, Instant.parse("2026-07-10T07:20:00Z"),
            null, null, sessionId, null);
        UserMessage secondPrompt = userText("先提交代码吧");
        AssistantMessage secondReply = new AssistantMessage(
            UUID.randomUUID().toString(),
            new AssistantContent("msg_2", List.of(new TextBlock("已提交以下两个 commit：")), null));

        startServer(fixedMessages(List.of(
            firstPrompt,
            interruptBeforeOutput,
            secondPrompt,
            secondReply)));

        try (Response response = client.newCall(new Request.Builder()
                .url(url("/api/sessions/" + sessionId + "/messages?token=" + TOKEN))
                .build()).execute()) {
            assertThat(response.code()).isEqualTo(200);
            String body = response.body().string();
            assertThat(body).doesNotContain(MessageConstants.INTERRUPT_MESSAGE);
            var messages = JsonUtils.getMapper().readTree(body).path("messages");
            assertThat(messages).hasSize(4);
            assertThat(messages.get(0).path("role").asText()).isEqualTo("user");
            assertThat(messages.get(0).path("text").asText()).isEqualTo("先提交代码吧");
            // Interrupted turn before assistant output projects as a stopped assistant marker, not a user bubble.
            assertThat(messages.get(1).path("role").asText()).isEqualTo("assistant");
            assertThat(messages.get(1).path("stopped").asBoolean()).isTrue();
            assertThat(messages.get(1).path("turn").asLong()).isEqualTo(1L);
            assertThat(messages.get(1).path("content")).isEmpty();
            // Second prompt opens turn 2 (the interrupt marker did not consume a turn number).
            assertThat(messages.get(2).path("role").asText()).isEqualTo("user");
            assertThat(messages.get(3).path("turn").asLong()).isEqualTo(2L);
            assertThat(messages.get(3).path("stopped").asBoolean()).isFalse();
        }
    }

    @Test
    @Timeout(20)
    void snapshotMarksPrecedingAssistantRowStoppedOnToolUseInterruptMarker() throws Exception {
        UserMessage prompt = userText("run build");
        AssistantMessage partial = new AssistantMessage(
            UUID.randomUUID().toString(),
            new AssistantContent("msg_partial", List.of(new TextBlock("running...")), null));
        UserMessage interruptTool = new UserMessage(
            UUID.randomUUID().toString(),
            MessageContent.ofBlocks(List.of(new TextBlock(MessageConstants.INTERRUPT_MESSAGE_FOR_TOOL_USE))),
            false, false, null, null, null, Instant.parse("2026-07-10T07:25:00Z"),
            null, null, sessionId, null);

        startServer(fixedMessages(List.of(prompt, partial, interruptTool)));

        try (Response response = client.newCall(new Request.Builder()
                .url(url("/api/sessions/" + sessionId + "/messages?token=" + TOKEN))
                .build()).execute()) {
            assertThat(response.code()).isEqualTo(200);
            String body = response.body().string();
            assertThat(body).doesNotContain(MessageConstants.INTERRUPT_MESSAGE_FOR_TOOL_USE);
            var messages = JsonUtils.getMapper().readTree(body).path("messages");
            assertThat(messages).hasSize(2);
            assertThat(messages.get(0).path("role").asText()).isEqualTo("user");
            assertThat(messages.get(1).path("stopped").asBoolean()).isTrue();
            assertThat(messages.get(1).path("content").get(0).path("text").asText()).isEqualTo("running...");
        }
    }

    private record NoopSink() implements SessionSink {
        @Override public void onTurnStart(UserInput input) {}
        @Override public void onMessage(SDKMessage msg) {}
        @Override public void onError(Throwable error, boolean userCancel) {}
        @Override public void onTurnComplete(TurnOutcome outcome) {}
        @Override public void onIdle() {}
    }
}
