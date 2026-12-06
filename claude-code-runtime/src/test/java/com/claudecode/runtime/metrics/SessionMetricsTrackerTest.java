package com.claudecode.runtime.metrics;

import com.claudecode.core.engine.TranscriptSink;
import com.claudecode.core.message.Message;
import com.claudecode.core.message.Usage;
import com.claudecode.core.metrics.SessionMetricsEvent;
import com.claudecode.core.metrics.SessionMetricsSnapshot;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SessionMetricsTrackerTest {
    @Test
    void foldsWholeStepWithRetryToolTimingAndDisjointUsage() {
        AtomicLong now = new AtomicLong();
        RecordingSink sink = new RecordingSink();
        SessionMetricsTracker tracker = new SessionMetricsTracker("s", () -> sink, now::get);

        tracker.startFresh("s");
        now.set(100); tracker.beginTurn("user-1");
        now.set(1_000); tracker.beginStep();
        tracker.beginStep(); // provider retry: same logical step
        now.set(1_800); tracker.firstToken();
        now.set(2_500); tracker.usage(new Usage(10, 24, 2, 88));
        now.set(3_000); tracker.assistantMessage();
        now.set(3_100); tracker.toolCall("call-1");
        now.set(3_600); tracker.toolResult("call-1");
        now.set(3_700); tracker.endStep();
        now.set(3_800); tracker.endTurn();

        SessionMetricsSnapshot value = tracker.snapshot();
        assertTrue(value.complete());
        assertEquals(1, value.turns());
        assertEquals(1, value.steps());
        assertEquals(2_000, value.llmMs());
        assertEquals(500, value.toolMs());
        assertEquals(800, value.ttftMs());
        assertEquals(1, value.ttftSteps());
        assertEquals(1_200, value.decodeMs());
        assertEquals(24, value.decodeTokens());
        assertEquals(100, value.billedInputTokens());
        assertEquals(20.0, value.tokensPerSecond());
        assertEquals(sink.events.size(), sink.events.getLast().seq() + 1);
    }

    @Test
    void resumeClosesTheStepAndTurnLeftOpenWithSyntheticEvents() {
        AtomicLong now = new AtomicLong(0);
        RecordingSink sink = new RecordingSink();
        SessionMetricsTracker tracker = new SessionMetricsTracker("s", () -> sink, now::get);

        // A process that died mid-step: the step is open and one tool never returned.
        List<SessionMetricsEvent> persisted = List.of(
            new SessionMetricsEvent(1, 0, 100, "s", SessionMetricsEvent.Kind.SESSION_START,
                null, 0, 0, null, 0, 0, 0, 0, false),
            new SessionMetricsEvent(1, 1, 200, "s", SessionMetricsEvent.Kind.TURN_START,
                "user-1", 1, 0, null, 0, 0, 0, 0, false),
            new SessionMetricsEvent(1, 2, 1_000, "s", SessionMetricsEvent.Kind.STEP_START,
                "user-1", 1, 1, null, 0, 0, 0, 0, false),
            new SessionMetricsEvent(1, 3, 1_800, "s", SessionMetricsEvent.Kind.ASSISTANT_FIRST_TOKEN,
                "user-1", 1, 1, null, 0, 0, 0, 0, false),
            new SessionMetricsEvent(1, 4, 3_100, "s", SessionMetricsEvent.Kind.TOOL_CALL,
                "user-1", 1, 1, "call-1", 0, 0, 0, 0, false));

        now.set(50_000);
        tracker.restore("s", persisted, List.of("user-1"));

        SessionMetricsSnapshot value = tracker.snapshot();
        assertTrue(value.complete());
        assertEquals(1, value.steps(), "the interrupted step still counts");
        assertEquals(1, value.turns());
        assertEquals(800, value.ttftMs());
        assertEquals(0, value.toolMs(), "an unmatched tool contributes no tool time");

        assertEquals(2, sink.events.size(), "resume closes the step and the turn");
        SessionMetricsEvent stepEnd = sink.events.getFirst();
        assertEquals(SessionMetricsEvent.Kind.STEP_END, stepEnd.kind());
        assertTrue(stepEnd.synthetic());
        assertEquals(5, stepEnd.seq(), "recovered events continue the durable sequence");
        SessionMetricsEvent turnEnd = sink.events.get(1);
        assertEquals(SessionMetricsEvent.Kind.TURN_END, turnEnd.kind());
        assertTrue(turnEnd.synthetic());
        assertEquals(6, turnEnd.seq());
        assertEquals(1, turnEnd.turn());
    }

    @Test
    void legacyOrSequenceGapIsIncomplete() {
        SessionMetricsTracker tracker = new SessionMetricsTracker("old", () -> null,
            System::currentTimeMillis);
        tracker.restore("old", List.of(), List.of("u"));
        assertFalse(tracker.snapshot().complete());

        SessionMetricsEvent start = new SessionMetricsEvent(1, 0, 1, "old",
            SessionMetricsEvent.Kind.SESSION_START, null, 0, 0, null,
            0, 0, 0, 0, false);
        SessionMetricsEvent gap = new SessionMetricsEvent(1, 2, 2, "old",
            SessionMetricsEvent.Kind.TURN_START, "u", 1, 0, null,
            0, 0, 0, 0, false);
        tracker.restore("old", List.of(start, gap), List.of("u"));
        assertFalse(tracker.snapshot().complete());
    }

    @Test
    void liveSnapshotFollowsTheStepStillInFlightWithoutMutatingTheFold() {
        AtomicLong now = new AtomicLong();
        SessionMetricsTracker tracker = new SessionMetricsTracker("s", () -> null, now::get);

        tracker.startFresh("s");
        now.set(100);
        tracker.beginTurn("user-1");

        // Nothing open yet — the live view is exactly the settled fold.
        assertEquals(tracker.snapshot(), tracker.liveSnapshot());

        now.set(1_000);
        tracker.beginStep();

        // Streaming. The settled fold cannot move until STEP_END, which for a
        // tool-using step lands after every tool finishes; the live view must.
        now.set(1_800);
        tracker.firstToken();
        now.set(61_000);
        SessionMetricsSnapshot streaming = tracker.liveSnapshot();
        assertTrue(streaming.complete());
        assertEquals(1, streaming.turns(), "the turn in flight counts once");
        assertEquals(1, streaming.steps());
        assertEquals(60_000, streaming.llmMs(), "LLM time tracks the clock while streaming");
        assertEquals(800, streaming.ttftMs());
        assertEquals(1, streaming.ttftSteps());
        assertNull(streaming.tokensPerSecond(),
            "tok/s must not be extrapolated over an unknown output-token count");
        assertEquals(0, streaming.outputTokens());
        assertEquals(0, tracker.snapshot().steps(), "the durable fold must not move");

        // message_delta: usage and the assistant message land together, so the
        // token counts and decode speed update immediately instead of waiting
        // for the step's tool calls to finish.
        now.set(61_800);
        tracker.usage(new Usage(10, 1_200, 2, 88));
        tracker.assistantMessage();
        now.set(90_000);
        SessionMetricsSnapshot afterMessage = tracker.liveSnapshot();
        assertEquals(60_800, afterMessage.llmMs(),
            "LLM time freezes at the assistant message even though the step stays open");
        assertEquals(1_200, afterMessage.outputTokens());
        assertEquals(100, afterMessage.billedInputTokens());
        assertEquals(20.0, afterMessage.tokensPerSecond());

        // A tool that is still running is credited from its start.
        now.set(90_000);
        tracker.toolCall("call-1");
        now.set(95_000);
        assertEquals(5_000, tracker.liveSnapshot().toolMs());

        // Closing the step must land on exactly what the live view predicted.
        now.set(95_000);
        tracker.toolResult("call-1");
        tracker.endStep();
        SessionMetricsSnapshot settled = tracker.snapshot();
        assertEquals(afterMessage.llmMs(), settled.llmMs());
        assertEquals(afterMessage.outputTokens(), settled.outputTokens());
        assertEquals(afterMessage.ttftMs(), settled.ttftMs());
        assertEquals(5_000, settled.toolMs());
        assertEquals(1, settled.steps());
        assertEquals(settled, tracker.liveSnapshot(), "no open step → no projection");
    }

    @Test
    void liveSnapshotStaysIncompleteWhenTheFoldIs() {
        SessionMetricsTracker tracker = new SessionMetricsTracker("old", () -> null,
            System::currentTimeMillis);
        tracker.restore("old", List.of(), List.of("u"));
        assertFalse(tracker.liveSnapshot().complete(),
            "an unusable fold must not be dressed up as live progress");
        assertEquals(tracker.snapshot(), tracker.liveSnapshot());
    }

    @Test
    void officialAppendedPromptWithoutMetricTurnInvalidatesCoverage() {        SessionMetricsEvent start = new SessionMetricsEvent(1, 0, 1, "s",
            SessionMetricsEvent.Kind.SESSION_START, null, 0, 0, null,
            0, 0, 0, 0, false);
        SessionMetricsTracker tracker = new SessionMetricsTracker("s", () -> null,
            System::currentTimeMillis);

        tracker.restore("s", List.of(start), List.of("official-user"));

        assertFalse(tracker.snapshot().complete());
    }

    private static final class RecordingSink implements TranscriptSink {
        private final List<SessionMetricsEvent> events = new ArrayList<>();
        @Override public void record(String sessionId, Message message) {}
        @Override public void recordSessionMetrics(String sessionId, SessionMetricsEvent event) {
            events.add(event);
        }
    }
}
