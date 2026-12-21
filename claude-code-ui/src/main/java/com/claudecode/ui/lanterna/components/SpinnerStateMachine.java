package com.claudecode.ui.lanterna.components;

import com.claudecode.core.io.IoUtils;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import org.apache.commons.lang3.Strings;

/**
 * Translates streaming {@code SDKMessage.StreamEvent}s into {@link SpinnerComponent} state
 * transitions for one query turn: thinking start/stop, tool-use sinusoidal mode, verb changes,
 * response-length accumulation, and "meaningful content" tracking.
 */
public final class SpinnerStateMachine {

    private final Consumer<Runnable> uiInvoker;
    private final SpinnerComponent spinner;

    // Per-turn transient state (was the three boxed locals in executeQuery).
    // gotMeaningfulContent is read from the executor's finally (a different
    // thread than onStreamEvent posts to), hence volatile.
    private volatile boolean gotMeaningfulContent = false;
    private long thinkingStartMs = 0;
    private int  totalResponseChars = 0;
    private final AtomicInteger pendingToolCount = new AtomicInteger();
    private boolean responseHasTools = false;

    private volatile boolean textVisible = false;

    private static final long TEXT_STALL_MS = 2_000L;

    private static final long TEXT_STALL_POLL_MS = 400L;

    private static final ScheduledExecutorService STALL_PROBE =
        Executors.newSingleThreadScheduledExecutor(r -> {
            Thread thread = new Thread(r, "spinner-text-stall");
            thread.setDaemon(true);
            return thread;
        });

    private final AtomicLong lastTextDeltaMs = new AtomicLong();
    private final AtomicReference<ScheduledFuture<?>> stallProbe = new AtomicReference<>();

    private volatile boolean stallSpinnerShown;
    private final long textStallMs;
    private final long textStallPollMs;
    private final LongSupplier clockMillis;
    private final ScheduledExecutorService stallScheduler;

    public SpinnerStateMachine(Consumer<Runnable> uiInvoker, SpinnerComponent spinner) {
        this(uiInvoker, spinner, TEXT_STALL_MS, TEXT_STALL_POLL_MS,
            System::currentTimeMillis, STALL_PROBE);
    }

    /** Test seam: shortens the stall window so a test need not sleep two seconds. */
    SpinnerStateMachine(Consumer<Runnable> uiInvoker, SpinnerComponent spinner,
                        long textStallMs, long textStallPollMs) {
        this(uiInvoker, spinner, textStallMs, textStallPollMs,
            System::currentTimeMillis, STALL_PROBE);
    }

    /** Test seam: injects a deterministic clock and stall scheduler. */
    SpinnerStateMachine(Consumer<Runnable> uiInvoker, SpinnerComponent spinner,
                        long textStallMs, long textStallPollMs,
                        LongSupplier clockMillis, ScheduledExecutorService stallScheduler) {
        this.uiInvoker = uiInvoker;
        this.spinner = spinner;
        this.textStallMs = textStallMs;
        this.textStallPollMs = textStallPollMs;
        this.clockMillis = Objects.requireNonNull(clockMillis, "clockMillis");
        this.stallScheduler = Objects.requireNonNull(stallScheduler, "stallScheduler");
    }

    /** Start the spinner for a new turn: set the tip + effort suffix, then start. */
    public void startTurn(String tip, String effortSuffix) {

        spinner.beginTurnClock();
        textVisible = false;
        disarmTextStallProbe();
        uiInvoker.accept(() -> {
            spinner.setSpinnerTip(tip);
            spinner.setEffortSuffix(effortSuffix);
            spinner.showTurnSpinner();
        });
    }

    /** True once a tool_use block or streamed text has arrived this turn. */
    public boolean gotMeaningfulContent() {
        return gotMeaningfulContent;
    }

    /**
     * Feed one stream event. Called on the api-query virtual thread; all
     * {@link SpinnerComponent} mutations hop to the UI thread via {@code uiInvoker}.
     */
    public void onStreamEvent(String eventType, String evData) {
        switch (eventType) {
            case "stream_request_start" -> {
                responseHasTools = false;
                pendingToolCount.set(0);
                uiInvoker.accept(() -> {
                    if (!spinner.isSpinning()) {
                        spinner.start(spinner.getCurrentVerb());
                    }
                    spinner.setRequestingMode(true);
                });
            }
            case "tool_streaming_start" -> {
                // A tool_use block started streaming.
                gotMeaningfulContent = true;
                responseHasTools = true;
                pendingToolCount.incrementAndGet();
                String toolName = Strings.CS.contains(evData, "|")
                    ? evData.substring(0, evData.indexOf('|')) : evData;
                String toolVerb = SpinnerVerbs.forTool(toolName);
                final long thinkDuration = takeThinkingDuration();
                // Re-show spinner if a previous content_block_delta stopped it.
                uiInvoker.accept(() -> {
                    if (!spinner.isSpinning()) {
                        spinner.start(toolVerb);
                    }
                    spinner.setVerb(toolVerb);

                    spinner.setRequestingMode(false);
                    spinner.setToolUseMode(false);
                    if (thinkDuration > 0) {
                        spinner.setThinkingDuration(thinkDuration);
                        scheduleThinkingClear();
                    }
                });
            }
            case "thinking_delta" -> {

                if (thinkingStartMs == 0) {
                    thinkingStartMs = clockMillis.getAsLong();
                    uiInvoker.accept(() -> {
                        // Re-show spinner if a previous content_block_delta stopped
                        // it. Subsequent rounds (multi-step tool use) need the spinner
                        // back when the model resumes thinking.
                        if (!spinner.isSpinning()) {
                            spinner.start(spinner.getCurrentVerb());
                        }
                        spinner.setRequestingMode(false);
                        spinner.setThinking(true);
                    });
                }
            }
            case "message_stop" -> {
                if (responseHasTools) {
                    uiInvoker.accept(() -> {
                        spinner.setRequestingMode(false);
                        spinner.setToolUseMode(true);
                    });
                }
            }
            case "tool_result_success", "tool_result_error" -> {
                boolean toolsRemain = pendingToolCount.updateAndGet(
                    count -> Math.max(0, count - 1)) > 0;
                uiInvoker.accept(() -> {
                    spinner.setToolUseMode(toolsRemain);
                    spinner.setVerb(spinner.getCurrentVerb());
                });
            }
            case "content_block_delta" -> {

                gotMeaningfulContent = true;
                totalResponseChars += evData.length();
                final int chars = totalResponseChars;
                noteTextAdvanced();

                final long thinkDuration = takeThinkingDuration();
                uiInvoker.accept(() -> {
                    if (thinkDuration > 0) {
                        spinner.setThinkingDuration(thinkDuration);
                        scheduleThinkingClear();
                    }
                    spinner.setResponseLength(chars);
                });
            }
            case "stop_hook_run_start" -> // Stop hooks running — show spinner suffix while hooks execute.
                uiInvoker.accept(() -> {
                    spinner.setSuffix("running stop hook");
                    if (!spinner.isSpinning()) spinner.start("Running");
                });
            case "stop_hook_run_done" -> // Stop hooks finished — clear suffix; spinner will stop on Result.
                uiInvoker.accept(() -> spinner.setSuffix(""));
            default -> { /* other stream events don't affect the spinner */ }
        }
    }

    /**
     * Drives spinner visibility from the render layer's visible-streaming-text
     * phase: mirrors 197's {@code !visibleStreamingText || isBriefOnly}.
     */
    public void onStreamTextVisibility(boolean visible) {
        if (visible) {
            if (!textVisible) {
                textVisible = true;
                uiInvoker.accept(spinner::stop);
                armTextStallProbe();
            }
        } else {
            if (textVisible) {
                textVisible = false;
                disarmTextStallProbe();
                if (pendingToolCount.get() > 0 && !spinner.isSpinning()) {
                    uiInvoker.accept(() -> {
                        if (!spinner.isSpinning()) spinner.start(spinner.getCurrentVerb());
                    });
                }
            }
        }
    }

    private void noteTextAdvanced() {
        lastTextDeltaMs.set(clockMillis.getAsLong());
        if (stallSpinnerShown) {
            stallSpinnerShown = false;
            uiInvoker.accept(spinner::stop);
        }
    }

    private void armTextStallProbe() {
        lastTextDeltaMs.set(clockMillis.getAsLong());
        stallSpinnerShown = false;
        ScheduledFuture<?> probe = stallScheduler.scheduleWithFixedDelay(this::checkTextStall,
            textStallPollMs, textStallPollMs, TimeUnit.MILLISECONDS);
        IoUtils.cancelQuietly(stallProbe.getAndSet(probe));
    }

    private void disarmTextStallProbe() {
        IoUtils.cancelQuietly(stallProbe.getAndSet(null));
        stallSpinnerShown = false;
    }

    private void checkTextStall() {
        if (!textVisible || !spinner.isTurnClockActive()) {
            disarmTextStallProbe();
            return;
        }
        if (stallSpinnerShown) return;
        if (clockMillis.getAsLong() - lastTextDeltaMs.get() < textStallMs) return;
        stallSpinnerShown = true;
        uiInvoker.accept(() -> {
            // Re-check on the UI thread: a delta may have landed while this task
            // was queued, in which case noteTextAdvanced already cleared the flag.
            if (!stallSpinnerShown || !textVisible) return;
            if (!spinner.isTurnClockActive()) return;
            if (!spinner.isSpinning()) spinner.start(spinner.getCurrentVerb());
        });
    }

    private long takeThinkingDuration() {
        long thinkMs = thinkingStartMs;
        thinkingStartMs = 0;
        return thinkMs > 0 ? clockMillis.getAsLong() - thinkMs : 0;
    }

    private void scheduleThinkingClear() {
        CompletableFuture
            .delayedExecutor(2, TimeUnit.SECONDS)
            .execute(() -> uiInvoker.accept(() -> spinner.setThinking(false)));
    }
}
