package com.claudecode.services.telemetry;

import com.claudecode.core.config.ClaudePaths;
import com.claudecode.core.config.EnvUtils;
import com.claudecode.core.telemetry.OtelNames;
import com.claudecode.core.telemetry.TelemetryContentPolicy;
import io.opentelemetry.sdk.metrics.export.AggregationTemporalitySelector;
import io.opentelemetry.sdk.trace.samplers.Sampler;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;

/**
 * Full OpenTelemetry telemetry configuration parsed from process/settings environment variables,
 * matching Claude Code 2.1.311 plus local OTLP/JSONL file export for private deployments.
 */
public record OtelTelemetryConfig(
    boolean enabled,
    boolean tracingEnabled,
    boolean allowConsole,
    String serviceName,
    List<ExporterSpec> metricExporters,
    List<ExporterSpec> logExporters,
    List<ExporterSpec> traceExporters,
    SignalOtlpConfig metricsOtlp,
    SignalOtlpConfig logsOtlp,
    SignalOtlpConfig tracesOtlp,
    Path fileDirectory,
    long fileMaxBytes,
    int fileMaxBackups,
    String prometheusHost,
    int prometheusPort,
    long metricExportIntervalMs,
    long logsExportIntervalMs,
    long tracesExportIntervalMs,
    int blrpMaxQueueSize,
    int blrpMaxExportBatchSize,
    long blrpExportTimeoutMs,
    int bspMaxQueueSize,
    int bspMaxExportBatchSize,
    long bspExportTimeoutMs,
    long flushTimeoutMs,
    long shutdownTimeoutMs,
    String temporalityPreference,
    SamplerSpec samplerSpec,
    MetricIncludeFlags metricIncludeFlags,
    TelemetryContentPolicy contentPolicy,
    Map<String, String> resourceAttributes,
    String otelHeadersHelperCommand,
    long headersHelperDebounceMs,
    String incomingTraceparent,
    String incomingTracestate,
    List<String> workspaceHostPaths,
    String remoteSessionId
) {
    public static final long DEFAULT_METRIC_EXPORT_INTERVAL_MS = 60_000L;
    public static final long DEFAULT_LOGS_EXPORT_INTERVAL_MS = 5_000L;
    public static final long DEFAULT_TRACES_EXPORT_INTERVAL_MS = 5_000L;
    public static final long DEFAULT_FLUSH_TIMEOUT_MS = 5_000L;
    public static final long DEFAULT_SHUTDOWN_TIMEOUT_MS = 2_000L;
    public static final long DEFAULT_HEADERS_HELPER_DEBOUNCE_MS = 1_740_000L;
    public static final long DEFAULT_FILE_MAX_BYTES = 50L * 1024L * 1024L;
    public static final int DEFAULT_FILE_MAX_BACKUPS = 3;
    public static final String DEFAULT_PROMETHEUS_HOST = "127.0.0.1";
    public static final int DEFAULT_PROMETHEUS_PORT = 9464;

    private static final int MAX_RESOURCE_ATTR_LEN = 255;

    public enum ExporterKind {
        OTLP,
        CONSOLE,
        FILE,
        PROMETHEUS
    }

    public record ExporterSpec(ExporterKind kind, Path fileDirOverride) {
        public static ExporterSpec of(ExporterKind kind) {
            return new ExporterSpec(kind, null);
        }
    }

    public record SignalOtlpConfig(
        String protocol,
        String endpoint,
        Map<String, String> headers,
        String compression,
        long timeoutMs,
        Path trustedCertPath,
        Path clientCertPath,
        Path clientKeyPath
    ) {}

    public record SamplerSpec(String name, double ratio) {
        public Sampler toSampler() {
            return switch (name) {
                case "always_on" -> Sampler.alwaysOn();
                case "always_off" -> Sampler.alwaysOff();
                case "traceidratio" -> Sampler.traceIdRatioBased(ratio);
                case "parentbased_always_off" -> Sampler.parentBased(Sampler.alwaysOff());
                case "parentbased_traceidratio" -> Sampler.parentBased(Sampler.traceIdRatioBased(ratio));
                default -> Sampler.parentBased(Sampler.alwaysOn());
            };
        }
    }

    public record MetricIncludeFlags(
        boolean includeSessionId,
        boolean includeVersion,
        boolean includeAccountUuid,
        boolean includeEntrypoint,
        boolean includeResourceAttributes,
        boolean includeRepository
    ) {}

    public AggregationTemporalitySelector aggregationTemporalitySelector() {
        return switch (temporalityPreference.toLowerCase(Locale.ROOT)) {
            case "cumulative" -> AggregationTemporalitySelector.alwaysCumulative();
            case "lowmemory" -> AggregationTemporalitySelector.lowMemory();
            default -> AggregationTemporalitySelector.deltaPreferred();
        };
    }

    public boolean isPrometheusOnlyMetrics() {
        return !metricExporters.isEmpty()
            && metricExporters.stream().allMatch(spec -> spec.kind() == ExporterKind.PROMETHEUS);
    }

    public static OtelTelemetryConfig fromEnvironment(
            Map<String, String> rawEnv, boolean allowConsole, String otelHeadersHelperCommand) {
        Map<String, String> env = rawEnv != null ? rawEnv : Map.of();
        boolean enabled = EnvUtils.isEnvTruthy(env.get("CLAUDE_CODE_ENABLE_TELEMETRY"));

        Path defaultFileDir = resolveDefaultFileDir(env);
        boolean explicitFileDir = StringUtils.isNotBlank(env.get("CLAUDE_CODE_OTEL_FILE_DIR"))
            || StringUtils.isNotBlank(env.get("OTEL_EXPORTER_FILE_DIR"));

        boolean hasAnyExporterEnv = env.containsKey("OTEL_METRICS_EXPORTER")
            || env.containsKey("OTEL_LOGS_EXPORTER")
            || env.containsKey("OTEL_TRACES_EXPORTER");
        boolean hasGlobalOtlpEndpoint = StringUtils.isNotBlank(env.get("OTEL_EXPORTER_OTLP_ENDPOINT"));
        boolean hasMetricsOtlpEndpoint = hasGlobalOtlpEndpoint
            || StringUtils.isNotBlank(env.get("OTEL_EXPORTER_OTLP_METRICS_ENDPOINT"));
        boolean hasLogsOtlpEndpoint = hasGlobalOtlpEndpoint
            || StringUtils.isNotBlank(env.get("OTEL_EXPORTER_OTLP_LOGS_ENDPOINT"));
        boolean hasTracesOtlpEndpoint = hasGlobalOtlpEndpoint
            || StringUtils.isNotBlank(env.get("OTEL_EXPORTER_OTLP_TRACES_ENDPOINT"));
        boolean hasAnyOtlpEndpoint = hasMetricsOtlpEndpoint || hasLogsOtlpEndpoint || hasTracesOtlpEndpoint;

        boolean fallbackToLocalFile = enabled && (explicitFileDir || (!hasAnyExporterEnv && !hasAnyOtlpEndpoint));

        List<ExporterSpec> metricExporters = parseExporterList(
            env.get("OTEL_METRICS_EXPORTER"), allowConsole, true,
            fallbackToLocalFile && !env.containsKey("OTEL_METRICS_EXPORTER"),
            enabled && hasMetricsOtlpEndpoint && !env.containsKey("OTEL_METRICS_EXPORTER"));
        List<ExporterSpec> logExporters = parseExporterList(
            env.get("OTEL_LOGS_EXPORTER"), allowConsole, false,
            fallbackToLocalFile && !env.containsKey("OTEL_LOGS_EXPORTER"),
            enabled && hasLogsOtlpEndpoint && !env.containsKey("OTEL_LOGS_EXPORTER"));
        List<ExporterSpec> traceExporters = parseExporterList(
            env.get("OTEL_TRACES_EXPORTER"), allowConsole, false,
            fallbackToLocalFile && !env.containsKey("OTEL_TRACES_EXPORTER"),
            enabled && hasTracesOtlpEndpoint && !env.containsKey("OTEL_TRACES_EXPORTER"));

        String enhancedBeta = firstNonNull(
            env.get("CLAUDE_CODE_ENHANCED_TELEMETRY_BETA"),
            env.get("ENABLE_ENHANCED_TELEMETRY_BETA"));
        boolean tracingEnabled;
        if (enhancedBeta != null && EnvUtils.isEnvDefinedFalsy(enhancedBeta)) {
            tracingEnabled = false;
        } else if (enhancedBeta != null && EnvUtils.isEnvTruthy(enhancedBeta)) {
            tracingEnabled = enabled;
        } else {
            // Private-client friendly: whenever trace exporters are configured (including local file),
            // emit full hierarchical spans automatically unless explicitly turned off.
            tracingEnabled = enabled && !traceExporters.isEmpty();
        }

        SignalOtlpConfig metricsOtlp = parseSignalOtlp(env, "METRICS", "metrics");
        SignalOtlpConfig logsOtlp = parseSignalOtlp(env, "LOGS", "logs");
        SignalOtlpConfig tracesOtlp = parseSignalOtlp(env, "TRACES", "traces");

        String serviceName = StringUtils.defaultIfBlank(
            env.get("OTEL_SERVICE_NAME"), OtelNames.DEFAULT_SERVICE_NAME).trim();

        long fileMaxBytes = parsePositiveLong(
            env.get("CLAUDE_CODE_OTEL_FILE_MAX_BYTES"), DEFAULT_FILE_MAX_BYTES);
        int fileMaxBackups = parseNonNegativeInt(
            env.get("CLAUDE_CODE_OTEL_FILE_MAX_BACKUPS"), DEFAULT_FILE_MAX_BACKUPS);

        String promHost = StringUtils.defaultIfBlank(
            env.get("OTEL_EXPORTER_PROMETHEUS_HOST"), DEFAULT_PROMETHEUS_HOST).trim();
        int promPort = parseNonNegativeInt(
            env.get("OTEL_EXPORTER_PROMETHEUS_PORT"), DEFAULT_PROMETHEUS_PORT);

        long metricInterval = parsePositiveLong(
            env.get("OTEL_METRIC_EXPORT_INTERVAL"), DEFAULT_METRIC_EXPORT_INTERVAL_MS);
        long logsInterval = parsePositiveLong(
            StringUtils.firstNonBlank(env.get("OTEL_LOGS_EXPORT_INTERVAL"), env.get("OTEL_BLRP_SCHEDULE_DELAY")),
            DEFAULT_LOGS_EXPORT_INTERVAL_MS);
        long tracesInterval = parsePositiveLong(
            StringUtils.firstNonBlank(env.get("OTEL_TRACES_EXPORT_INTERVAL"), env.get("OTEL_BSP_SCHEDULE_DELAY")),
            DEFAULT_TRACES_EXPORT_INTERVAL_MS);

        int blrpMaxQueue = parsePositiveInt(env.get("OTEL_BLRP_MAX_QUEUE_SIZE"), 2048);
        int blrpMaxBatch = Math.min(blrpMaxQueue, parsePositiveInt(env.get("OTEL_BLRP_MAX_EXPORT_BATCH_SIZE"), 512));
        long blrpTimeout = parsePositiveLong(env.get("OTEL_BLRP_EXPORT_TIMEOUT"), 30_000L);

        int bspMaxQueue = parsePositiveInt(env.get("OTEL_BSP_MAX_QUEUE_SIZE"), 2048);
        int bspMaxBatch = Math.min(bspMaxQueue, parsePositiveInt(env.get("OTEL_BSP_MAX_EXPORT_BATCH_SIZE"), 512));
        long bspTimeout = parsePositiveLong(env.get("OTEL_BSP_EXPORT_TIMEOUT"), 30_000L);

        long flushTimeout = parsePositiveLong(
            env.get("CLAUDE_CODE_OTEL_FLUSH_TIMEOUT_MS"), DEFAULT_FLUSH_TIMEOUT_MS);
        long shutdownTimeout = parsePositiveLong(
            env.get("CLAUDE_CODE_OTEL_SHUTDOWN_TIMEOUT_MS"), DEFAULT_SHUTDOWN_TIMEOUT_MS);

        // Matches 2.1.311 At(): default temporality preference is delta.
        String temporality = StringUtils.defaultIfBlank(
            env.get("OTEL_EXPORTER_OTLP_METRICS_TEMPORALITY_PREFERENCE"), "delta").trim();

        SamplerSpec samplerSpec = parseSampler(env);

        MetricIncludeFlags includeFlags = new MetricIncludeFlags(
            parseBooleanWithDefault(env.get("OTEL_METRICS_INCLUDE_SESSION_ID"), true),
            parseBooleanWithDefault(env.get("OTEL_METRICS_INCLUDE_VERSION"), false),
            parseBooleanWithDefault(env.get("OTEL_METRICS_INCLUDE_ACCOUNT_UUID"), true),
            parseBooleanWithDefault(env.get("OTEL_METRICS_INCLUDE_ENTRYPOINT"), false),
            parseBooleanWithDefault(env.get("OTEL_METRICS_INCLUDE_RESOURCE_ATTRIBUTES"), true),
            parseBooleanWithDefault(env.get("OTEL_METRICS_INCLUDE_REPOSITORY"), false)
        );

        TelemetryContentPolicy contentPolicy = TelemetryContentPolicy.fromEnvironment(env);
        Map<String, String> resourceAttrs = parseResourceAttributes(env.get("OTEL_RESOURCE_ATTRIBUTES"));

        long headersDebounce = parsePositiveLong(
            env.get("CLAUDE_CODE_OTEL_HEADERS_HELPER_DEBOUNCE_MS"), DEFAULT_HEADERS_HELPER_DEBOUNCE_MS);

        List<String> workspaceHostPaths = parseWorkspaceHostPaths(env.get("CLAUDE_CODE_WORKSPACE_HOST_PATHS"));

        return new OtelTelemetryConfig(
            enabled,
            tracingEnabled,
            allowConsole,
            serviceName,
            List.copyOf(metricExporters),
            List.copyOf(logExporters),
            List.copyOf(traceExporters),
            metricsOtlp,
            logsOtlp,
            tracesOtlp,
            defaultFileDir,
            fileMaxBytes,
            fileMaxBackups,
            promHost,
            promPort,
            metricInterval,
            logsInterval,
            tracesInterval,
            blrpMaxQueue,
            blrpMaxBatch,
            blrpTimeout,
            bspMaxQueue,
            bspMaxBatch,
            bspTimeout,
            flushTimeout,
            shutdownTimeout,
            temporality,
            samplerSpec,
            includeFlags,
            contentPolicy,
            Collections.unmodifiableMap(resourceAttrs),
            StringUtils.trimToNull(otelHeadersHelperCommand),
            headersDebounce,
            StringUtils.trimToNull(env.get("TRACEPARENT")),
            StringUtils.trimToNull(env.get("TRACESTATE")),
            workspaceHostPaths,
            StringUtils.trimToNull(env.get("CLAUDE_CODE_REMOTE_SESSION_ID"))
        );
    }

    private static Path resolveDefaultFileDir(Map<String, String> env) {
        String custom = StringUtils.firstNonBlank(
            env.get("CLAUDE_CODE_OTEL_FILE_DIR"), env.get("OTEL_EXPORTER_FILE_DIR"));
        if (StringUtils.isNotBlank(custom)) {
            return Path.of(custom.trim()).toAbsolutePath().normalize();
        }
        return ClaudePaths.currentClaudeHome().resolve("telemetry").toAbsolutePath().normalize();
    }

    static List<ExporterSpec> parseExporterList(
            String rawValue, boolean allowConsole, boolean allowPrometheus, boolean defaultToFile) {
        return parseExporterList(rawValue, allowConsole, allowPrometheus, defaultToFile, false);
    }

    static List<ExporterSpec> parseExporterList(
            String rawValue,
            boolean allowConsole,
            boolean allowPrometheus,
            boolean defaultToFile,
            boolean defaultToOtlp) {
        if (rawValue == null) {
            List<ExporterSpec> defaults = new ArrayList<>();
            if (defaultToOtlp) {
                defaults.add(ExporterSpec.of(ExporterKind.OTLP));
            }
            if (defaultToFile) {
                defaults.add(ExporterSpec.of(ExporterKind.FILE));
            }
            return List.copyOf(defaults);
        }
        List<ExporterSpec> out = new ArrayList<>();
        for (String part : rawValue.split(",")) {
            String trimmed = part.trim();
            if (trimmed.isEmpty() || Strings.CI.equals(trimmed, "none")) {
                continue;
            }
            String lower = trimmed.toLowerCase(Locale.ROOT);
            if (Strings.CS.equals(lower, "console")) {
                if (allowConsole) {
                    out.add(ExporterSpec.of(ExporterKind.CONSOLE));
                }
            } else if (Strings.CS.equals(lower, "otlp")) {
                out.add(ExporterSpec.of(ExporterKind.OTLP));
            } else if (Strings.CS.equals(lower, "prometheus")) {
                if (allowPrometheus) {
                    out.add(ExporterSpec.of(ExporterKind.PROMETHEUS));
                }
            } else if (Strings.CS.equals(lower, "file") || Strings.CS.equals(lower, "jsonl")) {
                out.add(ExporterSpec.of(ExporterKind.FILE));
            } else if (Strings.CS.startsWith(lower, "file:") || Strings.CS.startsWith(lower, "jsonl:")) {
                int colon = trimmed.indexOf(':');
                String pathPart = trimmed.substring(colon + 1).trim();
                Path override = pathPart.isEmpty() ? null : Path.of(pathPart).toAbsolutePath().normalize();
                out.add(new ExporterSpec(ExporterKind.FILE, override));
            }
        }
        return out;
    }

    private static SignalOtlpConfig parseSignalOtlp(
            Map<String, String> env, String signalUpper, String signalPath) {
        String protocol = StringUtils.defaultIfBlank(
            StringUtils.firstNonBlank(
                env.get("OTEL_EXPORTER_OTLP_" + signalUpper + "_PROTOCOL"),
                env.get("OTEL_EXPORTER_OTLP_PROTOCOL")),
            "grpc").trim().toLowerCase(Locale.ROOT);

        String signalEndpoint = StringUtils.trimToNull(
            env.get("OTEL_EXPORTER_OTLP_" + signalUpper + "_ENDPOINT"));
        String globalEndpoint = StringUtils.trimToNull(env.get("OTEL_EXPORTER_OTLP_ENDPOINT"));
        String endpoint;
        if (signalEndpoint != null) {
            endpoint = signalEndpoint;
        } else if (globalEndpoint != null) {
            if (Strings.CS.equals(protocol, "grpc")) {
                endpoint = globalEndpoint;
            } else {
                String base = Strings.CS.endsWith(globalEndpoint, "/")
                    ? globalEndpoint.substring(0, globalEndpoint.length() - 1)
                    : globalEndpoint;
                endpoint = base + "/v1/" + signalPath;
            }
        } else {
            endpoint = Strings.CS.equals(protocol, "grpc")
                ? "http://localhost:4317"
                : "http://localhost:4318/v1/" + signalPath;
        }

        Map<String, String> headers = new LinkedHashMap<>(parseHeaders(env.get("OTEL_EXPORTER_OTLP_HEADERS")));
        headers.putAll(parseHeaders(env.get("OTEL_EXPORTER_OTLP_" + signalUpper + "_HEADERS")));

        String compression = StringUtils.trimToNull(StringUtils.firstNonBlank(
            env.get("OTEL_EXPORTER_OTLP_" + signalUpper + "_COMPRESSION"),
            env.get("OTEL_EXPORTER_OTLP_COMPRESSION")));

        long timeoutMs = parsePositiveLong(
            StringUtils.firstNonBlank(
                env.get("OTEL_EXPORTER_OTLP_" + signalUpper + "_TIMEOUT"),
                env.get("OTEL_EXPORTER_OTLP_TIMEOUT")),
            10_000L);

        Path trustedCert = parseOptionalPath(StringUtils.firstNonBlank(
            env.get("OTEL_EXPORTER_OTLP_" + signalUpper + "_CERTIFICATE"),
            env.get("OTEL_EXPORTER_OTLP_CERTIFICATE")));
        Path clientCert = parseOptionalPath(StringUtils.firstNonBlank(
            env.get("OTEL_EXPORTER_OTLP_" + signalUpper + "_CLIENT_CERTIFICATE"),
            env.get("OTEL_EXPORTER_OTLP_CLIENT_CERTIFICATE")));
        Path clientKey = parseOptionalPath(StringUtils.firstNonBlank(
            env.get("OTEL_EXPORTER_OTLP_" + signalUpper + "_CLIENT_KEY"),
            env.get("OTEL_EXPORTER_OTLP_CLIENT_KEY")));

        return new SignalOtlpConfig(
            protocol, endpoint, Collections.unmodifiableMap(headers), compression,
            timeoutMs, trustedCert, clientCert, clientKey);
    }

    static Map<String, String> parseHeaders(String raw) {
        Map<String, String> out = new LinkedHashMap<>();
        if (StringUtils.isBlank(raw)) {
            return out;
        }
        for (String pair : raw.split(",")) {
            int eq = pair.indexOf('=');
            if (eq > 0) {
                String key = pair.substring(0, eq).trim();
                String val = pair.substring(eq + 1).trim();
                if (!key.isEmpty()) {
                    out.put(key, val);
                }
            }
        }
        return out;
    }

    /** Parses {@code OTEL_RESOURCE_ATTRIBUTES} matching 2.1.311 {@code q()} validation & URL-decoding. */
    static Map<String, String> parseResourceAttributes(String raw) {
        Map<String, String> out = new LinkedHashMap<>();
        if (StringUtils.isBlank(raw)) {
            return out;
        }
        try {
            for (String entry : raw.split(",")) {
                String[] parts = entry.split("=", -1);
                if (parts.length != 2) {
                    continue;
                }
                String key = parts[0].trim();
                String val = stripSurroundingQuotes(parts[1].trim());
                if (key.isEmpty() || key.length() > MAX_RESOURCE_ATTR_LEN || !isValidBaggageToken(key)) {
                    return Map.of();
                }
                if (val.length() > MAX_RESOURCE_ATTR_LEN || !isValidBaggageToken(val)) {
                    return Map.of();
                }
                out.put(key, URLDecoder.decode(val, StandardCharsets.UTF_8));
            }
        } catch (IllegalArgumentException _) {
            return Map.of();
        }
        return out;
    }

    private static String stripSurroundingQuotes(String value) {
        String result = value;
        if (result.length() >= 2 && result.charAt(0) == '"' && result.charAt(result.length() - 1) == '"') {
            result = result.substring(1, result.length() - 1);
        }
        return result;
    }

    private static boolean isValidBaggageToken(String text) {
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (ch < 33 || ch == ',' || ch == ';' || ch == '\\' || ch > 126) {
                return false;
            }
        }
        return true;
    }

    private static SamplerSpec parseSampler(Map<String, String> env) {
        String name = StringUtils.defaultIfBlank(
            env.get("OTEL_TRACES_SAMPLER"), "parentbased_always_on").trim().toLowerCase(Locale.ROOT);
        double ratio = 1.0;
        String arg = env.get("OTEL_TRACES_SAMPLER_ARG");
        if (StringUtils.isNotBlank(arg)) {
            try {
                double parsed = Double.parseDouble(arg.trim());
                if (parsed >= 0.0 && parsed <= 1.0) {
                    ratio = parsed;
                }
            } catch (NumberFormatException _) {
                ratio = 1.0;
            }
        }
        return new SamplerSpec(name, ratio);
    }

    private static List<String> parseWorkspaceHostPaths(String raw) {
        if (StringUtils.isBlank(raw)) {
            return List.of();
        }
        List<String> paths = new ArrayList<>();
        for (String part : raw.split("\\|")) {
            if (StringUtils.isNotBlank(part)) {
                paths.add(part);
            }
        }
        return List.copyOf(paths);
    }

    private static boolean parseBooleanWithDefault(String raw, boolean defaultValue) {
        if (raw == null) {
            return defaultValue;
        }
        if (EnvUtils.isEnvTruthy(raw)) {
            return true;
        }
        if (EnvUtils.isEnvDefinedFalsy(raw)) {
            return false;
        }
        return defaultValue;
    }

    private static Path parseOptionalPath(String raw) {
        return StringUtils.isBlank(raw) ? null : Path.of(raw.trim());
    }

    private static long parsePositiveLong(String raw, long fallback) {
        if (StringUtils.isBlank(raw)) {
            return fallback;
        }
        try {
            long parsed = Long.parseLong(raw.trim());
            return parsed > 0L ? parsed : fallback;
        } catch (NumberFormatException _) {
            return fallback;
        }
    }

    private static int parsePositiveInt(String raw, int fallback) {
        if (StringUtils.isBlank(raw)) {
            return fallback;
        }
        try {
            int parsed = Integer.parseInt(raw.trim());
            return parsed > 0 ? parsed : fallback;
        } catch (NumberFormatException _) {
            return fallback;
        }
    }

    private static int parseNonNegativeInt(String raw, int fallback) {
        if (StringUtils.isBlank(raw)) {
            return fallback;
        }
        try {
            int parsed = Integer.parseInt(raw.trim());
            return parsed >= 0 ? parsed : fallback;
        } catch (NumberFormatException _) {
            return fallback;
        }
    }

    private static String firstNonNull(String a, String b) {
        return a != null ? a : b;
    }
}
