package com.claudecode.core.telemetry;

import java.util.HashSet;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.LongSupplier;

/**
 * Tracks active user and CLI time for the {@code claude_code.active_time.total} OTEL counter.
 * Ported faithfully from Claude Code 2.1.311 ({@code mod#1557} / {@code ActiveTimeTracker}).
 */
public final class ActiveTimeTracker {

    /** Consecutive user input events within 5 seconds count as active user time. */
    public static final long USER_ACTIVITY_TIMEOUT_MS = 5_000L;

    private final LongSupplier clock;
    private final BiConsumer<Double, String> recorder;
    private final Set<String> activeOperations = new HashSet<>();
    private long lastUserActivityTime;
    private long lastCliRecordedTime;
    private boolean cliActive;

    public ActiveTimeTracker() {
        this(System::currentTimeMillis, TelemetryBridge::recordActiveTime);
    }

    public ActiveTimeTracker(LongSupplier clock, BiConsumer<Double, String> recorder) {
        this.clock = clock;
        this.recorder = recorder;
        this.lastCliRecordedTime = clock.getAsLong();
    }

    public synchronized void recordUserActivity() {
        long now = clock.getAsLong();
        if (!cliActive && lastUserActivityTime != 0L) {
            double deltaSec = (now - lastUserActivityTime) / 1000.0;
            if (deltaSec > 0.0 && deltaSec < USER_ACTIVITY_TIMEOUT_MS / 1000.0) {
                recorder.accept(deltaSec, "user");
            }
        }
        lastUserActivityTime = now;
    }

    public synchronized void startCliActivity(String operationId) {
        if (operationId == null) {
            return;
        }
        if (activeOperations.contains(operationId)) {
            endCliActivity(operationId);
        }
        boolean wasIdle = activeOperations.isEmpty();
        activeOperations.add(operationId);
        if (wasIdle) {
            cliActive = true;
            lastCliRecordedTime = clock.getAsLong();
        }
    }

    public synchronized void endCliActivity(String operationId) {
        if (operationId == null || !activeOperations.remove(operationId)) {
            return;
        }
        if (activeOperations.isEmpty()) {
            long now = clock.getAsLong();
            double deltaSec = (now - lastCliRecordedTime) / 1000.0;
            if (deltaSec > 0.0) {
                recorder.accept(deltaSec, "cli");
            }
            lastCliRecordedTime = now;
            cliActive = false;
        }
    }

    public synchronized boolean isCliActive() {
        return cliActive;
    }

    public synchronized void reset() {
        activeOperations.clear();
        lastUserActivityTime = 0L;
        lastCliRecordedTime = clock.getAsLong();
        cliActive = false;
    }
}
