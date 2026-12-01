package com.claudecode.cli;

import com.claudecode.core.io.FileUtils;
import com.claudecode.mcp.McpConfigLoader;
import com.claudecode.mcp.McpConfigWriter;
import com.claudecode.mcp.McpServerScope;
import com.claudecode.runtime.capabilities.SessionCapabilityPort.FileChange;
import com.claudecode.tools.skills.Skill;
import java.io.IOException;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.apache.commons.lang3.Strings;

/**
 * Moves a skill or an MCP server between the config scopes Claude Code reads them
 * from, and describes beforehand which files that touches.
 *
 * <ul>
 *   <li>Skills live as {@code <root>/<dir>/SKILL.md} under the user root
 *       ({@code ~/.claude/skills}) or the project root ({@code .claude/skills}); a
 *       move relocates the directory. Managed, bundled, plugin, MCP and legacy
 *       {@code commands/} skills, and nested ones found under subdirectories, stay
 *       where they are.</li>
 *   <li>MCP servers move between user and local ({@code ~/.claude.json}) and project
 *       ({@code .mcp.json}) config; see {@link McpConfigWriter#moveServer}.</li>
 * </ul>
 *
 * <p>Names stay the same, so saved switches ({@code skillOverrides},
 * {@code disabledMcpServers}) keep applying after a move.
 */
final class CapabilityScopeMover {

    static final String USER = "user";
    static final String PROJECT = "project";
    static final String LOCAL = "local";

    private static final String SKILL_FILE = "SKILL.md";

    /** A described move; {@link #apply} performs it. */
    record Plan(String from, String to, List<FileChange> changes, List<String> notes, Action apply) {}

    @FunctionalInterface
    interface Action {
        void run() throws IOException;
    }

    private final Path userSkillsRoot;
    private final Path globalConfig;

    CapabilityScopeMover(Path userSkillsRoot, Path globalConfig) {
        this.userSkillsRoot = userSkillsRoot.toAbsolutePath().normalize();
        this.globalConfig = globalConfig;
    }

    // ---- skills ---------------------------------------------------------

    List<String> skillTargets(Skill skill, Path projectDir) {
        String from = skillScope(skill, projectDir);
        if (from == null) return List.of();
        return List.of(USER.equals(from) ? PROJECT : USER);
    }

    Plan planSkill(Skill skill, String target, Path projectDir) {
        String from = skillScope(skill, projectDir);
        if (from == null) {
            throw new IllegalArgumentException("Skill '" + skill.name() + "' is "
                + skill.source().name().toLowerCase(Locale.ROOT)
                + " and cannot be moved; only skills in ~/.claude/skills or .claude/skills can");
        }
        if (!USER.equals(target) && !PROJECT.equals(target)) {
            throw new IllegalArgumentException("A skill can move to user or project scope, not '" + target + "'");
        }
        if (from.equals(target)) {
            throw new IllegalArgumentException("Skill '" + skill.name() + "' is already in " + target + " scope");
        }
        Path source = skill.sourceFile().getParent();
        Path destination = rootFor(target, projectDir).resolve(source.getFileName().toString());
        if (Files.exists(destination, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalArgumentException(destination + " already exists");
        }
        List<String> notes = USER.equals(from)
            ? List.of("other_projects_lose", "shared_with_collaborators")
            : List.of("all_projects_gain", "collaborators_lose");
        return new Plan(from, target,
            List.of(new FileChange(source.toString(), "remove", ""),
                new FileChange(destination.toString(), "add", "")),
            notes,
            () -> moveDirectory(source, destination));
    }

    private String skillScope(Skill skill, Path projectDir) {
        if (skill.sourceFile() == null || !Strings.CS.equals(SKILL_FILE, fileName(skill.sourceFile()))) {
            return null;
        }
        Path root = skill.sourceFile().toAbsolutePath().normalize().getParent().getParent();
        if (skill.source() == Skill.SkillSource.USER && root.equals(userSkillsRoot)) return USER;
        if (skill.source() == Skill.SkillSource.PROJECT && projectDir != null
                && root.equals(rootFor(PROJECT, projectDir))) {
            return PROJECT;
        }
        return null;
    }

    private Path rootFor(String scope, Path projectDir) {
        return USER.equals(scope)
            ? userSkillsRoot
            : projectDir.toAbsolutePath().normalize().resolve(".claude").resolve("skills");
    }

    /**
     * A linked skill directory moves as a link to the same place; the link is
     * rewritten absolute, since a relative target would point elsewhere from its
     * new parent.
     */
    private static void moveDirectory(Path source, Path destination) throws IOException {
        Files.createDirectories(destination.getParent());
        if (Files.isSymbolicLink(source)) {
            Path linked = source.getParent().resolve(Files.readSymbolicLink(source)).normalize();
            Files.createSymbolicLink(destination, linked);
            Files.delete(source);
            return;
        }
        try {
            Files.move(source, destination);
        } catch (DirectoryNotEmptyException _) {
            // A rename cannot cross file stores; copy first so nothing is lost if
            // the delete is interrupted.
            FileUtils.copyDirectory(source, destination);
            FileUtils.deleteRecursively(source);
        }
    }

    private static String fileName(Path path) {
        Path name = path.getFileName();
        return name == null ? "" : name.toString();
    }

    // ---- MCP servers ----------------------------------------------------

    static List<String> mcpTargets(McpServerScope scope) {
        if (!isWritable(scope)) return List.of();
        List<String> targets = new ArrayList<>();
        for (McpServerScope candidate : List.of(McpServerScope.USER, McpServerScope.PROJECT, McpServerScope.LOCAL)) {
            if (candidate != scope && isWritable(candidate)) targets.add(wire(candidate));
        }
        return targets;
    }

    Plan planMcpServer(String serverName, McpServerScope from, String target, Path projectDir) {
        McpServerScope to = parseMcpScope(target);
        if (!isWritable(from)) {
            throw new IllegalArgumentException("MCP server '" + serverName + "' comes from "
                + from.label().toLowerCase(Locale.ROOT) + " and cannot be moved");
        }
        if (!isWritable(to)) {
            throw new IllegalArgumentException("Scope " + target + " is not an enabled setting source");
        }
        if (from == to) {
            throw new IllegalArgumentException("MCP server '" + serverName + "' is already in " + target + " scope");
        }
        Path sourcePath = pathFor(from, projectDir);
        Path targetPath = pathFor(to, projectDir);
        String projectKey = McpConfigLoader.projectConfigKey(projectDir);
        List<FileChange> changes = sourcePath.equals(targetPath)
            ? List.of(new FileChange(sourcePath.toString(), "relocate",
                entry(from, projectKey, serverName) + " → " + entry(to, projectKey, serverName)))
            : List.of(new FileChange(sourcePath.toString(), "remove", entry(from, projectKey, serverName)),
                new FileChange(targetPath.toString(), "add", entry(to, projectKey, serverName)));
        List<String> notes = new ArrayList<>();
        if (from == McpServerScope.USER) notes.add("other_projects_lose");
        if (to == McpServerScope.USER) notes.add("all_projects_gain");
        if (to == McpServerScope.PROJECT) notes.add("shared_with_collaborators");
        if (from == McpServerScope.PROJECT) notes.add("collaborators_lose");
        return new Plan(wire(from), wire(to), changes, notes,
            () -> McpConfigWriter.moveServer(from, to, projectDir, serverName));
    }

    private Path pathFor(McpServerScope scope, Path projectDir) {
        return scope == McpServerScope.PROJECT ? projectDir.resolve(".mcp.json") : globalConfig;
    }

    private static String entry(McpServerScope scope, String projectKey, String serverName) {
        return scope == McpServerScope.LOCAL
            ? "projects[\"" + projectKey + "\"].mcpServers." + serverName
            : "mcpServers." + serverName;
    }

    private static boolean isWritable(McpServerScope scope) {
        return (scope == McpServerScope.USER || scope == McpServerScope.PROJECT || scope == McpServerScope.LOCAL)
            && McpConfigLoader.isFileScopeEnabled(scope);
    }

    private static McpServerScope parseMcpScope(String target) {
        return switch (target == null ? "" : target) {
            case USER -> McpServerScope.USER;
            case PROJECT -> McpServerScope.PROJECT;
            case LOCAL -> McpServerScope.LOCAL;
            default -> throw new IllegalArgumentException(
                "An MCP server can move to user, project or local scope, not '" + target + "'");
        };
    }

    private static String wire(McpServerScope scope) {
        return scope.name().toLowerCase(Locale.ROOT);
    }
}
