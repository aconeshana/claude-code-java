package com.claudecode.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import com.claudecode.core.serialization.JsonUtils;
import com.claudecode.core.message.SDKMessage;
import com.claudecode.runtime.sessionhost.SessionHostInfo;
import com.claudecode.runtime.sessionhost.SessionHostRegistry;
import com.claudecode.runtime.sessionhost.SessionHostSession;
import com.claudecode.runtime.sessionhost.SessionOpenRequest;
import com.claudecode.runtime.turn.SessionEventHub;
import com.claudecode.runtime.turn.SessionSink;
import com.claudecode.runtime.turn.TurnOutcome;
import com.claudecode.runtime.turn.UserInput;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CompletableFuture;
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

    private record NoopSink() implements SessionSink {
        @Override public void onTurnStart(UserInput input) {}
        @Override public void onMessage(SDKMessage msg) {}
        @Override public void onError(Throwable error, boolean userCancel) {}
        @Override public void onTurnComplete(TurnOutcome outcome) {}
        @Override public void onIdle() {}
    }
}
