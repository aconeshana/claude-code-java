package com.claudecode.services.config;

import com.claudecode.permissions.RuleSource;
import com.claudecode.services.git.GitignoreHelper;
import com.claudecode.core.config.ClaudePaths;
import com.claudecode.core.config.EnvUtils;
import com.claudecode.core.process.SubprocessEnvironment;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Resolves git-related behavior that depends on settings without coupling the git helpers back to
 * the settings loader.
 */
public final class GitSettings {

    private static final String DISABLE_GIT_INSTRUCTIONS_ENV =
        "CLAUDE_CODE_DISABLE_GIT_INSTRUCTIONS";
    private static final String LOCAL_SETTINGS_PATH = ".claude/settings.local.json";
    private static final Set<CompletableFuture<Void>> PENDING_GITIGNORE =
        ConcurrentHashMap.newKeySet();

    private GitSettings() {}

    /**
     * Returns whether git guidance belongs in the system prompt for this
     * process. A recognized environment override takes precedence over the
     * effective layered setting, which defaults to enabled.
     */
    public static boolean shouldIncludeGitInstructions() {
        String disableEnv = SubprocessEnvironment.get(DISABLE_GIT_INSTRUCTIONS_ENV);
        if (EnvUtils.isEnvTruthy(disableEnv)) return false;
        if (EnvUtils.isEnvDefinedFalsy(disableEnv)) return true;
        return resolveIncludeGitInstructions(
            disableEnv,
            RuntimeSettings.loadOptionalBoolean("includeGitInstructions"));
    }

    static boolean resolveIncludeGitInstructions(String disableEnv, Boolean settingValue) {
        if (EnvUtils.isEnvTruthy(disableEnv)) return false;
        if (EnvUtils.isEnvDefinedFalsy(disableEnv)) return true;
        return settingValue == null || settingValue;
    }

    /**
     * Keeps a locally written settings file out of source control without
     * blocking the settings write that triggered it.
     */
    static void ensureLocalSettingsIgnored(String cwd, RuleSource tier) {
        ensureLocalSettingsIgnored(cwd, tier, ClaudePaths.currentUserHome());
    }

    static void ensureLocalSettingsIgnored(String cwd, RuleSource tier, Path userHome) {
        if (tier != RuleSource.LOCAL_SETTINGS) return;

        Path home = userHome != null ? userHome : ClaudePaths.currentUserHome();
        String projectRoot = SettingsPaths.sessionProjectRoot(cwd).toString();
        CompletableFuture<Void> task = new CompletableFuture<>();
        PENDING_GITIGNORE.add(task);
        Thread.startVirtualThread(() -> {
            try {
                GitignoreHelper.addFileGlobRuleToGitignore(
                    LOCAL_SETTINGS_PATH, projectRoot, home);
            } finally {
                PENDING_GITIGNORE.remove(task);
                task.complete(null);
            }
        });
    }

    /**
     * Waits for all in-flight background gitignore updates scheduled by
     * local-settings writes to complete, preventing background git subprocesses
     * from racing temporary-directory cleanup.
     */
    public static boolean awaitPendingGitignoreUpdates(Duration timeout)
            throws InterruptedException {
        long deadlineNanos = System.nanoTime() + Math.max(0L, timeout.toNanos());
        while (true) {
            List<CompletableFuture<Void>> snapshot = List.copyOf(PENDING_GITIGNORE);
            if (snapshot.isEmpty()) return true;
            for (CompletableFuture<Void> future : snapshot) {
                long remaining = deadlineNanos - System.nanoTime();
                if (remaining <= 0L) return future.isDone() && PENDING_GITIGNORE.isEmpty();
                try {
                    future.get(remaining, TimeUnit.NANOSECONDS);
                } catch (TimeoutException _) {
                    return false;
                } catch (ExecutionException _) {
                    // Completion is already recorded in finally; continue draining.
                }
            }
        }
    }
}
