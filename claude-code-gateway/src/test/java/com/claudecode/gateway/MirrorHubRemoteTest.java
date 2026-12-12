package com.claudecode.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import com.claudecode.core.serialization.JsonUtils;
import com.claudecode.core.message.SDKMessage;
import com.claudecode.core.message.Usage;
import com.claudecode.runtime.sessionhost.SessionHostInfo;
import com.claudecode.runtime.sessionhost.SessionHostRegistry;
import com.claudecode.runtime.sessionhost.SessionHostSession;
import com.claudecode.runtime.sessionhost.SessionOpenRequest;
import com.claudecode.runtime.sessionlink.SessionLinkEventSink;
import com.claudecode.runtime.turn.SessionEventHub;
import com.claudecode.runtime.turn.SessionSink;
import com.claudecode.runtime.turn.TurnOutcome;
import com.claudecode.runtime.turn.UserInput;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import org.apache.commons.lang3.Strings;
import org.junit.jupiter.api.Test;

class MirrorHubRemoteTest {

    private final SessionHostRegistry registry = new SessionHostRegistry(
        new SessionHostRegistry.Activator() {
            @Override public CompletableFuture<SessionHostSession> activate(
                    SessionOpenRequest request) {
                throw new UnsupportedOperationException("not used by this test");
            }
            @Override public List<SessionHostInfo> list() {
                return List.of();
            }
        });

    @Test
    void remoteEventIsJournaledWithSessionIdAndUnchangedPayload() {
        MirrorHub hub = new MirrorHub(registry);
        ObjectNode payload = JsonUtils.getMapper().createObjectNode()
            .put("name", "Bash").put("result", "ok");

        hub.publishRemote("remote-1", "tool.completed", payload);

        List<MirrorHub.MirrorFrame> replay = hub.replayAfter(0);
        assertThat(replay).hasSize(1);
        MirrorHub.MirrorFrame frame = replay.getFirst();
        assertThat(frame.event()).isEqualTo("tool.completed");
        assertThat(frame.data()).contains("\"session_id\":\"remote-1\"");
        assertThat(frame.data()).contains("\"result\":\"ok\"");
        assertThat(payload.has("session_id")).isFalse();
    }

    @Test
    void remoteToolStartedPromotesStructuredInputRawForWebUiSummaries() {
        MirrorHub hub = new MirrorHub(registry);
        ObjectNode raw = JsonUtils.getMapper().createObjectNode()
            .put("command", "git status")
            .put("description", "Check workspace status");
        ObjectNode payload = JsonUtils.getMapper().createObjectNode()
            .put("name", "Bash")
            .put("tool_use_id", "tu-1")
            .put("input", raw.toString());
        payload.set("input_raw", raw);

        hub.publishRemote("remote-1", "tool.started", payload);

        List<MirrorHub.MirrorFrame> replay = hub.replayAfter(0);
        assertThat(replay).hasSize(1);
        var data = JsonUtils.getMapper().valueToTree(
            replay.getFirst().data());
        assertThat(data.asText()).contains("\"description\":\"Check workspace status\"");
        assertThat(data.asText()).contains("\"input\":{\"command\":\"git status\",\"description\":\"Check workspace status\"}");
    }

    @Test
    void remoteTurnCompletedNormalizesTurnUsageToCanonicalWireFields() throws Exception {
        MirrorHub hub = new MirrorHub(registry);
        ObjectNode payload = JsonUtils.getMapper().createObjectNode()
            .put("content", "done")
            .put("done", true)
            .put("input_tokens", 120)
            .put("output_tokens", 733)
            .put("cache_creation_input_tokens", 45)
            .put("cache_read_input_tokens", 800)
            .put("duration_ms", 1500);

        hub.publishRemote("remote-1", "turn.completed", payload);

        List<MirrorHub.MirrorFrame> replay = hub.replayAfter(0);
        assertThat(replay).hasSize(1);
        var frameJson = JsonUtils.getMapper().readTree(replay.getFirst().data());
        var turnUsage = frameJson.path("turn_usage");
        assertThat(turnUsage.isObject()).isTrue();
        assertThat(turnUsage.path("uncached_input_tokens").asLong(-1)).isEqualTo(120L);
        assertThat(turnUsage.path("output_tokens").asLong(-1)).isEqualTo(733L);
        assertThat(turnUsage.path("cache_write_tokens").asLong(-1)).isEqualTo(45L);
        assertThat(turnUsage.path("cache_read_tokens").asLong(-1)).isEqualTo(800L);
        assertThat(turnUsage.path("total_tokens").asLong(-1)).isEqualTo(1698L);
        assertThat(turnUsage.has("input_tokens")).isFalse();
        assertThat(turnUsage.has("cache_creation_input_tokens")).isFalse();
        assertThat(turnUsage.has("cache_read_input_tokens")).isFalse();
    }

    @Test
    void remoteTurnCompletedFromSessionLinkSinkLocksCanonicalWireContract() throws Exception {
        MirrorHub hub = new MirrorHub(registry);
        SessionLinkEventSink sink = new SessionLinkEventSink("remote-tui-1",
            frame -> hub.publishRemote(frame.sessionId(), frame.name(), frame.payload()));

        sink.onTurnStart(UserInput.of("check usage", "check usage", Map.of(), "default"));
        sink.onMessage(new SDKMessage.Result("success", List.of(),
            new Usage(120, 733, 45, 800), Map.of(), Map.of(),
            "remote-tui-1", 0, List.of(), "off", null, 4321L, 4000L, 1, 1, 1, 1,
            "end_turn", "res-1", "all good", false, List.of()));

        MirrorHub.MirrorFrame completed = hub.replayAfter(0).stream()
            .filter(f -> Strings.CS.equals("turn.completed", f.event()))
            .findFirst().orElseThrow();
        JsonNode data = JsonUtils.getMapper().readTree(completed.data());
        assertThat(data.path("session_id").asText()).isEqualTo("remote-tui-1");
        assertThat(data.path("done").asBoolean()).isTrue();
        assertThat(data.path("elapsed_ms").asLong(-1)).isEqualTo(4321L);
        assertThat(data.has("user_cancel")).isTrue();
        assertThat(data.path("user_cancel").asBoolean(true)).isFalse();
        assertThat(data.path("stop_reason").asText()).isEqualTo("end_turn");

        JsonNode turnUsage = data.path("turn_usage");
        assertThat(turnUsage.isObject()).isTrue();
        assertThat(turnUsage.path("uncached_input_tokens").isIntegralNumber()).isTrue();
        assertThat(turnUsage.path("output_tokens").isIntegralNumber()).isTrue();
        assertThat(turnUsage.path("cache_write_tokens").isIntegralNumber()).isTrue();
        assertThat(turnUsage.path("cache_read_tokens").isIntegralNumber()).isTrue();
        assertThat(turnUsage.path("total_tokens").isIntegralNumber()).isTrue();
        assertThat(turnUsage.path("uncached_input_tokens").asLong()).isEqualTo(120L);
        assertThat(turnUsage.path("output_tokens").asLong()).isEqualTo(733L);
        assertThat(turnUsage.path("cache_write_tokens").asLong()).isEqualTo(45L);
        assertThat(turnUsage.path("cache_read_tokens").asLong()).isEqualTo(800L);
        assertThat(turnUsage.path("total_tokens").asLong()).isEqualTo(1698L);
    }

    @Test
    void remoteTurnCompletedFallbackPromotesMetadataElapsedMsAndUserCancel() throws Exception {
        MirrorHub hub = new MirrorHub(registry);
        SessionLinkEventSink sink = new SessionLinkEventSink("remote-tui-2",
            frame -> hub.publishRemote(frame.sessionId(), frame.name(), frame.payload()));

        sink.onTurnStart(UserInput.of("cancel me", "cancel me", Map.of(), "default"));
        sink.onTurnComplete(new TurnOutcome(true, false, 2500L, null, null, null, "default"));

        MirrorHub.MirrorFrame completed = hub.replayAfter(0).stream()
            .filter(f -> Strings.CS.equals("turn.completed", f.event()))
            .findFirst().orElseThrow();
        JsonNode data = JsonUtils.getMapper().readTree(completed.data());
        assertThat(data.path("elapsed_ms").asLong(-1)).isEqualTo(2500L);
        assertThat(data.path("user_cancel").asBoolean(false)).isTrue();
    }

    @Test
    void journalingDoesNotNeedTheHubMonitorHeldByDetach() throws InterruptedException {
        MirrorHub hub = new MirrorHub(registry);
        Thread publisher = Thread.ofVirtual().start(() ->
            hub.publishRemote("remote-1", "tool.completed", null));

        synchronized (hub) {
            publisher.join(2_000);
            assertThat(publisher.isAlive()).isFalse();
        }
    }

    @Test
    void remoteEventIsIgnoredWhenSessionIsAlreadyFollowedLocally() {
        MirrorHub hub = new MirrorHub(registry);
        SessionEventHub events = new SessionEventHub(new NoopSink(), _ -> {});
        SessionHostInfo info = new SessionHostInfo(
            "local-1", "/work", "local session", 0, Instant.now(), "main");
        SessionHostSession local = new SessionHostSession(
            info, events, _ -> CompletableFuture.completedFuture(null));
        hub.attachSession(local);

        hub.publishRemote("local-1", "output.text",
            JsonUtils.getMapper().createObjectNode().put("content", "duplicate text"));
        hub.publishRemote("local-1", "output.thinking",
            JsonUtils.getMapper().createObjectNode().put("content", "duplicate thinking"));

        assertThat(hub.replayAfter(0)).isEmpty();
    }

    @Test
    void remoteTurnRequestUpdatesLiveMessageCountWithoutJournalingOrFanningOut() {
        MirrorHub hub = new MirrorHub(registry);
        List<String> liveEvents = new ArrayList<>();
        AutoCloseable sub = hub.subscribe(frame -> liveEvents.add(frame.event()));
        try {
            SessionLinkEventSink sink = new SessionLinkEventSink("remote-tui-count",
                frame -> hub.publishRemote(frame.sessionId(), frame.name(), frame.payload()));

            sink.onTurnStart(UserInput.of("long task", "long task", Map.of(), "default"));
            sink.onMessage(new SDKMessage.StreamRequestStart("anthropic.claude-opus-5-5", 3));
            assertThat(hub.liveMessageCount("remote-tui-count")).hasValue(3);

            sink.onMessage(new SDKMessage.StreamRequestStart("anthropic.claude-opus-5-5", 7));
            assertThat(hub.liveMessageCount("remote-tui-count")).hasValue(7);

            sink.onMessage(new SDKMessage.StreamRequestStart("anthropic.claude-opus-5-5", 11));
            assertThat(hub.liveMessageCount("remote-tui-count")).hasValue(11);

            // Non-integral or negative message_count must not clobber the valid live count.
            hub.publishRemote("remote-tui-count", "turn.request",
                JsonUtils.getMapper().createObjectNode().put("message_count", "not-a-number"));
            hub.publishRemote("remote-tui-count", "turn.request",
                JsonUtils.getMapper().createObjectNode().put("message_count", -1));
            assertThat(hub.liveMessageCount("remote-tui-count")).hasValue(11);

            List<String> journaled = hub.replayAfter(0).stream().map(MirrorHub.MirrorFrame::event).toList();
            assertThat(journaled).containsExactly("turn.started", "turn.model");
            assertThat(liveEvents).containsExactly("turn.started", "turn.model");
        } finally {
            try { sub.close(); } catch (Exception _) {}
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
