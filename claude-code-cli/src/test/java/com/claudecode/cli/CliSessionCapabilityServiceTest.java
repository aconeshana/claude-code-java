package com.claudecode.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.claudecode.core.serialization.JsonUtils;
import com.claudecode.runtime.capabilities.SessionCapabilityPort;
import com.claudecode.services.config.SettingsPaths;
import com.claudecode.tools.ToolRegistry;
import com.claudecode.tools.mcp.McpRuntime;
import com.claudecode.tools.skills.Skill;
import com.claudecode.tools.skills.SkillLoader;
import java.io.IOException;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.commons.lang3.Strings;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * A switch is saved and applied to the session that made it; a session opened
 * afterwards starts with it, while one already running keeps what it started with.
 */
class CliSessionCapabilityServiceTest {

    @TempDir
    Path tempDir;

    private String originalHome;
    private Path project;
    private Path userSkills;
    private SkillLoader skills;
    private CliSessionCapabilityService service;

    @BeforeEach
    void setUp() throws IOException {
        originalHome = System.getProperty("user.home");
        Path home = tempDir.resolve("home");
        project = tempDir.resolve("project");
        Files.createDirectories(home);
        Files.createDirectories(project);
        System.setProperty("user.home", home.toString());
        userSkills = home.resolve(".claude/skills");
        skills = new SkillLoader();
        skills.addSource(Skill.SkillSource.USER, userSkills);
        service = new CliSessionCapabilityService(
            new ToolRegistry(), skills, null, null, null,
            () -> "", () -> project, () -> "claude-opus-5-5",
            new CapabilityScopeMover(userSkills, home.resolve(".claude.json")));
    }

    @AfterEach
    void restoreHome() {
        if (originalHome == null) System.clearProperty("user.home");
        else System.setProperty("user.home", originalHome);
    }

    @Test
    void skillSwitchIsSavedAndReachesSessionsOpenedAfterIt() throws IOException {
        service.bindSessionProject("running", project.toString());
        service.bindSessionProject("editor", project.toString());

        var outcome = service.toggle(new SessionCapabilityPort.ToggleRequest(
            "editor", SessionCapabilityPort.Kind.SKILL, "deploy", null, false));

        assertTrue(outcome.changed());
        // Saved where Claude Code keeps it, not in a private field.
        assertEquals("off", JsonUtils.readJson(SettingsPaths.localSettingsPath(project.toString()))
            .path("skillOverrides").path("deploy").asText());
        // Applied to the session that made the switch.
        assertFalse(service.isSkillEnabled("editor", "deploy"));
        // A session opened afterwards starts without it — the report that a
        // switch "did not propagate" came from the removed session-only mode.
        service.bindSessionProject("fresh", project.toString());
        assertFalse(service.isSkillEnabled("fresh", "deploy"));
        // A session already running keeps what it started with.
        assertTrue(service.isSkillEnabled("running", "deploy"));
    }

    @Test
    void reEnablingLeavesNoOverrideBehind() throws IOException {
        service.bindSessionProject("s", project.toString());
        service.toggle(new SessionCapabilityPort.ToggleRequest(
            "s", SessionCapabilityPort.Kind.SKILL, "deploy", null, false));

        var outcome = service.toggle(new SessionCapabilityPort.ToggleRequest(
            "s", SessionCapabilityPort.Kind.SKILL, "deploy", null, true));

        assertTrue(outcome.changed());
        assertTrue(service.isSkillEnabled("s", "deploy"));
        assertFalse(JsonUtils.readJson(SettingsPaths.localSettingsPath(project.toString()))
            .has("skillOverrides"));
    }

    @Test
    void aUserSkillMovesIntoTheProjectAfterADryRunThatTouchesNothing() throws IOException {
        Path skillDir = writeSkill(userSkills, "deploy");
        service.bindSessionProject("s", project.toString());
        assertEquals(List.of("project"), skillItem("deploy").moveTargets());

        var plan = service.move(new SessionCapabilityPort.MoveRequest(
            "s", SessionCapabilityPort.Kind.SKILL, "deploy", "project", true));

        assertFalse(plan.moved());
        assertNull(plan.snapshot());
        assertEquals(List.of("other_projects_lose", "shared_with_collaborators"), plan.notes());
        assertTrue(Files.isDirectory(skillDir));

        var outcome = service.move(new SessionCapabilityPort.MoveRequest(
            "s", SessionCapabilityPort.Kind.SKILL, "deploy", "project", false));

        assertTrue(outcome.moved());
        assertFalse(Files.exists(skillDir));
        assertTrue(Files.isRegularFile(project.resolve(".claude/skills/deploy/SKILL.md")));
        // The project root did not exist at bind time; the move registers it.
        var moved = outcome.snapshot().skills().stream()
            .filter(item -> Strings.CS.equals("deploy", item.name())).findFirst().orElseThrow();
        assertEquals("project", moved.source());
        assertEquals(List.of("user"), moved.moveTargets());
    }

    @Test
    void aMoveNeverOverwritesASkillAlreadyInTheTarget() throws IOException {
        writeSkill(userSkills, "deploy");
        Path existing = writeSkill(project.resolve(".claude/skills"), "deploy");
        Files.writeString(existing.resolve("SKILL.md"), "---\nname: deploy\ndescription: mine\n---\nkeep");
        service.bindSessionProject("s", project.toString());

        assertThrows(IllegalArgumentException.class, () -> service.move(new SessionCapabilityPort.MoveRequest(
            "s", SessionCapabilityPort.Kind.SKILL, "deploy", "user", false)));
        assertTrue(Strings.CS.endsWith(Files.readString(existing.resolve("SKILL.md")), "keep"));
    }

    @Test
    void toolsHaveNoScopeToMoveTo() {
        assertThrows(IllegalArgumentException.class, () -> service.move(new SessionCapabilityPort.MoveRequest(
            "s", SessionCapabilityPort.Kind.TOOL, "Bash", "user", true)));
    }

    @Test
    void bindSessionProjectConnectsEnabledMcpServersAsynchronously() throws IOException {
        Files.writeString(project.resolve(".mcp.json"), """
            {
              "mcpServers": {
                "slow-mcp": {
                  "type": "stdio",
                  "command": "echo",
                  "args": ["hi"]
                }
              }
            }
            """);
        AtomicInteger syncCalls = new AtomicInteger();
        List<String> asyncCalls = new CopyOnWriteArrayList<>();
        CompletableFuture<Void> pending = new CompletableFuture<>();
        McpRuntime runtime = (McpRuntime) Proxy.newProxyInstance(
            McpRuntime.class.getClassLoader(),
            new Class<?>[]{McpRuntime.class},
            (_, method, args) -> switch (method.getName()) {
                case "ensureServerConnected" -> {
                    syncCalls.incrementAndGet();
                    yield null;
                }
                case "ensureServerConnectedAsync" -> {
                    asyncCalls.add((String) args[0]);
                    yield pending;
                }
                default -> null;
            });
        CliSessionCapabilityService withMcp = new CliSessionCapabilityService(
            new ToolRegistry(), skills, runtime, null, null,
            () -> "", () -> project, () -> "claude-opus-5-5",
            new CapabilityScopeMover(userSkills, tempDir.resolve("home/.claude.json")));

        // Must return immediately even while the async MCP connect future stays incomplete.
        withMcp.bindSessionProject("new-session", project.toString());

        assertEquals(0, syncCalls.get(), "bindSessionProject must not block on sync ensureServerConnected");
        assertTrue(asyncCalls.contains("slow-mcp"), "expected slow-mcp in asyncCalls: " + asyncCalls);
        assertFalse(pending.isDone());
        pending.complete(null);
    }

    private SessionCapabilityPort.SkillItem skillItem(String name) {
        return service.snapshot("s", null).skills().stream()
            .filter(item -> Strings.CS.equals(name, item.name())).findFirst().orElseThrow();
    }

    private static Path writeSkill(Path root, String name) throws IOException {
        Path dir = root.resolve(name);
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("SKILL.md"), "---\nname: " + name + "\ndescription: d\n---\nbody");
        return dir;
    }
}
