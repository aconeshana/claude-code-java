package com.claudecode.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.claudecode.core.serialization.JsonUtils;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CapabilityConfigStoreTest {

    @Test
    void persistsAndReloadsProjectCapabilityDefaultsWithoutClobberingSiblingFields(
            @TempDir Path tempDir) throws Exception {
        Path projectDir = tempDir.resolve("my-project");
        Files.createDirectories(projectDir);
        Path globalJson = tempDir.resolve(".claude.json");
        Files.writeString(globalJson, """
            {
              "numStartups": 42,
              "projects": {}
            }
            """);

        assertTrue(CapabilityConfigStore.setDisabledEntry(
            projectDir, CapabilityConfigStore.FIELD_DISABLED_TOOLS, "WebSearch", true, globalJson));
        assertFalse(CapabilityConfigStore.setDisabledEntry(
            projectDir, CapabilityConfigStore.FIELD_DISABLED_TOOLS, "WebSearch", true, globalJson));
        assertTrue(CapabilityConfigStore.setDisabledEntry(
            projectDir, CapabilityConfigStore.FIELD_DISABLED_MCP_SERVERS, "github", true, globalJson));
        assertTrue(CapabilityConfigStore.setDisabledEntry(
            projectDir, CapabilityConfigStore.FIELD_DISABLED_MCP_TOOLS, "mcp__github__create_issue",
            true, globalJson));

        var loaded = CapabilityConfigStore.loadProjectDefaults(projectDir, globalJson);
        assertEquals(Set.of("WebSearch"), loaded.disabledTools());
        assertEquals(Set.of("github"), loaded.disabledMcpServers());
        assertEquals(Set.of("mcp__github__create_issue"), loaded.disabledMcpTools());
        assertEquals(42, JsonUtils.readJson(globalJson).path("numStartups").asInt());

        // Re-enabling removes the entry cleanly.
        assertTrue(CapabilityConfigStore.setDisabledEntry(
            projectDir, CapabilityConfigStore.FIELD_DISABLED_TOOLS, "WebSearch", false, globalJson));
        assertTrue(CapabilityConfigStore.loadProjectDefaults(projectDir, globalJson)
            .disabledTools().isEmpty());

        // Kernel tools cannot be persisted as disabled.
        assertThrows(IllegalArgumentException.class, () ->
            CapabilityConfigStore.setDisabledEntry(
                projectDir, CapabilityConfigStore.FIELD_DISABLED_TOOLS, "ToolInvoke", true, globalJson));
    }

    @Test
    void legacyDisabledSkillsAreReadableUntilClearedAndClearingKeepsSiblings(
            @TempDir Path tempDir) throws Exception {
        Path projectDir = tempDir.resolve("my-project");
        Files.createDirectories(projectDir);
        Path globalJson = tempDir.resolve(".claude.json");
        String key = McpConfigLoader.projectConfigKey(projectDir);
        Files.writeString(globalJson, "{\"projects\":{\"" + key.replace("\\", "\\\\")
            + "\":{\"disabledSkills\":[\"deploy\",\"reap\"],\"disabledMcpServers\":[\"github\"]}}}");

        assertEquals(Set.of("deploy", "reap"),
            CapabilityConfigStore.legacyDisabledSkills(projectDir, globalJson));
        assertTrue(CapabilityConfigStore.clearLegacyDisabledSkills(projectDir, globalJson));
        assertFalse(CapabilityConfigStore.clearLegacyDisabledSkills(projectDir, globalJson));

        assertTrue(CapabilityConfigStore.legacyDisabledSkills(projectDir, globalJson).isEmpty());
        assertEquals(Set.of("github"),
            CapabilityConfigStore.loadProjectDefaults(projectDir, globalJson).disabledMcpServers());
    }

    @Test
    void userScopedMcpDisablePropagatesAcrossProjectsAndClearsLegacyProjectEntry(
            @TempDir Path tempDir) throws Exception {
        Path projectA = Files.createDirectories(tempDir.resolve("project-a"));
        Path projectB = Files.createDirectories(tempDir.resolve("project-b"));
        Path globalJson = tempDir.resolve(".claude.json");
        String keyA = McpConfigLoader.projectConfigKey(projectA).replace("\\", "\\\\");
        Files.writeString(globalJson, """
            {
              "mcpServers": {
                "rea": { "type": "stdio", "command": "node", "args": ["rea.mjs"] }
              },
              "projects": {
                "%s": { "disabledMcpServers": ["rea"] }
              }
            }
            """.formatted(keyA));

        // Disabling user-scoped server writes to top-level disabledMcpServers and clears stale project entry.
        assertTrue(CapabilityConfigStore.setMcpServerDisabled(
            projectA, "rea", McpServerScope.USER, true, globalJson));

        var defaultsB = CapabilityConfigStore.loadProjectDefaults(projectB, globalJson);
        assertTrue(defaultsB.isMcpServerDisabled("rea", McpServerScope.USER));
        assertTrue(McpConfigLoader.loadConfig(projectB, globalJson).servers().get("rea").disabled());

        // Re-enabling user-scoped server from projectB enables it globally across both projects.
        assertTrue(CapabilityConfigStore.setMcpServerDisabled(
            projectB, "rea", McpServerScope.USER, false, globalJson));
        assertFalse(CapabilityConfigStore.loadProjectDefaults(projectA, globalJson)
            .isMcpServerDisabled("rea", McpServerScope.USER));
        assertFalse(McpConfigLoader.loadConfig(projectA, globalJson).servers().get("rea").disabled());
        assertFalse(McpConfigLoader.loadConfig(projectB, globalJson).servers().get("rea").disabled());
    }

    @Test
    void projectScopedMcpTakesPrecedenceOverUserLevelDisable(@TempDir Path tempDir) throws Exception {
        Path projectA = Files.createDirectories(tempDir.resolve("project-a"));
        Path projectB = Files.createDirectories(tempDir.resolve("project-b"));
        Path globalJson = tempDir.resolve(".claude.json");
        Files.writeString(globalJson, """
            {
              "mcpServers": {
                "rea": { "type": "stdio", "command": "node", "args": ["user-rea.mjs"] }
              }
            }
            """);
        // projectB defines its own project-level "rea" in .mcp.json (higher priority than user-level).
        Files.writeString(projectB.resolve(".mcp.json"), """
            {
              "mcpServers": {
                "rea": { "type": "stdio", "command": "node", "args": ["project-rea.mjs"] }
              }
            }
            """);

        assertTrue(CapabilityConfigStore.setMcpServerDisabled(
            projectA, "rea", McpServerScope.USER, true, globalJson));

        // projectA uses the user-scoped server -> disabled globally.
        McpConfig configA = McpConfigLoader.loadConfig(projectA, globalJson);
        assertEquals(McpServerScope.USER, configA.scopeOf("rea"));
        assertTrue(configA.servers().get("rea").disabled());

        // projectB's project-scoped server takes precedence over user-level disablement -> stays enabled.
        McpConfig configB = McpConfigLoader.loadConfig(projectB, globalJson);
        assertEquals(McpServerScope.PROJECT, configB.scopeOf("rea"));
        assertFalse(configB.servers().get("rea").disabled());
        assertFalse(CapabilityConfigStore.loadProjectDefaults(projectB, globalJson)
            .isMcpServerDisabled("rea", McpServerScope.PROJECT));
    }
}
