package com.claudecode.ui.lanterna.repl;

import com.claudecode.core.message.AssistantContent;
import com.claudecode.core.message.AssistantMessage;
import com.claudecode.core.message.ContentBlock;
import com.claudecode.core.message.SDKMessage;
import com.claudecode.core.message.ThinkingBlock;
import com.claudecode.core.message.Usage;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Single-slot cache holding the most recent completed thinking block so that pressing
 * ESC mid-turn can salvage it into the transcript instead of losing it.
 */
final class InterruptedThinkingCache {

    /** Matches 197's {@code 30000 - (now - streamingEndedAt) > 0} liveness window. */
    static final long TTL_MILLIS = 30_000L;

    private String thinking;
    private long endedAtMillis;

    /** Replaces the slot with the given thinking body, restarting the expiry window. */
    synchronized void store(String thinking, long nowMillis) {
        this.thinking = thinking;
        this.endedAtMillis = nowMillis;
    }

    /**
     * Returns the trimmed cached thinking, or {@code null} when the slot is empty, blank,
     * or older than {@link #TTL_MILLIS}. Non-destructive — 197's slot likewise survives
     * being read, and is only cleared by the expiry timer or the next writer.
     */
    synchronized String peekFresh(long nowMillis) {
        if (thinking == null) return null;
        if (nowMillis - endedAtMillis >= TTL_MILLIS) return null;
        String trimmed = thinking.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    /**
     * Wraps salvaged thinking in the virtual assistant message 197 appends on cancel:
     * a lone thinking block with an empty signature, flagged {@code isVirtual}.
     */
    static SDKMessage.Assistant virtualThinkingMessage(String thinking) {
        List<ContentBlock> blocks = List.of(new ThinkingBlock(thinking, ""));
        AssistantMessage message = new AssistantMessage(
            UUID.randomUUID().toString(), AssistantContent.of(blocks), false, null,
            Instant.now(), null, null, null, null, null, null, Boolean.TRUE, null, null, null);
        return new SDKMessage.Assistant(message, Usage.EMPTY);
    }
}
