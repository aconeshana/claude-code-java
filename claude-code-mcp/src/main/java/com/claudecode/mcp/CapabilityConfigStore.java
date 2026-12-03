package com.claudecode.mcp;

import com.claudecode.core.annotation.Explanation;
import com.claudecode.core.config.ClaudePaths;
import com.claudecode.core.engine.SessionCapabilityFilter;
import com.claudecode.core.io.FileUtils;
import com.claudecode.core.serialization.JsonUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.Objects;
import java.util.Set;
import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Project-scoped persistent baseline store for progressive capability switches in
 * {@code ~/.claude.json} ({@code projects[<canonicalGitRoot>]}).
 *
 * <p>Reuses {@code disabledMcpServers} — the field {@code /mcp disable} writes for
 * every server scope — alongside {@code disabledMcpTools} and {@code disabledTools},
 * so every newly opened session inherits the user's saved switches. Skills are not
 * kept here: Claude Code persists them as {@code skillOverrides} in settings, and
 * the {@code disabledSkills} field this store once wrote is only read back so it can
 * be migrated there and removed.
 */
@Explanation("Extends ~/.claude.json project config with disablement sets for built-in and individual MCP tools, which Claude Code has no switch for")
public final class CapabilityConfigStore {

    private static final Logger LOG = LoggerFactory.getLogger(CapabilityConfigStore.class);

    public static final String FIELD_DISABLED_MCP_SERVERS = "disabledMcpServers";
    public static final String FIELD_DISABLED_MCP_TOOLS = "disabledMcpTools";
    /** Superseded by {@code skillOverrides}; read only to migrate it away. */
    public static final String FIELD_LEGACY_DISABLED_SKILLS = "disabledSkills";
    public static final String FIELD_DISABLED_TOOLS = "disabledTools";

    private CapabilityConfigStore() {}

    public record ProjectDefaults(
            Set<String> disabledTools,
            Set<String> disabledMcpServers,
            Set<String> disabledMcpTools,
            Set<String> userDisabledMcpServers,
            Set<String> disabledMcpjsonServers,
            Set<String> enabledMcpjsonServers,
            Boolean enableAllProjectMcpServers) {

        public ProjectDefaults(
                Set<String> disabledTools,
                Set<String> disabledMcpServers,
                Set<String> disabledMcpTools) {
            this(disabledTools, disabledMcpServers, disabledMcpTools, Set.of(), Set.of(), Set.of(), null);
        }

        public ProjectDefaults(
                Set<String> disabledTools,
                Set<String> disabledMcpServers,
                Set<String> disabledMcpTools,
                Set<String> userDisabledMcpServers) {
            this(disabledTools, disabledMcpServers, disabledMcpTools, userDisabledMcpServers,
                Set.of(), Set.of(), null);
        }

        public ProjectDefaults {
            disabledTools = disabledTools == null ? Set.of() : Set.copyOf(disabledTools);
            disabledMcpServers = disabledMcpServers == null ? Set.of() : Set.copyOf(disabledMcpServers);
            disabledMcpTools = disabledMcpTools == null ? Set.of() : Set.copyOf(disabledMcpTools);
            userDisabledMcpServers = userDisabledMcpServers == null ? Set.of() : Set.copyOf(userDisabledMcpServers);
            disabledMcpjsonServers = disabledMcpjsonServers == null ? Set.of() : Set.copyOf(disabledMcpjsonServers);
            enabledMcpjsonServers = enabledMcpjsonServers == null ? Set.of() : Set.copyOf(enabledMcpjsonServers);
        }

        public static ProjectDefaults empty() {
            return new ProjectDefaults(Set.of(), Set.of(), Set.of(), Set.of(), Set.of(), Set.of(), null);
        }

        /**
         * Resolves whether {@code serverName} is disabled by saved defaults for its winning scope.
         * Project/local definitions take precedence over user-level disablement, while user-scoped
         * servers honor the global top-level {@code disabledMcpServers} set (plus any legacy
         * project-level entry). Project-scoped servers from {@code .mcp.json} also honor
         * {@code disabledMcpjsonServers}, {@code enabledMcpjsonServers}, and
         * {@code enableAllProjectMcpServers} from project/local settings.
         */
        public boolean isMcpServerDisabled(String serverName, McpServerScope scope) {
            if (StringUtils.isBlank(serverName)) return false;
            if (scope == McpServerScope.USER) {
                return userDisabledMcpServers.contains(serverName)
                    || disabledMcpServers.contains(serverName);
            }
            if (scope == McpServerScope.PROJECT) {
                if (disabledMcpServers.contains(serverName)
                        || disabledMcpjsonServers.contains(serverName)) {
                    return true;
                }
                if (Boolean.FALSE.equals(enableAllProjectMcpServers)
                        && !enabledMcpjsonServers.contains(serverName)) {
                    return true;
                }
                return false;
            }
            return disabledMcpServers.contains(serverName);
        }
    }

    public static ProjectDefaults loadProjectDefaults(Path projectDir) {
        return loadProjectDefaults(projectDir, ClaudePaths.GLOBAL_JSON);
    }

    static ProjectDefaults loadProjectDefaults(Path projectDir, Path globalConfigPath) {
        McpConfigLoader.ProjectMcpSettings projectMcpSettings =
            McpConfigLoader.loadProjectMcpSettings(projectDir);
        Set<String> tools = Set.of();
        Set<String> projectDisabledMcp = Set.of();
        Set<String> projectDisabledMcpTools = Set.of();
        Set<String> userDisabledMcp = Set.of();
        if (globalConfigPath != null && Files.isRegularFile(globalConfigPath)) {
            try {
                JsonNode root = JsonUtils.readJson(globalConfigPath);
                if (root != null && root.isObject()) {
                    userDisabledMcp = readStringSet(root.get(FIELD_DISABLED_MCP_SERVERS));
                    if (projectDir != null) {
                        String key = McpConfigLoader.projectConfigKey(projectDir);
                        JsonNode project = root.path("projects").path(key);
                        if (project.isObject()) {
                            Set<String> parsedTools = readStringSet(project.get(FIELD_DISABLED_TOOLS));
                            parsedTools.removeAll(SessionCapabilityFilter.KERNEL_TOOLS);
                            tools = parsedTools;
                            projectDisabledMcp = readStringSet(project.get(FIELD_DISABLED_MCP_SERVERS));
                            projectDisabledMcpTools = readStringSet(project.get(FIELD_DISABLED_MCP_TOOLS));
                        }
                    }
                }
            } catch (IOException e) {
                LOG.debug("Failed to read project capability defaults from {}: {}",
                    globalConfigPath, e.toString());
            }
        }
        return new ProjectDefaults(
            tools,
            projectDisabledMcp,
            projectDisabledMcpTools,
            userDisabledMcp,
            projectMcpSettings.disabledMcpjsonServers(),
            projectMcpSettings.enabledMcpjsonServers(),
            projectMcpSettings.enableAllProjectMcpServers());
    }

    public static boolean setToolDisabled(Path projectDir, String toolName, boolean disabled)
            throws IOException {
        return setDisabledEntry(projectDir, FIELD_DISABLED_TOOLS, toolName, disabled,
            ClaudePaths.GLOBAL_JSON);
    }

    /** Skill names still recorded under the superseded {@code disabledSkills} field. */
    public static Set<String> legacyDisabledSkills(Path projectDir) {
        return legacyDisabledSkills(projectDir, ClaudePaths.GLOBAL_JSON);
    }

    static Set<String> legacyDisabledSkills(Path projectDir, Path globalConfigPath) {
        if (projectDir == null || globalConfigPath == null || !Files.isRegularFile(globalConfigPath)) {
            return Set.of();
        }
        try {
            JsonNode root = JsonUtils.readJson(globalConfigPath);
            if (root == null || !root.isObject()) return Set.of();
            JsonNode project = root.path("projects").path(McpConfigLoader.projectConfigKey(projectDir));
            return project.isObject() && project.has(FIELD_LEGACY_DISABLED_SKILLS)
                ? Set.copyOf(readStringSet(project.get(FIELD_LEGACY_DISABLED_SKILLS)))
                : Set.of();
        } catch (IOException e) {
            LOG.debug("Failed to read legacy disabled skills from {}: {}", globalConfigPath, e.toString());
            return Set.of();
        }
    }

    /**
     * Removes the superseded {@code disabledSkills} field from the project entry,
     * returning whether it was present. Callers carry its names over first, so the
     * field is only dropped once nothing depends on it.
     */
    public static boolean clearLegacyDisabledSkills(Path projectDir) throws IOException {
        return clearLegacyDisabledSkills(projectDir, ClaudePaths.GLOBAL_JSON);
    }

    static boolean clearLegacyDisabledSkills(Path projectDir, Path globalConfigPath) throws IOException {
        if (projectDir == null || !Files.isRegularFile(globalConfigPath)) return false;
        ObjectNode root = readObject(globalConfigPath);
        JsonNode project = root.path("projects").path(McpConfigLoader.projectConfigKey(projectDir));
        if (!(project instanceof ObjectNode entry) || !entry.has(FIELD_LEGACY_DISABLED_SKILLS)) {
            return false;
        }
        entry.remove(FIELD_LEGACY_DISABLED_SKILLS);
        FileUtils.atomicReplace(globalConfigPath, temp -> JsonUtils.writeJson(temp, root, true));
        LOG.info("Removed superseded {} from {}", FIELD_LEGACY_DISABLED_SKILLS, globalConfigPath);
        return true;
    }

    public static boolean setMcpServerDisabled(Path projectDir, String serverName, boolean disabled)
            throws IOException {
        return setDisabledEntry(projectDir, FIELD_DISABLED_MCP_SERVERS, serverName, disabled,
            ClaudePaths.GLOBAL_JSON);
    }

    /**
     * Persists an MCP server enable/disable switch at the server's owning scope:
     * {@link McpServerScope#USER} writes to top-level {@code disabledMcpServers} in
     * {@code ~/.claude.json} (global across all projects) and clears any stale entry under the
     * current project; project/local scopes write to {@code projects[<projectDir>].disabledMcpServers}.
     */
    @Explanation("Persists user-scoped MCP server switches at top-level ~/.claude.json disabledMcpServers so global MCP toggles propagate across projects")
    public static boolean setMcpServerDisabled(
            Path projectDir, String serverName, McpServerScope scope, boolean disabled)
            throws IOException {
        return setMcpServerDisabled(projectDir, serverName, scope, disabled, ClaudePaths.GLOBAL_JSON);
    }

    static boolean setMcpServerDisabled(
            Path projectDir, String serverName, McpServerScope scope, boolean disabled,
            Path globalConfigPath) throws IOException {
        if (scope != McpServerScope.USER) {
            return setDisabledEntry(projectDir, FIELD_DISABLED_MCP_SERVERS, serverName, disabled,
                globalConfigPath);
        }
        if (StringUtils.isBlank(serverName)) {
            throw new IllegalArgumentException("Capability name must not be blank");
        }
        String trimmed = serverName.strip();
        ObjectNode root = Files.isRegularFile(globalConfigPath)
            ? readObject(globalConfigPath)
            : JsonUtils.getMapper().createObjectNode();

        LinkedHashSet<String> userNames = readStringSet(root.get(FIELD_DISABLED_MCP_SERVERS));
        boolean userChanged = disabled ? userNames.add(trimmed) : userNames.remove(trimmed);

        boolean clearedProject = false;
        ObjectNode projectEntry = null;
        LinkedHashSet<String> projectNames = null;
        if (projectDir != null && root.get("projects") instanceof ObjectNode projects) {
            JsonNode candidate = projects.get(McpConfigLoader.projectConfigKey(projectDir));
            if (candidate instanceof ObjectNode proj && proj.has(FIELD_DISABLED_MCP_SERVERS)) {
                projectNames = readStringSet(proj.get(FIELD_DISABLED_MCP_SERVERS));
                if (projectNames.remove(trimmed)) {
                    clearedProject = true;
                    projectEntry = proj;
                }
            }
        }
        if (!userChanged && !clearedProject) return false;

        if (userChanged) {
            ArrayNode arr = root.putArray(FIELD_DISABLED_MCP_SERVERS);
            userNames.forEach(arr::add);
        }
        if (clearedProject && projectEntry != null) {
            ArrayNode arr = projectEntry.putArray(FIELD_DISABLED_MCP_SERVERS);
            projectNames.forEach(arr::add);
        }
        FileUtils.atomicReplace(globalConfigPath, temp -> JsonUtils.writeJson(temp, root, true));
        LOG.info("Updated user-level {} '{}' disabled={} in {}",
            FIELD_DISABLED_MCP_SERVERS, trimmed, disabled, globalConfigPath);
        return true;
    }

    public static boolean setMcpToolDisabled(Path projectDir, String fullToolName, boolean disabled)
            throws IOException {
        return setDisabledEntry(projectDir, FIELD_DISABLED_MCP_TOOLS, fullToolName, disabled,
            ClaudePaths.GLOBAL_JSON);
    }

    static boolean setDisabledEntry(
            Path projectDir, String fieldName, String entryName, boolean disabled,
            Path globalConfigPath) throws IOException {
        Objects.requireNonNull(projectDir, "projectDir is required");
        if (StringUtils.isBlank(entryName)) {
            throw new IllegalArgumentException("Capability name must not be blank");
        }
        String trimmed = entryName.strip();
        if (FIELD_DISABLED_TOOLS.equals(fieldName)
                && SessionCapabilityFilter.KERNEL_TOOLS.contains(trimmed)) {
            throw new IllegalArgumentException(
                "Kernel capability '" + trimmed + "' cannot be disabled");
        }

        ObjectNode root = Files.isRegularFile(globalConfigPath)
            ? readObject(globalConfigPath)
            : JsonUtils.getMapper().createObjectNode();
        ObjectNode projects = ensureObject(root, "projects");
        ObjectNode project = ensureObject(projects, McpConfigLoader.projectConfigKey(projectDir));

        LinkedHashSet<String> names = readStringSet(project.get(fieldName));
        boolean changed = disabled ? names.add(trimmed) : names.remove(trimmed);
        if (!changed) return false;

        ArrayNode arr = project.putArray(fieldName);
        names.forEach(arr::add);
        FileUtils.atomicReplace(globalConfigPath, temp -> JsonUtils.writeJson(temp, root, true));
        LOG.info("Updated {} '{}' disabled={} in {}", fieldName, trimmed, disabled, globalConfigPath);
        return true;
    }

    private static LinkedHashSet<String> readStringSet(JsonNode node) {
        LinkedHashSet<String> set = new LinkedHashSet<>();
        if (node != null && node.isArray()) {
            for (JsonNode item : node) {
                if (item.isTextual() && StringUtils.isNotBlank(item.asText())) {
                    set.add(item.asText().strip());
                }
            }
        }
        return set;
    }

    private static ObjectNode readObject(Path path) throws IOException {
        JsonNode node = JsonUtils.readJson(path);
        if (node == null || !node.isObject()) {
            throw new IOException("Expected JSON object at " + path);
        }
        return (ObjectNode) node;
    }

    private static ObjectNode ensureObject(ObjectNode parent, String key) {
        JsonNode existing = parent.get(key);
        if (existing != null && existing.isObject()) {
            return (ObjectNode) existing;
        }
        return parent.putObject(key);
    }
}
