package com.claudecode.gateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.claudecode.runtime.sessionlink.SessionLinkEndpoint;
import com.claudecode.runtime.webworker.WebWorkerDirectory;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The session row menu's mutating actions for a session this process does not
 * host, answered from the transcript on disk.
 */
class TranscriptSessionActionsTest {

    private static final String UNMAPPED = "the wrapped port was never configured";

    private Path home;
    private String sourceId;

    @BeforeEach
    void setUp() throws IOException {
        home = Files.createTempDirectory(SessionLinkEndpoint.socketTempRoot(), "tsa");
        sourceId = UUID.randomUUID().toString();
    }

    @AfterEach
    void tearDown() throws IOException {
        deleteTree(home);
    }

    // --------------------------------------------------------- happy paths

    @Test
    void renameAppendsACustomTitleToTheTranscript() throws IOException {
        Path transcript = writeTranscript(sourceId);

        new TranscriptSessionActions(unmapped(), home).rename(sourceId, "a better name");

        assertThat(Files.readString(transcript))
            .contains("\"type\":\"custom-title\"")
            .contains("\"customTitle\":\"a better name\"")
            .contains(sourceId);
    }

    @Test
    void archiveAppendsTheArchivedMarkerWithoutTouchingTheRows() throws IOException {
        Path transcript = writeTranscript(sourceId);
        String before = Files.readString(transcript);

        new TranscriptSessionActions(unmapped(), home).archive(sourceId);

        String after = Files.readString(transcript);
        assertThat(after).startsWith(before);
        assertThat(after).contains("\"type\":\"archived\"").contains("\"archived\":true");
    }

    @Test
    void forkWritesAChildTranscriptBesideItsParent() throws IOException {
        Path transcript = writeTranscript(sourceId);
        String before = Files.readString(transcript);

        GatewaySessionActionsPort.ForkResult forked =
            new TranscriptSessionActions(unmapped(), home).fork(sourceId, null);

        assertThat(forked.sessionId()).isNotEqualTo(sourceId);
        Path child = transcript.resolveSibling(forked.sessionId() + ".jsonl");
        assertThat(child).exists();
        String derived = Files.readString(child);
        assertThat(derived).contains("\"sessionId\":\"" + forked.sessionId() + "\"");
        assertThat(derived).contains("\"customTitle\"");
        assertThat(derived).contains("\"forkedFrom\"");
        assertThat(Files.readString(transcript)).isEqualTo(before);
    }

    @Test
    void deleteRemovesTheTranscriptAndItsSidecarDirectory() throws IOException {
        Path transcript = writeTranscript(sourceId);
        Path sidecar = transcript.getParent().resolve(sourceId);
        Files.createDirectories(sidecar);
        Files.writeString(sidecar.resolve("state.json"), "{}\n");

        boolean deleted = new TranscriptSessionActions(unmapped(), home).delete(sourceId);

        assertThat(deleted).isTrue();
        assertThat(transcript).doesNotExist();
        assertThat(sidecar).doesNotExist();
    }

    // ------------------------------------------------------- unknown ids

    @Test
    void anUnknownSessionIsReportedAsUnknownOnEveryAction() {
        TranscriptSessionActions actions = new TranscriptSessionActions(unmapped(), home);
        String missing = UUID.randomUUID().toString();

        assertThatThrownBy(() -> actions.rename(missing, "name"))
            .isInstanceOf(GatewaySessionActionsPort.UnknownSessionException.class)
            .hasMessageContaining(missing);
        assertThatThrownBy(() -> actions.fork(missing, null))
            .isInstanceOf(GatewaySessionActionsPort.UnknownSessionException.class)
            .hasMessageContaining(missing);
        assertThatThrownBy(() -> actions.archive(missing))
            .isInstanceOf(GatewaySessionActionsPort.UnknownSessionException.class)
            .hasMessageContaining(missing);
    }

    @Test
    void deletingAnUnknownSessionAnswersFalseRatherThanThrowing() {
        assertThat(new TranscriptSessionActions(unmapped(), home).delete(UUID.randomUUID().toString()))
            .isFalse();
    }

    @Test
    void aFailureOnASessionThatExistsIsNotReportedAsUnknown() throws IOException {
        Path project = Files.createDirectories(home.resolve("projects").resolve("-work"));
        Files.writeString(project.resolve(sourceId + ".jsonl"),
            "{\"type\":\"user\",\"uuid\":\"" + UUID.randomUUID() + "\",\"sessionId\":\"" + sourceId
                + "\",\"isSidechain\":true,\"message\":{\"role\":\"user\"}}\n");

        assertThatThrownBy(() -> new TranscriptSessionActions(unmapped(), home).fork(sourceId, null))
            .isInstanceOf(RuntimeException.class)
            .isNotInstanceOf(GatewaySessionActionsPort.UnknownSessionException.class);
    }

    // ----------------------------------------------- local-first dispatch

    @Test
    void aLocalAnswerWinsOverTheTranscript() throws IOException {
        writeTranscript(sourceId);
        RecordingLocal local = new RecordingLocal();

        GatewaySessionActionsPort actions = new TranscriptSessionActions(local, home);
        actions.rename(sourceId, "renamed");
        assertThat(actions.fork(sourceId, null).sessionId()).isEqualTo(RecordingLocal.FORKED);
        actions.archive(sourceId);
        assertThat(actions.delete(sourceId)).isTrue();

        assertThat(local.calls).containsExactly("rename", "fork", "archive", "delete");
        assertThat(Files.readString(transcriptOf(sourceId))).doesNotContain("custom-title");
    }

    @Test
    void aLocalFailureIsNotRetriedAgainstTheTranscript() throws IOException {
        Path transcript = writeTranscript(sourceId);
        RecordingLocal local = new RecordingLocal();
        local.failure = new GatewaySessionActionsPort.UnknownSessionException("host says gone");

        assertThatThrownBy(() -> new TranscriptSessionActions(local, home).rename(sourceId, "x"))
            .isInstanceOf(GatewaySessionActionsPort.UnknownSessionException.class)
            .hasMessageContaining("host says gone");
        assertThat(Files.readString(transcript)).doesNotContain("custom-title");
    }

    @Test
    void anUnconfiguredLocalPortFallsThroughToTheTranscript() throws IOException {
        Path transcript = writeTranscript(sourceId);
        GatewaySessionActionsPort unmapped = new GatewaySessionActionsPort() {};

        assertThatThrownBy(() -> unmapped.rename(sourceId, "x"))
            .isInstanceOf(UnsupportedOperationException.class)
            .hasMessageContaining("is not configured");

        new TranscriptSessionActions(unmapped, home).rename(sourceId, "x");

        assertThat(Files.readString(transcript)).contains("\"customTitle\":\"x\"");
    }

    // ------------------------------------------------------------- retired

    @Test
    void aSessionWithNoTranscriptYetIsNotRetired() {
        assertThat(new TranscriptSessionActions(unmapped(), home)
            .retired(UUID.randomUUID().toString()))
            .isFalse();
    }

    @Test
    void anArchivedTranscriptRetiresItsRow() throws IOException {
        writeTranscript(sourceId);
        TranscriptSessionActions actions = new TranscriptSessionActions(unmapped(), home);
        assertThat(actions.retired(sourceId)).isFalse();

        actions.archive(sourceId);

        assertThat(actions.retired(sourceId)).isTrue();
    }

    @Test
    void aLiveTranscriptIsNotRetired() throws IOException {
        writeTranscript(sourceId);

        assertThat(new TranscriptSessionActions(unmapped(), home).retired(sourceId)).isFalse();
    }

    @Test
    void aDeletedSessionIsReportedAsDeleted() throws IOException {
        writeTranscript(sourceId);
        TranscriptSessionActions actions = new TranscriptSessionActions(unmapped(), home);
        assertThat(actions.wasDeleted(sourceId)).isFalse();

        assertThat(actions.delete(sourceId)).isTrue();

        assertThat(actions.wasDeleted(sourceId)).isTrue();
        // Not "archived": the marker route is a separate fact, and folding the
        // two would make the deletion answer depend on which branch ran.
        assertThat(actions.retired(sourceId)).isFalse();
    }

    @Test
    void anUnsuccessfulDeleteIsNotRecorded() {
        TranscriptSessionActions actions = new TranscriptSessionActions(unmapped(), home);
        String missing = UUID.randomUUID().toString();

        assertThat(actions.delete(missing)).isFalse();

        assertThat(actions.wasDeleted(missing)).isFalse();
    }

    @Test
    void anUntouchedSessionIsNotDeleted() {
        assertThat(new TranscriptSessionActions(unmapped(), home)
            .wasDeleted(UUID.randomUUID().toString()))
            .isFalse();
    }

    @Test
    void theConfigurationHomeIsTheWorkerDirectorysParent() {
        assertThat(TranscriptSessionActions.configurationHomeOf(
                new WebWorkerDirectory(home.resolve("web-workers"))))
            .isEqualTo(home);
    }

    // ------------------------------------------------------------ fixtures

    private static GatewaySessionActionsPort unmapped() {
        return new GatewaySessionActionsPort() {
            @Override public void rename(String sessionId, String title) {
                throw new UnsupportedOperationException(UNMAPPED);
            }

            @Override public ForkResult fork(String sessionId, String title) {
                throw new UnsupportedOperationException(UNMAPPED);
            }

            @Override public void archive(String sessionId) {
                throw new UnsupportedOperationException(UNMAPPED);
            }

            @Override public boolean delete(String sessionId) {
                throw new UnsupportedOperationException(UNMAPPED);
            }
        };
    }

    private static final class RecordingLocal implements GatewaySessionActionsPort {
        static final String FORKED = UUID.randomUUID().toString();

        final List<String> calls = new ArrayList<>();
        RuntimeException failure;

        private void record(String call) {
            calls.add(call);
            if (failure != null) throw failure;
        }

        @Override public void rename(String sessionId, String title) {
            record("rename");
        }

        @Override public ForkResult fork(String sessionId, String title) {
            record("fork");
            return new ForkResult(FORKED);
        }

        @Override public void archive(String sessionId) {
            record("archive");
        }

        @Override public boolean delete(String sessionId) {
            record("delete");
            return true;
        }
    }

    private Path writeTranscript(String sessionId) throws IOException {
        Path project = Files.createDirectories(home.resolve("projects").resolve("-work"));
        Path transcript = project.resolve(sessionId + ".jsonl");
        String user = UUID.randomUUID().toString();
        String assistant = UUID.randomUUID().toString();
        Files.writeString(transcript,
            "{\"type\":\"user\",\"uuid\":\"" + user + "\",\"parentUuid\":null,\"sessionId\":\""
                + sessionId + "\",\"message\":{\"role\":\"user\",\"content\":\"hello\"},"
                + "\"timestamp\":\"2026-01-01T00:00:00Z\"}\n"
                + "{\"type\":\"assistant\",\"uuid\":\"" + assistant + "\",\"parentUuid\":\""
                + user + "\",\"sessionId\":\"" + sessionId + "\",\"message\":{\"role\":\"assistant\","
                + "\"content\":[{\"type\":\"text\",\"text\":\"hi\"}]},"
                + "\"timestamp\":\"2026-01-01T00:00:01Z\"}\n",
            StandardCharsets.UTF_8);
        return transcript;
    }

    private Path transcriptOf(String sessionId) {
        return home.resolve("projects").resolve("-work").resolve(sessionId + ".jsonl");
    }

    private static void deleteTree(Path path) throws IOException {
        if (!Files.exists(path)) return;
        try (Stream<Path> paths = Files.walk(path)) {
            for (Path entry : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(entry);
            }
        }
    }
}