package com.claudecode.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import com.claudecode.core.message.MessageContent;
import com.claudecode.core.message.MessageOrigin;
import com.claudecode.core.message.SDKMessage;
import com.claudecode.core.message.SystemMessage;
import com.claudecode.core.message.UserMessage;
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
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;

/** Verifies how MirrorHub translates system title updates and status transitions into SSE frames. */
class MirrorHubSystemEventsTest {

    private static final SessionSink NOOP_SINK = new SessionSink() {
        @Override public void onTurnStart(UserInput input) {}
        @Override public void onMessage(SDKMessage msg) {}
        @Override public void onError(Throwable error, boolean userCancel) {}
        @Override public void onTurnComplete(TurnOutcome outcome) {}
        @Override public void onIdle() {}
    };

    private static MirrorHub hubWithAttachedSession(String sessionId, SessionEventHub events) {
        MirrorHub hub = new MirrorHub(new SessionHostRegistry(new SessionHostRegistry.Activator() {
            @Override public CompletableFuture<SessionHostSession> activate(
                    SessionOpenRequest request) {
                throw new UnsupportedOperationException("not used");
            }
            @Override public List<SessionHostInfo> list() {
                return List.of();
            }
        }));
        SessionHostSession host = new SessionHostSession(
            new SessionHostInfo(sessionId, "/repo", "", 0, Instant.now(), ""),
            events,
            _ -> CompletableFuture.completedFuture(null));
        hub.attachSession(host);
        return hub;
    }

    @Test
    void aiTitleSystemMessagePublishesSessionsChangedWithoutChatOutput() {
        SessionEventHub events = new SessionEventHub(NOOP_SINK, null);
        MirrorHub hub = hubWithAttachedSession("sess-title", events);
        List<MirrorHub.MirrorFrame> frames = new ArrayList<>();
        hub.subscribe(frames::add);

        events.onMessage(new SDKMessage.System(
            new SystemMessage(UUID.randomUUID().toString(), "ai_title", "info", "Fix WebUI auto naming")));

        assertThat(frames).extracting(MirrorHub.MirrorFrame::event)
            .containsExactly("sessions.changed");
    }

    @Test
    void midTurnDrainedPromptPublishesTurnStartedWithoutADroneRow() throws Exception {
        SessionEventHub events = new SessionEventHub(NOOP_SINK, null);
        MirrorHub hub = hubWithAttachedSession("sess-mid-turn", events);
        List<MirrorHub.MirrorFrame> frames = new ArrayList<>();
        hub.subscribe(frames::add);

        events.onMessage(new SDKMessage.User(new UserMessage(
            UUID.randomUUID().toString(), MessageContent.ofText("also check the logs"),
            false, false, null, MessageOrigin.SYSTEM, null, Instant.now(), null, "default",
            "sess-mid-turn", null)));
        // A background notification rides the same origin and stays out of the transcript.
        events.onMessage(new SDKMessage.User(new UserMessage(
            UUID.randomUUID().toString(), MessageContent.ofText("background task finished"),
            true, false, null, MessageOrigin.SYSTEM, null, Instant.now(), null, null,
            "sess-mid-turn", null)));

        assertThat(frames).extracting(MirrorHub.MirrorFrame::event)
            .containsExactly("turn.started");
        JsonNode data = JsonUtils.getMapper().readTree(frames.getFirst().data());
        assertThat(data.path("display_text").asText()).isEqualTo("also check the logs");
        assertThat(data.path("origin").asText()).isEqualTo("web");
        assertThat(data.path("permission_mode").asText()).isEqualTo("default");
        assertThat(data.path("time").asLong()).isPositive();
    }

    @Test
    void statusMessagePublishesTransientStatusChanged() throws Exception {
        SessionEventHub events = new SessionEventHub(NOOP_SINK, null);
        MirrorHub hub = hubWithAttachedSession("sess-compact", events);
        List<MirrorHub.MirrorFrame> frames = new ArrayList<>();
        hub.subscribe(frames::add);

        events.onMessage(new SDKMessage.Status("compacting", null, null));
        events.onMessage(new SDKMessage.Status(null, "success", null));

        assertThat(frames).hasSize(2);
        assertThat(frames.getFirst().event()).isEqualTo("status.changed");
        assertThat(frames.getFirst().id()).isEqualTo(0L);
        JsonNode first = JsonUtils.getMapper().readTree(frames.getFirst().data());
        assertThat(first.path("status").asText()).isEqualTo("compacting");
        assertThat(frames.get(1).event()).isEqualTo("status.changed");
        JsonNode second = JsonUtils.getMapper().readTree(frames.get(1).data());
        assertThat(second.path("status").isNull()).isTrue();
    }
}
