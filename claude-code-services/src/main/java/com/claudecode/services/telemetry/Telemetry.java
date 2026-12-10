package com.claudecode.services.telemetry;

import com.claudecode.core.config.EnvUtils;
import com.claudecode.core.process.SubprocessEnvironment;
import com.claudecode.core.telemetry.TelemetryBridge;
import com.claudecode.core.telemetry.TelemetrySink;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Process-wide holder for the active {@link TelemetryProvider} / {@link TelemetrySink} and owner
 * of its lifecycle (initialize / flush / shutdown).
 *
 * <p>Bridges the OpenTelemetry SDK backend in {@code claude-code-services} into
 * {@link TelemetryBridge} in {@code claude-code-core} so every lower module can emit metrics,
 * structured events, and hierarchical spans seamlessly.
 */
public final class Telemetry {

    private static final Logger log = LoggerFactory.getLogger(Telemetry.class);
    private static final AtomicBoolean SHUTDOWN_HOOK_REGISTERED = new AtomicBoolean(false);

    private static volatile TelemetryProvider active = TelemetryProvider.noOp();

    private Telemetry() {}

    /** Initializes telemetry from the current process + settings environment. */
    public static void initialize(boolean allowConsole) {
        initialize(SubprocessEnvironment.snapshot(), allowConsole, null, null, null, null);
    }

    /**
     * Initializes telemetry with explicit settings-sourced {@code otelHeadersHelper} and session
     * metadata (called after workspace settings are applied).
     */
    public static void initialize(
            boolean allowConsole,
            String otelHeadersHelperCommand,
            String sessionId,
            Path workingDirectory,
            String entrypoint) {
        initialize(
            SubprocessEnvironment.snapshot(),
            allowConsole,
            otelHeadersHelperCommand,
            sessionId,
            workingDirectory,
            entrypoint);
    }

    /** Package-private variant that injects a synthetic environment (tests). */
    static void initialize(Map<String, String> env, boolean allowConsole) {
        initialize(env, allowConsole, null, null, null, null);
    }

    /** Full initialization entry point used by both production startup and integration tests. */
    public static synchronized void initialize(
            Map<String, String> env,
            boolean allowConsole,
            String otelHeadersHelperCommand,
            String sessionId,
            Path workingDirectory,
            String entrypoint) {
        TelemetryProvider previous = active;
        if (isEnabled(env)) {
            try {
                OtelTelemetryConfig config = OtelTelemetryConfig.fromEnvironment(
                    env, allowConsole, otelHeadersHelperCommand);
                OtelTelemetryProvider provider = new OtelTelemetryProvider(config, env, workingDirectory);
                provider.updateSessionContext(
                    sessionId,
                    workingDirectory != null ? workingDirectory.toString() : null,
                    entrypoint,
                    null);
                active = provider;
                TelemetryBridge.install(provider);
                registerShutdownHookOnce();
            } catch (Throwable t) {
                active = TelemetryProvider.noOp();
                TelemetryBridge.install(TelemetrySink.NOOP);
                log.warn("Telemetry initialization failed; telemetry disabled", t);
            }
        } else {
            active = TelemetryProvider.noOp();
            TelemetryBridge.install(TelemetrySink.NOOP);
        }
        if (previous != null && previous != active && previous.isEnabled()) {
            try {
                previous.shutdown();
            } catch (Throwable t) {
                log.debug("Failed shutting down previous telemetry provider", t);
            }
        }
    }

    public static TelemetryProvider instance() {
        return active;
    }

    public static void flush() {
        active.flush();
    }

    public static synchronized void shutdown() {
        TelemetryProvider current = active;
        active = TelemetryProvider.noOp();
        TelemetryBridge.reset();
        if (current != null && current.isEnabled()) {
            current.shutdown();
        }
    }

    static boolean isEnabled(Map<String, String> env) {
        return env != null && EnvUtils.isEnvTruthy(env.get("CLAUDE_CODE_ENABLE_TELEMETRY"));
    }

    private static void registerShutdownHookOnce() {
        if (SHUTDOWN_HOOK_REGISTERED.compareAndSet(false, true)) {
            try {
                Runtime.getRuntime().addShutdownHook(Thread.ofPlatform()
                    .name("otel-telemetry-shutdown")
                    .unstarted(() -> {
                        try {
                            flush();
                            shutdown();
                        } catch (Throwable _) {
                            // Never fail JVM exit due to telemetry teardown.
                        }
                    }));
            } catch (IllegalStateException _) {
                // JVM is already shutting down.
            }
        }
    }
}
