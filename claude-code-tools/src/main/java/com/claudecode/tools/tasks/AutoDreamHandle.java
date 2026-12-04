package com.claudecode.tools.tasks;

/** Kill hook for a running DREAM (auto-dream) background task. */
public interface AutoDreamHandle {

    /**
     * Aborts the running dream: stops the forked sub-agent, rolls back the
     * consolidation lock, and marks the task {@code KILLED}. Returns
     * {@code false} (no-op) if the task is unknown or already finished.
     */
    boolean kill();
}
