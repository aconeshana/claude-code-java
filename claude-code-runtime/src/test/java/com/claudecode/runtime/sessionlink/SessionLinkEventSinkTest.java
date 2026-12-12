package com.claudecode.runtime.sessionlink;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.claudecode.core.message.AssistantContent;
import com.claudecode.core.message.AssistantMessage;
import com.claudecode.core.message.MessageContent;
import com.claudecode.core.message.MessageOrigin;
import com.claudecode.core.message.SDKMessage;
import com.claudecode.core.message.TextBlock;
import com.claudecode.core.message.ThinkingBlock;
import com.claudecode.core.message.ToolResultBlock;
import com.claudecode.core.message.ToolUseBlock;
import com.claudecode.core.message.UserMessage;
import com.claudecode.core.message.Usage;
import com.claudecode.core.serialization.JsonUtils;
import com.claudecode.runtime.turn.TurnOutcome;
import com.claudecode.runtime.turn.UserInput;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.apache.commons.lang3.Strings;

class SessionLinkEventSinkTest {

    @Test
    void projectsAssistantAndToolBlocksWithoutTerminalRendering() {
        List<SessionLinkFrame> frames = new ArrayList<>();
        SessionLinkEventSink sink = new SessionLinkEventSink("session-7", frames::add);
        var input = JsonUtils.getMapper().createObjectNode().put("command", "pwd");

        sink.onTurnStart(UserInput.of("hello", "hello", Map.of(), "default"));
        sink.onMessage(new SDKMessage.StreamRequestStart("claude-opus-4-6", 3));
        sink.onMessage(new SDKMessage.Assistant(new AssistantMessage("a1",
            AssistantContent.of("m1", List.of(
                new ThinkingBlock("checking", null),
                new TextBlock("working"),
                new ToolUseBlock("tool-1", "Bash", input)))), Usage.EMPTY));
        sink.onMessage(new SDKMessage.User(new UserMessage("u1",
            MessageContent.ofBlocks(List.of(new ToolResultBlock("tool-1",
                List.of(new TextBlock("/project")), false))))));

        assertEquals(List.of("turn.started", "turn.model", "output.thinking", "output.text",
            "tool.started", "tool.completed"), frames.stream().map(SessionLinkFrame::name).toList());
        assertEquals("hello", frames.getFirst().payload().path("display_text").asText());
        assertEquals("tui", frames.getFirst().payload().path("origin").asText());
        assertEquals("default", frames.getFirst().payload().path("permission_mode").asText());
        assertEquals("claude-opus-4-6", frames.get(1).payload().path("model").asText());
        assertEquals("checking", frames.get(2).payload().path("content").asText());
        // Go cc-connect's outputThinkingPayload declares only `content` and decodes with
        // DisallowUnknownFields, so any extra field (message_id or metadata) kills the link.
        assertEquals(Set.of("content"), fieldNames(frames.get(2)), "output.thinking");
        assertEquals("Bash", frames.get(4).payload().path("name").asText());
        assertEquals(Set.of("name", "input", "input_raw"), fieldNames(frames.get(4)), "tool.started");
        assertEquals("pwd", frames.get(4).payload().path("input_raw").path("command").asText());
        // toolCompletedPayload declares no tool_use_id either; cc-connect correlates a result
        // with its call by name, and the Web UI falls back to its pending-call match.
        assertEquals(Set.of("name", "result", "status", "success"), fieldNames(frames.get(5)),
            "tool.completed");
        assertEquals("/project", frames.get(5).payload().path("result").asText());
        assertTrue(frames.get(5).payload().path("success").asBoolean());
    }

    /**
     * Every event payload must fit the Go cc-connect struct it decodes into: that client decodes
     * with {@code DisallowUnknownFields}, and the first unknown field tears down the whole link
     * (every attached IM session with it). Only {@code output.text} and {@code turn.completed}
     * declare an open {@code metadata} map; the rest are closed.
     */
    @Test
    void payloadsFitTheGoSessionHostSchema() {
        List<SessionLinkFrame> frames = new ArrayList<>();
        SessionLinkEventSink sink = new SessionLinkEventSink("session-schema", frames::add);
        var input = JsonUtils.getMapper().createObjectNode().put("command", "pwd");

        sink.onTurnStart(UserInput.of("hello", "hello", Map.of(), "default"));
        sink.onMessage(new SDKMessage.StreamRequestStart("claude-opus-4-6", 3));
        sink.onMessage(new SDKMessage.StreamRequestStart("claude-opus-4-6", 5));
        sink.onMessage(new SDKMessage.Assistant(new AssistantMessage("a1",
            AssistantContent.of("m1", List.of(
                new TextBlock("working"),
                new ThinkingBlock("checking", null),
                new ToolUseBlock("tool-1", "Bash", input)))), Usage.EMPTY));
        sink.onMessage(new SDKMessage.User(new UserMessage("u1",
            MessageContent.ofBlocks(List.of(new ToolResultBlock("tool-1",
                List.of(new TextBlock("/project")), false))))));
        sink.onMessage(result("done"));
        sink.onError(new IllegalStateException("boom"), false);

        Map<String, Set<String>> allowed = Map.of(
            "turn.started", Set.of("display_text", "permission_mode", "origin",
                "model_override", "effort_override"),
            "turn.model", Set.of("model", "message_count"),
            "output.text", Set.of("content", "synthetic", "metadata"),
            "output.thinking", Set.of("content"),
            "tool.started", Set.of("name", "input", "input_raw"),
            "tool.completed", Set.of("name", "result", "status", "exit_code", "success"),
            "turn.completed", Set.of("content", "done", "input_tokens", "output_tokens",
                "cache_creation_input_tokens", "cache_read_input_tokens", "metadata"),
            "session.error", Set.of("message"));
        for (SessionLinkFrame frame : frames) {
            Set<String> declared = allowed.get(frame.name());
            if (declared == null) continue; // Events cc-connect does not know are ignored whole.
            assertTrue(declared.containsAll(fieldNames(frame)),
                frame.name() + " sends fields cc-connect rejects: " + fieldNames(frame));
        }
        // Guards the table above: every schema-bearing event is actually exercised here.
        Set<String> emitted = new HashSet<>();
        for (SessionLinkFrame frame : frames) emitted.add(frame.name());
        emitted.retainAll(allowed.keySet());
        assertEquals(allowed.keySet(), emitted);
    }

    private static Set<String> fieldNames(SessionLinkFrame frame) {
        Set<String> names = new LinkedHashSet<>();
        frame.payload().fieldNames().forEachRemaining(names::add);
        return names;
    }

    @Test
    void drainedMidTurnPromptReachesTheImAsUserInput() {
        List<SessionLinkFrame> frames = new ArrayList<>();
        SessionLinkEventSink sink = new SessionLinkEventSink("session-mid-turn", frames::add);

        sink.onTurnStart(UserInput.of("long task", "long task", Map.of(), "default"));
        sink.onMessage(new SDKMessage.User(new UserMessage("u-mid",
            MessageContent.ofText("also check the logs"), false, false, null,
            MessageOrigin.SYSTEM, null, Instant.now(), null, "default",
            "session-mid-turn", null)));
        // A background notification rides the same origin and must stay out of the IM.
        sink.onMessage(new SDKMessage.User(new UserMessage("u-note",
            MessageContent.ofText("background task finished"), true, false, null,
            MessageOrigin.SYSTEM, null, Instant.now(), null, null,
            "session-mid-turn", null)));

        assertEquals(List.of("turn.started", "turn.started"),
            frames.stream().map(SessionLinkFrame::name).toList());
        SessionLinkFrame midTurn = frames.get(1);
        assertEquals("also check the logs", midTurn.payload().path("display_text").asText());
        assertEquals("default", midTurn.payload().path("permission_mode").asText());
        // cc-connect echoes host input only when the origin is not "remote".
        assertFalse(Strings.CS.equals("remote", midTurn.payload().path("origin").asText()),
            "a TUI/Web insertion must be echoed into the IM thread");
        assertEquals(Set.of("display_text", "permission_mode", "origin"),
            fieldNames(midTurn), "mid-turn turn.started");
    }

    @Test
    void turnStartedCarriesRemoteInputOrigin() {
        List<SessionLinkFrame> frames = new ArrayList<>();
        SessionLinkEventSink sink = new SessionLinkEventSink("session-remote", frames::add);

        sink.onTurnStart(UserInput.of("from Feishu", "from Feishu", Map.of(), "default")
            .withInputOrigin("remote"));

        assertEquals("remote", frames.getFirst().payload().path("origin").asText());
    }

    @Test
    void emitsExactlyOneTerminalEventEvenWhenSdkResultAlreadyArrived() {
        List<SessionLinkFrame> frames = new ArrayList<>();
        SessionLinkEventSink sink = new SessionLinkEventSink("session-8", frames::add);
        sink.onTurnStart(UserInput.of("hello", "hello", Map.of(), "default"));
        sink.onMessage(result("done"));
        sink.onTurnComplete(new TurnOutcome(false, false, 8L, null, null, null, "default"));

        List<SessionLinkFrame> completed = frames.stream()
            .filter(frame -> Strings.CS.equals("turn.completed", frame.name())).toList();
        assertEquals(1, completed.size());
        assertEquals("done", completed.getFirst().payload().path("content").asText());
        assertTrue(completed.getFirst().payload().path("done").asBoolean());
        assertFalse(completed.getFirst().payload().path("metadata").has("fallback"));
    }

    @Test
    void keepsTurnFailureRecoverableAndStillPublishesCompletion() {
        List<SessionLinkFrame> frames = new ArrayList<>();
        SessionLinkEventSink sink = new SessionLinkEventSink("session-error", frames::add);

        sink.onTurnStart(UserInput.of("retry", "retry", Map.of(), "default"));
        sink.onError(new IllegalStateException("network timeout"), false);
        sink.onTurnComplete(new TurnOutcome(false, false, 12L, null, null, null, "default"));

        assertEquals(List.of("turn.started", "session.error", "turn.completed"),
            frames.stream().map(SessionLinkFrame::name).toList());
        assertEquals("network timeout", frames.get(1).payload().path("message").asText());
        assertTrue(frames.get(2).payload().path("done").asBoolean());
        assertTrue(frames.get(2).payload().path("metadata").path("fallback").asBoolean());
    }

    @Test
    void userCancellationCompletesTurnWithoutPublishingSessionError() {
        List<SessionLinkFrame> frames = new ArrayList<>();
        SessionLinkEventSink sink = new SessionLinkEventSink("session-cancel", frames::add);

        sink.onTurnStart(UserInput.of("stop", "stop", Map.of(), "default"));
        sink.onError(new IllegalStateException("Request interrupted"), true);
        sink.onTurnComplete(new TurnOutcome(true, false, 5L, null, null, null, "default"));

        assertEquals(List.of("turn.started", "turn.completed"),
            frames.stream().map(SessionLinkFrame::name).toList());
        assertTrue(frames.getLast().payload().path("metadata").path("user_cancel").asBoolean());
    }

    @Test
    void resultTurnCompletedCarriesDurationMsInMetadata() {
        List<SessionLinkFrame> frames = new ArrayList<>();
        SessionLinkEventSink sink = new SessionLinkEventSink("session-duration", frames::add);
        sink.onTurnStart(UserInput.of("hello", "hello", Map.of(), "default"));
        sink.onMessage(new SDKMessage.Result("success", List.of(),
            new Usage(120, 733, 45, 800), Map.of(), Map.of(),
            "session-duration", 0, List.of(), "off", null, 4321L, 4000L, 1, 1, 1, 1,
            "end_turn", "r-dur", "done", false, List.of()));

        SessionLinkFrame completed = frames.stream()
            .filter(frame -> Strings.CS.equals("turn.completed", frame.name()))
            .findFirst().orElseThrow();
        assertEquals(4321L, completed.payload().path("metadata").path("elapsed_ms").asLong(-1));
    }

    @Test
    void deduplicatesRepeatedSameModelRequestsWithinTurnWhilePreservingCounts() {
        List<SessionLinkFrame> frames = new ArrayList<>();
        SessionLinkEventSink sink = new SessionLinkEventSink("session-multi-step", frames::add);
        var input = JsonUtils.getMapper().createObjectNode().put("command", "ls");

        // Turn 1: three tool-loop iterations on the same model, then a mid-turn fallback switch.
        sink.onTurnStart(UserInput.of("investigate", "investigate", Map.of(), "default"));
        sink.onMessage(new SDKMessage.StreamRequestStart("anthropic.claude-opus-5-5", 3));
        sink.onMessage(new SDKMessage.Assistant(new AssistantMessage("a1",
            AssistantContent.of("m1", List.of(new ToolUseBlock("t1", "Bash", input)))), Usage.EMPTY));
        sink.onMessage(new SDKMessage.User(new UserMessage("u1",
            MessageContent.ofBlocks(List.of(new ToolResultBlock("t1",
                List.of(new TextBlock("ok")), false))))));
        sink.onMessage(new SDKMessage.StreamRequestStart("anthropic.claude-opus-5-5", 5));
        sink.onMessage(new SDKMessage.Assistant(new AssistantMessage("a2",
            AssistantContent.of("m2", List.of(new ToolUseBlock("t2", "Bash", input)))), Usage.EMPTY));
        sink.onMessage(new SDKMessage.User(new UserMessage("u2",
            MessageContent.ofBlocks(List.of(new ToolResultBlock("t2",
                List.of(new TextBlock("ok2")), false))))));
        sink.onMessage(new SDKMessage.StreamRequestStart("anthropic.claude-opus-5-5", 7));
        sink.onMessage(new SDKMessage.StreamRequestStart("claude-sonnet-4-6", 9));
        sink.onMessage(new SDKMessage.StreamRequestStart("claude-sonnet-4-6", 11));
        sink.onMessage(result("turn 1 done"));
        sink.onTurnComplete(new TurnOutcome(false, false, 100L, null, null, null, "default"));

        // Turn 2: same model as end of turn 1 must be announced once for the new turn, then deduped.
        sink.onTurnStart(UserInput.of("follow up", "follow up", Map.of(), "default"));
        sink.onMessage(new SDKMessage.StreamRequestStart("claude-sonnet-4-6", 13));
        sink.onMessage(new SDKMessage.StreamRequestStart("claude-sonnet-4-6", 15));
        sink.onMessage(result("turn 2 done"));

        List<SessionLinkFrame> modelFrames = frames.stream()
            .filter(frame -> Strings.CS.equals("turn.model", frame.name()))
            .toList();
        assertEquals(3, modelFrames.size(), "only first request per turn and model switches emit turn.model");
        assertEquals("anthropic.claude-opus-5-5", modelFrames.getFirst().payload().path("model").asText());
        assertEquals(3, modelFrames.getFirst().payload().path("message_count").asInt());
        assertEquals("claude-sonnet-4-6", modelFrames.get(1).payload().path("model").asText());
        assertEquals(9, modelFrames.get(1).payload().path("message_count").asInt());
        assertEquals("claude-sonnet-4-6", modelFrames.get(2).payload().path("model").asText());
        assertEquals(13, modelFrames.get(2).payload().path("message_count").asInt());

        List<SessionLinkFrame> requestFrames = frames.stream()
            .filter(frame -> Strings.CS.equals("turn.request", frame.name()))
            .toList();
        assertEquals(List.of(5, 7, 11, 15),
            requestFrames.stream().map(frame -> frame.payload().path("message_count").asInt()).toList());
        assertTrue(requestFrames.stream().allMatch(frame -> Set.of("message_count").equals(fieldNames(frame))),
            "turn.request carries a uniform message_count-only payload");
    }

    @Test
    void blankModelWhitespaceAndMidTurnSteeringPreserveModelDedup() {
        List<SessionLinkFrame> frames = new ArrayList<>();
        SessionLinkEventSink sink = new SessionLinkEventSink("session-blank-model", frames::add);

        sink.onTurnStart(UserInput.of("hello", "hello", Map.of(), "default"));
        sink.onMessage(new SDKMessage.StreamRequestStart(null, 2));
        sink.onMessage(new SDKMessage.StreamRequestStart("   ", 3));
        sink.onMessage(new SDKMessage.StreamRequestStart("  anthropic.claude-opus-5-5  ", 4));
        // Intervening blank model must not clear lastPublishedModel.
        sink.onMessage(new SDKMessage.StreamRequestStart(null, 5));
        sink.onMessage(new SDKMessage.StreamRequestStart("anthropic.claude-opus-5-5", 6));
        // Mid-turn user steering emits turn.started but keeps the current model announced.
        sink.onMessage(new SDKMessage.User(new UserMessage("u-mid",
            MessageContent.ofText("keep going"), false, false, null,
            MessageOrigin.SYSTEM, null, Instant.now(), null, "default",
            "session-blank-model", null)));
        sink.onMessage(new SDKMessage.StreamRequestStart("anthropic.claude-opus-5-5", 8));

        assertEquals(List.of("turn.started", "turn.request", "turn.request", "turn.model",
                "turn.request", "turn.request", "turn.started", "turn.request"),
            frames.stream().map(SessionLinkFrame::name).toList());
        assertEquals("anthropic.claude-opus-5-5", frames.get(3).payload().path("model").asText());
        assertEquals(8, frames.get(7).payload().path("message_count").asInt());
    }

    private static SDKMessage.Result result(String text) {
        return new SDKMessage.Result("success", List.of(), Usage.EMPTY, Map.of(), Map.of(),
            "session-8", 0, List.of(), "off", null, 1, 1, 1, 1, 1, 1,
            "end_turn", "r1", text, false, List.of());
    }
}
