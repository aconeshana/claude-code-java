package com.claudecode.core.queue;

/** Whether a running tool use is cancelled by a mid-turn user submission. */
public enum InterruptBehavior {
    /** The tool use is cancelled when the user steers mid-turn. */
    CANCEL,
    /** The tool use runs to completion; a mid-turn submission only queues. */
    BLOCK
}
