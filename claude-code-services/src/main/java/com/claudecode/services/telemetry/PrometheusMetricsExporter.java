package com.claudecode.services.telemetry;

import com.sun.net.httpserver.HttpServer;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.metrics.InstrumentType;
import io.opentelemetry.sdk.metrics.data.AggregationTemporality;
import io.opentelemetry.sdk.metrics.data.DoublePointData;
import io.opentelemetry.sdk.metrics.data.LongPointData;
import io.opentelemetry.sdk.metrics.data.MetricData;
import io.opentelemetry.sdk.metrics.export.MetricExporter;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Lightweight Prometheus scrape endpoint exporter ({@code OTEL_METRICS_EXPORTER=prometheus}),
 * serving {@code /metrics} in Prometheus text exposition format on
 * {@code OTEL_EXPORTER_PROMETHEUS_HOST}:{@code OTEL_EXPORTER_PROMETHEUS_PORT}.
 */
final class PrometheusMetricsExporter implements MetricExporter {

    private static final Logger log = LoggerFactory.getLogger(PrometheusMetricsExporter.class);
    private static final String CONTENT_TYPE = "text/plain; version=0.0.4; charset=utf-8";

    private final Map<String, MetricData> latestMetrics = new ConcurrentHashMap<>();
    private final HttpServer server;
    private volatile Runnable onScrape;

    PrometheusMetricsExporter(String host, int port) throws IOException {
        HttpServer httpServer = HttpServer.create(new InetSocketAddress(host, port), 0);
        httpServer.createContext("/metrics", exchange -> {
            Runnable refresh = onScrape;
            if (refresh != null) {
                try {
                    refresh.run();
                } catch (Exception _) {
                    // Serve the latest available snapshot even if flush fails.
                }
            }
            byte[] body = renderPrometheusText().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", CONTENT_TYPE);
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        httpServer.start();
        this.server = httpServer;
        log.debug("[3P telemetry] Prometheus metrics endpoint listening on http://{}:{}/metrics",
            host, httpServer.getAddress().getPort());
    }

    void setOnScrape(Runnable onScrape) {
        this.onScrape = onScrape;
    }

    int boundPort() {
        return server.getAddress().getPort();
    }

    @Override
    public AggregationTemporality getAggregationTemporality(InstrumentType instrumentType) {
        return AggregationTemporality.CUMULATIVE;
    }

    @Override
    public CompletableResultCode export(Collection<MetricData> metrics) {
        if (metrics != null) {
            for (MetricData m : metrics) {
                latestMetrics.put(m.getName(), m);
            }
        }
        return CompletableResultCode.ofSuccess();
    }

    @Override
    public CompletableResultCode flush() {
        return CompletableResultCode.ofSuccess();
    }

    @Override
    public CompletableResultCode shutdown() {
        server.stop(0);
        return CompletableResultCode.ofSuccess();
    }

    String renderPrometheusText() {
        StringBuilder sb = new StringBuilder();
        Map<String, MetricData> snapshot = new LinkedHashMap<>(latestMetrics);
        for (MetricData m : snapshot.values()) {
            String promName = sanitizeMetricName(m.getName());
            if (StringUtils.isNotBlank(m.getDescription())) {
                sb.append("# HELP ").append(promName).append(' ')
                    .append(escapeHelp(m.getDescription())).append('\n');
            }
            String promType = switch (m.getType()) {
                case LONG_SUM, DOUBLE_SUM -> "counter";
                case LONG_GAUGE, DOUBLE_GAUGE -> "gauge";
                case HISTOGRAM -> "histogram";
                default -> "untyped";
            };
            sb.append("# TYPE ").append(promName).append(' ').append(promType).append('\n');
            switch (m.getType()) {
                case LONG_SUM -> {
                    for (LongPointData p : m.getLongSumData().getPoints()) {
                        appendSample(sb, promName, p.getAttributes(), Long.toString(p.getValue()));
                    }
                }
                case DOUBLE_SUM -> {
                    for (DoublePointData p : m.getDoubleSumData().getPoints()) {
                        appendSample(sb, promName, p.getAttributes(), Double.toString(p.getValue()));
                    }
                }
                case LONG_GAUGE -> {
                    for (LongPointData p : m.getLongGaugeData().getPoints()) {
                        appendSample(sb, promName, p.getAttributes(), Long.toString(p.getValue()));
                    }
                }
                case DOUBLE_GAUGE -> {
                    for (DoublePointData p : m.getDoubleGaugeData().getPoints()) {
                        appendSample(sb, promName, p.getAttributes(), Double.toString(p.getValue()));
                    }
                }
                default -> {
                    // Counter/gauge instruments cover all claude_code.* metrics.
                }
            }
        }
        return sb.toString();
    }

    private static void appendSample(StringBuilder sb, String name, Attributes attrs, String value) {
        sb.append(name);
        if (attrs != null && !attrs.isEmpty()) {
            sb.append('{');
            boolean[] first = {true};
            attrs.forEach((key, val) -> {
                if (!first[0]) {
                    sb.append(',');
                }
                first[0] = false;
                sb.append(sanitizeLabelName(key.getKey()))
                    .append("=\"")
                    .append(escapeLabelValue(String.valueOf(val)))
                    .append('"');
            });
            sb.append('}');
        }
        sb.append(' ').append(value).append('\n');
    }

    private static String sanitizeMetricName(String name) {
        StringBuilder sb = new StringBuilder(name.length());
        for (int i = 0; i < name.length(); i++) {
            char ch = name.charAt(i);
            boolean valid = (ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z')
                || (ch >= '0' && ch <= '9') || ch == '_' || ch == ':';
            sb.append(valid ? ch : '_');
        }
        return sb.toString();
    }

    private static String sanitizeLabelName(String name) {
        StringBuilder sb = new StringBuilder(name.length());
        for (int i = 0; i < name.length(); i++) {
            char ch = name.charAt(i);
            boolean valid = (ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z')
                || (ch >= '0' && ch <= '9') || ch == '_';
            sb.append(valid ? ch : '_');
        }
        return sb.toString();
    }

    private static String escapeHelp(String text) {
        return text.replace("\\", "\\\\").replace("\n", "\\n");
    }

    private static String escapeLabelValue(String text) {
        return text.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n");
    }
}
