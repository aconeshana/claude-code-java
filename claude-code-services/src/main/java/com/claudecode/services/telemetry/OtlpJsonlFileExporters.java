package com.claudecode.services.telemetry;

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
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Collection;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Local OTLP/JSONL file exporters for Logs, Metrics, and Traces.
 *
 * <p>Each exported batch is appended as a single compact, newline-delimited OTLP/JSON document
 * ({@code otel-logs.jsonl}, {@code otel-metrics.jsonl}, {@code otel-traces.jsonl}) so external
 * log collectors (OpenTelemetry Collector {@code filelogreceiver}, FluentBit, Vector, Filebeat,
 * Grafana Alloy) can tail and ship records with zero custom protocol translation.
 */
public final class OtlpJsonlFileExporters {

    public static final String LOGS_FILE_NAME = "otel-logs.jsonl";
    public static final String METRICS_FILE_NAME = "otel-metrics.jsonl";
    public static final String TRACES_FILE_NAME = "otel-traces.jsonl";

    private static final Logger log = LoggerFactory.getLogger(OtlpJsonlFileExporters.class);

    private OtlpJsonlFileExporters() {}

    public static LogRecordExporter logs(Path dir, long maxBytes, int maxBackups) {
        return new FileLogRecordExporter(new RotatingJsonlWriter(dir.resolve(LOGS_FILE_NAME), maxBytes, maxBackups));
    }

    public static MetricExporter metrics(
            Path dir, long maxBytes, int maxBackups, AggregationTemporalitySelector temporalitySelector) {
        return new FileMetricExporter(
            new RotatingJsonlWriter(dir.resolve(METRICS_FILE_NAME), maxBytes, maxBackups),
            temporalitySelector);
    }

    public static SpanExporter traces(Path dir, long maxBytes, int maxBackups) {
        return new FileSpanExporter(new RotatingJsonlWriter(dir.resolve(TRACES_FILE_NAME), maxBytes, maxBackups));
    }

    static final class RotatingJsonlWriter {
        private static final ConcurrentHashMap<Path, Object> PATH_LOCKS = new ConcurrentHashMap<>();

        private final Path targetFile;
        private final Path lockFile;
        private final long maxBytes;
        private final int maxBackups;
        private final AtomicBoolean closed = new AtomicBoolean(false);

        RotatingJsonlWriter(Path targetFile, long maxBytes, int maxBackups) {
            this.targetFile = targetFile.toAbsolutePath().normalize();
            this.lockFile = this.targetFile.resolveSibling("." + this.targetFile.getFileName() + ".lock");
            this.maxBytes = Math.max(1024L, maxBytes);
            this.maxBackups = Math.max(0, maxBackups);
        }

        void appendLine(String jsonLine) throws IOException {
            if (closed.get() || jsonLine == null || jsonLine.isEmpty()) {
                return;
            }
            Object jvmLock = PATH_LOCKS.computeIfAbsent(targetFile, _ -> new Object());
            synchronized (jvmLock) {
                if (closed.get()) {
                    return;
                }
                Path parent = targetFile.getParent();
                if (parent != null) {
                    Files.createDirectories(parent);
                }
                if (Files.isSymbolicLink(targetFile)) {
                    log.warn("[3P telemetry] Refusing to write OTLP JSONL to symlink: {}", targetFile);
                    return;
                }
                try (FileChannel lockChannel = FileChannel.open(
                        lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                     FileLock _ = lockChannel.lock()) {
                    if (Files.isSymbolicLink(targetFile)) {
                        log.warn("[3P telemetry] Refusing to write OTLP JSONL to symlink: {}", targetFile);
                        return;
                    }
                    byte[] bytes = (jsonLine + "\n").getBytes(StandardCharsets.UTF_8);
                    rotateIfNeeded(bytes.length);
                    Files.write(
                        targetFile,
                        bytes,
                        StandardOpenOption.CREATE,
                        StandardOpenOption.WRITE,
                        StandardOpenOption.APPEND);
                }
            }
        }

        private void rotateIfNeeded(long incomingBytes) throws IOException {
            if (!Files.exists(targetFile) || Files.isSymbolicLink(targetFile)) {
                return;
            }
            long size;
            try {
                size = Files.size(targetFile);
            } catch (NoSuchFileException _) {
                return;
            }
            if (size <= 0L || (size < maxBytes && size + incomingBytes <= maxBytes)) {
                return;
            }
            if (maxBackups == 0) {
                Files.deleteIfExists(targetFile);
                return;
            }
            Path oldest = backupPath(maxBackups);
            Files.deleteIfExists(oldest);
            for (int i = maxBackups - 1; i >= 1; i--) {
                Path from = backupPath(i);
                if (Files.exists(from) && !Files.isSymbolicLink(from)) {
                    try {
                        Files.move(from, backupPath(i + 1), StandardCopyOption.REPLACE_EXISTING);
                    } catch (NoSuchFileException _) {
                        // Ignore concurrent external rotation.
                    }
                }
            }
            try {
                Files.move(targetFile, backupPath(1), StandardCopyOption.REPLACE_EXISTING);
            } catch (NoSuchFileException _) {
                // Ignore concurrent external rotation.
            }
        }

        private Path backupPath(int index) {
            return targetFile.resolveSibling(targetFile.getFileName().toString() + "." + index);
        }

        void close() {
            Object jvmLock = PATH_LOCKS.computeIfAbsent(targetFile, _ -> new Object());
            synchronized (jvmLock) {
                closed.set(true);
            }
        }
    }

    private static final class FileLogRecordExporter implements LogRecordExporter {
        private final RotatingJsonlWriter writer;

        private FileLogRecordExporter(RotatingJsonlWriter writer) {
            this.writer = writer;
        }

        @Override
        public CompletableResultCode export(Collection<LogRecordData> logs) {
            if (logs == null || logs.isEmpty()) {
                return CompletableResultCode.ofSuccess();
            }
            try {
                writer.appendLine(OtlpJsonSerializer.serializeLogs(logs));
                return CompletableResultCode.ofSuccess();
            } catch (IOException e) {
                log.warn("[3P telemetry] Failed writing OTLP JSONL logs: {}", e.getMessage());
                return CompletableResultCode.ofFailure();
            }
        }

        @Override
        public CompletableResultCode flush() {
            return CompletableResultCode.ofSuccess();
        }

        @Override
        public CompletableResultCode shutdown() {
            writer.close();
            return CompletableResultCode.ofSuccess();
        }
    }

    private static final class FileMetricExporter implements MetricExporter {
        private final RotatingJsonlWriter writer;
        private final AggregationTemporalitySelector temporalitySelector;

        private FileMetricExporter(
                RotatingJsonlWriter writer, AggregationTemporalitySelector temporalitySelector) {
            this.writer = writer;
            this.temporalitySelector = temporalitySelector != null
                ? temporalitySelector
                : AggregationTemporalitySelector.deltaPreferred();
        }

        @Override
        public AggregationTemporality getAggregationTemporality(InstrumentType instrumentType) {
            return temporalitySelector.getAggregationTemporality(instrumentType);
        }

        @Override
        public CompletableResultCode export(Collection<MetricData> metrics) {
            if (metrics == null || metrics.isEmpty()) {
                return CompletableResultCode.ofSuccess();
            }
            try {
                writer.appendLine(OtlpJsonSerializer.serializeMetrics(metrics));
                return CompletableResultCode.ofSuccess();
            } catch (IOException e) {
                log.warn("[3P telemetry] Failed writing OTLP JSONL metrics: {}", e.getMessage());
                return CompletableResultCode.ofFailure();
            }
        }

        @Override
        public CompletableResultCode flush() {
            return CompletableResultCode.ofSuccess();
        }

        @Override
        public CompletableResultCode shutdown() {
            writer.close();
            return CompletableResultCode.ofSuccess();
        }
    }

    private static final class FileSpanExporter implements SpanExporter {
        private final RotatingJsonlWriter writer;

        private FileSpanExporter(RotatingJsonlWriter writer) {
            this.writer = writer;
        }

        @Override
        public CompletableResultCode export(Collection<SpanData> spans) {
            if (spans == null || spans.isEmpty()) {
                return CompletableResultCode.ofSuccess();
            }
            try {
                writer.appendLine(OtlpJsonSerializer.serializeTraces(spans));
                return CompletableResultCode.ofSuccess();
            } catch (IOException e) {
                log.warn("[3P telemetry] Failed writing OTLP JSONL traces: {}", e.getMessage());
                return CompletableResultCode.ofFailure();
            }
        }

        @Override
        public CompletableResultCode flush() {
            return CompletableResultCode.ofSuccess();
        }

        @Override
        public CompletableResultCode shutdown() {
            writer.close();
            return CompletableResultCode.ofSuccess();
        }
    }
}
