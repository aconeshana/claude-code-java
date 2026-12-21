package com.claudecode.services.config;

import com.claudecode.permissions.RuleSource;
import io.methvin.watcher.DirectoryChangeEvent;
import io.methvin.watcher.DirectoryChangeEvent.EventType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Field;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.PriorityQueue;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.Callable;
import java.util.concurrent.Delayed;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Drives {@link SettingsHotReloader#handleEvent} directly with fabricated {@link
 * DirectoryChangeEvent}s and a deterministic virtual-time scheduler so the state machine
 * (debounce / delete grace / internal-write suppression) runs synchronously with zero
 * {@code Thread.sleep} timing dependence.
 */
class SettingsHotReloaderTest {

    private static final long DEBOUNCE_MS = 30;
    private static final long DELETE_GRACE_MS = 60;
    private static final long INTERNAL_WRITE_WINDOW_MS = 5000;

    @TempDir Path tmp;

    private Path userPath;
    private Path projectPath;
    private Path localPath;
    private Path policyPath;
    private List<RuleSource> notifications;
    private ManualScheduledExecutor scheduler;
    private SettingsHotReloader reloader;

    @BeforeEach
    void setup() {
        InternalWrites.clearInternalWrites();
        userPath    = tmp.resolve("user/settings.json");
        projectPath = tmp.resolve("project/settings.json");
        localPath   = tmp.resolve("project/settings.local.json");
        policyPath  = tmp.resolve("policy/managed-settings.json");
        notifications = new ArrayList<>();
        scheduler = new ManualScheduledExecutor();
        reloader = new SettingsHotReloader(
            userPath, projectPath, localPath, null,
            notifications::add,
            DEBOUNCE_MS, DELETE_GRACE_MS, INTERNAL_WRITE_WINDOW_MS,
            scheduler);
    }

    @AfterEach
    void tearDown() {
        if (reloader != null) reloader.close();
        scheduler.shutdownNow();
    }

    // ── Debounce ─────────────────────────────────────────────────────────

    @Test
    void singleModify_firesOnceAfterDebounce() {
        reloader.handleEvent(event(EventType.MODIFY, userPath));
        scheduler.advanceBy(DEBOUNCE_MS - 1);
        assertTrue(notifications.isEmpty(), "must wait full debounce window before firing");
        scheduler.advanceBy(1);
        assertEquals(List.of(RuleSource.USER_SETTINGS), notifications);
    }

    @Test
    void rapidWrites_coalesceIntoOneFire() {
        reloader.handleEvent(event(EventType.MODIFY, userPath));
        reloader.handleEvent(event(EventType.MODIFY, userPath));
        reloader.handleEvent(event(EventType.MODIFY, userPath));
        scheduler.advanceBy(DEBOUNCE_MS * 3);
        assertEquals(1, notifications.size(),
            "burst of writes within debounce window must coalesce");
    }

    @Test
    void writesToDifferentFiles_fireIndependently() {
        reloader.handleEvent(event(EventType.MODIFY, userPath));
        reloader.handleEvent(event(EventType.MODIFY, projectPath));
        scheduler.advanceBy(DEBOUNCE_MS);
        assertEquals(2, notifications.size());
        assertTrue(notifications.contains(RuleSource.USER_SETTINGS));
        assertTrue(notifications.contains(RuleSource.PROJECT_SETTINGS));
    }

    // ── Internal-write suppression ───────────────────────────────────────

    @Test
    void internalWriteMark_suppressesNextEvent() {
        InternalWrites.markInternalWrite(userPath);
        reloader.handleEvent(event(EventType.MODIFY, userPath));
        scheduler.advanceBy(DEBOUNCE_MS * 3);
        assertTrue(notifications.isEmpty(),
            "marked path must be silently skipped");
    }

    @Test
    void internalWriteMark_isSingleShot_secondEventFires() {
        InternalWrites.markInternalWrite(userPath);
        reloader.handleEvent(event(EventType.MODIFY, userPath));   // suppressed
        reloader.handleEvent(event(EventType.MODIFY, userPath));   // real change
        scheduler.advanceBy(DEBOUNCE_MS);
        assertEquals(1, notifications.size(),
            "the second event (external) must fire — mark is single-shot");
    }

    @Test
    void internalWriteMark_doesNotSuppressDeleteGracePath() {
        InternalWrites.markInternalWrite(userPath);
        reloader.handleEvent(event(EventType.DELETE, userPath));
        scheduler.advanceBy(DELETE_GRACE_MS);
        assertEquals(List.of(RuleSource.USER_SETTINGS), notifications,
            "TS consumes internal-write markers only for change/add, not unlink");
    }

    // ── Delete grace period ──────────────────────────────────────────────

    @Test
    void deleteThenRecreate_withinGrace_treatedAsChange() {
        reloader.handleEvent(event(EventType.DELETE, userPath));
        scheduler.advanceBy(DELETE_GRACE_MS / 2);
        // Re-created inside the delete grace window (IDE atomic-save pattern).
        reloader.handleEvent(event(EventType.CREATE, userPath));
        scheduler.advanceBy(DEBOUNCE_MS);
        assertEquals(1, notifications.size());
        scheduler.advanceBy(DELETE_GRACE_MS * 2);
        assertEquals(1, notifications.size(),
            "delete + recreate inside grace should collapse to a single change");
    }

    @Test
    void deleteWithoutRecreate_firesAfterGrace() {
        reloader.handleEvent(event(EventType.DELETE, userPath));
        scheduler.advanceBy(DELETE_GRACE_MS - 1);
        assertTrue(notifications.isEmpty());
        scheduler.advanceBy(1);
        assertEquals(List.of(RuleSource.USER_SETTINGS), notifications);
    }

    @Test
    void doubleDelete_coalesces() {
        reloader.handleEvent(event(EventType.DELETE, userPath));
        reloader.handleEvent(event(EventType.DELETE, userPath));
        scheduler.advanceBy(DELETE_GRACE_MS * 2);
        assertEquals(1, notifications.size(),
            "back-to-back deletes should not fire twice");
    }

    // ── Unrelated files ──────────────────────────────────────────────────

    @Test
    void eventOnUnrelatedFile_ignored() {
        Path stranger = tmp.resolve("user/random.txt");
        reloader.handleEvent(event(EventType.MODIFY, stranger));
        scheduler.advanceBy(DEBOUNCE_MS * 3);
        assertTrue(notifications.isEmpty(),
            "only the three known settings paths trigger the listener");
    }

    @Test
    void managedPolicyDropIn_mapsToPolicySettings() {
        try (SettingsHotReloader r = new SettingsHotReloader(
                userPath, projectPath, localPath, policyPath,
                notifications::add,
                DEBOUNCE_MS, DELETE_GRACE_MS, INTERNAL_WRITE_WINDOW_MS,
                scheduler)) {
            Path dropIn = policyPath.getParent().resolve("managed-settings.d/20-security.json");
            r.handleEvent(event(EventType.CREATE, dropIn));
            scheduler.advanceBy(DEBOUNCE_MS);
            assertEquals(List.of(RuleSource.POLICY_SETTINGS), notifications);
        }
    }

    @Test
    void freshInstall_stillStartsMdmPollingWithoutFilesystemDirectories() throws Exception {
        reloader.start();
        Field field = SettingsHotReloader.class.getDeclaredField("mdmRefresh");
        field.setAccessible(true);
        assertNotNull(field.get(reloader),
            "MDM polling must not depend on settings directories existing");
    }

    // ── Path routing ─────────────────────────────────────────────────────

    @Test
    void projectPath_mapsToProjectSettings() {
        reloader.handleEvent(event(EventType.MODIFY, projectPath));
        scheduler.advanceBy(DEBOUNCE_MS);
        assertEquals(List.of(RuleSource.PROJECT_SETTINGS), notifications);
    }

    @Test
    void localPath_mapsToLocalSettings() {
        reloader.handleEvent(event(EventType.MODIFY, localPath));
        scheduler.advanceBy(DEBOUNCE_MS);
        assertEquals(List.of(RuleSource.LOCAL_SETTINGS), notifications);
    }

    // ── Listener resilience ──────────────────────────────────────────────

    @Test
    void listenerException_doesNotKillFuturNotifications() {
        List<RuleSource> observed = new ArrayList<>();
        try (SettingsHotReloader r = new SettingsHotReloader(
                userPath, projectPath, localPath, null,
                src -> {
                    observed.add(src);
                    if (observed.size() == 1) throw new RuntimeException("boom");
                },
                DEBOUNCE_MS, DELETE_GRACE_MS, INTERNAL_WRITE_WINDOW_MS,
                scheduler)) {
            r.handleEvent(event(EventType.MODIFY, userPath));   // throws
            scheduler.advanceBy(DEBOUNCE_MS);
            r.handleEvent(event(EventType.MODIFY, projectPath)); // must still fire
            scheduler.advanceBy(DEBOUNCE_MS);
            assertEquals(List.of(RuleSource.USER_SETTINGS, RuleSource.PROJECT_SETTINGS), observed,
                "listener exception must be swallowed — next event still fires");
        }
    }

    // ── Helpers ──────────────────────────────────────────────────────────

    private DirectoryChangeEvent event(EventType type, Path path) {
        return new DirectoryChangeEvent(type, /*isDirectory*/ false,
            path.toAbsolutePath().normalize(), /*hash*/ null, /*count*/ 1,
            path.toAbsolutePath().normalize().getParent());
    }

    private static final class ManualScheduledExecutor extends AbstractExecutorService
            implements ScheduledExecutorService {

        private final PriorityQueue<ScheduledTask> queue = new PriorityQueue<>(
            Comparator.comparingLong(ScheduledTask::dueAtMs)
                .thenComparingLong(ScheduledTask::sequence));
        private final AtomicLong nextSeq = new AtomicLong();
        private final AtomicBoolean shutdown = new AtomicBoolean();
        private long nowMs;

        void advanceBy(long deltaMs) {
            long targetMs = nowMs + deltaMs;
            while (!queue.isEmpty()) {
                ScheduledTask next = queue.peek();
                if (next.isCancelled()) {
                    queue.poll();
                    continue;
                }
                if (next.dueAtMs() > targetMs) break;
                queue.poll();
                nowMs = next.dueAtMs();
                next.run();
                if (next.periodMs > 0 && !next.isCancelled() && !shutdown.get()) {
                    queue.add(next.reschedule(nowMs + next.periodMs));
                }
            }
            nowMs = targetMs;
        }

        @Override
        public ScheduledFuture<?> schedule(Runnable command, long delay, TimeUnit unit) {
            ScheduledTask task = new ScheduledTask(
                command, nowMs + unit.toMillis(delay), 0L, nextSeq.incrementAndGet());
            queue.add(task);
            return task;
        }

        @Override
        public <V> ScheduledFuture<V> schedule(Callable<V> callable, long delay, TimeUnit unit) {
            throw new UnsupportedOperationException();
        }

        @Override
        public ScheduledFuture<?> scheduleAtFixedRate(
                Runnable command, long initialDelay, long period, TimeUnit unit) {
            ScheduledTask task = new ScheduledTask(
                command, nowMs + unit.toMillis(initialDelay), unit.toMillis(period),
                nextSeq.incrementAndGet());
            queue.add(task);
            return task;
        }

        @Override
        public ScheduledFuture<?> scheduleWithFixedDelay(
                Runnable command, long initialDelay, long delay, TimeUnit unit) {
            return scheduleAtFixedRate(command, initialDelay, delay, unit);
        }

        @Override public void shutdown() { shutdown.set(true); }

        @Override
        public List<Runnable> shutdownNow() {
            shutdown.set(true);
            queue.clear();
            return List.of();
        }

        @Override public boolean isShutdown() { return shutdown.get(); }
        @Override public boolean isTerminated() { return shutdown.get(); }
        @Override public boolean awaitTermination(long timeout, TimeUnit unit) { return true; }
        @Override public void execute(Runnable command) { command.run(); }

        private final class ScheduledTask implements ScheduledFuture<Object> {
            private final Runnable command;
            private final long dueAtMs;
            private final long periodMs;
            private final long sequence;
            private final AtomicBoolean cancelled = new AtomicBoolean();
            private volatile boolean done;

            ScheduledTask(Runnable command, long dueAtMs, long periodMs, long sequence) {
                this.command = command;
                this.dueAtMs = dueAtMs;
                this.periodMs = periodMs;
                this.sequence = sequence;
            }

            long dueAtMs() { return dueAtMs; }
            long sequence() { return sequence; }

            void run() {
                if (cancelled.get()) return;
                try {
                    command.run();
                } finally {
                    if (periodMs <= 0) done = true;
                }
            }

            ScheduledTask reschedule(long nextDueMs) {
                return new ScheduledTask(command, nextDueMs, periodMs, nextSeq.incrementAndGet());
            }

            @Override
            public long getDelay(TimeUnit unit) {
                return unit.convert(dueAtMs - nowMs, TimeUnit.MILLISECONDS);
            }

            @Override
            public int compareTo(Delayed other) {
                return Long.compare(
                    getDelay(TimeUnit.MILLISECONDS), other.getDelay(TimeUnit.MILLISECONDS));
            }

            @Override
            public boolean cancel(boolean mayInterruptIfRunning) {
                return !done && cancelled.compareAndSet(false, true);
            }

            @Override public boolean isCancelled() { return cancelled.get(); }
            @Override public boolean isDone() { return done || cancelled.get(); }
            @Override public Object get() { return null; }
            @Override public Object get(long timeout, TimeUnit unit) { return null; }
        }
    }
}
