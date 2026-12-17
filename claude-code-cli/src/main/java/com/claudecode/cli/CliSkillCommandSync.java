package com.claudecode.cli;

import com.claudecode.commands.Command;
import com.claudecode.commands.CommandRegistry;
import com.claudecode.core.config.ClaudeConfigDirectories;
import com.claudecode.tools.skills.Skill;
import com.claudecode.tools.skills.SkillLoader;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Projects user-invocable skills into the slash/headless command registry. */
final class CliSkillCommandSync {

    private static final Logger LOG = LoggerFactory.getLogger(CliSkillCommandSync.class);

    static int sync(CommandRegistry registry, SkillLoader loader, Path cwd) {
        return new CliSkillCommandSync().sync(registry, loader.loadAll(), cwd);
    }

    /**
     * Syncs skills for a single headless/WebUI session directory, isolating {@code PROJECT} skills
     * so entries loaded for another workspace into a shared {@link SkillLoader} never leak or
     * shadow this workspace's own skills.
     */
    static int syncForProject(CommandRegistry registry, SkillLoader loader, Path projectDir) {
        return new CliSkillCommandSync().syncScopedForProject(registry, loader, projectDir);
    }

    int syncScopedForProject(CommandRegistry registry, SkillLoader loader, Path projectDir) {
        return sync(registry, scopeSkillsToProject(loader, projectDir), projectDir);
    }

    synchronized int sync(CommandRegistry registry, List<Skill> skills, Path cwd) {
        Set<String> seenNames = new HashSet<>();
        List<Candidate> candidates = new ArrayList<>();
        // Pass 1: record every projected/shadowing primary name before validating aliases so
        // an earlier skill's alias never shadows or creates a ghost match for a later primary.
        for (Skill skill : skills == null ? List.<Skill>of() : skills) {
            if (!shouldProject(skill)) continue;
            String trimmedName = skill.name().trim();
            if (Strings.CS.startsWith(trimmedName, "/")) {
                LOG.warn("Skipping skill with leading-slash name: {}", skill.name());
                continue;
            }
            String key = trimmedName.toLowerCase(Locale.ROOT);
            if (!seenNames.add(key)) continue;
            if (!skill.userInvocable()) continue;
            if (registry.isBuiltInCommandName(key)) continue;
            Optional<Command> existing = registry.find(key);
            if (existing.isPresent() && !(existing.get() instanceof CliSkillPromptCommand)) {
                continue;
            }
            candidates.add(new Candidate(skill, key));
        }

        Set<String> seenAliases = new HashSet<>();
        List<CliSkillPromptCommand> commands = new ArrayList<>(candidates.size());
        for (Candidate candidate : candidates) {
            Skill skill = candidate.skill();
            List<String> safeAliases = sanitizeAliases(
                skill, candidate.key(), registry, seenNames, seenAliases);
            try {
                commands.add(new CliSkillPromptCommand(skill, cwd, safeAliases));
                safeAliases.forEach(a -> seenAliases.add(a.toLowerCase(Locale.ROOT)));
            } catch (RuntimeException failure) {
                LOG.warn("Skipping malformed skill '{}': {}", skill.name(), failure.getMessage());
            }
        }
        return registry.replaceMatchingIfUnowned(
            (_, existing) -> existing instanceof CliSkillPromptCommand, commands);
    }

    private static List<String> sanitizeAliases(
            Skill skill, String primaryKey, CommandRegistry registry,
            Set<String> seenNames, Set<String> seenAliases) {
        List<String> raw = skill.aliases();
        if (raw.isEmpty()) return List.of();
        List<String> accepted = new ArrayList<>();
        Set<String> local = new HashSet<>();
        for (String candidate : raw) {
            String cleaned = candidate == null ? "" : candidate.trim();
            while (Strings.CS.startsWith(cleaned, "/")) {
                cleaned = cleaned.substring(1).trim();
            }
            if (StringUtils.isBlank(cleaned)) continue;
            String aliasKey = cleaned.toLowerCase(Locale.ROOT);
            if (Strings.CS.equals(aliasKey, primaryKey) || !local.add(aliasKey)) continue;
            if (seenNames.contains(aliasKey) || seenAliases.contains(aliasKey)) continue;
            if (registry.isBuiltInCommandName(aliasKey)) continue;
            Optional<Command> existing = registry.find(aliasKey);
            if (existing.isPresent() && !(existing.get() instanceof CliSkillPromptCommand)) {
                continue;
            }
            accepted.add(cleaned);
        }
        return List.copyOf(accepted);
    }

    private static List<Skill> scopeSkillsToProject(SkillLoader loader, Path projectDir) {
        if (projectDir == null) return loader.loadAll();
        if (!loader.isEnabled()) return List.of();
        boolean includeProject = loader.isProjectSourcesEnabled();
        List<Skill> all = loader.loadAll();
        Path realProjectDir = canonical(projectDir);
        boolean hasBeforeDynamic = all.stream().anyMatch(skill -> skill != null
            && (skill.source() == Skill.SkillSource.PLUGIN
                || skill.source() == Skill.SkillSource.BUNDLED));

        List<Skill> prefix = new ArrayList<>();
        List<Skill> pluginAndBundled = new ArrayList<>();
        List<Skill> dynamicProject = new ArrayList<>();
        List<Skill> tail = new ArrayList<>();
        boolean pastProjectSlot = false;
        for (Skill skill : all) {
            if (skill == null) continue;
            if (skill.source() == Skill.SkillSource.PROJECT) {
                if (includeProject
                        && (!hasBeforeDynamic || pastProjectSlot)
                        && isDynamicProjectSkillFor(skill, realProjectDir)) {
                    dynamicProject.add(skill);
                }
                continue;
            }
            if (!pastProjectSlot
                    && (skill.source() == Skill.SkillSource.MANAGED
                        || skill.source() == Skill.SkillSource.USER)) {
                prefix.add(skill);
            } else if (skill.source() == Skill.SkillSource.BUILTIN
                    || skill.source() == Skill.SkillSource.MCP) {
                pastProjectSlot = true;
                tail.add(skill);
            } else {
                pastProjectSlot = true;
                pluginAndBundled.add(skill);
            }
        }

        // Load this session's own project roots directly in canonical nearest-first
        // skills-then-commands order so sibling/child workspaces never leak or shadow it,
        // and place them right after MANAGED/USER (ahead of PLUGIN/BUNDLED/dynamic/MCP).
        List<Skill> scoped = new ArrayList<>(all.size() + 8);
        scoped.addAll(prefix);
        if (includeProject) {
            Set<String> seenFiles = new HashSet<>();
            for (Path dir : ClaudeConfigDirectories.projectDirs(projectDir, "skills")) {
                for (Skill skill : loader.loadFromDirectory(dir, Skill.SkillSource.PROJECT)) {
                    Path file = skill.sourceFile();
                    if (file == null || seenFiles.add(canonical(file).toString())) {
                        scoped.add(skill);
                    }
                }
            }
            for (Path dir : ClaudeConfigDirectories.projectDirs(projectDir, "commands")) {
                for (Skill skill : loader.loadLegacyCommandsFromDirectory(
                        dir, Skill.SkillSource.PROJECT)) {
                    Path file = skill.sourceFile();
                    if (file == null || seenFiles.add(canonical(file).toString())) {
                        scoped.add(skill);
                    }
                }
            }
        }
        scoped.addAll(pluginAndBundled);
        scoped.addAll(dynamicProject);
        scoped.addAll(tail);
        return List.copyOf(scoped);
    }

    private static boolean isDynamicProjectSkillFor(Skill skill, Path realProjectDir) {
        if (skill.frontmatter() == null || skill.sourceFile() == null) return false;
        Object rawScope = skill.frontmatter().get("dynamicScope");
        if (!(rawScope instanceof String scope) || StringUtils.isBlank(scope)) return false;
        try {
            if (Strings.CS.startsWith(scope, "~")) return false;
            Path scopePath = Path.of(scope);
            if (scopePath.isAbsolute()) return false;
            Path normalizedScope = scopePath.normalize();
            String normalizedText = normalizedScope.toString();
            if (normalizedText.isEmpty()
                    || Strings.CS.equals(".", normalizedText)
                    || normalizedScope.startsWith("..")) {
                return false;
            }
            Path expectedSkillsDir = canonical(
                realProjectDir.resolve(normalizedScope).resolve(".claude").resolve("skills"));
            return expectedSkillsDir.startsWith(realProjectDir)
                && canonical(skill.sourceFile()).startsWith(expectedSkillsDir);
        } catch (RuntimeException _) {
            return false;
        }
    }

    private static Path canonical(Path path) {
        try {
            return path.toRealPath();
        } catch (IOException | SecurityException _) {
            return path.toAbsolutePath().normalize();
        }
    }

    private static boolean shouldProject(Skill skill) {
        if (skill == null || skill.source() == null || StringUtils.isBlank(skill.name())) {
            return false;
        }
        if (skill.commandProjection()) return true;
        if (skill.source() == Skill.SkillSource.PLUGIN && skill.isPluginCommand()) return false;
        return switch (skill.source()) {
            case USER, PROJECT, MANAGED, PLUGIN -> true;
            case BUILTIN, BUNDLED, MCP -> false;
        };
    }

    private record Candidate(Skill skill, String key) {}
}
