package com.claudecode.ui.lanterna.components;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.Callable;
import java.util.concurrent.Delayed;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link SpinnerStateMachine} — drives it with a synchronous
 * {@code uiInvoker}, virtual clock, and manual stall scheduler (so {@link SpinnerComponent}
 * mutations happen deterministically with zero {@code Thread.sleep} flakiness).
 */
class SpinnerStateMachineTest {

    private static final Consumer<Runnable> SYNC = Runnable::run;

    private final AtomicLong clockMs = new AtomicLong(10_000L);
    private final ManualStallScheduler stallScheduler = new ManualStallScheduler(clockMs);
    private final SpinnerComponent spinner = new SpinnerComponent(clockMs::get);

    private SpinnerStateMachine newMachine() {
        return new SpinnerStateMachine(SYNC, spinner, STALL_MS, POLL_MS,
            clockMs::get, stallScheduler);
    }

    @AfterEach
    void stopSpinner() {
        spinner.stop(); // cancel any animation scheduled by start
        stallScheduler.shutdownNow();
    }

    @Test
    void gotMeaningfulContent_startsFalse() {
        assertFalse(newMachine().gotMeaningfulContent());
    }

    @Test
    void thinkingAndStopHooks_areNotMeaningfulContent() {
        SpinnerStateMachine m = newMachine();
        m.onStreamEvent("thinking_delta", "");
        m.onStreamEvent("stop_hook_run_start", "");
        m.onStreamEvent("stop_hook_run_done", "");
        assertFalse(m.gotMeaningfulContent(),
            "thinking / stop-hook events must not count as meaningful content");
    }

    @Test
    void toolStreamingStart_entersToolInputAndClearsThinkingPresentation() {
        SpinnerStateMachine m = newMachine();
        m.startTurn("tip", "");
        m.onStreamEvent("thinking_delta", "thinking");
        m.onStreamEvent("tool_streaming_start", "Agent|tool-1|msg-1");

        assertTrue(m.gotMeaningfulContent());
        assertEquals(SpinnerVerbs.forTool("Agent"), spinner.getCurrentVerb());
        assertFalse(spinner.isToolUseMode(),
            "content_block_start(tool_use) is 197's tool-input mode, not tool-use yet");
        assertFalse(spinner.isRequestingMode());
    }

    @Test
    void messageStop_entersToolUseAfterToolBlock() {
        SpinnerStateMachine m = newMachine();
        m.startTurn("tip", "");
        m.onStreamEvent("tool_streaming_start", "Agent|tool-1|msg-1");

        m.onStreamEvent("message_stop", "");

        assertTrue(spinner.isToolUseMode(),
            "197 switches to tool-use while foreground tools/subagents execute");
        assertFalse(spinner.isRequestingMode());
    }

    @Test
    void streamRequestStart_entersRequestingForNextModelRound() {
        SpinnerStateMachine m = newMachine();
        m.startTurn("tip", "");
        m.onStreamEvent("tool_streaming_start", "Agent|tool-1|msg-1");
        m.onStreamEvent("message_stop", "");

        m.onStreamEvent("stream_request_start", "");

        assertTrue(spinner.isRequestingMode());
        assertFalse(spinner.isToolUseMode());
    }

    @Test
    void thinkingDelta_leavesRequestingMode() {
        SpinnerStateMachine m = newMachine();
        m.startTurn("tip", "");
        m.onStreamEvent("stream_request_start", "");

        m.onStreamEvent("thinking_delta", "thinking");

        assertFalse(spinner.isRequestingMode());
    }

    @Test
    void parallelTools_keepToolUseModeUntilEveryResultArrives() {
        SpinnerStateMachine m = newMachine();
        m.startTurn("tip", "");
        m.onStreamEvent("tool_streaming_start", "Agent|tool-1|msg-1");
        m.onStreamEvent("tool_streaming_start", "Agent|tool-2|msg-1");
        m.onStreamEvent("tool_streaming_start", "Agent|tool-3|msg-1");
        m.onStreamEvent("message_stop", "");

        m.onStreamEvent("tool_result_success", "tool-1");
        m.onStreamEvent("tool_result_error", "tool-2");
        assertTrue(spinner.isToolUseMode(),
            "one completed subagent must not end the parent tool-use state while siblings run");

        m.onStreamEvent("tool_result_success", "tool-3");
        assertFalse(spinner.isToolUseMode());
    }

    @Test
    void contentBlockDelta_marksMeaningful_butOnlyWindowClosesSpinner() {
        SpinnerStateMachine m = newMachine();
        m.startTurn("tip", "");
        assertTrue(spinner.isSpinning(), "startTurn shows the spinner");

        // A raw delta alone records content and length; it must NOT hide the spinner —
        // visibility is driven by the render-layer window via onStreamTextVisibility.
        m.onStreamEvent("content_block_delta", "hello");
        assertTrue(m.gotMeaningfulContent());
        assertTrue(spinner.isSpinning(),
            "the per-delta event must not drive spinner visibility");

        // Opening the visible-streaming-text window (the dispatcher's streamedThisTurn)
        // is what yields the spinner to the rendered text.
        m.onStreamTextVisibility(true);
        assertFalse(spinner.isSpinning(), "streamed text window stops the spinner");
    }

    @Test
    void legacyToolCallStart_doesNotControlSpinnerLifecycle() {
        SpinnerStateMachine m = newMachine();
        m.startTurn("tip", "");
        String originalVerb = spinner.getCurrentVerb();
        m.onStreamEvent("tool_call_start", "Bash|{\"command\":\"ls\"}");
        assertEquals(originalVerb, spinner.getCurrentVerb(),
            "production lifecycle is driven by provider-neutral streaming events");
    }

    @Test
    void toolStreamingStart_reshowsSpinnerAfterTextWindowClosesMidTurn() {
        SpinnerStateMachine m = newMachine();
        m.startTurn("tip", "");
        m.onStreamTextVisibility(true); // text window open — spinner yields
        assertFalse(spinner.isSpinning());

        // Multi-step turn: a tool starts while text was visible — spinner comes back
        // (tool_streaming_start re-shows it regardless of window state).
        m.onStreamEvent("tool_streaming_start", "Read");
        assertTrue(spinner.isSpinning());
    }

    @Test
    void toolStreamingStart_reshowsSpinner_EvenBeforeWindowClose() {
        SpinnerStateMachine m = newMachine();
        m.startTurn("tip", "");
        m.onStreamTextVisibility(true);
        assertFalse(spinner.isSpinning());

        // tool_streaming_start re-shows immediately; the later window-close must not
        // double-stop it (window close with no tools left leaves it hidden).
        m.onStreamEvent("tool_streaming_start", "Read");
        assertTrue(spinner.isSpinning());

        // Still no tool finished — pendingToolCount > 0, so closing the window keeps it.
        m.onStreamTextVisibility(false);
        assertTrue(spinner.isSpinning(),
            "window close with an active tool must keep the spinner");
    }

    @Test
    void reshowingSpinnerDoesNotRestartTheTurnClock() {
        SpinnerStateMachine m = newMachine();
        m.startTurn("tip", "");
        long turnStart = spinner.turnStartMillis();

        m.onStreamTextVisibility(true); // text window open
        assertFalse(spinner.isSpinning());
        clockMs.addAndGet(25);

        m.onStreamEvent("stream_request_start", "");

        assertTrue(spinner.isSpinning());
        assertEquals(turnStart, spinner.turnStartMillis(),
            "a later model/tool phase may re-show the animation, but the completion "
                + "duration must remain anchored to the original user submission");
    }

    @Test
    void turnClockStartsSynchronouslyBeforeQueuedPresentationRuns() {
        List<Runnable> queuedUi = new ArrayList<>();
        SpinnerStateMachine machine = new SpinnerStateMachine(
            queuedUi::add, spinner, STALL_MS, POLL_MS, clockMs::get, stallScheduler);
        long beforeSubmit = clockMs.get();

        machine.startTurn("tip", "");

        assertEquals(beforeSubmit, spinner.turnStartMillis(),
            "the authoritative turn clock must be anchored at submission, not when the GUI "
                + "event queue later paints the spinner");
        assertFalse(spinner.isVisible(),
            "only the visual spinner presentation should remain queued");
        assertEquals(1, queuedUi.size());
    }

    @Test
    void permissionPauseAccountingSurvivesSpinnerHideAndReshow() {
        SpinnerStateMachine m = newMachine();
        m.startTurn("tip", "");
        clockMs.addAndGet(100);

        spinner.pauseTimer();
        clockMs.addAndGet(150);
        m.onStreamTextVisibility(true); // text window open hides the spinner
        m.onStreamEvent("stream_request_start", "");
        clockMs.addAndGet(40);
        spinner.resumeTimer();
        clockMs.addAndGet(20);

        long activeElapsed = spinner.adjustedElapsedMsForTranscript();
        assertEquals(120L, activeElapsed,
            "active time before/after pause must be preserved while pause time is excluded");
    }

    @Test
    void streamingTextWindow_keepsSpinnerHiddenThenToolRestoresIt() {
        SpinnerStateMachine m = newMachine();
        m.startTurn("tip", "");
        m.onStreamEvent("tool_streaming_start", "Bash|tool-1|msg-1");
        m.onStreamEvent("message_stop", ""); // bash now executing — toolUseMode on
        assertTrue(spinner.isToolUseMode());

        // A parallel/second text block renders while bash runs: the window opens and the
        // spinner yields to the text (197: visibleStreamingText beats the spinner).
        m.onStreamTextVisibility(true);
        assertFalse(spinner.isSpinning(),
            "visible streamed text yields the spinner even during tool use");
        assertEquals(SpinnerVerbs.forTool("Bash"), spinner.getCurrentVerb());

        // The tool is still executing, and the text window closes (block committed) —
        // B2 restores the spinner only because a tool is still in flight.
        m.onStreamTextVisibility(false);
        assertTrue(spinner.isSpinning(),
            "window close with an in-flight tool must restore the spinner");
        assertEquals(SpinnerVerbs.forTool("Bash"), spinner.getCurrentVerb());
    }

    @Test
    void streamingTextWindowCloseWithoutTool_leavesSpinnerHidden() {
        SpinnerStateMachine m = newMachine();
        m.startTurn("tip", "");
        m.onStreamTextVisibility(true);
        assertFalse(spinner.isSpinning());

        // Pure-text tail: the window closes with no tool running and no more model
        // rounds — the spinner must NOT come back (the turn completes and stops it).
        m.onStreamTextVisibility(false);
        assertFalse(spinner.isSpinning(),
            "a pure-text tail never re-shows the spinner when the window closes");
    }

    @Test
    void sequentialToolRounds_withTextBetween_neverFlicker() {

        SpinnerStateMachine m = newMachine();
        m.startTurn("tip", "");
        m.onStreamEvent("tool_streaming_start", "Bash|tool-1|msg-1");
        m.onStreamEvent("message_stop", "");

        // Tool A result arrives, then the model streams text (window opens) while
        // tool B is queued/starting.
        m.onStreamEvent("tool_result_success", "tool-1");
        m.onStreamTextVisibility(true); // text streams in the gap
        assertFalse(spinner.isSpinning(), "text yields the spinner");

        // Tool B begins — re-shown once.
        m.onStreamEvent("tool_streaming_start", "Read|tool-2|msg-2");
        assertTrue(spinner.isSpinning());
        m.onStreamTextVisibility(false); // text window closes
        assertTrue(spinner.isSpinning(),
            "B2: closing the text window with tool-2 still in flight must NOT restart-stop-restart");
    }

    @Test
    void unknownEvent_isIgnored() {
        SpinnerStateMachine m = newMachine();
        m.startTurn("tip", "");
        m.onStreamEvent("some_unrelated_event", "payload");
        // No state change, no exception.
        assertFalse(m.gotMeaningfulContent());
        assertTrue(spinner.isSpinning());
    }

    private static final long STALL_MS = 120L;
    private static final long POLL_MS = 20L;

    private SpinnerStateMachine newStallMachine() {
        return new SpinnerStateMachine(SYNC, spinner, STALL_MS, POLL_MS,
            clockMs::get, stallScheduler);
    }

    @Test
    void stalledStreamingText_reShowsSpinner() {
        SpinnerStateMachine m = newStallMachine();
        m.startTurn("tip", "");
        m.onStreamEvent("content_block_delta", "hello");
        m.onStreamTextVisibility(true);
        assertFalse(spinner.isSpinning(), "text initially yields the spinner");

        stallScheduler.advanceBy(STALL_MS - POLL_MS);
        assertFalse(spinner.isSpinning(), "spinner stays hidden before stall threshold");
        stallScheduler.advanceBy(POLL_MS);
        assertTrue(spinner.isSpinning(), "text that stops advancing must re-show the spinner");
    }

    @Test
    void resumedStreamingText_yieldsSpinnerBackToText() {
        SpinnerStateMachine m = newStallMachine();
        m.startTurn("tip", "");
        m.onStreamTextVisibility(true);
        stallScheduler.advanceBy(STALL_MS);
        assertTrue(spinner.isSpinning(), "stall re-shows the spinner");

        m.onStreamEvent("content_block_delta", "more text");
        assertFalse(spinner.isSpinning(),
            "text resuming hands the screen back to it, as when the phase opened");
    }

    @Test
    void endedTurn_isNotRevivedByTheStallProbe() {
        SpinnerStateMachine m = newStallMachine();
        m.startTurn("tip", "");
        m.onStreamTextVisibility(true);
        // Turn ends while the text window is still open — the pure-text tail case.
        spinner.finishTurnClock();
        spinner.stop();

        for (int i = 0; i < 10; i++) {
            stallScheduler.advanceBy(STALL_MS);
            assertFalse(spinner.isSpinning(),
                "a completed turn must not have its spinner revived by the stall probe");
        }
    }

    @Test
    void closingTextWindow_disarmsTheStallProbe() {
        SpinnerStateMachine m = newStallMachine();
        m.startTurn("tip", "");
        m.onStreamTextVisibility(true);
        m.onStreamTextVisibility(false); // pure-text tail: no tool in flight
        spinner.stop();

        for (int i = 0; i < 10; i++) {
            stallScheduler.advanceBy(STALL_MS);
            assertFalse(spinner.isSpinning(),
                "a closed text window must leave no probe able to re-show the spinner");
        }
    }

    private static final class ManualStallScheduler extends AbstractExecutorService
            implements ScheduledExecutorService {

        private final AtomicLong clockMs;
        private final List<ProbeTask> tasks = new ArrayList<>();
        private final AtomicBoolean shutdown = new AtomicBoolean();

        ManualStallScheduler(AtomicLong clockMs) {
            this.clockMs = clockMs;
        }

        void advanceBy(long deltaMs) {
            long target = clockMs.get() + deltaMs;
            while (true) {
                ProbeTask earliest = null;
                for (ProbeTask task : List.copyOf(tasks)) {
                    if (task.isCancelled()) {
                        tasks.remove(task);
                        continue;
                    }
                    if (task.nextRunMs <= target
                            && (earliest == null || task.nextRunMs < earliest.nextRunMs)) {
                        earliest = task;
                    }
                }
                if (earliest == null) break;
                clockMs.set(earliest.nextRunMs);
                earliest.command.run();
                if (!earliest.isCancelled() && earliest.periodMs > 0) {
                    earliest.nextRunMs += earliest.periodMs;
                } else {
                    tasks.remove(earliest);
                }
            }
            clockMs.set(target);
        }

        @Override
        public ScheduledFuture<?> scheduleWithFixedDelay(
                Runnable command, long initialDelay, long delay, TimeUnit unit) {
            ProbeTask task = new ProbeTask(
                command, clockMs.get() + unit.toMillis(initialDelay), unit.toMillis(delay));
            tasks.add(task);
            return task;
        }

        @Override
        public ScheduledFuture<?> scheduleAtFixedRate(
                Runnable command, long initialDelay, long period, TimeUnit unit) {
            return scheduleWithFixedDelay(command, initialDelay, period, unit);
        }

        @Override
        public ScheduledFuture<?> schedule(Runnable command, long delay, TimeUnit unit) {
            ProbeTask task = new ProbeTask(command, clockMs.get() + unit.toMillis(delay), 0L);
            tasks.add(task);
            return task;
        }

        @Override
        public <V> ScheduledFuture<V> schedule(Callable<V> callable, long delay, TimeUnit unit) {
            throw new UnsupportedOperationException();
        }

        @Override public void shutdown() { shutdown.set(true); }

        @Override
        public List<Runnable> shutdownNow() {
            shutdown.set(true);
            tasks.clear();
            return List.of();
        }

        @Override public boolean isShutdown() { return shutdown.get(); }
        @Override public boolean isTerminated() { return shutdown.get(); }
        @Override public boolean awaitTermination(long timeout, TimeUnit unit) { return true; }
        @Override public void execute(Runnable command) { command.run(); }

        private final class ProbeTask implements ScheduledFuture<Object> {
            private final Runnable command;
            private long nextRunMs;
            private final long periodMs;
            private final AtomicBoolean cancelled = new AtomicBoolean();

            ProbeTask(Runnable command, long nextRunMs, long periodMs) {
                this.command = command;
                this.nextRunMs = nextRunMs;
                this.periodMs = periodMs;
            }

            @Override
            public long getDelay(TimeUnit unit) {
                return unit.convert(nextRunMs - clockMs.get(), TimeUnit.MILLISECONDS);
            }

            @Override
            public int compareTo(Delayed other) {
                return Long.compare(
                    getDelay(TimeUnit.MILLISECONDS), other.getDelay(TimeUnit.MILLISECONDS));
            }

            @Override
            public boolean cancel(boolean mayInterruptIfRunning) {
                return cancelled.compareAndSet(false, true);
            }

            @Override public boolean isCancelled() { return cancelled.get(); }
            @Override public boolean isDone() { return cancelled.get(); }
            @Override public Object get() { return null; }
            @Override public Object get(long timeout, TimeUnit unit) { return null; }
        }
    }
}
