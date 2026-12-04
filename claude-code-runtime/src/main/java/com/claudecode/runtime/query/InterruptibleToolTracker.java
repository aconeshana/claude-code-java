package com.claudecode.runtime.query;

import com.claudecode.core.queue.InterruptBehavior;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Mid-turn steer flag over the set of currently executing tools — the runtime twin
 * of {@code StreamingToolExecutor.updateInterruptibleState}. The flag is true only
 * while at least one tool executes AND every executing tool reports
 * {@link InterruptBehavior#CANCEL}; any executing {@code BLOCK} tool keeps it down,
 * so a mid-turn user submission only queues instead of aborting the turn.
 */
final class InterruptibleToolTracker {

    private final AtomicInteger executing = new AtomicInteger();
    private final AtomicInteger executingBlockers = new AtomicInteger();

    /** A tool began executing with the given interrupt behavior. */
    void onToolStarted(InterruptBehavior behavior) {
        executing.incrementAndGet();
        if (behavior == InterruptBehavior.BLOCK) executingBlockers.incrementAndGet();
    }

    /** A tool finished executing (any outcome) with the given interrupt behavior. */
    void onToolFinished(InterruptBehavior behavior) {
        executing.decrementAndGet();
        if (behavior == InterruptBehavior.BLOCK) executingBlockers.decrementAndGet();
    }

    /** True while only cancellable tools are executing (and at least one is). */
    boolean hasInterruptibleToolInProgress() {
        return executing.get() > 0 && executingBlockers.get() == 0;
    }
}
