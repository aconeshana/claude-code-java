package com.claudecode.runtime.query;

/** Circuit-breaker state for auto-compact, threaded across loop iterations. */
record AutoCompactTrackingState(
    /** Whether a compact has happened on this tracking instance. */
    boolean compacted,
    /** Number of turns since the most recent compact (reset to 0 on success). */
    int turnCounter,

    String turnId,
    /** Consecutive auto-compact failures; reset to 0 on success. The circuit breaker. */
    int consecutiveFailures,
    /** Consecutive compactions whose context refilled within 3 turns (rapid-refill breaker). */
    int consecutiveRapidRefills) {

    /** Stop retrying auto-compact after this many consecutive failures. */
    public static final int MAX_CONSECUTIVE_AUTOCOMPACT_FAILURES = 3;

    /** Trip the rapid-refill breaker after this many fast refills in a row. */
    public static final int MAX_CONSECUTIVE_RAPID_REFILLS = 3;

    /** Turns within which a refill counts as rapid. */
    public static final int RAPID_REFILL_TURNS = 3;

    AutoCompactTrackingState(boolean compacted, int turnCounter, String turnId,
                             int consecutiveFailures) {
        this(compacted, turnCounter, turnId, consecutiveFailures, 0);
    }

    public static AutoCompactTrackingState initial() {
        return new AutoCompactTrackingState(false, 0, "", 0, 0);
    }

    public AutoCompactTrackingState withSuccess(String turnId) {
        return new AutoCompactTrackingState(true, 0, turnId, 0, consecutiveRapidRefills);
    }

    /** 2.1.311 {@code IIo}: a successful compact records the computed rapid-refill count. */
    public AutoCompactTrackingState withSuccess(String turnId, int rapidRefills) {
        return new AutoCompactTrackingState(true, 0, turnId, 0, rapidRefills);
    }

    public AutoCompactTrackingState withFailure(int consecutiveFailures) {
        return new AutoCompactTrackingState(
            compacted, turnCounter, turnId, consecutiveFailures, consecutiveRapidRefills);
    }

    public AutoCompactTrackingState withTurnCounter(int turnCounter) {
        return new AutoCompactTrackingState(
            compacted, turnCounter, turnId, consecutiveFailures, consecutiveRapidRefills);
    }

    /**
     * 2.1.311 {@code mKo}: bump the rapid-refill streak when the previous compact happened fewer
     * than 3 turns ago; otherwise restart at 0.
     */
    public int nextConsecutiveRapidRefills() {
        return compacted && turnCounter < RAPID_REFILL_TURNS
            ? consecutiveRapidRefills + 1
            : 0;
    }

    /** 2.1.311 {@code NHr}: true when the rapid-refill breaker should trip. */
    public boolean rapidRefillBreakerTripped() {
        return nextConsecutiveRapidRefills() >= MAX_CONSECUTIVE_RAPID_REFILLS;
    }

    /**
     * Circuit-breaker predicate: once {@link #consecutiveFailures} reaches
     * {@link #MAX_CONSECUTIVE_AUTOCOMPACT_FAILURES} we stop retrying auto-compact.
     */
    public boolean shouldRetry() {
        return consecutiveFailures < MAX_CONSECUTIVE_AUTOCOMPACT_FAILURES;
    }
}
