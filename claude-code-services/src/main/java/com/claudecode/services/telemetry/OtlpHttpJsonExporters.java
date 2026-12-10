package com.claudecode.services.telemetry;

import com.claudecode.http.SharedHttpClient;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.logs.data.LogRecordData;
import io.opentelemetry.sdk.logs.export.LogRecordExporter;
import io.opentelemetry.sdk.metrics.InstrumentType;
import io.opentelemetry.sdk.metrics.data.AggregationTemporality;
import io.opentelemetry.sdk.metrics.data.MetricData;
import io.opentelemetry.sdk.metrics.export.AggregationTemporalitySelector;
import io.opentelemetry.sdk.metrics.export.MetricExporter;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Collection;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import java.util.zip.GZIPOutputStream;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import org.apache.commons.lang3.Strings;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * OTLP HTTP/JSON exporters ({@code OTEL_EXPORTER_OTLP_PROTOCOL=http/json}) backed by OkHttp and
 * {@link OtlpJsonSerializer}, supporting gzip compression and dynamic {@code otelHeadersHelper}
 * header refresh.
 */
final class OtlpHttpJsonExporters {

    private static final Logger log = LoggerFactory.getLogger(OtlpHttpJsonExporters.class);
    private static final MediaType JSON = MediaType.get("application/json; charset=utf-8");

    private OtlpHttpJsonExporters() {}

    static LogRecordExporter logs(
            OtelTelemetryConfig.SignalOtlpConfig config, Supplier<Map<String, String>> headersSupplier) {
        HttpJsonSender sender = new HttpJsonSender("logs", config, headersSupplier);
        return new LogRecordExporter() {
            @Override
            public CompletableResultCode export(Collection<LogRecordData> logs) {
                if (logs == null || logs.isEmpty()) {
                    return CompletableResultCode.ofSuccess();
                }
                return sender.send(() -> OtlpJsonSerializer.serializeLogs(logs));
            }

            @Override public CompletableResultCode flush() { return CompletableResultCode.ofSuccess(); }
            @Override public CompletableResultCode shutdown() { sender.shutdown(); return CompletableResultCode.ofSuccess(); }
        };
    }

    static MetricExporter metrics(
            OtelTelemetryConfig.SignalOtlpConfig config,
            Supplier<Map<String, String>> headersSupplier,
            AggregationTemporalitySelector temporalitySelector) {
        HttpJsonSender sender = new HttpJsonSender("metrics", config, headersSupplier);
        AggregationTemporalitySelector selector = temporalitySelector != null
            ? temporalitySelector
            : AggregationTemporalitySelector.deltaPreferred();
        return new MetricExporter() {
            @Override
            public AggregationTemporality getAggregationTemporality(InstrumentType instrumentType) {
                return selector.getAggregationTemporality(instrumentType);
            }

            @Override
            public CompletableResultCode export(Collection<MetricData> metrics) {
                if (metrics == null || metrics.isEmpty()) {
                    return CompletableResultCode.ofSuccess();
                }
                return sender.send(() -> OtlpJsonSerializer.serializeMetrics(metrics));
            }

            @Override public CompletableResultCode flush() { return CompletableResultCode.ofSuccess(); }
            @Override public CompletableResultCode shutdown() { sender.shutdown(); return CompletableResultCode.ofSuccess(); }
        };
    }

    static SpanExporter traces(
            OtelTelemetryConfig.SignalOtlpConfig config, Supplier<Map<String, String>> headersSupplier) {
        HttpJsonSender sender = new HttpJsonSender("traces", config, headersSupplier);
        return new SpanExporter() {
            @Override
            public CompletableResultCode export(Collection<SpanData> spans) {
                if (spans == null || spans.isEmpty()) {
                    return CompletableResultCode.ofSuccess();
                }
                return sender.send(() -> OtlpJsonSerializer.serializeTraces(spans));
            }

            @Override public CompletableResultCode flush() { return CompletableResultCode.ofSuccess(); }
            @Override public CompletableResultCode shutdown() { sender.shutdown(); return CompletableResultCode.ofSuccess(); }
        };
    }

    @FunctionalInterface
    private interface PayloadSupplier {
        String get() throws IOException;
    }

    private static final class HttpJsonSender {
        private final String signal;
        private final String endpoint;
        private final boolean gzip;
        private final Supplier<Map<String, String>> headersSupplier;
        private final OkHttpClient client;
        private final AtomicBoolean closed = new AtomicBoolean(false);
        private final AtomicBoolean firstExportLogged = new AtomicBoolean(false);

        private HttpJsonSender(
                String signal,
                OtelTelemetryConfig.SignalOtlpConfig config,
                Supplier<Map<String, String>> headersSupplier) {
            this.signal = signal;
            this.endpoint = config.endpoint();
            this.gzip = Strings.CI.equals("gzip", config.compression());
            this.headersSupplier = headersSupplier;
            Duration timeout = Duration.ofMillis(Math.max(1_000L, config.timeoutMs()));
            this.client = SharedHttpClient.shared().newBuilder()
                .connectTimeout(timeout)
                .readTimeout(timeout)
                .writeTimeout(timeout)
                .callTimeout(timeout)
                .build();
        }

        CompletableResultCode send(PayloadSupplier payloadSupplier) {
            if (closed.get()) {
                return CompletableResultCode.ofFailure();
            }
            try {
                byte[] payload = payloadSupplier.get().getBytes(StandardCharsets.UTF_8);
                if (gzip) {
                    payload = compressGzip(payload);
                }
                Request.Builder reqBuilder = new Request.Builder()
                    .url(endpoint)
                    .post(RequestBody.create(payload, JSON));
                if (gzip) {
                    reqBuilder.header("Content-Encoding", "gzip");
                }
                Map<String, String> headers = headersSupplier.get();
                if (headers != null) {
                    headers.forEach(reqBuilder::header);
                }
                try (Response response = client.newCall(reqBuilder.build()).execute()) {
                    boolean ok = response.isSuccessful();
                    if (firstExportLogged.compareAndSet(false, true)) {
                        log.debug("[3P telemetry] First {} http/json export: {}",
                            signal, ok ? "SUCCESS" : "FAILED (HTTP " + response.code() + ")");
                    }
                    if (!ok) {
                        log.warn("[3P telemetry] OTLP http/json {} export failed: HTTP {}",
                            signal, response.code());
                    }
                    return ok ? CompletableResultCode.ofSuccess() : CompletableResultCode.ofFailure();
                }
            } catch (Exception e) {
                if (firstExportLogged.compareAndSet(false, true)) {
                    log.debug("[3P telemetry] First {} http/json export: FAILED ({})",
                        signal, e.getMessage());
                }
                log.warn("[3P telemetry] OTLP http/json {} export failed: {}", signal, e.getMessage());
                return CompletableResultCode.ofFailure();
            }
        }

        void shutdown() {
            closed.set(true);
        }

        private static byte[] compressGzip(byte[] raw) throws IOException {
            ByteArrayOutputStream out = new ByteArrayOutputStream(raw.length);
            try (GZIPOutputStream gz = new GZIPOutputStream(out)) {
                gz.write(raw);
            }
            return out.toByteArray();
        }
    }
}
