package com.claudecode.session;

import com.claudecode.core.metrics.SessionMetricsEvent;
import com.claudecode.core.serialization.JsonUtils;
import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Stream;

/**
 * {@link SessionStorage#readSessionMetrics} and
 * {@link SessionStorage#readMetricTurnIds} for a reader that replays the same
 * session's metrics over and over while another process keeps writing it: the
 * webui gateway refreshing a remote session's stats pills.
 */
public final class TranscriptMetricInputs {

    private static final int MAX_KEPT_SESSIONS = 64;

    /**
     * The two inputs a metrics replay consumes.
     *
     * @param events the metric events, from the sidecar when it exists
     * @param turnIds the transcript turns that each owe one measured turn
     */
    public record MetricInputs(List<SessionMetricsEvent> events, List<String> turnIds) {
        public MetricInputs {
            events = List.copyOf(events);
            turnIds = List.copyOf(turnIds);
        }

        static final MetricInputs NONE = new MetricInputs(List.of(), List.of());
    }

    private final ConcurrentMap<Path, Slot> slots = new ConcurrentHashMap<>();

    /**
     * The metric events and turn ids of the transcript at {@code sessionFile},
     * as the whole-file reads would return them now.
     *
     * <p>While neither the transcript nor its metrics sidecar changed, the
     * same instance is returned, so a caller can keep what it computed from
     * it by identity.
     *
     * @return empty inputs when the transcript does not exist
     * @throws UncheckedIOException when a file cannot be read or decoded
     */
    public MetricInputs read(Path sessionFile) {
        Path key = sessionFile.toAbsolutePath().normalize();
        if (slots.size() >= MAX_KEPT_SESSIONS && !slots.containsKey(key)) slots.clear();
        Slot slot = slots.computeIfAbsent(key, _ -> new Slot());
        slot.lock.lock();
        try {
            return slot.refresh(key);
        } catch (IOException e) {
            slot.forget();
            throw new UncheckedIOException("Failed to read session metrics: " + key, e);
        } catch (RuntimeException e) {
            slot.forget();
            throw e;
        } finally {
            slot.lock.unlock();
        }
    }

    private static final class Slot {
        private final ReentrantLock lock = new ReentrantLock();
        private Transcript transcript;
        private Sidecar sidecar;
        private MetricInputs inputs;

        MetricInputs refresh(Path sessionFile) throws IOException {
            BasicFileAttributes transcriptAttributes = attributesOf(sessionFile);
            if (transcriptAttributes == null) {
                forget();
                return MetricInputs.NONE;
            }
            Path sidecarFile = SessionMetricsFiles.sidecar(sessionFile);
            BasicFileAttributes sidecarAttributes = attributesOf(sidecarFile);
            if (inputs != null
                    && transcript.cursor.describes(transcriptAttributes)
                    && sidecarUnchanged(sidecarAttributes)) {
                return inputs;
            }
            transcript = Transcript.advance(transcript, sessionFile, transcriptAttributes);
            sidecar = sidecarAttributes == null
                ? null
                : Sidecar.advance(sidecar, sidecarFile, sidecarAttributes);
            inputs = new MetricInputs(
                sidecar != null ? sidecar.events() : transcript.events(),
                transcript.turnIds());
            return inputs;
        }

        private boolean sidecarUnchanged(BasicFileAttributes attributes) {
            if (sidecar == null) return attributes == null;
            return attributes != null && sidecar.cursor.describes(attributes);
        }

        void forget() {
            transcript = null;
            sidecar = null;
            inputs = null;
        }
    }

    private record Transcript(AppendCursor cursor, List<SessionMetricsEvent> settledEvents,
            MetricTurnIndex index, List<JsonNode> unfinished) {

        static Transcript advance(Transcript previous, Path file,
                BasicFileAttributes attributes) throws IOException {
            AppendCursor.Appended appended = read(
                previous == null ? null : previous.cursor, file, attributes);
            boolean fresh = previous == null || appended.restarted();
            MetricTurnIndex index = fresh ? new MetricTurnIndex() : previous.index;
            List<JsonNode> settled = rows(appended.settledLines(), appended.firstSettledLine());
            settled.forEach(index::accept);
            List<SessionMetricsEvent> events = concat(
                fresh ? List.of() : previous.settledEvents, eventsOf(settled));
            return new Transcript(appended.cursor(), events, index,
                rows(appended.unfinishedLines(), appended.firstUnfinishedLine()));
        }

        List<SessionMetricsEvent> events() {
            return concat(settledEvents, eventsOf(unfinished));
        }

        List<String> turnIds() {
            return unfinished.isEmpty()
                ? index.turnIds()
                : index.turnIds(MetricTurnIndex.rowsOf(unfinished));
        }
    }

    private record Sidecar(AppendCursor cursor, List<SessionMetricsEvent> settledEvents,
            List<SessionMetricsEvent> unfinishedEvents) {

        static Sidecar advance(Sidecar previous, Path file, BasicFileAttributes attributes)
                throws IOException {
            AppendCursor.Appended appended = read(
                previous == null ? null : previous.cursor, file, attributes);
            boolean fresh = previous == null || appended.restarted();
            List<SessionMetricsEvent> events = concat(
                fresh ? List.of() : previous.settledEvents,
                eventsOf(rows(appended.settledLines(), appended.firstSettledLine())));
            return new Sidecar(appended.cursor(), events,
                eventsOf(rows(appended.unfinishedLines(), appended.firstUnfinishedLine())));
        }

        List<SessionMetricsEvent> events() {
            return concat(settledEvents, unfinishedEvents);
        }
    }

    private static AppendCursor.Appended read(AppendCursor previous, Path file,
            BasicFileAttributes attributes) throws IOException {
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ)) {
            return AppendCursor.read(previous, channel, attributes);
        }
    }

    private static BasicFileAttributes attributesOf(Path file) throws IOException {
        try {
            BasicFileAttributes attributes = Files.readAttributes(file, BasicFileAttributes.class);
            return attributes.isRegularFile() ? attributes : null;
        } catch (NoSuchFileException _) {
            return null;
        }
    }

    private static List<JsonNode> rows(List<String> lines, long firstLineNumber) {
        List<JsonNode> rows = new ArrayList<>(lines.size());
        for (int i = 0; i < lines.size(); i++) {
            String raw = firstLineNumber + i == 1 ? JsonUtils.stripBom(lines.get(i)) : lines.get(i);
            String line = raw.trim();
            if (line.isEmpty()) continue;
            try {
                rows.add(JsonUtils.parseTree(line));
            } catch (UncheckedIOException _) {
                // A malformed row carries nothing a whole-file read would keep.
            }
        }
        return rows;
    }

    private static List<SessionMetricsEvent> eventsOf(List<JsonNode> rows) {
        List<SessionMetricsEvent> events = new ArrayList<>();
        for (JsonNode row : rows) {
            SessionMetricsEvent event = SessionStorage.metricRow(row);
            if (event != null) events.add(event);
        }
        return events;
    }

    private static <T> List<T> concat(List<T> head, List<T> tail) {
        if (tail.isEmpty()) return List.copyOf(head);
        return Stream.concat(head.stream(), tail.stream()).toList();
    }
}
