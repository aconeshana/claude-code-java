package com.claudecode.services.telemetry;

import com.claudecode.core.serialization.JsonUtils;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.AttributeType;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.common.KeyValue;
import io.opentelemetry.api.common.Value;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.sdk.common.InstrumentationScopeInfo;
import io.opentelemetry.sdk.logs.data.LogRecordData;
import io.opentelemetry.sdk.metrics.data.AggregationTemporality;
import io.opentelemetry.sdk.metrics.data.DoublePointData;
import io.opentelemetry.sdk.metrics.data.HistogramPointData;
import io.opentelemetry.sdk.metrics.data.LongPointData;
import io.opentelemetry.sdk.metrics.data.MetricData;
import io.opentelemetry.sdk.metrics.data.SummaryPointData;
import io.opentelemetry.sdk.resources.Resource;
import io.opentelemetry.sdk.trace.data.EventData;
import io.opentelemetry.sdk.trace.data.LinkData;
import io.opentelemetry.sdk.trace.data.SpanData;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.apache.commons.lang3.StringUtils;

/**
 * Canonical OpenTelemetry OTLP/JSON v1 Protobuf-JSON serializer for Logs, Metrics, and Traces.
 *
 * <p>Produces spec-compliant {@code ExportLogsServiceRequest}, {@code ExportMetricsServiceRequest},
 * and {@code ExportTraceServiceRequest} JSON payloads usable directly by both:
 * <ul>
 *   <li>Local JSONL file exporters ({@link OtlpJsonlFileExporters}) for downstream log collectors
 *       (OpenTelemetry Collector {@code filelogreceiver}, FluentBit, Vector, Filebeat, Grafana Alloy)</li>
 *   <li>Remote OTLP HTTP/JSON exporters ({@link OtlpHttpJsonExporters}, {@code Content-Type: application/json})</li>
 * </ul>
 */
public final class OtlpJsonSerializer {

    private static final ObjectMapper MAPPER = JsonUtils.getMapper();

    private OtlpJsonSerializer() {}

    /** Serializes a batch of log records as an OTLP/JSON {@code ExportLogsServiceRequest}. */
    public static String serializeLogs(Collection<LogRecordData> records) throws IOException {
        ObjectNode root = MAPPER.createObjectNode();
        ArrayNode resourceLogs = root.putArray("resourceLogs");

        Map<Resource, Map<InstrumentationScopeInfo, List<LogRecordData>>> grouped = new LinkedHashMap<>();
        for (LogRecordData rec : records) {
            grouped
                .computeIfAbsent(rec.getResource(), _ -> new LinkedHashMap<>())
                .computeIfAbsent(rec.getInstrumentationScopeInfo(), _ -> new ArrayList<>())
                .add(rec);
        }

        for (var resEntry : grouped.entrySet()) {
            ObjectNode resLogNode = resourceLogs.addObject();
            resLogNode.set("resource", serializeResource(resEntry.getKey()));
            if (StringUtils.isNotBlank(resEntry.getKey().getSchemaUrl())) {
                resLogNode.put("schemaUrl", resEntry.getKey().getSchemaUrl());
            }
            ArrayNode scopeLogs = resLogNode.putArray("scopeLogs");
            for (var scopeEntry : resEntry.getValue().entrySet()) {
                ObjectNode scopeLogNode = scopeLogs.addObject();
                scopeLogNode.set("scope", serializeScope(scopeEntry.getKey()));
                if (StringUtils.isNotBlank(scopeEntry.getKey().getSchemaUrl())) {
                    scopeLogNode.put("schemaUrl", scopeEntry.getKey().getSchemaUrl());
                }
                ArrayNode logRecords = scopeLogNode.putArray("logRecords");
                for (LogRecordData rec : scopeEntry.getValue()) {
                    logRecords.add(serializeLogRecord(rec));
                }
            }
        }
        return MAPPER.writeValueAsString(root);
    }

    /** Serializes a batch of metrics as an OTLP/JSON {@code ExportMetricsServiceRequest}. */
    public static String serializeMetrics(Collection<MetricData> metrics) throws IOException {
        ObjectNode root = MAPPER.createObjectNode();
        ArrayNode resourceMetrics = root.putArray("resourceMetrics");

        Map<Resource, Map<InstrumentationScopeInfo, List<MetricData>>> grouped = new LinkedHashMap<>();
        for (MetricData m : metrics) {
            grouped
                .computeIfAbsent(m.getResource(), _ -> new LinkedHashMap<>())
                .computeIfAbsent(m.getInstrumentationScopeInfo(), _ -> new ArrayList<>())
                .add(m);
        }

        for (var resEntry : grouped.entrySet()) {
            ObjectNode resMetricNode = resourceMetrics.addObject();
            resMetricNode.set("resource", serializeResource(resEntry.getKey()));
            if (StringUtils.isNotBlank(resEntry.getKey().getSchemaUrl())) {
                resMetricNode.put("schemaUrl", resEntry.getKey().getSchemaUrl());
            }
            ArrayNode scopeMetrics = resMetricNode.putArray("scopeMetrics");
            for (var scopeEntry : resEntry.getValue().entrySet()) {
                ObjectNode scopeMetricNode = scopeMetrics.addObject();
                scopeMetricNode.set("scope", serializeScope(scopeEntry.getKey()));
                if (StringUtils.isNotBlank(scopeEntry.getKey().getSchemaUrl())) {
                    scopeMetricNode.put("schemaUrl", scopeEntry.getKey().getSchemaUrl());
                }
                ArrayNode metricsArr = scopeMetricNode.putArray("metrics");
                for (MetricData m : scopeEntry.getValue()) {
                    metricsArr.add(serializeMetric(m));
                }
            }
        }
        return MAPPER.writeValueAsString(root);
    }

    /** Serializes a batch of spans as an OTLP/JSON {@code ExportTraceServiceRequest}. */
    public static String serializeTraces(Collection<SpanData> spans) throws IOException {
        ObjectNode root = MAPPER.createObjectNode();
        ArrayNode resourceSpans = root.putArray("resourceSpans");

        Map<Resource, Map<InstrumentationScopeInfo, List<SpanData>>> grouped = new LinkedHashMap<>();
        for (SpanData span : spans) {
            grouped
                .computeIfAbsent(span.getResource(), _ -> new LinkedHashMap<>())
                .computeIfAbsent(span.getInstrumentationScopeInfo(), _ -> new ArrayList<>())
                .add(span);
        }

        for (var resEntry : grouped.entrySet()) {
            ObjectNode resSpanNode = resourceSpans.addObject();
            resSpanNode.set("resource", serializeResource(resEntry.getKey()));
            if (StringUtils.isNotBlank(resEntry.getKey().getSchemaUrl())) {
                resSpanNode.put("schemaUrl", resEntry.getKey().getSchemaUrl());
            }
            ArrayNode scopeSpans = resSpanNode.putArray("scopeSpans");
            for (var scopeEntry : resEntry.getValue().entrySet()) {
                ObjectNode scopeSpanNode = scopeSpans.addObject();
                scopeSpanNode.set("scope", serializeScope(scopeEntry.getKey()));
                if (StringUtils.isNotBlank(scopeEntry.getKey().getSchemaUrl())) {
                    scopeSpanNode.put("schemaUrl", scopeEntry.getKey().getSchemaUrl());
                }
                ArrayNode spansArr = scopeSpanNode.putArray("spans");
                for (SpanData span : scopeEntry.getValue()) {
                    spansArr.add(serializeSpan(span));
                }
            }
        }
        return MAPPER.writeValueAsString(root);
    }

    private static ObjectNode serializeLogRecord(LogRecordData rec) {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("timeUnixNano", Long.toUnsignedString(rec.getTimestampEpochNanos()));
        long observed = rec.getObservedTimestampEpochNanos();
        if (observed > 0L) {
            node.put("observedTimeUnixNano", Long.toUnsignedString(observed));
        }
        int sevNum = rec.getSeverity().getSeverityNumber();
        if (sevNum > 0) {
            node.put("severityNumber", sevNum);
        }
        if (StringUtils.isNotBlank(rec.getSeverityText())) {
            node.put("severityText", rec.getSeverityText());
        }
        Value<?> body = rec.getBodyValue();
        if (body != null) {
            node.set("body", serializeValue(body));
        }
        node.set("attributes", serializeAttributes(rec.getAttributes()));
        int dropped = Math.max(0, rec.getTotalAttributeCount() - rec.getAttributes().size());
        if (dropped > 0) {
            node.put("droppedAttributesCount", dropped);
        }
        SpanContext sc = rec.getSpanContext();
        if (sc != null && sc.isValid()) {
            node.put("traceId", sc.getTraceId());
            node.put("spanId", sc.getSpanId());
            node.put("flags", sc.getTraceFlags().asByte() & 0xFF);
        }
        return node;
    }

    private static ObjectNode serializeMetric(MetricData metric) {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("name", metric.getName());
        if (StringUtils.isNotEmpty(metric.getDescription())) {
            node.put("description", metric.getDescription());
        }
        if (StringUtils.isNotEmpty(metric.getUnit())) {
            node.put("unit", metric.getUnit());
        }
        switch (metric.getType()) {
            case LONG_SUM -> {
                var sum = metric.getLongSumData();
                ObjectNode sumNode = node.putObject("sum");
                ArrayNode pts = sumNode.putArray("dataPoints");
                for (LongPointData p : sum.getPoints()) {
                    pts.add(serializeLongPoint(p));
                }
                sumNode.put("aggregationTemporality", temporalityNumber(sum.getAggregationTemporality()));
                sumNode.put("isMonotonic", sum.isMonotonic());
            }
            case DOUBLE_SUM -> {
                var sum = metric.getDoubleSumData();
                ObjectNode sumNode = node.putObject("sum");
                ArrayNode pts = sumNode.putArray("dataPoints");
                for (DoublePointData p : sum.getPoints()) {
                    pts.add(serializeDoublePoint(p));
                }
                sumNode.put("aggregationTemporality", temporalityNumber(sum.getAggregationTemporality()));
                sumNode.put("isMonotonic", sum.isMonotonic());
            }
            case LONG_GAUGE -> {
                ObjectNode gaugeNode = node.putObject("gauge");
                ArrayNode pts = gaugeNode.putArray("dataPoints");
                for (LongPointData p : metric.getLongGaugeData().getPoints()) {
                    pts.add(serializeLongPoint(p));
                }
            }
            case DOUBLE_GAUGE -> {
                ObjectNode gaugeNode = node.putObject("gauge");
                ArrayNode pts = gaugeNode.putArray("dataPoints");
                for (DoublePointData p : metric.getDoubleGaugeData().getPoints()) {
                    pts.add(serializeDoublePoint(p));
                }
            }
            case HISTOGRAM -> {
                var hist = metric.getHistogramData();
                ObjectNode histNode = node.putObject("histogram");
                ArrayNode pts = histNode.putArray("dataPoints");
                for (HistogramPointData p : hist.getPoints()) {
                    ObjectNode pt = pts.addObject();
                    pt.set("attributes", serializeAttributes(p.getAttributes()));
                    pt.put("startTimeUnixNano", Long.toUnsignedString(p.getStartEpochNanos()));
                    pt.put("timeUnixNano", Long.toUnsignedString(p.getEpochNanos()));
                    pt.put("count", Long.toUnsignedString(p.getCount()));
                    pt.put("sum", p.getSum());
                    ArrayNode counts = pt.putArray("bucketCounts");
                    for (Long c : p.getCounts()) {
                        counts.add(Long.toUnsignedString(c));
                    }
                    ArrayNode bounds = pt.putArray("explicitBounds");
                    for (Double b : p.getBoundaries()) {
                        bounds.add(b);
                    }
                    if (p.hasMin()) {
                        pt.put("min", p.getMin());
                    }
                    if (p.hasMax()) {
                        pt.put("max", p.getMax());
                    }
                }
                histNode.put("aggregationTemporality", temporalityNumber(hist.getAggregationTemporality()));
            }
            case SUMMARY -> {
                ObjectNode summaryNode = node.putObject("summary");
                ArrayNode pts = summaryNode.putArray("dataPoints");
                for (SummaryPointData p : metric.getSummaryData().getPoints()) {
                    ObjectNode pt = pts.addObject();
                    pt.set("attributes", serializeAttributes(p.getAttributes()));
                    pt.put("startTimeUnixNano", Long.toUnsignedString(p.getStartEpochNanos()));
                    pt.put("timeUnixNano", Long.toUnsignedString(p.getEpochNanos()));
                    pt.put("count", Long.toUnsignedString(p.getCount()));
                    pt.put("sum", p.getSum());
                }
            }
            default -> {
                // Exponential histograms not currently emitted by claude_code metrics.
            }
        }
        return node;
    }

    private static ObjectNode serializeLongPoint(LongPointData p) {
        ObjectNode pt = MAPPER.createObjectNode();
        pt.set("attributes", serializeAttributes(p.getAttributes()));
        pt.put("startTimeUnixNano", Long.toUnsignedString(p.getStartEpochNanos()));
        pt.put("timeUnixNano", Long.toUnsignedString(p.getEpochNanos()));
        pt.put("asInt", Long.toString(p.getValue()));
        return pt;
    }

    private static ObjectNode serializeDoublePoint(DoublePointData p) {
        ObjectNode pt = MAPPER.createObjectNode();
        pt.set("attributes", serializeAttributes(p.getAttributes()));
        pt.put("startTimeUnixNano", Long.toUnsignedString(p.getStartEpochNanos()));
        pt.put("timeUnixNano", Long.toUnsignedString(p.getEpochNanos()));
        pt.put("asDouble", p.getValue());
        return pt;
    }

    private static ObjectNode serializeSpan(SpanData span) {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("traceId", span.getTraceId());
        node.put("spanId", span.getSpanId());
        if (span.getParentSpanContext().isValid()) {
            node.put("parentSpanId", span.getParentSpanId());
        }
        node.put("name", span.getName());
        node.put("kind", spanKindNumber(span.getKind()));
        node.put("startTimeUnixNano", Long.toUnsignedString(span.getStartEpochNanos()));
        node.put("endTimeUnixNano", Long.toUnsignedString(span.getEndEpochNanos()));
        node.set("attributes", serializeAttributes(span.getAttributes()));
        int droppedAttrs = Math.max(0, span.getTotalAttributeCount() - span.getAttributes().size());
        if (droppedAttrs > 0) {
            node.put("droppedAttributesCount", droppedAttrs);
        }
        if (!span.getEvents().isEmpty()) {
            ArrayNode events = node.putArray("events");
            for (EventData ev : span.getEvents()) {
                ObjectNode evNode = events.addObject();
                evNode.put("timeUnixNano", Long.toUnsignedString(ev.getEpochNanos()));
                evNode.put("name", ev.getName());
                evNode.set("attributes", serializeAttributes(ev.getAttributes()));
            }
        }
        if (!span.getLinks().isEmpty()) {
            ArrayNode links = node.putArray("links");
            for (LinkData link : span.getLinks()) {
                ObjectNode linkNode = links.addObject();
                linkNode.put("traceId", link.getSpanContext().getTraceId());
                linkNode.put("spanId", link.getSpanContext().getSpanId());
                linkNode.set("attributes", serializeAttributes(link.getAttributes()));
            }
        }
        ObjectNode status = node.putObject("status");
        status.put("code", statusCodeNumber(span.getStatus().getStatusCode()));
        if (StringUtils.isNotEmpty(span.getStatus().getDescription())) {
            status.put("message", span.getStatus().getDescription());
        }
        return node;
    }

    private static ObjectNode serializeResource(Resource resource) {
        ObjectNode node = MAPPER.createObjectNode();
        node.set("attributes", serializeAttributes(resource != null ? resource.getAttributes() : Attributes.empty()));
        return node;
    }

    private static ObjectNode serializeScope(InstrumentationScopeInfo scope) {
        ObjectNode node = MAPPER.createObjectNode();
        if (scope != null) {
            node.put("name", scope.getName());
            if (StringUtils.isNotEmpty(scope.getVersion())) {
                node.put("version", scope.getVersion());
            }
        }
        return node;
    }

    private static ArrayNode serializeAttributes(Attributes attributes) {
        ArrayNode arr = MAPPER.createArrayNode();
        if (attributes == null || attributes.isEmpty()) {
            return arr;
        }
        attributes.forEach((key, value) -> {
            ObjectNode kv = arr.addObject();
            kv.put("key", key.getKey());
            kv.set("value", serializeAttributeValue(key, value));
        });
        return arr;
    }

    @SuppressWarnings("unchecked")
    private static ObjectNode serializeAttributeValue(AttributeKey<?> key, Object value) {
        ObjectNode val = MAPPER.createObjectNode();
        if (value == null) {
            return val;
        }
        AttributeType type = key.getType();
        switch (type) {
            case STRING -> val.put("stringValue", (String) value);
            case BOOLEAN -> val.put("boolValue", (Boolean) value);
            case LONG -> val.put("intValue", Long.toString((Long) value));
            case DOUBLE -> val.put("doubleValue", (Double) value);
            case STRING_ARRAY -> {
                ArrayNode arr = val.putObject("arrayValue").putArray("values");
                for (String item : (List<String>) value) {
                    arr.addObject().put("stringValue", item);
                }
            }
            case BOOLEAN_ARRAY -> {
                ArrayNode arr = val.putObject("arrayValue").putArray("values");
                for (Boolean item : (List<Boolean>) value) {
                    arr.addObject().put("boolValue", item);
                }
            }
            case LONG_ARRAY -> {
                ArrayNode arr = val.putObject("arrayValue").putArray("values");
                for (Long item : (List<Long>) value) {
                    arr.addObject().put("intValue", Long.toString(item));
                }
            }
            case DOUBLE_ARRAY -> {
                ArrayNode arr = val.putObject("arrayValue").putArray("values");
                for (Double item : (List<Double>) value) {
                    arr.addObject().put("doubleValue", item);
                }
            }
            default -> val.put("stringValue", String.valueOf(value));
        }
        return val;
    }

    private static ObjectNode serializeValue(Value<?> value) {
        ObjectNode out = MAPPER.createObjectNode();
        if (value == null) {
            return out;
        }
        switch (value.getType()) {
            case STRING -> out.put("stringValue", (String) value.getValue());
            case BOOLEAN -> out.put("boolValue", (Boolean) value.getValue());
            case LONG -> out.put("intValue", Long.toString((Long) value.getValue()));
            case DOUBLE -> out.put("doubleValue", (Double) value.getValue());
            case ARRAY -> {
                ArrayNode arr = out.putObject("arrayValue").putArray("values");
                @SuppressWarnings("unchecked")
                List<Value<?>> items = (List<Value<?>>) value.getValue();
                for (Value<?> item : items) {
                    arr.add(serializeValue(item));
                }
            }
            case KEY_VALUE_LIST -> {
                ArrayNode arr = out.putObject("kvlistValue").putArray("values");
                @SuppressWarnings("unchecked")
                List<KeyValue> kvs = (List<KeyValue>) value.getValue();
                for (var kv : kvs) {
                    ObjectNode entry = arr.addObject();
                    entry.put("key", kv.getKey());
                    entry.set("value", serializeValue(kv.getValue()));
                }
            }
            default -> out.put("stringValue", value.asString());
        }
        return out;
    }

    private static int temporalityNumber(AggregationTemporality temporality) {
        return temporality == AggregationTemporality.DELTA ? 1 : 2;
    }

    private static int spanKindNumber(SpanKind kind) {
        return switch (kind) {
            case INTERNAL -> 1;
            case SERVER -> 2;
            case CLIENT -> 3;
            case PRODUCER -> 4;
            case CONSUMER -> 5;
        };
    }

    private static int statusCodeNumber(StatusCode code) {
        return switch (code) {
            case UNSET -> 0;
            case OK -> 1;
            case ERROR -> 2;
        };
    }
}
