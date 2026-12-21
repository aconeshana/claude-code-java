package com.claudecode.services.telemetry;

import com.claudecode.core.config.VersionInfo;
import com.claudecode.core.message.Usage;
import com.claudecode.core.telemetry.OtelNames;
import com.claudecode.core.telemetry.TelemetryAgentContext;
import com.claudecode.core.telemetry.TelemetryBridge;
import com.claudecode.core.telemetry.TelemetryContentPolicy;
import com.claudecode.core.telemetry.TelemetrySink;
import com.claudecode.core.telemetry.TelemetrySpan;
import com.fasterxml.jackson.databind.JsonNode;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.common.AttributesBuilder;
import io.opentelemetry.api.logs.LogRecordBuilder;
import io.opentelemetry.api.logs.Logger;
import io.opentelemetry.api.logs.Severity;
import io.opentelemetry.api.metrics.DoubleCounter;
import io.opentelemetry.api.metrics.LongCounter;
import io.opentelemetry.api.metrics.Meter;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanBuilder;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.propagation.TextMapGetter;
import io.opentelemetry.exporter.logging.LoggingMetricExporter;
import io.opentelemetry.exporter.logging.LoggingSpanExporter;
import io.opentelemetry.exporter.logging.SystemOutLogRecordExporter;
import io.opentelemetry.exporter.otlp.http.logs.OtlpHttpLogRecordExporter;
import io.opentelemetry.exporter.otlp.http.metrics.OtlpHttpMetricExporter;
import io.opentelemetry.exporter.otlp.http.trace.OtlpHttpSpanExporter;
import io.opentelemetry.exporter.otlp.logs.OtlpGrpcLogRecordExporter;
import io.opentelemetry.exporter.otlp.metrics.OtlpGrpcMetricExporter;
import io.opentelemetry.exporter.otlp.trace.OtlpGrpcSpanExporter;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.logs.SdkLoggerProvider;
import io.opentelemetry.sdk.logs.export.BatchLogRecordProcessor;
import io.opentelemetry.sdk.logs.export.LogRecordExporter;
import io.opentelemetry.sdk.metrics.SdkMeterProvider;
import io.opentelemetry.sdk.metrics.export.MetricExporter;
import io.opentelemetry.sdk.metrics.export.MetricReader;
import io.opentelemetry.sdk.metrics.export.PeriodicMetricReader;
import io.opentelemetry.sdk.resources.Resource;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.SpanLimits;
import io.opentelemetry.sdk.trace.export.BatchSpanProcessor;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;
import org.slf4j.LoggerFactory;

/**
 * Full OpenTelemetry SDK telemetry engine implementing both {@link TelemetryProvider} and
 * {@link TelemetrySink}, aligned with Claude Code 2.1.311 ({@code chunk-0hvvv4j9.js},
 * {@code chunk-k41j8zpt.js}, {@code chunk-krgydqj9.js}) plus local OTLP/JSONL file export.
 */
final class OtelTelemetryProvider implements TelemetryProvider, TelemetrySink {

    private static final org.slf4j.Logger log = LoggerFactory.getLogger(OtelTelemetryProvider.class);
    private static final String SERVICE_VERSION = VersionInfo.version();
    private static final W3CTraceContextPropagator W3C_PROPAGATOR = W3CTraceContextPropagator.getInstance();

    private static final TextMapGetter<Map<String, String>> MAP_GETTER = new TextMapGetter<>() {
        @Override
        public Iterable<String> keys(Map<String, String> carrier) {
            return carrier.keySet();
        }

        @Override
        public String get(Map<String, String> carrier, String key) {
            if (carrier == null || key == null) {
                return null;
            }
            return carrier.get(key);
        }
    };

    private final OtelTelemetryConfig config;
    private final Map<String, String> env;
    private final String localUserId;
    private final OtelHeadersHelper headersHelper;
    private final OtelRawBodyWriter rawBodyWriter;

    private final SdkMeterProvider meterProvider;
    private final SdkLoggerProvider loggerProvider;
    private final SdkTracerProvider tracerProvider;
    private final Meter meter;
    private final Logger eventLogger;
    private final Tracer tracer;

    private final LongCounter sessionCounter;
    private final LongCounter locCounter;
    private final LongCounter prCounter;
    private final LongCounter commitCounter;
    private final DoubleCounter costCounter;
    private final LongCounter tokenCounter;
    private final LongCounter codeEditDecisionCounter;
    private final DoubleCounter activeTimeCounter;
    private record PrometheusBinding(PrometheusMetricsExporter exporter, PeriodicMetricReader reader) {}

    private final Map<String, DoubleCounter> customCounters = new ConcurrentHashMap<>();
    private final List<PrometheusBinding> prometheusBindings = new ArrayList<>();

    private final AtomicLong eventSequence = new AtomicLong(0L);
    private final AtomicLong interactionSequence = new AtomicLong(0L);
    private final AtomicBoolean shutdownDone = new AtomicBoolean(false);

    private volatile String sessionId;
    private volatile String entrypoint;
    private volatile Map<String, String> vcsAttributes = Map.of();
    private volatile String currentPromptId;

    OtelTelemetryProvider(Map<String, String> env, boolean allowConsole) {
        this(OtelTelemetryConfig.fromEnvironment(env, allowConsole, null), env, null);
    }

    OtelTelemetryProvider(OtelTelemetryConfig config, Map<String, String> env, Path workingDirectory) {
        this.config = config;
        this.env = env != null ? Map.copyOf(env) : Map.of();
        this.localUserId = OtelResourceBuilder.deriveLocalUserId(this.env);
        this.headersHelper = new OtelHeadersHelper(
            config.otelHeadersHelperCommand(), config.headersHelperDebounceMs(), workingDirectory);
        this.rawBodyWriter = new OtelRawBodyWriter(config.contentPolicy());
        this.entrypoint = this.env.get("CLAUDE_CODE_ENTRYPOINT");
        if (workingDirectory != null && config.metricIncludeFlags().includeRepository()) {
            this.vcsAttributes = OtelResourceBuilder.detectVcsAttributes(workingDirectory);
        }

        Resource resource = OtelResourceBuilder.buildResource(config);

        // --- Metrics (scope: com.anthropic.claude_code) ---
        var meterBuilder = SdkMeterProvider.builder().setResource(resource);
        for (OtelTelemetryConfig.ExporterSpec spec : config.metricExporters()) {
            MetricReader reader = buildMetricReader(spec);
            if (reader != null) {
                meterBuilder.registerMetricReader(reader);
            }
        }
        this.meterProvider = meterBuilder.build();
        for (PrometheusBinding binding : prometheusBindings) {
            binding.exporter().setOnScrape(() ->
                binding.reader().forceFlush().join(2_000L, TimeUnit.MILLISECONDS));
        }
        this.meter = meterProvider.meterBuilder(OtelNames.SCOPE_METRICS)
            .setInstrumentationVersion(SERVICE_VERSION)
            .build();

        boolean omitUnits = config.isPrometheusOnlyMetrics();
        this.sessionCounter = meter.counterBuilder(OtelNames.METRIC_SESSION_COUNT)
            .setDescription(OtelNames.DESC_SESSION_COUNT)
            .build();
        this.locCounter = meter.counterBuilder(OtelNames.METRIC_LINES_OF_CODE_COUNT)
            .setDescription(OtelNames.DESC_LINES_OF_CODE_COUNT)
            .build();
        this.prCounter = meter.counterBuilder(OtelNames.METRIC_PULL_REQUEST_COUNT)
            .setDescription(OtelNames.DESC_PULL_REQUEST_COUNT)
            .build();
        this.commitCounter = meter.counterBuilder(OtelNames.METRIC_COMMIT_COUNT)
            .setDescription(OtelNames.DESC_COMMIT_COUNT)
            .build();
        var costBuilder = meter.counterBuilder(OtelNames.METRIC_COST_USAGE)
            .setDescription(OtelNames.DESC_COST_USAGE)
            .ofDoubles();
        if (!omitUnits) {
            costBuilder.setUnit(OtelNames.UNIT_USD);
        }
        this.costCounter = costBuilder.build();

        var tokenBuilder = meter.counterBuilder(OtelNames.METRIC_TOKEN_USAGE)
            .setDescription(OtelNames.DESC_TOKEN_USAGE);
        if (!omitUnits) {
            tokenBuilder.setUnit(OtelNames.UNIT_TOKENS);
        }
        this.tokenCounter = tokenBuilder.build();

        this.codeEditDecisionCounter = meter.counterBuilder(OtelNames.METRIC_CODE_EDIT_TOOL_DECISION)
            .setDescription(OtelNames.DESC_CODE_EDIT_TOOL_DECISION)
            .build();

        var activeTimeBuilder = meter.counterBuilder(OtelNames.METRIC_ACTIVE_TIME_TOTAL)
            .setDescription(OtelNames.DESC_ACTIVE_TIME_TOTAL)
            .ofDoubles();
        if (!omitUnits) {
            activeTimeBuilder.setUnit(OtelNames.UNIT_SECONDS);
        }
        this.activeTimeCounter = activeTimeBuilder.build();

        // --- Logs / Events (scope: com.anthropic.claude_code.events) ---
        List<LogRecordExporter> logExporters = buildLogExporters();
        SdkLoggerProvider loggerProviderLocal = null;
        if (!logExporters.isEmpty()) {
            var loggerBuilder = SdkLoggerProvider.builder().setResource(resource);
            for (LogRecordExporter exporter : logExporters) {
                loggerBuilder.addLogRecordProcessor(BatchLogRecordProcessor.builder(exporter)
                    .setScheduleDelay(config.logsExportIntervalMs(), TimeUnit.MILLISECONDS)
                    .setMaxQueueSize(config.blrpMaxQueueSize())
                    .setMaxExportBatchSize(config.blrpMaxExportBatchSize())
                    .setExporterTimeout(config.blrpExportTimeoutMs(), TimeUnit.MILLISECONDS)
                    .build());
            }
            loggerProviderLocal = loggerBuilder.build();
        }
        this.loggerProvider = loggerProviderLocal;
        this.eventLogger = loggerProviderLocal != null
            ? loggerProviderLocal.loggerBuilder(OtelNames.SCOPE_EVENTS)
                .setInstrumentationVersion(SERVICE_VERSION)
                .build()
            : null;

        // --- Traces (scope: com.anthropic.claude_code.tracing, version 1.0.0) ---
        List<SpanExporter> spanExporters = buildSpanExporters();
        SdkTracerProvider tracerProviderLocal = null;
        if (config.tracingEnabled() && !spanExporters.isEmpty()) {
            SpanLimits spanLimits = SpanLimits.builder()
                .setMaxAttributeValueLength(config.contentPolicy().contentMaxLength())
                .build();
            var tracerBuilder = SdkTracerProvider.builder()
                .setResource(resource)
                .setSampler(config.samplerSpec().toSampler())
                .setSpanLimits(spanLimits);
            for (SpanExporter exporter : spanExporters) {
                tracerBuilder.addSpanProcessor(BatchSpanProcessor.builder(exporter)
                    .setScheduleDelay(config.tracesExportIntervalMs(), TimeUnit.MILLISECONDS)
                    .setMaxQueueSize(config.bspMaxQueueSize())
                    .setMaxExportBatchSize(config.bspMaxExportBatchSize())
                    .setExporterTimeout(config.bspExportTimeoutMs(), TimeUnit.MILLISECONDS)
                    .build());
            }
            tracerProviderLocal = tracerBuilder.build();
        }
        this.tracerProvider = tracerProviderLocal;
        this.tracer = tracerProviderLocal != null
            ? tracerProviderLocal.tracerBuilder(OtelNames.SCOPE_TRACING)
                .setInstrumentationVersion(OtelNames.TRACING_SCOPE_VERSION)
                .build()
            : null;

        if (config.enabled()
                && config.metricExporters().isEmpty()
                && config.logExporters().isEmpty()
                && config.traceExporters().isEmpty()) {
            log.warn("[3P telemetry] CLAUDE_CODE_ENABLE_TELEMETRY is enabled but no exporters are active; "
                + "set OTEL_METRICS_EXPORTER / OTEL_LOGS_EXPORTER / OTEL_TRACES_EXPORTER, "
                + "OTEL_EXPORTER_OTLP_ENDPOINT, or CLAUDE_CODE_OTEL_FILE_DIR");
        }
        log.debug("[3P telemetry] Initialized OTEL engine: metrics={}, logs={}, traces={}, tracingEnabled={}, fileDir={}",
            config.metricExporters(), config.logExporters(), config.traceExporters(),
            config.tracingEnabled(), config.fileDirectory());
    }

    OtelTelemetryConfig config() {
        return config;
    }

    List<Integer> prometheusBoundPorts() {
        return prometheusBindings.stream().map(b -> b.exporter().boundPort()).toList();
    }

    // ── TelemetrySink session metadata ───────────────────────────────────────

    @Override
    public boolean isEnabled() {
        return true;
    }

    @Override
    public boolean isTracingEnabled() {
        return tracer != null;
    }

    @Override
    public TelemetryContentPolicy contentPolicy() {
        return config.contentPolicy();
    }

    @Override
    public void updateSessionContext(
            String sessionId, String workingDirectory, String entrypoint, String model) {
        if (StringUtils.isNotBlank(sessionId)) {
            this.sessionId = sessionId;
        }
        if (StringUtils.isNotBlank(entrypoint)) {
            this.entrypoint = entrypoint;
        }
        if (StringUtils.isNotBlank(workingDirectory) && config.metricIncludeFlags().includeRepository()) {
            this.vcsAttributes = OtelResourceBuilder.detectVcsAttributes(Path.of(workingDirectory));
        }
    }

    @Override
    public void setPromptId(String promptId) {
        this.currentPromptId = StringUtils.trimToNull(promptId);
    }

    // ── Canonical 8 metrics (2.1.311) ────────────────────────────────────────

    @Override
    public void recordSessionStart(String startType) {
        Map<String, Object> attrs = commonAttributes(null);
        attrs.put("start_type", StringUtils.defaultIfBlank(startType, "startup"));
        sessionCounter.add(1L, toAttributes(attrs));
    }

    @Override
    public void recordLinesOfCode(long added, long removed, String model) {
        if (added > 0L) {
            Map<String, Object> attrs = commonAttributes(null);
            attrs.put("type", "added");
            if (StringUtils.isNotBlank(model)) {
                attrs.put("model", model);
            }
            locCounter.add(added, toAttributes(attrs));
        }
        if (removed > 0L) {
            Map<String, Object> attrs = commonAttributes(null);
            attrs.put("type", "removed");
            if (StringUtils.isNotBlank(model)) {
                attrs.put("model", model);
            }
            locCounter.add(removed, toAttributes(attrs));
        }
    }

    @Override
    public void recordPullRequestCreated(long count) {
        if (count > 0L) {
            prCounter.add(count, toAttributes(commonAttributes(null)));
        }
    }

    @Override
    public void recordCommitCreated(long count) {
        if (count > 0L) {
            commitCounter.add(count, toAttributes(commonAttributes(null)));
        }
    }

    @Override
    public void recordCostAndTokens(
            String model,
            double costUsd,
            Usage usage,
            boolean fastMode,
            String querySource,
            String effort) {
        Map<String, Object> base = commonAttributes(null);
        if (StringUtils.isNotBlank(model)) {
            base.put("model", model);
        }
        if (fastMode) {
            base.put("speed", "fast");
        }
        if (StringUtils.isNotBlank(querySource)) {
            base.put("query_source", querySource);
        }
        if (StringUtils.isNotBlank(effort)) {
            base.put("effort", effort);
        }
        if (Double.isFinite(costUsd) && costUsd >= 0.0) {
            costCounter.add(costUsd, toAttributes(base));
        }
        if (usage != null) {
            addTokenMetric(base, "input", usage.inputTokens());
            addTokenMetric(base, "output", usage.outputTokens());
            addTokenMetric(base, "cacheRead", usage.cacheReadInputTokens());
            addTokenMetric(base, "cacheCreation", usage.cacheCreationInputTokens());
        }
    }

    private void addTokenMetric(Map<String, Object> base, String type, long count) {
        if (count < 0L) {
            return;
        }
        Map<String, Object> attrs = new LinkedHashMap<>(base);
        attrs.put("type", type);
        tokenCounter.add(count, toAttributes(attrs));
    }

    @Override
    public void recordCodeEditDecision(
            String toolName, String decision, String source, String language) {
        Map<String, Object> attrs = commonAttributes(null);
        if (StringUtils.isNotBlank(toolName)) {
            attrs.put("tool_name", toolName);
        }
        if (StringUtils.isNotBlank(decision)) {
            attrs.put("decision", decision);
        }
        if (StringUtils.isNotBlank(source)) {
            attrs.put("source", source);
        }
        if (StringUtils.isNotBlank(language)) {
            attrs.put("language", language);
        }
        codeEditDecisionCounter.add(1L, toAttributes(attrs));
    }

    @Override
    public void recordActiveTime(double seconds, String type) {
        if (!Double.isFinite(seconds) || seconds <= 0.0) {
            return;
        }
        Map<String, Object> attrs = commonAttributes(null);
        attrs.put("type", StringUtils.defaultIfBlank(type, "cli"));
        activeTimeCounter.add(seconds, toAttributes(attrs));
    }

    @Override
    public void recordMetric(String name, double value, Map<String, String> tags) {
        if (StringUtils.isBlank(name)) {
            return;
        }
        DoubleCounter counter = customCounters.computeIfAbsent(
            name, n -> meter.counterBuilder(n).ofDoubles().build());
        Map<String, Object> merged = commonAttributes(null);
        if (tags != null) {
            merged.putAll(tags);
        }
        counter.add(value, toAttributes(merged));
    }

    // ── Structured OTEL log events (2.1.311 Ai / Tii / Aii) ──────────────────

    @Override
    public void emitEvent(
            String eventName, Map<String, Object> attributes, TelemetryAgentContext agentContext) {
        if (eventLogger == null || StringUtils.isBlank(eventName)) {
            return;
        }
        Instant now = Instant.now();
        Map<String, Object> merged = commonAttributes(agentContext);
        merged.put(OtelNames.ATTR_EVENT_NAME, eventName);
        merged.put(OtelNames.ATTR_EVENT_TIMESTAMP, now.toString());
        merged.put(OtelNames.ATTR_EVENT_SEQUENCE, eventSequence.getAndIncrement());

        String promptId = effectivePromptId(agentContext);
        if (StringUtils.isNotBlank(promptId)) {
            merged.put(OtelNames.ATTR_PROMPT_ID, promptId);
        }
        if (!config.workspaceHostPaths().isEmpty()) {
            merged.put(OtelNames.ATTR_WORKSPACE_HOST_PATHS, config.workspaceHostPaths());
        }
        stampAgentIds(merged, agentContext);
        if (attributes != null) {
            for (var entry : attributes.entrySet()) {
                if (entry.getKey() != null && entry.getValue() != null) {
                    merged.put(entry.getKey(), entry.getValue());
                }
            }
        }

        Context activeCtx = resolveEventContext();
        LogRecordBuilder builder = eventLogger.logRecordBuilder()
            .setTimestamp(now)
            .setObservedTimestamp(now)
            .setSeverity(Severity.INFO)
            .setSeverityText("INFO")
            .setBody(OtelNames.EVENT_BODY_PREFIX + eventName)
            .setAllAttributes(toAttributes(merged))
            .setContext(activeCtx);
        builder.emit();
    }

    @Override
    public void recordLog(String level, String message) {
        if (eventLogger == null) {
            return;
        }
        Instant now = Instant.now();
        eventLogger.logRecordBuilder()
            .setTimestamp(now)
            .setObservedTimestamp(now)
            .setSeverity(parseSeverity(level))
            .setSeverityText(StringUtils.defaultIfBlank(level, "INFO"))
            .setBody(message != null ? message : "")
            .setContext(Context.current())
            .emit();
    }

    @Override
    public String emitRawApiRequestBody(
            String model,
            String querySource,
            JsonNode requestBody,
            TelemetryAgentContext agentContext) {
        return rawBodyWriter.emitRequestBody(model, querySource, requestBody, agentContext, this::emitEvent);
    }

    @Override
    public void emitRawApiResponseBody(
            String model,
            String querySource,
            String requestId,
            String requestBodyId,
            String messageId,
            String messageUuid,
            JsonNode responseBody,
            TelemetryAgentContext agentContext) {
        String effectiveSession = effectiveSessionId(agentContext);
        rawBodyWriter.emitResponseBody(
            effectiveSession, model, querySource, requestId, requestBodyId,
            messageId, messageUuid, responseBody, agentContext, this::emitEvent);
    }

    // ── Hierarchical distributed trace spans (2.1.311 sessionTracing) ────────

    @Override
    public TelemetrySpan startInteractionSpan(String prompt, TelemetryAgentContext agentContext) {
        if (tracer == null) {
            return TelemetrySpan.NOOP;
        }
        String safePrompt = prompt != null ? prompt : "";
        long seq = interactionSequence.incrementAndGet();
        Map<String, Object> attrs = commonAttributes(agentContext);
        attrs.put(OtelNames.ATTR_SPAN_TYPE, "interaction");
        attrs.put(OtelNames.ATTR_GEN_AI_OPERATION_NAME, "invoke_agent");
        String effectiveSession = effectiveSessionId(agentContext);
        if (StringUtils.isNotBlank(effectiveSession)) {
            attrs.put(OtelNames.ATTR_GEN_AI_CONVERSATION_ID, effectiveSession);
        }
        attrs.put("user_prompt", config.contentPolicy().promptTextOrRedacted(safePrompt));
        attrs.put("user_prompt_length", safePrompt.length());
        attrs.put("interaction.sequence", seq);

        Context base = Context.current();
        Context parentCtx = base;
        String parentSource = "none";
        SpanContext currentSc = Span.fromContext(base).getSpanContext();
        if ((!currentSc.isValid()) && StringUtils.isNotBlank(config.incomingTraceparent())) {
            Map<String, String> carrier = new LinkedHashMap<>();
            carrier.put("traceparent", config.incomingTraceparent());
            if (StringUtils.isNotBlank(config.incomingTracestate())) {
                carrier.put("tracestate", config.incomingTracestate());
            }
            Context extracted = W3C_PROPAGATOR.extract(base, carrier, MAP_GETTER);
            if (Span.fromContext(extracted).getSpanContext().isValid()) {
                parentCtx = extracted;
                parentSource = "env";
            }
        }
        attrs.put("parent.source", parentSource);

        Span span = tracer.spanBuilder(OtelNames.SPAN_INTERACTION)
            .setParent(parentCtx)
            .setAllAttributes(toAttributes(attrs))
            .startSpan();
        return new OtelSpanHandle(span, System.nanoTime(), true, true);
    }

    @Override
    public TelemetrySpan startSpan(
            String spanName,
            String spanType,
            Map<String, Object> attributes,
            TelemetryAgentContext agentContext) {
        if (tracer == null || StringUtils.isBlank(spanName)) {
            return TelemetrySpan.NOOP;
        }
        Map<String, Object> merged = commonAttributes(agentContext);
        if (StringUtils.isNotBlank(spanType)) {
            merged.put(OtelNames.ATTR_SPAN_TYPE, spanType);
        }
        String effectiveSession = effectiveSessionId(agentContext);
        if (agentContext != null && !agentContext.mainSession() && StringUtils.isNotBlank(agentContext.agentId())) {
            merged.put(OtelNames.ATTR_GEN_AI_CONVERSATION_ID, agentContext.agentId());
        } else if (StringUtils.isNotBlank(effectiveSession)) {
            merged.put(OtelNames.ATTR_GEN_AI_CONVERSATION_ID, effectiveSession);
        }
        stampAgentIds(merged, agentContext);
        if (attributes != null) {
            for (var entry : attributes.entrySet()) {
                if (entry.getKey() != null && entry.getValue() != null) {
                    merged.put(entry.getKey(), entry.getValue());
                }
            }
        }
        SpanBuilder builder = tracer.spanBuilder(spanName)
            .setParent(Context.current())
            .setAllAttributes(toAttributes(merged));
        return new OtelSpanHandle(builder.startSpan(), System.nanoTime(), false, true);
    }

    @Override
    public void recordSpan(String name, Map<String, String> attributes) {
        if (tracer == null) {
            return;
        }
        Map<String, Object> merged = commonAttributes(null);
        if (attributes != null) {
            merged.putAll(attributes);
        }
        Span span = tracer.spanBuilder(name)
            .setParent(Context.current())
            .setAllAttributes(toAttributes(merged))
            .startSpan();
        span.end();
    }

    @Override
    public String currentTraceparent() {
        Span active = Span.current();
        return formatTraceparent(active.getSpanContext());
    }

    @Override
    public TelemetrySpan currentSpan() {
        Span active = Span.current();
        if (!active.getSpanContext().isValid()) {
            return TelemetrySpan.NOOP;
        }
        return new OtelSpanHandle(active, 0L, false, false);
    }

    // ── Lifecycle: flush & shutdown ──────────────────────────────────────────

    @Override
    public void flush() {
        long timeoutMs = config.flushTimeoutMs();
        List<CompletableFuture<Boolean>> tasks = new ArrayList<>(3);
        if (meterProvider != null) {
            tasks.add(runBoundedSignalOp("metrics-flush", meterProvider::forceFlush, timeoutMs));
        }
        if (loggerProvider != null) {
            tasks.add(runBoundedSignalOp("logs-flush", loggerProvider::forceFlush, timeoutMs));
        }
        if (tracerProvider != null) {
            tasks.add(runBoundedSignalOp("traces-flush", tracerProvider::forceFlush, timeoutMs));
        }
        awaitBoundedSignalOps(tasks, timeoutMs);
    }

    @Override
    public void shutdown() {
        if (!shutdownDone.compareAndSet(false, true)) {
            return;
        }
        long timeoutMs = config.shutdownTimeoutMs();
        List<CompletableFuture<Boolean>> tasks = new ArrayList<>(3);
        if (meterProvider != null) {
            tasks.add(runBoundedSignalOp("metrics-shutdown", meterProvider::shutdown, timeoutMs));
        }
        if (loggerProvider != null) {
            tasks.add(runBoundedSignalOp("logs-shutdown", loggerProvider::shutdown, timeoutMs));
        }
        if (tracerProvider != null) {
            tasks.add(runBoundedSignalOp("traces-shutdown", tracerProvider::shutdown, timeoutMs));
        }
        if (tasks.isEmpty()) {
            return;
        }
        if (!awaitBoundedSignalOps(tasks, timeoutMs)) {
            log.warn("[3P telemetry] OpenTelemetry shutdown timed out after {}ms "
                + "(override with CLAUDE_CODE_OTEL_SHUTDOWN_TIMEOUT_MS)", timeoutMs);
        }
    }

    /**
     * Runs an OpenTelemetry provider flush/shutdown off the calling thread because
     * {@code PeriodicMetricReader.shutdown()} synchronously blocks up to 15s on internal
     * flush/worker joins before returning a {@link CompletableResultCode}, bypassing the
     * configured timeout if called inline.
     */
    private static CompletableFuture<Boolean> runBoundedSignalOp(
            String name, Supplier<CompletableResultCode> op, long timeoutMs) {
        CompletableFuture<Boolean> result = new CompletableFuture<>();
        Thread.ofVirtual().name("otel-" + name).start(() -> {
            try {
                CompletableResultCode code = op.get();
                if (code == null) {
                    result.complete(true);
                    return;
                }
                result.complete(code.join(timeoutMs, TimeUnit.MILLISECONDS).isDone());
            } catch (Throwable t) {
                log.debug("[3P telemetry] OpenTelemetry {} failed: {}", name, t.getMessage());
                result.complete(true);
            }
        });
        return result;
    }

    private static boolean awaitBoundedSignalOps(List<CompletableFuture<Boolean>> tasks, long timeoutMs) {
        if (tasks.isEmpty()) {
            return true;
        }
        CompletableFuture<Void> all = CompletableFuture.allOf(tasks.toArray(CompletableFuture[]::new));
        try {
            all.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException _) {
            return false;
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            return false;
        } catch (ExecutionException e) {
            log.debug("[3P telemetry] OpenTelemetry lifecycle op failed: {}", e.getMessage());
        }
        return tasks.stream().allMatch(f -> f.getNow(false));
    }

    // ── Exporter factories ───────────────────────────────────────────────────

    private MetricReader buildMetricReader(OtelTelemetryConfig.ExporterSpec spec) {
        return switch (spec.kind()) {
            case CONSOLE -> PeriodicMetricReader.builder(LoggingMetricExporter.create())
                .setInterval(config.metricExportIntervalMs(), TimeUnit.MILLISECONDS)
                .build();
            case FILE -> {
                Path dir = spec.fileDirOverride() != null ? spec.fileDirOverride() : config.fileDirectory();
                MetricExporter exporter = OtlpJsonlFileExporters.metrics(
                    dir, config.fileMaxBytes(), config.fileMaxBackups(),
                    config.aggregationTemporalitySelector());
                yield PeriodicMetricReader.builder(exporter)
                    .setInterval(config.metricExportIntervalMs(), TimeUnit.MILLISECONDS)
                    .build();
            }
            case OTLP -> {
                MetricExporter exporter = buildOtlpMetricExporter(config.metricsOtlp());
                yield exporter != null
                    ? PeriodicMetricReader.builder(exporter)
                        .setInterval(config.metricExportIntervalMs(), TimeUnit.MILLISECONDS)
                        .build()
                    : null;
            }
            case PROMETHEUS -> {
                try {
                    PrometheusMetricsExporter prom = new PrometheusMetricsExporter(
                        config.prometheusHost(), config.prometheusPort());
                    long scrapeRefresh = Math.min(config.metricExportIntervalMs(), 5_000L);
                    PeriodicMetricReader reader = PeriodicMetricReader.builder(prom)
                        .setInterval(scrapeRefresh, TimeUnit.MILLISECONDS)
                        .build();
                    prometheusBindings.add(new PrometheusBinding(prom, reader));
                    yield reader;
                } catch (IOException e) {
                    log.warn("[3P telemetry] Failed starting Prometheus metrics endpoint on {}:{}: {}",
                        config.prometheusHost(), config.prometheusPort(), e.getMessage());
                    yield null;
                }
            }
        };
    }

    private List<LogRecordExporter> buildLogExporters() {
        List<LogRecordExporter> exporters = new ArrayList<>();
        for (OtelTelemetryConfig.ExporterSpec spec : config.logExporters()) {
            switch (spec.kind()) {
                case CONSOLE -> exporters.add(SystemOutLogRecordExporter.create());
                case FILE -> {
                    Path dir = spec.fileDirOverride() != null ? spec.fileDirOverride() : config.fileDirectory();
                    exporters.add(OtlpJsonlFileExporters.logs(dir, config.fileMaxBytes(), config.fileMaxBackups()));
                }
                case OTLP -> {
                    LogRecordExporter exporter = buildOtlpLogExporter(config.logsOtlp());
                    if (exporter != null) {
                        exporters.add(exporter);
                    }
                }
                case PROMETHEUS -> { /* not applicable to logs */ }
            }
        }
        return exporters;
    }

    private List<SpanExporter> buildSpanExporters() {
        List<SpanExporter> exporters = new ArrayList<>();
        for (OtelTelemetryConfig.ExporterSpec spec : config.traceExporters()) {
            switch (spec.kind()) {
                case CONSOLE -> exporters.add(LoggingSpanExporter.create());
                case FILE -> {
                    Path dir = spec.fileDirOverride() != null ? spec.fileDirOverride() : config.fileDirectory();
                    exporters.add(OtlpJsonlFileExporters.traces(dir, config.fileMaxBytes(), config.fileMaxBackups()));
                }
                case OTLP -> {
                    SpanExporter exporter = buildOtlpSpanExporter(config.tracesOtlp());
                    if (exporter != null) {
                        exporters.add(exporter);
                    }
                }
                case PROMETHEUS -> { /* not applicable to traces */ }
            }
        }
        return exporters;
    }

    private MetricExporter buildOtlpMetricExporter(OtelTelemetryConfig.SignalOtlpConfig otlp) {
        Supplier<Map<String, String>> headers = mergedHeadersSupplier(otlp.headers());
        return switch (otlp.protocol()) {
            case "grpc" -> {
                var builder = OtlpGrpcMetricExporter.builder()
                    .setEndpoint(otlp.endpoint())
                    .setHeaders(headers)
                    .setTimeout(otlp.timeoutMs(), TimeUnit.MILLISECONDS)
                    .setAggregationTemporalitySelector(config.aggregationTemporalitySelector());
                if (StringUtils.isNotBlank(otlp.compression()) && !Strings.CI.equals("none", otlp.compression())) {
                    builder.setCompression(otlp.compression());
                }
                applyGrpcTls(otlp, builder::setTrustedCertificates, builder::setClientTls);
                yield builder.build();
            }
            case "http/protobuf" -> {
                var builder = OtlpHttpMetricExporter.builder()
                    .setEndpoint(otlp.endpoint())
                    .setHeaders(headers)
                    .setTimeout(otlp.timeoutMs(), TimeUnit.MILLISECONDS)
                    .setAggregationTemporalitySelector(config.aggregationTemporalitySelector());
                if (StringUtils.isNotBlank(otlp.compression()) && !Strings.CI.equals("none", otlp.compression())) {
                    builder.setCompression(otlp.compression());
                }
                applyHttpTls(otlp, builder::setTrustedCertificates, builder::setClientTls);
                yield builder.build();
            }
            case "http/json" -> OtlpHttpJsonExporters.metrics(
                otlp, headers, config.aggregationTemporalitySelector());
            default -> {
                log.warn("[3P telemetry] Unknown OTLP metrics protocol: {}", otlp.protocol());
                yield null;
            }
        };
    }

    private LogRecordExporter buildOtlpLogExporter(OtelTelemetryConfig.SignalOtlpConfig otlp) {
        Supplier<Map<String, String>> headers = mergedHeadersSupplier(otlp.headers());
        return switch (otlp.protocol()) {
            case "grpc" -> {
                var builder = OtlpGrpcLogRecordExporter.builder()
                    .setEndpoint(otlp.endpoint())
                    .setHeaders(headers)
                    .setTimeout(otlp.timeoutMs(), TimeUnit.MILLISECONDS);
                if (StringUtils.isNotBlank(otlp.compression()) && !Strings.CI.equals("none", otlp.compression())) {
                    builder.setCompression(otlp.compression());
                }
                applyGrpcTls(otlp, builder::setTrustedCertificates, builder::setClientTls);
                yield builder.build();
            }
            case "http/protobuf" -> {
                var builder = OtlpHttpLogRecordExporter.builder()
                    .setEndpoint(otlp.endpoint())
                    .setHeaders(headers)
                    .setTimeout(otlp.timeoutMs(), TimeUnit.MILLISECONDS);
                if (StringUtils.isNotBlank(otlp.compression()) && !Strings.CI.equals("none", otlp.compression())) {
                    builder.setCompression(otlp.compression());
                }
                applyHttpTls(otlp, builder::setTrustedCertificates, builder::setClientTls);
                yield builder.build();
            }
            case "http/json" -> OtlpHttpJsonExporters.logs(otlp, headers);
            default -> {
                log.warn("[3P telemetry] Unknown OTLP logs protocol: {}", otlp.protocol());
                yield null;
            }
        };
    }

    private SpanExporter buildOtlpSpanExporter(OtelTelemetryConfig.SignalOtlpConfig otlp) {
        Supplier<Map<String, String>> headers = mergedHeadersSupplier(otlp.headers());
        return switch (otlp.protocol()) {
            case "grpc" -> {
                var builder = OtlpGrpcSpanExporter.builder()
                    .setEndpoint(otlp.endpoint())
                    .setHeaders(headers)
                    .setTimeout(otlp.timeoutMs(), TimeUnit.MILLISECONDS);
                if (StringUtils.isNotBlank(otlp.compression()) && !Strings.CI.equals("none", otlp.compression())) {
                    builder.setCompression(otlp.compression());
                }
                applyGrpcTls(otlp, builder::setTrustedCertificates, builder::setClientTls);
                yield builder.build();
            }
            case "http/protobuf" -> {
                var builder = OtlpHttpSpanExporter.builder()
                    .setEndpoint(otlp.endpoint())
                    .setHeaders(headers)
                    .setTimeout(otlp.timeoutMs(), TimeUnit.MILLISECONDS);
                if (StringUtils.isNotBlank(otlp.compression()) && !Strings.CI.equals("none", otlp.compression())) {
                    builder.setCompression(otlp.compression());
                }
                applyHttpTls(otlp, builder::setTrustedCertificates, builder::setClientTls);
                yield builder.build();
            }
            case "http/json" -> OtlpHttpJsonExporters.traces(otlp, headers);
            default -> {
                log.warn("[3P telemetry] Unknown OTLP traces protocol: {}", otlp.protocol());
                yield null;
            }
        };
    }

    private Supplier<Map<String, String>> mergedHeadersSupplier(Map<String, String> staticHeaders) {
        return () -> {
            Map<String, String> dynamic = headersHelper.isConfigured()
                ? headersHelper.resolveHeaders()
                : Map.of();
            if (dynamic.isEmpty()) {
                return staticHeaders;
            }
            Map<String, String> merged = new LinkedHashMap<>(staticHeaders);
            merged.putAll(dynamic);
            return merged;
        };
    }

    @FunctionalInterface
    private interface TrustedCertSetter {
        void set(byte[] pem);
    }

    @FunctionalInterface
    private interface ClientTlsSetter {
        void set(byte[] privateKeyPem, byte[] certificatePem);
    }

    private static void applyGrpcTls(
            OtelTelemetryConfig.SignalOtlpConfig otlp,
            TrustedCertSetter trustedSetter,
            ClientTlsSetter clientTlsSetter) {
        applyHttpTls(otlp, trustedSetter, clientTlsSetter);
    }

    private static void applyHttpTls(
            OtelTelemetryConfig.SignalOtlpConfig otlp,
            TrustedCertSetter trustedSetter,
            ClientTlsSetter clientTlsSetter) {
        if (otlp.trustedCertPath() != null && Files.isRegularFile(otlp.trustedCertPath())) {
            try {
                trustedSetter.set(Files.readAllBytes(otlp.trustedCertPath()));
            } catch (IOException e) {
                log.warn("[3P telemetry] Failed reading OTLP trusted cert {}: {}",
                    otlp.trustedCertPath(), e.getMessage());
            }
        }
        if (otlp.clientCertPath() != null && otlp.clientKeyPath() != null
                && Files.isRegularFile(otlp.clientCertPath())
                && Files.isRegularFile(otlp.clientKeyPath())) {
            try {
                clientTlsSetter.set(
                    Files.readAllBytes(otlp.clientKeyPath()),
                    Files.readAllBytes(otlp.clientCertPath()));
            } catch (IOException e) {
                log.warn("[3P telemetry] Failed reading OTLP client TLS cert/key: {}", e.getMessage());
            }
        }
    }

    // ── Attribute & Context helpers ──────────────────────────────────────────

    private Map<String, Object> commonAttributes(TelemetryAgentContext agentContext) {
        return OtelResourceBuilder.buildCommonAttributes(
            config, env, localUserId, effectiveSessionId(agentContext), entrypoint, vcsAttributes);
    }

    private String effectiveSessionId(TelemetryAgentContext agentContext) {
        if (agentContext != null && StringUtils.isNotBlank(agentContext.sessionId())) {
            return agentContext.sessionId();
        }
        String scopedSession = TelemetryBridge.currentSessionId();
        if (StringUtils.isNotBlank(scopedSession)) {
            return scopedSession;
        }
        return sessionId;
    }

    private String effectivePromptId(TelemetryAgentContext agentContext) {
        if (agentContext != null && StringUtils.isNotBlank(agentContext.promptId())) {
            return agentContext.promptId();
        }
        String scopedPrompt = TelemetryBridge.currentPromptId();
        if (StringUtils.isNotBlank(scopedPrompt)) {
            return scopedPrompt;
        }
        return currentPromptId;
    }

    private static void stampAgentIds(Map<String, Object> target, TelemetryAgentContext agentContext) {
        if (agentContext == null || agentContext.mainSession()) {
            return;
        }
        if (StringUtils.isNotBlank(agentContext.agentId())) {
            target.put(OtelNames.ATTR_AGENT_ID, agentContext.agentId());
        }
        if (StringUtils.isNotBlank(agentContext.parentAgentId())) {
            target.put(OtelNames.ATTR_PARENT_AGENT_ID, agentContext.parentAgentId());
        }
    }

    private Context resolveEventContext() {
        Context current = Context.current();
        if (Span.fromContext(current).getSpanContext().isValid()) {
            return current;
        }
        if (StringUtils.isNotBlank(config.incomingTraceparent())) {
            Map<String, String> carrier = new LinkedHashMap<>();
            carrier.put("traceparent", config.incomingTraceparent());
            if (StringUtils.isNotBlank(config.incomingTracestate())) {
                carrier.put("tracestate", config.incomingTracestate());
            }
            Context extracted = W3C_PROPAGATOR.extract(current, carrier, MAP_GETTER);
            if (Span.fromContext(extracted).getSpanContext().isValid()) {
                return extracted;
            }
        }
        return current;
    }

    private Attributes toAttributes(Map<String, Object> map) {
        if (map == null || map.isEmpty()) {
            return Attributes.empty();
        }
        AttributesBuilder builder = Attributes.builder();
        for (var entry : map.entrySet()) {
            String key = entry.getKey();
            Object val = entry.getValue();
            if (StringUtils.isBlank(key) || val == null) {
                continue;
            }
            putTypedAttribute(builder, key, val);
        }
        return builder.build();
    }

    private void putTypedAttribute(AttributesBuilder builder, String key, Object val) {
        if (val instanceof String s) {
            builder.put(AttributeKey.stringKey(key), config.contentPolicy().truncate(s).content());
        } else if (val instanceof Long l) {
            builder.put(AttributeKey.longKey(key), l);
        } else if (val instanceof Integer i) {
            builder.put(AttributeKey.longKey(key), i.longValue());
        } else if (val instanceof Double d) {
            builder.put(AttributeKey.doubleKey(key), d);
        } else if (val instanceof Float f) {
            builder.put(AttributeKey.doubleKey(key), f.doubleValue());
        } else if (val instanceof Boolean b) {
            builder.put(AttributeKey.booleanKey(key), b);
        } else if (val instanceof List<?> list) {
            List<String> strings = new ArrayList<>(list.size());
            for (Object item : list) {
                if (item != null) {
                    strings.add(config.contentPolicy().truncate(String.valueOf(item)).content());
                }
            }
            builder.put(AttributeKey.stringArrayKey(key), strings);
        } else {
            builder.put(AttributeKey.stringKey(key),
                config.contentPolicy().truncate(String.valueOf(val)).content());
        }
    }

    private static Severity parseSeverity(String level) {
        if (StringUtils.isBlank(level)) {
            return Severity.INFO;
        }
        return switch (level.trim().toUpperCase(Locale.ROOT)) {
            case "TRACE" -> Severity.TRACE;
            case "DEBUG" -> Severity.DEBUG;
            case "WARN", "WARNING" -> Severity.WARN;
            case "ERROR" -> Severity.ERROR;
            case "FATAL" -> Severity.FATAL;
            default -> Severity.INFO;
        };
    }

    private static String formatTraceparent(SpanContext sc) {
        if (sc == null || !sc.isValid()) {
            return null;
        }
        return "00-" + sc.getTraceId() + "-" + sc.getSpanId() + "-" + sc.getTraceFlags().asHex();
    }

    private final class OtelSpanHandle implements TelemetrySpan {
        private final Span span;
        private final long startNanos;
        private final boolean interactionSpan;
        private final boolean owned;
        private final AtomicBoolean ended = new AtomicBoolean(false);

        private OtelSpanHandle(Span span, long startNanos, boolean interactionSpan, boolean owned) {
            this.span = span;
            this.startNanos = startNanos;
            this.interactionSpan = interactionSpan;
            this.owned = owned;
        }

        @Override
        public TelemetrySpan.Scope makeCurrent() {
            var otelScope = span.makeCurrent();
            return otelScope::close;
        }

        @Override
        public TelemetrySpan setAttribute(String key, String value) {
            if (StringUtils.isNotBlank(key) && value != null) {
                span.setAttribute(key, config.contentPolicy().truncate(value).content());
            }
            return this;
        }

        @Override
        public TelemetrySpan setAttribute(String key, long value) {
            if (StringUtils.isNotBlank(key)) {
                span.setAttribute(key, value);
            }
            return this;
        }

        @Override
        public TelemetrySpan setAttribute(String key, double value) {
            if (StringUtils.isNotBlank(key)) {
                span.setAttribute(key, value);
            }
            return this;
        }

        @Override
        public TelemetrySpan setAttribute(String key, boolean value) {
            if (StringUtils.isNotBlank(key)) {
                span.setAttribute(key, value);
            }
            return this;
        }

        @Override
        public TelemetrySpan setAttribute(String key, List<String> values) {
            if (StringUtils.isNotBlank(key) && values != null) {
                span.setAttribute(AttributeKey.stringArrayKey(key), values);
            }
            return this;
        }

        @Override
        public TelemetrySpan setAttributes(Map<String, Object> attributes) {
            if (attributes != null && !attributes.isEmpty()) {
                span.setAllAttributes(toAttributes(attributes));
            }
            return this;
        }

        @Override
        public TelemetrySpan addEvent(String name, Map<String, Object> attributes) {
            if (StringUtils.isNotBlank(name)) {
                span.addEvent(name, toAttributes(attributes));
            }
            return this;
        }

        @Override
        public TelemetrySpan setStatusError(String message) {
            span.setStatus(StatusCode.ERROR, message != null ? message : "");
            return this;
        }

        @Override
        public TelemetrySpan recordException(Throwable throwable) {
            if (throwable != null) {
                span.recordException(throwable);
            }
            return this;
        }

        @Override
        public String traceparent() {
            return formatTraceparent(span.getSpanContext());
        }

        @Override
        public String traceId() {
            return span.getSpanContext().isValid() ? span.getSpanContext().getTraceId() : null;
        }

        @Override
        public String spanId() {
            return span.getSpanContext().isValid() ? span.getSpanContext().getSpanId() : null;
        }

        @Override
        public boolean isRecording() {
            return span.isRecording();
        }

        @Override
        public void end() {
            if (!owned || !ended.compareAndSet(false, true)) {
                return;
            }
            if (interactionSpan) {
                long durationMs = Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
                span.setAttribute("interaction.duration_ms", durationMs);
            }
            span.end();
        }
    }
}
