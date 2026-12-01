package com.claudecode.services.config;

import com.claudecode.permissions.RuleSource;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Reads and edits the {@code skillOverrides} setting, the per-skill state
 * Claude Code persists when a skill is switched in {@code /skills}.
 *
 * <ul>
 *   <li>2.1.311 bundle {@code IHt} / {@code DCe} — a skill's effective state
 *       resolves through the merged settings, later sources winning
 *       (user &lt; project &lt; local &lt; flag &lt; policy), and is {@code on}
 *       when no source names it.</li>
 *   <li>2.1.311 bundle {@code IJt} / {@code runSkillOverrideEdit} — an edit is
 *       written to local settings only, as a diff against the tiers below
 *       local: a target equal to the lower-tier state removes the local key, so
 *       switching a skill back leaves no residue; a skill named by flag or
 *       policy settings is locked ("A higher-priority configuration sets this
 *       skill's state; it cannot be changed here.").</li>
 * </ul>
 */
public final class SkillOverrideSettings {

    private static final Logger LOG = LoggerFactory.getLogger(SkillOverrideSettings.class);

    public static final String KEY = "skillOverrides";
    public static final String ON = "on";
    public static final String OFF = "off";

    /** The states the setting accepts; anything else in a file is ignored. */
    private static final Set<String> STATES = Set.of(ON, "name-only", "user-invocable-only", OFF);

    private SkillOverrideSettings() {}

    /** Effective state per named skill, merged across every enabled source. */
    public static Map<String, String> effective(Path projectDir) {
        Map<String, String> merged = new LinkedHashMap<>();
        for (RuleSource source : List.of(RuleSource.USER_SETTINGS, RuleSource.PROJECT_SETTINGS,
                RuleSource.LOCAL_SETTINGS, RuleSource.FLAG_SETTINGS, RuleSource.POLICY_SETTINGS)) {
            merged.putAll(overridesOf(source, projectDir));
        }
        return merged;
    }

    /** Skills whose effective state is {@code off}. */
    public static Set<String> disabled(Path projectDir) {
        Set<String> names = new LinkedHashSet<>();
        effective(projectDir).forEach((name, state) -> {
            if (Strings.CS.equals(OFF, state)) names.add(name);
        });
        return names;
    }

    /** Whether flag or policy settings fix this skill's state. */
    public static boolean isLocked(Path projectDir, String skillName) {
        return overridesOf(RuleSource.FLAG_SETTINGS, projectDir).containsKey(skillName)
            || overridesOf(RuleSource.POLICY_SETTINGS, projectDir).containsKey(skillName);
    }

    /**
     * Sets one skill's state, returning whether local settings changed.
     *
     * @throws IllegalStateException when flag or policy settings lock the skill
     */
    public static boolean setState(Path projectDir, String skillName, String state) throws IOException {
        Objects.requireNonNull(projectDir, "projectDir is required");
        if (StringUtils.isBlank(skillName)) {
            throw new IllegalArgumentException("Skill name must not be blank");
        }
        if (!STATES.contains(state)) {
            throw new IllegalArgumentException("Unknown skill state: " + state);
        }
        String name = skillName.strip();
        if (isLocked(projectDir, name)) {
            throw new IllegalStateException(
                "A higher-priority configuration sets this skill's state; it cannot be changed here.");
        }
        Map<String, String> lowerTier = new LinkedHashMap<>(
            overridesOf(RuleSource.USER_SETTINGS, projectDir));
        lowerTier.putAll(overridesOf(RuleSource.PROJECT_SETTINGS, projectDir));
        // Writing the lower tier's own value would only pin it here, so it is
        // removed instead — that is what lets a later user/project change reach
        // this project again.
        String written = Strings.CS.equals(state, lowerTier.getOrDefault(name, ON)) ? null : state;
        String current = overridesOf(RuleSource.LOCAL_SETTINGS, projectDir).get(name);
        if (Objects.equals(written, current)) return false;

        String dir = projectDir.toString();
        SettingsFileStore.mutate(SettingsPaths.localSettingsPath(dir), root -> {
            JsonNode existing = root.get(KEY);
            ObjectNode overrides = existing != null && existing.isObject()
                ? (ObjectNode) existing : root.putObject(KEY);
            if (written == null) overrides.remove(name);
            else overrides.put(name, written);
            if (overrides.isEmpty()) root.remove(KEY);
        });
        GitSettings.ensureLocalSettingsIgnored(dir, RuleSource.LOCAL_SETTINGS);
        LOG.info("Set skill '{}' override to {} in local settings of {}", name,
            written == null ? "(lower tier)" : written, dir);
        return true;
    }

    private static Map<String, String> overridesOf(RuleSource source, Path projectDir) {
        if (!SettingsSources.isEnabled(source)) return Map.of();
        ObjectNode settings = switch (source) {
            case USER_SETTINGS -> SettingsTreeReader.readAccepted(SettingsPaths.userSettingsPath(), false);
            case PROJECT_SETTINGS -> projectDir == null ? null : SettingsTreeReader.readAccepted(
                SettingsPaths.projectSettingsPath(projectDir.toString()), false);
            case LOCAL_SETTINGS -> projectDir == null ? null : SettingsTreeReader.readAccepted(
                SettingsPaths.localSettingsPath(projectDir.toString()), false);
            case FLAG_SETTINGS -> SettingsSources.flagSettingsSnapshot();
            case POLICY_SETTINGS -> SettingsSnapshots.policySnapshot();
            default -> null;
        };
        JsonNode node = settings == null ? null : settings.get(KEY);
        if (node == null || !node.isObject()) return Map.of();
        Map<String, String> out = new LinkedHashMap<>();
        node.properties().forEach(entry -> {
            JsonNode value = entry.getValue();
            if (value.isTextual() && STATES.contains(value.asText())) {
                out.put(entry.getKey(), value.asText());
            }
        });
        return out;
    }
}
