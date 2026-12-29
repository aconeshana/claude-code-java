package com.claudecode.services.config;

import java.time.Duration;
import com.claudecode.core.serialization.JsonUtils;
import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The {@code skillOverrides} contract recovered from the 2.1.311 bundle: edits
 * land in local settings as a diff against the user/project tiers.
 */
class SkillOverrideSettingsTest {

    @AfterEach
    void awaitLocalSettingsWrite() throws InterruptedException {
        assertTrue(GitSettings.awaitPendingGitignoreUpdates(Duration.ofSeconds(5)));
    }

    @TempDir
    Path tempDir;

    private String originalHome;
    private Path project;

    @BeforeEach
    void redirectHome() throws IOException {
        originalHome = System.getProperty("user.home");
        Path home = tempDir.resolve("home");
        project = tempDir.resolve("project");
        Files.createDirectories(home);
        Files.createDirectories(project);
        System.setProperty("user.home", home.toString());
    }

    @AfterEach
    void restoreHome() {
        if (originalHome == null) System.clearProperty("user.home");
        else System.setProperty("user.home", originalHome);
    }

    @Test
    void disablingWritesOffToLocalSettingsOnly() throws IOException {
        assertTrue(SkillOverrideSettings.setState(project, "deploy", SkillOverrideSettings.OFF));

        JsonNode local = JsonUtils.readJson(SettingsPaths.localSettingsPath(project.toString()));
        assertEquals("off", local.path("skillOverrides").path("deploy").asText());
        assertFalse(Files.exists(SettingsPaths.userSettingsPath()));
        assertFalse(Files.exists(SettingsPaths.projectSettingsPath(project.toString())));
        assertEquals(Set.of("deploy"), SkillOverrideSettings.disabled(project));
    }

    @Test
    void reEnablingRemovesTheLocalKeyInsteadOfPinningOn() throws IOException {
        Path local = SettingsPaths.localSettingsPath(project.toString());
        Files.createDirectories(local.getParent());
        Files.writeString(local, "{\"model\":\"opus\",\"skillOverrides\":{\"deploy\":\"off\"}}");

        assertTrue(SkillOverrideSettings.setState(project, "deploy", SkillOverrideSettings.ON));

        // "on" equals the lower tier's default, so nothing is left behind —
        // and the now-empty container goes with it, while unrelated keys stay.
        JsonNode root = JsonUtils.readJson(local);
        assertFalse(root.has("skillOverrides"));
        assertEquals("opus", root.path("model").asText());
        assertTrue(SkillOverrideSettings.disabled(project).isEmpty());
    }

    @Test
    void enablingAUserLevelOffWritesAnExplicitLocalOn() throws IOException {
        Path user = SettingsPaths.userSettingsPath();
        Files.createDirectories(user.getParent());
        Files.writeString(user, "{\"skillOverrides\":{\"deploy\":\"off\"}}");

        assertTrue(SkillOverrideSettings.setState(project, "deploy", SkillOverrideSettings.ON));

        // Removing a local key would leave the user-level "off" in force, so
        // the only way to turn it on for this project is an explicit "on".
        JsonNode local = JsonUtils.readJson(SettingsPaths.localSettingsPath(project.toString()));
        assertEquals("on", local.path("skillOverrides").path("deploy").asText());
        assertEquals("off", JsonUtils.readJson(user).path("skillOverrides").path("deploy").asText());
        assertTrue(SkillOverrideSettings.disabled(project).isEmpty());
    }

    @Test
    void laterSourcesWinWhenMerging() throws IOException {
        Path user = SettingsPaths.userSettingsPath();
        Files.createDirectories(user.getParent());
        Files.writeString(user, "{\"skillOverrides\":{\"a\":\"off\",\"b\":\"off\"}}");
        Path projectSettings = SettingsPaths.projectSettingsPath(project.toString());
        Files.createDirectories(projectSettings.getParent());
        Files.writeString(projectSettings, "{\"skillOverrides\":{\"b\":\"on\",\"c\":\"name-only\"}}");

        assertEquals(Map.of("a", "off", "b", "on", "c", "name-only"),
            SkillOverrideSettings.effective(project));
        assertEquals(Set.of("a"), SkillOverrideSettings.disabled(project));
    }

    @Test
    void writingTheCurrentStateIsANoOp() throws IOException {
        assertFalse(SkillOverrideSettings.setState(project, "deploy", SkillOverrideSettings.ON));
        assertFalse(Files.exists(SettingsPaths.localSettingsPath(project.toString())));
    }

    @Test
    void rejectsUnknownStates() {
        assertThrows(IllegalArgumentException.class,
            () -> SkillOverrideSettings.setState(project, "deploy", "false"));
    }
}
