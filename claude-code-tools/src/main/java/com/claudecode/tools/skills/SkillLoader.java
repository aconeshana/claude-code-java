package com.claudecode.tools.skills;

import com.claudecode.core.util.FrontmatterParser;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.Collator;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.BiPredicate;
import java.util.stream.Stream;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Loads skills from multiple sources: managed, user, project, bundled, and MCP paths. */
public class SkillLoader {

    private static final Logger LOG = LoggerFactory.getLogger(SkillLoader.class);
    private static final String SKILL_EXTENSION = ".md";
    private static final String SKILL_FILE = "SKILL.md";
    private static final long MAX_SKILL_FILE_BYTES = 1_000_000L;
    private static final Set<String> INTERNAL_FRONTMATTER_KEYS =
        Set.of("dynamicScope", "unqualifiedName", "pluginCommand", "commandProjection");

    private final FrontmatterParser frontmatterParser;
    private final List<SourcePath> sourcePaths;
    private final Object cacheLock = new Object();
    private volatile List<Skill> cachedSkills;
    private volatile boolean enabled = true;
    private volatile boolean projectSourcesEnabled = true;
    private volatile BiPredicate<String, String> sessionSkillFilter;
    private enum SourceLayout { SKILLS, LEGACY_COMMANDS }
    private record SourcePath(Skill.SkillSource source, Path directory, SourceLayout layout) {}

    private volatile List<PluginSkillRoot> pluginSkillRoots = List.of();

    private volatile List<Skill> pluginCommandSkills = List.of();

    private volatile List<Skill> bundledSkillsBeforePlugins = List.of();

    private volatile List<Skill> bundledSkills = List.of();

    private volatile List<Skill> mcpSkills = List.of();

    private final Map<String, Skill> dynamicProjectSkills = new LinkedHashMap<>();

    /** One plugin's skill root. */
    public record PluginSkillRoot(
            String pluginName, Path directory, String directSkillName) {
        public PluginSkillRoot(String pluginName, Path directory) {
            this(pluginName, directory, null);
        }
    }

    public SkillLoader() {
        this(FrontmatterParser.shared(), new LinkedHashMap<>());
    }

    public SkillLoader(FrontmatterParser frontmatterParser, Map<Skill.SkillSource, Path> sourcePaths) {
        this.frontmatterParser = frontmatterParser;
        this.sourcePaths = new ArrayList<>();
        sourcePaths.forEach((source, directory) ->
            this.sourcePaths.add(new SourcePath(source, directory, SourceLayout.SKILLS)));
    }

    /** Configure a source path for skill loading. */
    public void addSource(Skill.SkillSource source, Path directory) {
        SourcePath candidate = new SourcePath(source, directory, SourceLayout.SKILLS);
        synchronized (cacheLock) {
            if (!sourcePaths.contains(candidate)) {
                sourcePaths.add(candidate);
                cachedSkills = null;
            }
        }
    }

    /** Adds one legacy {@code .claude/commands} root as model-invocable skills. */
    public void addLegacyCommandsSource(Skill.SkillSource source, Path directory) {
        SourcePath candidate = new SourcePath(source, directory, SourceLayout.LEGACY_COMMANDS);
        synchronized (cacheLock) {
            if (!sourcePaths.contains(candidate)) {
                sourcePaths.add(candidate);
                cachedSkills = null;
            }
        }
    }

    /**
     * Enables or disables every model-invocable skill source atomically.
     * Plugin refreshes may continue replacing their source lists while the
     * loader is disabled; {@link #loadAll} remains empty until re-enabled.
     */
    public void setEnabled(boolean enabled) {
        synchronized (cacheLock) {
            if (this.enabled != enabled) {
                this.enabled = enabled;
                cachedSkills = null;
            }
        }
    }

    public boolean isEnabled() {
        return enabled;
    }

    /** Records whether {@code PROJECT} skill sources are permitted by {@code --setting-sources}. */
    public void setProjectSourcesEnabled(boolean projectSourcesEnabled) {
        synchronized (cacheLock) {
            if (this.projectSourcesEnabled != projectSourcesEnabled) {
                this.projectSourcesEnabled = projectSourcesEnabled;
                cachedSkills = null;
            }
        }
    }

    public boolean isProjectSourcesEnabled() {
        return projectSourcesEnabled;
    }

    /**
     * Installs an optional per-session skill enablement filter {@code (sessionId, skillName) -> enabled}.
     * {@link #loadAll()} continues returning all discovered skills for UI catalogs, while
     * {@link #loadEnabled(String)} filters by the active session state.
     */
    public void setSessionSkillFilter(BiPredicate<String, String> filter) {
        this.sessionSkillFilter = filter;
    }

    public boolean isSkillEnabled(String sessionId, String skillName) {
        BiPredicate<String, String> filter = this.sessionSkillFilter;
        if (filter == null || skillName == null) return true;
        return filter.test(sessionId != null ? sessionId : "", skillName);
    }

    /** Loads all skills currently enabled for {@code sessionId}. */
    public List<Skill> loadEnabled(String sessionId) {
        List<Skill> all = loadAll();
        BiPredicate<String, String> filter = this.sessionSkillFilter;
        if (filter == null || all.isEmpty()) return all;
        String sid = sessionId != null ? sessionId : "";
        return all.stream()
            .filter(skill -> filter.test(sid, skill.name()))
            .toList();
    }

    /** Replaces the plugin skill roots in one atomic swap ({@code null} clears). */
    public void setPluginSkillRoots(List<PluginSkillRoot> roots) {
        synchronized (cacheLock) {
            this.pluginSkillRoots = roots == null ? List.of() : List.copyOf(roots);
            cachedSkills = null;
        }
    }

    /**
     * Replaces parsed plugin {@code commands/} in one atomic swap. The plugin
     * runtime owns parsing because command frontmatter has plugin-specific
     * variables and metadata; this loader owns their model-facing inventory.
     */
    public void setPluginCommandSkills(List<Skill> commands) {
        synchronized (cacheLock) {
            this.pluginCommandSkills = commands == null ? List.of() : List.copyOf(commands);
            cachedSkills = null;
        }
    }

    /** Replaces the built-in skill registry in one atomic swap. */
    public void setBundledSkills(List<Skill> skills) {
        synchronized (cacheLock) {
            this.bundledSkills = skills == null ? List.of() : List.copyOf(skills);
            cachedSkills = null;
        }
    }

    /** Replaces the built-in registry segment loaded before plugin skills. */
    public void setBundledSkillsBeforePlugins(List<Skill> skills) {
        synchronized (cacheLock) {
            this.bundledSkillsBeforePlugins = skills == null ? List.of() : List.copyOf(skills);
            cachedSkills = null;
        }
    }

    /** Replaces the connected MCP skill snapshot atomically. */
    public void setMcpSkills(List<Skill> skills) {
        synchronized (cacheLock) {
            this.mcpSkills = skills == null ? List.of() : List.copyOf(skills);
            cachedSkills = null;
        }
    }

    void mergeDynamicProjectSkills(List<Skill> skills, Path workingDirectory) {
        if (!projectSourcesEnabled || skills == null || skills.isEmpty()) return;
        synchronized (dynamicProjectSkills) {
            for (Skill skill : skills) {
                dynamicProjectSkills.put(skill.name(), withDynamicScope(skill, workingDirectory));
            }
        }
        invalidateCache();
    }

    /**
     * Invalidates the parsed inventory after an explicit filesystem refresh.
     * Runtime source replacements call this automatically; callers only need
     * it when files below an unchanged source root may have changed.
     */
    public void invalidateCache() {
        synchronized (cacheLock) {
            cachedSkills = null;
        }
    }

    /** Load all skills from all configured sources. */
    public List<Skill> loadAll() {
        if (!enabled) return List.of();
        List<Skill> snapshot = cachedSkills;
        if (snapshot != null) return snapshot;
        synchronized (cacheLock) {
            if (!enabled) return List.of();
            snapshot = cachedSkills;
            if (snapshot == null) {
                snapshot = loadAllUncached();
                cachedSkills = snapshot;
            }
            return snapshot;
        }
    }

    private List<Skill> loadAllUncached() {
        List<Skill> skills = new ArrayList<>();
        Set<String> seenFileIds = new HashSet<>();
        boolean includeProject = projectSourcesEnabled;

        for (SourcePath entry : sourcePaths) {
            if (!includeProject && entry.source() == Skill.SkillSource.PROJECT) continue;
            List<Skill> loaded = entry.layout() == SourceLayout.LEGACY_COMMANDS
                ? loadLegacyCommandsFromDirectory(entry.directory(), entry.source())
                : loadFromDirectory(entry.directory(), entry.source());
            for (Skill skill : loaded) {
                addIfNewPhysicalFile(skills, seenFileIds, skill);
            }
        }
        skills.addAll(bundledSkillsBeforePlugins);
        skills.addAll(pluginCommandSkills);
        for (PluginSkillRoot root : pluginSkillRoots) {
            for (Skill skill : loadPluginSkills(root)) {
                addIfNewPhysicalFile(skills, seenFileIds, skill);
            }
        }
        int firstBuiltin = bundledSkills.size();
        for (int i = 0; i < bundledSkills.size(); i++) {
            if (bundledSkills.get(i).source() == Skill.SkillSource.BUILTIN) {
                firstBuiltin = i;
                break;
            }
            skills.add(bundledSkills.get(i));
        }

        // Dynamic skills sit immediately before compiled builtin commands.

        // its description with the path scope. A base-name collision preserves
        // both commands by qualifying the nested one as <scope>:<name>.
        if (includeProject) {
            Set<String> baseNames = new HashSet<>();
            for (Skill skill : skills) baseNames.add(skill.name());
            List<Skill> dynamicSnapshot;
            synchronized (dynamicProjectSkills) {
                dynamicSnapshot = List.copyOf(dynamicProjectSkills.values());
            }
            for (Skill skill : dynamicSnapshot) {
                String scope = dynamicScope(skill);
                if (scope == null) {
                    if (baseNames.add(skill.name())) skills.add(skill);
                    continue;
                }
                if (baseNames.contains(skill.name())) {
                    String scopedName = scope + ":" + skill.name();
                    if (!baseNames.add(scopedName)) continue;
                    skills.add(withDynamicIdentity(
                        skill,
                        scopedName,
                        skill.description() + " (scoped to " + scope
                            + "/ — use this instead of the unscoped \"" + skill.name()
                            + "\" skill when the files being changed are under " + scope + "/)",
                        skill.name()));
                } else {
                    baseNames.add(skill.name());
                    skills.add(withDynamicIdentity(
                        skill,
                        skill.name(),
                        skill.description() + " (from " + scope
                            + "/.claude/skills — applies when working on files under "
                            + scope + "/)",
                        null));
                }
            }
        }
        for (int i = firstBuiltin; i < bundledSkills.size(); i++) {
            skills.add(bundledSkills.get(i));
        }
        skills.addAll(mcpSkills);

        return List.copyOf(skills);
    }

    private static Skill withDynamicScope(Skill skill, Path workingDirectory) {
        String scope = nestedScope(skill, workingDirectory);
        if (scope == null) return skill;
        Map<String, Object> metadata = new LinkedHashMap<>();
        if (skill.frontmatter() != null) metadata.putAll(skill.frontmatter());
        metadata.put("dynamicScope", scope);
        return new Skill(
            skill.name(), skill.description(), skill.allowedTools(), skill.content(),
            skill.sourceFile(), skill.source(), skill.model(), skill.effort(),
            skill.context(), Collections.unmodifiableMap(metadata));
    }

    private static String nestedScope(Skill skill, Path workingDirectory) {
        if (skill == null || skill.sourceFile() == null || workingDirectory == null) return null;
        Path skillRoot = skill.sourceFile().toAbsolutePath().normalize().getParent();
        if (skillRoot == null) return null;
        Path cursor = skillRoot;
        Path containingDirectory = null;
        while (cursor != null) {
            Path name = cursor.getFileName();
            if (name != null && Strings.CS.equals(".claude", name.toString())) {
                containingDirectory = cursor.getParent();
                break;
            }
            cursor = cursor.getParent();
        }
        if (containingDirectory == null) return null;
        Path cwd = workingDirectory.toAbsolutePath().normalize();
        if (!containingDirectory.startsWith(cwd)) return null;
        Path relative = cwd.relativize(containingDirectory);
        if (relative.getNameCount() == 0 || relative.toString().isEmpty()) return null;
        String scope = relative.toString().replace(File.separatorChar, '/');
        return Strings.CS.startsWith(scope, "../") || Path.of(scope).isAbsolute() ? null : scope;
    }

    private static String dynamicScope(Skill skill) {
        if (skill.frontmatter() == null) return null;
        Object value = skill.frontmatter().get("dynamicScope");
        return value instanceof String text && !StringUtils.isBlank(text) ? text : null;
    }

    private static Skill withDynamicIdentity(
            Skill skill, String name, String description, String unqualifiedName) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        if (skill.frontmatter() != null) metadata.putAll(skill.frontmatter());
        if (unqualifiedName != null) metadata.put("unqualifiedName", unqualifiedName);
        return new Skill(
            name, description, skill.allowedTools(), skill.content(), skill.sourceFile(),
            skill.source(), skill.model(), skill.effort(), skill.context(),
            Collections.unmodifiableMap(metadata));
    }

    /**
     * Loads the deprecated recursive {@code /commands/} layout. File paths are
     * converted to colon-separated command names ({@code ccpanes/workspace.md}
     * → {@code ccpanes:workspace}). A directory containing {@code SKILL.md}
     * contributes that file under the directory name and suppresses sibling
     * markdown files in the same directory.
     */
    public List<Skill> loadLegacyCommandsFromDirectory(
            Path directory, Skill.SkillSource source) {
        if (directory == null || !Files.isDirectory(directory)) {
            return List.of();
        }
        try (Stream<Path> stream = Files.walk(directory)) {
            Collator collator = Collator.getInstance(Locale.ENGLISH);
            collator.setStrength(Collator.TERTIARY);
            List<Path> markdown = stream
                .filter(Files::isRegularFile)
                .filter(path -> Strings.CI.endsWith(path.getFileName().toString(), SKILL_EXTENSION))
                .sorted((left, right) -> {
                    int compared = collator.compare(
                        directory.relativize(left).toString(),
                        directory.relativize(right).toString());
                    return compared != 0 ? compared : left.compareTo(right);
                })
                .toList();
            Set<Path> skillDirs = new HashSet<>();
            for (Path file : markdown) {
                if (SKILL_FILE.equalsIgnoreCase(file.getFileName().toString())) {
                    skillDirs.add(file.getParent());
                }
            }

            List<Skill> skills = new ArrayList<>();
            for (Path file : markdown) {
                if (skillDirs.contains(file.getParent())
                        && !SKILL_FILE.equalsIgnoreCase(file.getFileName().toString())) {
                    continue;
                }
                String name = legacyCommandName(directory, file);
                Skill skill = loadLegacyCommandFile(file, name, source);
                if (skill != null) skills.add(skill);
            }
            return skills;
        } catch (IOException e) {
            LOG.warn("Failed to list legacy commands directory: {}", directory, e);
            return List.of();
        }
    }

    private static String legacyCommandName(Path root, Path file) {
        Path relative;
        if (SKILL_FILE.equalsIgnoreCase(file.getFileName().toString())) {
            relative = root.relativize(file.getParent());
            if (relative.getNameCount() == 0 || relative.toString().isEmpty()) {
                return root.getFileName().toString();
            }
        } else {
            relative = root.relativize(file);
        }
        List<String> parts = new ArrayList<>();
        for (Path part : relative) parts.add(part.toString());
        int last = parts.size() - 1;
        if (!SKILL_FILE.equalsIgnoreCase(file.getFileName().toString())) {
            String leaf = parts.get(last);
            parts.set(last, leaf.substring(0, leaf.length() - SKILL_EXTENSION.length()));
        }
        return String.join(":", parts);
    }

    private Skill loadLegacyCommandFile(Path file, String name, Skill.SkillSource source) {
        try {
            String content = Files.readString(file);
            FrontmatterParser.ParseResult parsed = frontmatterParser.parse(content);
            Map<String, Object> metadata = parsed.metadata();
            if (FrontmatterParser.parseBooleanFrontmatter(metadata.get("disable-model-invocation"))
                    || FrontmatterParser.parseBooleanFrontmatter(
                        metadata.get("disableModelInvocation"))) {
                return null;
            }
            String description = descriptionOrFallback(parsed, "Custom command");
            return new Skill(
                name, description, parsed.allowedTools(), parsed.body(), file, source,
                parsed.model(), parsed.effort(), parsed.context(),
                sanitizeFrontmatter(parsed.metadata()));
        } catch (IOException e) {
            LOG.warn("Failed to load legacy command skill: {}", file, e);
            return null;
        }
    }

    private static void addIfNewPhysicalFile(
            List<Skill> target, Set<String> seenFileIds, Skill skill) {
        String fileId = fileIdentity(skill.sourceFile());
        if (fileId == null || seenFileIds.add(fileId)) {
            target.add(skill);
        } else {
            LOG.debug("Skipping duplicate skill file: {}", skill.sourceFile());
        }
    }

    private static String fileIdentity(Path path) {
        try {
            return path.toRealPath().toString();
        } catch (IOException | SecurityException _) {

            return null;
        }
    }

    /** Loads one plugin skill root. */
    List<Skill> loadPluginSkills(PluginSkillRoot root) {
        Path dir = root.directory();
        if (dir == null || !Files.isDirectory(dir)) {
            return List.of();
        }
        List<Skill> skills = new ArrayList<>();
        Path directSkill = dir.resolve(SKILL_FILE);
        if (Files.isRegularFile(directSkill)) {
            String directName = root.directSkillName() == null
                ? dir.getFileName().toString()
                : root.directSkillName();
            Skill skill = loadPluginSkillFile(directSkill,
                root.pluginName() + ":" + directName);
            if (skill != null) skills.add(skill);
            return skills;
        }
        try (Stream<Path> entries = Files.list(dir)) {
            entries.filter(Files::isDirectory).sorted().forEach(sub -> {
                Path skillMd = sub.resolve(SKILL_FILE);
                if (!Files.isRegularFile(skillMd)) return;
                Skill skill = loadPluginSkillFile(skillMd,
                    root.pluginName() + ":" + sub.getFileName());
                if (skill != null) skills.add(skill);
            });
        } catch (IOException e) {
            LOG.warn("Failed to list plugin skill directory: {}", dir, e);
        }
        return skills;
    }

    private Skill loadPluginSkillFile(Path file, String name) {
        try {
            String content = Files.readString(file);
            FrontmatterParser.ParseResult parsed = frontmatterParser.parse(content);
            return new Skill(
                    name,
                    descriptionOrFallback(parsed, "Plugin skill"),
                    parsed.allowedTools(),
                    parsed.body(),
                    file,
                    Skill.SkillSource.PLUGIN,
                    parsed.model(),
                    parsed.effort(),
                    parsed.context(),
                    sanitizeFrontmatter(parsed.metadata())
            );
        } catch (IOException e) {
            LOG.warn("Failed to load plugin skill: {}", file, e);
            return null;
        }
    }

    /**
     * Load skills from a single directory.
     *
     * @param directory the directory to scan
     * @param source    the source type
     * @return list of skills found
     */
    public List<Skill> loadFromDirectory(Path directory, Skill.SkillSource source) {
        if (directory == null || !Files.isDirectory(directory)) {
            return List.of();
        }

        List<Skill> skills = new ArrayList<>();
        try (Stream<Path> entries = Files.list(directory)) {
            entries.sorted().forEach(entry -> {
                try {

                    // follows symlinks, matching entry.isSymbolicLink support.
                    if (!Files.isDirectory(entry)) return;
                    Path skillMd = entry.resolve(SKILL_FILE);
                    if (!Files.isRegularFile(skillMd)) return;
                    long size = Files.size(skillMd);
                    if (size > MAX_SKILL_FILE_BYTES) {
                        LOG.warn("Skipping oversized skill file: {} ({} bytes; limit is {})",
                            skillMd, size, MAX_SKILL_FILE_BYTES);
                        return;
                    }
                    Skill skill = loadSkillFile(
                        skillMd, entry.getFileName().toString(), source);
                    if (skill != null) skills.add(skill);
                } catch (IOException e) {
                    LOG.warn("Failed to load skill entry: {}", entry, e);
                }
            });
        } catch (IOException e) {
            LOG.warn("Failed to list skill directory: {}", directory, e);
        }

        return skills;
    }

    /** Load a single skill from {@code file}. */
    Skill loadSkillFile(Path file, String skillName, Skill.SkillSource source) throws IOException {
        String content = Files.readString(file);
        FrontmatterParser.ParseResult parsed = frontmatterParser.parse(content);

        return new Skill(
                skillName,
                descriptionOrFallback(parsed, "Skill"),
                parsed.allowedTools(),
                parsed.body(),
                file,
                source,
                parsed.model(),
                parsed.effort(),
                parsed.context(),
                sanitizeFrontmatter(parsed.metadata())
        );
    }

    private static Map<String, Object> sanitizeFrontmatter(Map<String, Object> metadata) {
        if (metadata == null || metadata.isEmpty()) return Map.of();
        boolean hasInternal = false;
        for (String key : INTERNAL_FRONTMATTER_KEYS) {
            if (metadata.containsKey(key)) {
                hasInternal = true;
                break;
            }
        }
        if (!hasInternal) return metadata;
        Map<String, Object> sanitized = new LinkedHashMap<>(metadata);
        INTERNAL_FRONTMATTER_KEYS.forEach(sanitized::remove);
        return Collections.unmodifiableMap(sanitized);
    }

    private static String descriptionOrFallback(
            FrontmatterParser.ParseResult parsed, String fallback) {
        String description = parsed.description();
        if (StringUtils.isNotBlank(description)) return description;
        return parsed.body().lines()
            .map(String::trim)
            .filter(line -> !line.isEmpty())
            .map(line -> line.replaceFirst("^#+\\s*", ""))
            .findFirst()
            .orElse(fallback);
    }
}
