package com.claudecode.services.config;

import com.claudecode.permissions.RuleSource;
import com.claudecode.services.git.GitignoreHelper;
import org.apache.commons.lang3.Strings;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GitSettingsTest {

    @TempDir Path tempDir;

    @Test
    void truthyDisableEnvironmentWinsOverSettings() {
        assertFalse(GitSettings.resolveIncludeGitInstructions("true", true));
        assertFalse(GitSettings.resolveIncludeGitInstructions("on", null));
    }

    @Test
    void explicitlyFalsyDisableEnvironmentForcesInstructionsOn() {
        assertTrue(GitSettings.resolveIncludeGitInstructions("false", false));
        assertTrue(GitSettings.resolveIncludeGitInstructions("0", false));
    }

    @Test
    void absentOrUnrecognizedEnvironmentUsesSettingThenDefaultsTrue() {
        assertFalse(GitSettings.resolveIncludeGitInstructions(null, false));
        assertTrue(GitSettings.resolveIncludeGitInstructions(null, true));
        assertTrue(GitSettings.resolveIncludeGitInstructions(null, null));
        assertFalse(GitSettings.resolveIncludeGitInstructions("unexpected", false));
    }

    @Test
    void onlyLocalSettingsWritesScheduleTheGitignoreSafetyRule() throws Exception {
        Path repository = initGitRepository();
        Path home = tempDir.resolve("home");
        Files.createDirectories(home);
        Path globalGitignore = home.resolve(".config/git/ignore");

        GitSettings.ensureLocalSettingsIgnored(repository.toString(), RuleSource.PROJECT_SETTINGS, home);
        assertTrue(GitSettings.awaitPendingGitignoreUpdates(Duration.ofSeconds(5)));

        assertFalse(Files.exists(globalGitignore));

        GitSettings.ensureLocalSettingsIgnored(repository.toString(), RuleSource.LOCAL_SETTINGS, home);
        assertTrue(GitSettings.awaitPendingGitignoreUpdates(Duration.ofSeconds(5)));

        assertTrue(Files.isReadable(globalGitignore));
        assertTrue(Strings.CS.contains(
            Files.readString(globalGitignore), "**/.claude/settings.local.json"));
    }

    @Test
    void gitignoreHelperDoesNotWriteWhenProjectDirectoryWasRemoved() {
        Path removedRepo = tempDir.resolve("removed-repo");
        Path home = tempDir.resolve("ephemeral-home");
        assertFalse(Files.exists(removedRepo));

        GitignoreHelper.addFileGlobRuleToGitignore(
            ".claude/settings.local.json", removedRepo.toString(), home);

        assertFalse(Files.exists(home),
            "background gitignore helper must not write when project directory no longer exists");
    }

    private Path initGitRepository() throws IOException, InterruptedException {
        Path repository = tempDir.resolve("repository");
        Files.createDirectories(repository);
        Process init = new ProcessBuilder("git", "init", "-q")
            .directory(repository.toFile())
            .start();
        assertTrue(init.waitFor(5, TimeUnit.SECONDS));
        return repository;
    }
}
