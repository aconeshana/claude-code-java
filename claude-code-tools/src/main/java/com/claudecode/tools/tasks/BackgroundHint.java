package com.claudecode.tools.tasks;

import com.claudecode.core.engine.ToolExecutionContext;

/** Show/teardown pairing for the "this call can be backgrounded" affordance. */
public final class BackgroundHint {

    private enum State { ARMED, SHOWN, CLEARED }

    private final ToolExecutionContext context;
    private State state = State.ARMED;

    public BackgroundHint(ToolExecutionContext context) {
        this.context = context;
    }

    /** Emits the affordance once. A no-op after {@link #disarm()} or a previous {@code show()}. */
    public synchronized void show() {
        if (state != State.ARMED) {
            return;
        }
        state = State.SHOWN;
        context.reportProgress(ToolExecutionContext.ProgressUpdate.agentBackgroundHint());
    }

    /**
     * Closes the window on any further {@link #show()} and reports whether an affordance was
     * left visible. Callers that already emit their own terminal progress update use this
     * directly; everyone else wants {@link #clear()}.
     */
    public synchronized boolean disarm() {
        boolean visible = state == State.SHOWN;
        state = State.CLEARED;
        return visible;
    }

    /** Disarms and, if an affordance was visible, tells the presentation layer to drop it. */
    public void clear() {
        if (disarm()) {
            context.reportProgress(
                ToolExecutionContext.ProgressUpdate.builder().complete(true).build());
        }
    }
}
