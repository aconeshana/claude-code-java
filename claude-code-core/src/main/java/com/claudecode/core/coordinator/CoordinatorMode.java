package com.claudecode.core.coordinator;

import com.claudecode.core.config.EnvUtils;
import com.claudecode.core.feature.FeatureGate;
import com.claudecode.core.process.SubprocessEnvironment;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;

/**
 * Shared coordinator-mode ("orchestrator") state, mirroring Claude Code 2.1.311's
 * {@code Da()} gate and {@code matchSessionMode}.
 *
 * <p>Gate: {@code CLAUDE_CODE_COORDINATOR_MODE} truthy AND the session is not a local
 * interactive TUI. Headless {@code -p} / SDK sessions are allowed; remote sessions are
 * allowed. The local interactive REPL never enters coordinator mode.
 *
 * <p>The coordinator flag is process-wide and inherited by workers (311 workers also
 * satisfy {@code Da()}), so callers that mean the main-thread coordinator must also check
 * the caller's agent id is absent ({@link #isMainThreadCoordinator}).
 */
public final class CoordinatorMode {

    public static final String ENV = "CLAUDE_CODE_COORDINATOR_MODE";
    public static final String SIMPLE_ENV = "CLAUDE_CODE_SIMPLE";
    public static final String MAX_SPAWN_DEPTH_ENV = "CLAUDE_CODE_MAX_SUBAGENT_SPAWN_DEPTH";

    /** 311 {@code eC()} default sub-agent spawn depth. */
    public static final int COORDINATOR_DEFAULT_SPAWN_DEPTH = 3;
    /** Java's ordinary (non-coordinator) default spawn depth. */
    public static final int DEFAULT_SPAWN_DEPTH = 2;

    public static final String ENTERED_MESSAGE =
        "Entered coordinator mode to match resumed session.";
    public static final String EXITED_MESSAGE =
        "Exited coordinator mode to match resumed session.";

    private CoordinatorMode() {}

    /** 311 {@code Da()}: coordinator env truthy and not a local interactive session. */
    public static boolean isCoordinatorMode() {
        if (!FeatureGate.isEnabled(FeatureGate.Flag.COORDINATOR_MODE)) return false;
        if (!EnvUtils.isEnvTruthy(SubprocessEnvironment.get(ENV))) return false;
        return !(isInteractive() && !isRemote());
    }

    /**
     * True when the main-thread agent (no sub-agent id) is running as the coordinator.
     * Workers inherit the env var, so the agent id is what separates the two.
     */
    public static boolean isMainThreadCoordinator(String agentId) {
        return StringUtils.isBlank(agentId) && isCoordinatorMode();
    }

    public static boolean isSimpleMode() {
        return EnvUtils.isEnvTruthy(SubprocessEnvironment.get(SIMPLE_ENV));
    }

    /** Transcript mode string persisted for a session: {@code "coordinator"} or {@code "normal"}. */
    public static String currentSessionMode() {
        return isCoordinatorMode() ? "coordinator" : "normal";
    }

    /** Default sub-agent spawn depth for the current mode. */
    public static int defaultSpawnDepth() {
        // 311 eC(): env override wins; otherwise the coordinator cap is 3.
        String raw = SubprocessEnvironment.get(MAX_SPAWN_DEPTH_ENV);
        if (StringUtils.isNotBlank(raw)) {
            try {
                int value = Integer.parseInt(raw.trim());
                if (value >= 1) return value;
            } catch (NumberFormatException _) {
                // fall through to the mode default
            }
        }
        return isCoordinatorMode() ? COORDINATOR_DEFAULT_SPAWN_DEPTH : DEFAULT_SPAWN_DEPTH;
    }

    /**
     * Reconciles the live coordinator env with a resumed session's persisted mode entry.
     * Flips {@code CLAUDE_CODE_COORDINATOR_MODE} when the session disagrees with the live
     * environment and returns the stderr notice 311 prints, or {@code null} when already
     * in sync (or the flip cannot satisfy the gate).
     */
    public static String matchSessionMode(String persistedMode) {
        if (StringUtils.isBlank(persistedMode)) return null;
        boolean wantCoordinator = Strings.CS.equals("coordinator", persistedMode);
        boolean active = isCoordinatorMode();
        if (wantCoordinator == active) return null;

        String previous = SubprocessEnvironment.get(ENV);
        SubprocessEnvironment.overrideRuntime(ENV, wantCoordinator ? "1" : "");
        if (isCoordinatorMode() != wantCoordinator) {
            SubprocessEnvironment.overrideRuntime(ENV, previous);
            return null;
        }
        return wantCoordinator ? ENTERED_MESSAGE : EXITED_MESSAGE;
    }

    private static boolean isInteractive() {
        if (isTruthyProperty(System.getProperty("claude.code.nonInteractive"))) return false;
        String entrypoint = System.getProperty("claude.code.entrypoint");
        if (StringUtils.isBlank(entrypoint)) {
            entrypoint = SubprocessEnvironment.get("CLAUDE_CODE_ENTRYPOINT");
        }
        return !Strings.CS.equalsAny(entrypoint, "sdk-cli", "sdk-ts", "sdk-py");
    }

    private static boolean isRemote() {
        return EnvUtils.isEnvTruthy(SubprocessEnvironment.get("CLAUDE_CODE_REMOTE"));
    }

    private static boolean isTruthyProperty(String value) {
        return Strings.CS.equals("true", value) || Strings.CS.equals("1", value);
    }
}
