package com.claudecode.cli;

import static org.assertj.core.api.Assertions.assertThat;

import com.claudecode.core.diff.FileChangeResult;
import com.claudecode.core.diff.StructuredPatchHunk;
import com.claudecode.core.message.Message;
import com.claudecode.core.message.MessageContent;
import com.claudecode.core.message.MessageOrigin;
import com.claudecode.core.message.UserMessage;
import com.claudecode.gateway.GatewayFileDiffPort;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * The changed-files viewer's extraction: one turn's file summary and one file's
 * hunk comparison read out of a session's transcript.
 */
class CliFileDiffAdapterTest {

    private static final String SESSION = "session-a";
    private static final String PATH = "/src/App.java";

    private static CliFileDiffAdapter adapter(List<Message> messages) {
        return new CliFileDiffAdapter(
            sessionId -> SESSION.equals(sessionId) ? Optional.of(messages) : Optional.empty());
    }

    private static List<Message> transcript(FileChangeResult... changes) {
        List<Message> messages = new ArrayList<>();
        messages.add(prompt("请改一下"));
        for (FileChangeResult change : changes) {
            messages.add(toolResult(change));
        }
        return messages;
    }

    private static UserMessage prompt(String text) {
        return new UserMessage("u-" + text.hashCode(), MessageContent.ofText(text), false, false,
            null, MessageOrigin.USER, null, Instant.now(), null, null, null);
    }

    private static UserMessage toolResult(Object payload) {
        return new UserMessage("tr-" + System.nanoTime(), MessageContent.ofText(""), false, false,
            payload, MessageOrigin.USER, null, Instant.now(), null, null, null);
    }

    private static StructuredPatchHunk hunk(String... lines) {
        return new StructuredPatchHunk(1, lines.length, 1, lines.length, List.of(lines));
    }

    private static FileChangeResult edit(String path, String... lines) {
        return FileChangeResult.edited(path, List.of(hunk(lines)));
    }

    @Test
    void passesTheHunksThroughIntact() {
        StructuredPatchHunk hunk = new StructuredPatchHunk(12, 4, 13, 5, List.of(
            " package app;", "-class Old {", "+class New {", " // tail", "+  void added() {}"));
        GatewayFileDiffPort.FileDiff diff = adapter(
            transcript(FileChangeResult.edited(PATH, List.of(hunk))))
            .port().diff(SESSION, PATH).orElseThrow();

        assertThat(diff.kind()).isEqualTo(GatewayFileDiffPort.FileDiff.Kind.TEXT);
        assertThat(diff.hunks()).hasSize(1);
        StructuredPatchHunk sent = diff.hunks().getFirst();
        assertThat(sent.oldStart()).isEqualTo(12);
        assertThat(sent.oldLines()).isEqualTo(4);
        assertThat(sent.newStart()).isEqualTo(13);
        assertThat(sent.newLines()).isEqualTo(5);
        assertThat(sent.lines()).containsExactly(
            " package app;", "-class Old {", "+class New {", " // tail", "+  void added() {}");
    }

    @Test
    void marksACreatedFileAsHavingNoBeforeSide() {
        GatewayFileDiffPort.FileDiff diff = adapter(
            transcript(FileChangeResult.created(PATH, "package app;\nclass New {}")))
            .port().diff(SESSION, PATH).orElseThrow();

        assertThat(diff.kind()).isEqualTo(GatewayFileDiffPort.FileDiff.Kind.TEXT);
        assertThat(diff.before()).isFalse();
        assertThat(diff.after()).isTrue();
        // `coarse` is the viewer's "line comparison timed out" notice; a
        // synthesized create hunk is an exact whole-file addition, not a
        // timed-out comparison, so the notice must stay off.
        assertThat(diff.coarse()).isFalse();
    }

    @Test
    void marksAnEditAsHavingBothSides() {
        GatewayFileDiffPort.FileDiff diff = adapter(transcript(edit(PATH, "-a", "+b")))
            .port().diff(SESSION, PATH).orElseThrow();

        assertThat(diff.before()).isTrue();
        assertThat(diff.after()).isTrue();
        assertThat(diff.coarse()).isFalse();
    }

    @Test
    void marksAFullyRemovedFileAsHavingNoAfterSide() {
        StructuredPatchHunk removal = new StructuredPatchHunk(1, 2, 0, 0, List.of("-a", "-b"));
        GatewayFileDiffPort.FileDiff diff = adapter(
            transcript(FileChangeResult.edited(PATH, List.of(removal))))
            .port().diff(SESSION, PATH).orElseThrow();

        assertThat(diff.before()).isTrue();
        assertThat(diff.after()).isFalse();
    }

    @Test
    void answersEmptyForAnUntouchedPath() {
        CliFileDiffAdapter adapter = adapter(transcript(edit(PATH, "-a", "+b")));

        assertThat(adapter.port().diff(SESSION, "/src/Other.java")).isEmpty();
    }

    @Test
    void answersEmptyForAnUnknownSession() {
        CliFileDiffAdapter adapter = adapter(transcript(edit(PATH, "-a", "+b")));

        assertThat(adapter.port().diff("no-such-session", PATH)).isEmpty();
    }

    @Test
    void answersEmptyForABlankPath() {
        CliFileDiffAdapter adapter = adapter(transcript(edit(PATH, "-a", "+b")));

        assertThat(adapter.port().diff(SESSION, "  ")).isEmpty();
    }

    @Test
    void answersWithTheNewestTurnThatTouchedThePath() {
        List<Message> messages = new ArrayList<>(transcript(edit(PATH, "-first", "+second")));
        messages.add(prompt("再改一次"));
        messages.add(toolResult(edit(PATH, "-second", "+third")));

        GatewayFileDiffPort.FileDiff diff = adapter(messages)
            .port().diff(SESSION, PATH).orElseThrow();

        assertThat(diff.hunks()).hasSize(1);
        assertThat(diff.hunks().getFirst().lines()).containsExactly("-second", "+third");
    }

    @Test
    void reportsNonTextContentAsBinary() {
        GatewayFileDiffPort.FileDiff diff = adapter(
            transcript(FileChangeResult.created("/bin/blob.dat", "before\0after")))
            .port().diff(SESSION, "/bin/blob.dat").orElseThrow();

        assertThat(diff.kind()).isEqualTo(GatewayFileDiffPort.FileDiff.Kind.BINARY);
    }

    // ── summary ──────────────────────────────────────────────────────────────

    @Test
    void readsATurnSummary() {
        List<Message> messages = new ArrayList<>(transcript(
            edit(PATH, " a", "-old", "+new"),
            FileChangeResult.created("/src/New.java", "package app;\nclass New {}")));

        GatewayFileDiffPort.ChangesSummary summary = adapter(messages)
            .port().summary(SESSION, 1).orElseThrow();

        assertThat(summary.turn()).isEqualTo(1);
        assertThat(summary.total()).isEqualTo(2);
        assertThat(summary.files()).extracting(GatewayFileDiffPort.ChangedFile::path)
            .containsExactlyInAnyOrder(PATH, "/src/New.java");
        // The header total is the sum of the rows, not an independent count.
        assertThat(summary.added())
            .isEqualTo(summary.files().stream().mapToInt(GatewayFileDiffPort.ChangedFile::added).sum());
        assertThat(summary.deleted())
            .isEqualTo(summary.files().stream().mapToInt(GatewayFileDiffPort.ChangedFile::deleted).sum());
    }

    @Test
    void answersEmptyForATurnThatChangedNothing() {
        CliFileDiffAdapter adapter = adapter(transcript(edit(PATH, "-a", "+b")));

        assertThat(adapter.port().summary(SESSION, 2)).isEmpty();
    }

    @Test
    void answersEmptyForATurnBelowOne() {
        CliFileDiffAdapter adapter = adapter(transcript(edit(PATH, "-a", "+b")));

        assertThat(adapter.port().summary(SESSION, 0)).isEmpty();
    }

    @Test
    void answersEmptyForAnUnknownSessionSummary() {
        CliFileDiffAdapter adapter = adapter(transcript(edit(PATH, "-a", "+b")));

        assertThat(adapter.port().summary("no-such-session", 1)).isEmpty();
    }

    @Test
    void theEmptyPortAnswersNothing() {
        assertThat(GatewayFileDiffPort.none().diff(SESSION, PATH)).isEmpty();
        assertThat(GatewayFileDiffPort.none().summary(SESSION, 1)).isEmpty();
    }
}