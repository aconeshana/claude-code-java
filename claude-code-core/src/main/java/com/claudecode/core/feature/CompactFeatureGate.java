package com.claudecode.core.feature;

import com.claudecode.core.config.CachedFeatureValues;
import com.claudecode.core.config.EnvUtils;
import com.claudecode.core.process.SubprocessEnvironment;
import java.util.Map;
import java.util.Set;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;

/**
 * 2.1.311 compaction feature gates, read from the cached GrowthBook values.
 *
 * <p>Defaults mirror the 2.1.311 bundle: flags fall back to their built-in value when the cache or
 * GrowthBook is unavailable.</p>
 */
public final class CompactFeatureGate {

    /** Query sources excluded from reactive compaction and blocking-limit surfacing (311 Jze). */
    private static final Set<String> SUPPRESSED_QUERY_SOURCES = Set.of(
        "prompt_suggestion", "away_summary", "agent_summary", "hook_prompt");

    /** Query sources eligible for the settings-window blocking-limit bypass (311 Xjr). */
    private static final Set<String> SIDE_QUERY_SOURCES = Set.of(
        "side_question", "extract_memories");

    private CompactFeatureGate() {}

    public static boolean plainHeron() {
        return flag("tengu_plain_heron", true);
    }

    public static boolean gentleAnchor() {
        return flag("tengu_gentle_anchor", true);
    }

    public static boolean linkedRose() {
        return flag("tengu_linked_rose", true);
    }

    public static boolean woollyForest() {
        return flag("tengu_woolly_forest", true);
    }

    public static boolean hiddenFrog() {
        return flag("tengu_hidden_frog", true);
    }

    public static boolean cleverGarden() {
        return flag("tengu_clever_garden", false);
    }

    public static boolean sleepyRipple() {
        return flag("tengu_sleepy_ripple", true);
    }

    public static boolean dapperFountain() {
        return flag("tengu_dapper_fountain", true);
    }

    public static boolean groovyEclipse() {
        return flag("tengu_groovy_eclipse", false);
    }

    public static boolean modularSeal() {
        return flag("tengu_modular_seal", false);
    }

    public static boolean wiseComet() {
        return flag("tengu_wise_comet", false);
    }

    public static boolean reactiveCompactRemote() {
        return flag("tengu_reactive_compact_remote", false);
    }

    /** 311 Jze: query sources that never run reactive compaction or surface blocking-limit errors. */
    public static boolean isSuppressedQuerySource(String querySource) {
        return querySource != null && SUPPRESSED_QUERY_SOURCES.contains(querySource);
    }

    /** 311 Xjr: side queries eligible for the settings-window blocking-limit bypass. */
    public static boolean isSideQuerySource(String querySource) {
        return querySource != null && SIDE_QUERY_SOURCES.contains(querySource);
    }

    /** 311 lWt: compaction summarization requests themselves never recurse. */
    public static boolean isCompactQuerySource(String querySource) {
        return Strings.CS.equals("compact", querySource);
    }

    /** Whether the remote runtime still allows reactive compaction (311 xF). */
    public static boolean remoteAllowed() {
        if (!EnvUtils.isEnvTruthy(SubprocessEnvironment.get("CLAUDE_CODE_REMOTE"))) {
            return true;
        }
        return reactiveCompactRemote();
    }

    /** Decides whether kept-tail thinking blocks are stripped (311 l9s). */
    public record ThinkingStripDecision(boolean strip, String source) {}

    public static ThinkingStripDecision thinkingStripDecision(String thinkingType) {
        String env = SubprocessEnvironment.get("CLAUDE_CODE_WISE_COMET");
        if (env != null) {
            return new ThinkingStripDecision(parseEnvBool(env), "env");
        }
        String type = StringUtils.isBlank(thinkingType) ? "adaptive" : thinkingType;
        if (!Strings.CS.equals("adaptive", type)) {
            return new ThinkingStripDecision(false, "thinking_type");
        }
        return new ThinkingStripDecision(wiseComet(), "flag");
    }

    private static boolean flag(String name, boolean fallback) {
        if (growthBookDisabled(SubprocessEnvironment.snapshot())) {
            return fallback;
        }
        return CachedFeatureValues.bool(name, fallback);
    }

    private static boolean parseEnvBool(String raw) {
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) return false;
        if (Strings.CS.equals("0", trimmed) || Strings.CI.equals("false", trimmed)
                || Strings.CI.equals("no", trimmed)) {
            return false;
        }
        return true;
    }

    static boolean growthBookDisabled(Map<String, String> env) {
        return Strings.CS.equals("test", env.get("NODE_ENV"))
            || EnvUtils.isEnvTruthy(env.get("CLAUDE_CODE_USE_BEDROCK"))
            || EnvUtils.isEnvTruthy(env.get("CLAUDE_CODE_USE_VERTEX"))
            || EnvUtils.isEnvTruthy(env.get("CLAUDE_CODE_USE_FOUNDRY"))
            || env.containsKey("CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC")
            || env.containsKey("DISABLE_TELEMETRY");
    }
}
