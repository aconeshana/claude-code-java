package com.claudecode.cli;

import com.claudecode.core.engine.TranscriptSink;
import com.claudecode.core.metrics.SessionMetricsSnapshot;
import com.claudecode.session.TranscriptMetricInputs;
import com.claudecode.runtime.metrics.SessionMetricsTracker;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * The durable HUD fold of a session this process did not open, replayed from
 * its on-disk transcript.
 */
final class CliTranscriptMetricsFold {

    private static final TranscriptSink NEVER_RECORDS = (_, _) -> { };

    private static final int MAX_KEPT_FOLDS = 64;

    private final TranscriptMetricInputs inputs = new TranscriptMetricInputs();
    private final ConcurrentMap<Path, Slot> folds = new ConcurrentHashMap<>();

    /**
     * The whole-session metrics of the transcript at {@code sessionFile}, or
     * empty when the file is absent, unreadable, or its fold is incomplete.
     */
    Optional<SessionMetricsSnapshot> of(String sessionId, Path sessionFile) {
        if (sessionId == null || sessionFile == null || !Files.isRegularFile(sessionFile)) {
            return Optional.empty();
        }
        Path key = sessionFile.toAbsolutePath().normalize();
        if (folds.size() >= MAX_KEPT_FOLDS && !folds.containsKey(key)) folds.clear();
        Slot slot = folds.computeIfAbsent(key, _ -> new Slot());
        slot.lock.lock();
        try {
            TranscriptMetricInputs.MetricInputs current = inputs.read(key);
            Memo memo = slot.memo;
            if (memo != null && memo.answers(sessionId, current)) return memo.metrics();
            Optional<SessionMetricsSnapshot> metrics = replay(sessionId, current);
            slot.memo = new Memo(sessionId, current, metrics);
            return metrics;
        } catch (RuntimeException _) {
            slot.memo = null;
            return Optional.empty();
        } finally {
            slot.lock.unlock();
        }
    }

    private static Optional<SessionMetricsSnapshot> replay(String sessionId,
            TranscriptMetricInputs.MetricInputs inputs) {
        // The replay target's sink is never installed: nothing is added to
        // this session here, the fold is only ever read.
        SessionMetricsTracker tracker = new SessionMetricsTracker(sessionId, () -> NEVER_RECORDS);
        tracker.restore(sessionId, inputs.events(), inputs.turnIds());
        SessionMetricsSnapshot snapshot = tracker.snapshot();
        return snapshot.complete() ? Optional.of(snapshot) : Optional.empty();
    }

    private static final class Slot {
        private final ReentrantLock lock = new ReentrantLock();
        private Memo memo;
    }

    private record Memo(String sessionId, TranscriptMetricInputs.MetricInputs inputs,
            Optional<SessionMetricsSnapshot> metrics) {
        boolean answers(String requested, TranscriptMetricInputs.MetricInputs current) {
            return sessionId.equals(requested) && inputs == current;
        }
    }
}
