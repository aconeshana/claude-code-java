package com.claudecode.services.hooks;

import com.claudecode.core.engine.HookDispatcher;
import com.claudecode.core.message.AttachmentMessage;
import com.claudecode.core.message.GoalStatusAttachment;
import com.claudecode.core.message.Message;
import com.claudecode.core.process.SubprocessEnvironment;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import org.apache.commons.lang3.StringUtils;

/**
 * The /goal state machine: installs the goal condition as a session-persistent
 * Stop prompt hook, tracks iterations across Stop dispatches, defers evaluation
 * while background work runs, and publishes MET / FAILED / PENDING transitions
 * with duration and token statistics.
 */
public final class GoalTracker {

    private static final long DEFAULT_GOAL_CHECKIN_MS = 300_000L;

    private final HookRegistry registry;
    private final Object lock = new Object();
    private volatile PromptHook goalPromptHook;
    private volatile HookDispatcher.ActiveGoal activeGoal;
    private final AtomicReference<HookDispatcher.GoalTransition> transition = new AtomicReference<>();
    private volatile LongSupplier tokenCountSupplier = () -> 0L;
    private volatile BooleanSupplier backgroundTasksRunningSupplier = () -> false;
    private volatile Consumer<String> idleCheckinWakeCallback;
    private volatile long deferredSinceMillis;
    private final AtomicLong deferralTimerGeneration = new AtomicLong();

    GoalTracker(HookRegistry registry) {
        this.registry = registry;
    }

    /** Token counter used for the final goal statistics. */
    public void setTokenCountSupplier(LongSupplier supplier) {
        this.tokenCountSupplier = supplier != null ? supplier : () -> 0L;
    }

    /** Defers goal evaluation while a shell/agent background task is active. */
    public void setBackgroundTasksRunningSupplier(BooleanSupplier supplier) {
        this.backgroundTasksRunningSupplier = supplier != null ? supplier : () -> false;
    }

    /** Optional wake callback invoked on an idle session when a deferred goal check-in timer fires. */
    public void setIdleCheckinWakeCallback(Consumer<String> callback) {
        this.idleCheckinWakeCallback = callback;
    }

    boolean set(String condition, long tokensAtStart) {
        synchronized (lock) {
            removeHookLocked();
            clearDeferral();
            PromptHook hook = new PromptHook(condition);
            goalPromptHook = hook;
            registry.addSessionHookCommand(HookEvent.STOP, hook);
            activeGoal = new HookDispatcher.ActiveGoal(
                condition, 0, System.currentTimeMillis(), tokensAtStart, null);
            transition.set(null);
            return true;
        }
    }

    String clear() {
        synchronized (lock) {
            String condition = activeGoal != null ? activeGoal.condition()
                : goalPromptHook != null ? goalPromptHook.prompt() : null;
            removeHookLocked();
            clearDeferral();
            activeGoal = null;
            transition.set(null);
            return condition;
        }
    }

    Optional<HookDispatcher.ActiveGoal> active() {
        return Optional.ofNullable(activeGoal);
    }

    Optional<HookDispatcher.GoalTransition> consumeTransition() {
        return Optional.ofNullable(transition.getAndSet(null));
    }

    /** The goal's Stop prompt hook, or {@code null} when no goal is set. */
    PromptHook currentHook() {
        return goalPromptHook;
    }

    /** Whether the given goal hook must sit out this Stop because background work is still running. */
    boolean shouldDefer(PromptHook goal) {
        if (goal == null || !backgroundTasksRunningSupplier.getAsBoolean()) {
            return false;
        }
        synchronized (lock) {
            if (deferredSinceMillis == 0L) {
                deferredSinceMillis = System.currentTimeMillis();
                armIdleCheckinTimerLocked(goal);
            }
        }
        return true;
    }

    /** Clears any active background-work deferral timer once background work has finished or goal clears. */
    void clearDeferral() {
        deferredSinceMillis = 0L;
        deferralTimerGeneration.incrementAndGet();
    }

    /**
     * Returns a {@code Goal check-in: «...»} blocking nudge if the active deferral window has
     * exceeded {@code CLAUDE_CODE_GOAL_CHECKIN_MS} (default 5 min), or {@code null} otherwise.
     */
    String pollCheckinNudge(PromptHook goal) {
        if (goal == null) return null;
        long since = deferredSinceMillis;
        if (since <= 0L) return null;
        long now = System.currentTimeMillis();
        long interval = resolveCheckinIntervalMillis();
        if (now - since < interval) {
            return null;
        }
        synchronized (lock) {
            if (deferredSinceMillis <= 0L || now - deferredSinceMillis < interval) {
                return null;
            }
            deferredSinceMillis = now;
            armIdleCheckinTimerLocked(goal);
        }
        return formatCheckinNudge(goal.prompt());
    }

    private void armIdleCheckinTimerLocked(PromptHook goal) {
        Consumer<String> wake = idleCheckinWakeCallback;
        if (wake == null || goal == null) return;
        long generation = deferralTimerGeneration.incrementAndGet();
        long interval = resolveCheckinIntervalMillis();
        Thread.ofVirtual().name("goal-idle-checkin").start(() -> {
            try {
                Thread.sleep(interval);
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
                return;
            }
            if (deferralTimerGeneration.get() != generation) return;
            HookDispatcher.ActiveGoal current = activeGoal;
            if (current == null || !current.condition().equals(goal.prompt())) return;
            if (!backgroundTasksRunningSupplier.getAsBoolean()) {
                clearDeferral();
                return;
            }
            synchronized (lock) {
                if (deferralTimerGeneration.get() != generation) return;
                deferredSinceMillis = System.currentTimeMillis();
                armIdleCheckinTimerLocked(goal);
            }
            wake.accept(formatCheckinNudge(goal.prompt()));
        });
    }

    private static String formatCheckinNudge(String condition) {
        String preview = condition != null && condition.length() > 160
            ? condition.substring(0, 159) + "…"
            : condition;
        return "Goal check-in: «" + preview + "» is still active while background work is running. "
            + "Check background task progress and continue toward the goal.";
    }

    static long resolveCheckinIntervalMillis() {
        String raw = SubprocessEnvironment.get("CLAUDE_CODE_GOAL_CHECKIN_MS");
        if (StringUtils.isNotBlank(raw)) {
            try {
                long ms = Long.parseLong(raw.trim());
                if (ms > 0L) return ms;
            } catch (NumberFormatException _) {
                // ignore invalid override
            }
        }
        return DEFAULT_GOAL_CHECKIN_MS;
    }

    void restoreFromTranscript(List<Message> messages, long tokensAtStart) {
        String condition = findGoalToRestore(messages);
        if (condition == null) clear();
        else set(condition, tokensAtStart);
    }

    static String findGoalToRestore(List<Message> messages) {
        if (messages == null) return null;
        for (int i = messages.size() - 1; i >= 0; i--) {
            Message message = messages.get(i);
            if (!(message instanceof AttachmentMessage attachment)
                    || !(attachment.payload() instanceof GoalStatusAttachment goal)) {
                continue;
            }
            return goal.met() || goal.hasFailedMarker() ? null : goal.condition();
        }
        return null;
    }

    /** Applies the evaluator verdict for {@code evaluatedGoal} found in this Stop's executions. */
    void record(PromptHook evaluatedGoal, List<HookExecution> executions) {
        if (evaluatedGoal == null) return;
        HookExecution execution = executions.stream()
            .filter(item -> item.command() == evaluatedGoal)
            .findFirst().orElse(null);
        if (execution == null) return;
        HookDispatcher.ActiveGoal current = activeGoal;
        if (current == null || !current.condition().equals(evaluatedGoal.prompt())) return;

        int iterations = current.iterations() + 1;
        HookResult result = HookOutcomes.baseResult(execution.result());
        if (result instanceof HookResult.ConditionNotMet(_, var reason)) {
            activeGoal = new HookDispatcher.ActiveGoal(current.condition(), iterations,
                current.setAtMillis(), current.tokensAtStart(), reason);
            transition.set(new HookDispatcher.GoalTransition(
                HookDispatcher.GoalTransitionKind.PENDING, current.condition(),
                reason, iterations, 0L, 0L));
            return;
        }
        if (result instanceof HookResult.ConditionMet(String reason)) {
            finish(current, iterations, reason, HookDispatcher.GoalTransitionKind.MET);
        } else if (result instanceof HookResult.ConditionImpossible(String reason)) {
            finish(current, iterations, reason, HookDispatcher.GoalTransitionKind.FAILED);
        }
    }

    private void finish(HookDispatcher.ActiveGoal current, int iterations,
                        String reason, HookDispatcher.GoalTransitionKind kind) {
        long duration = Math.max(0L, System.currentTimeMillis() - current.setAtMillis());
        long tokens = Math.max(0L, tokenCountSupplier.getAsLong() - current.tokensAtStart());
        synchronized (lock) {
            if (activeGoal == null || !activeGoal.condition().equals(current.condition())) return;
            removeHookLocked();
            clearDeferral();
            activeGoal = null;
        }
        transition.set(new HookDispatcher.GoalTransition(
            kind, current.condition(), reason, iterations, duration, tokens));
    }

    private void removeHookLocked() {
        if (goalPromptHook != null) {
            registry.removeSessionHookCommand(HookEvent.STOP, goalPromptHook);
            goalPromptHook = null;
        }
    }
}
