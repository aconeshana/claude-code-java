package com.claudecode.cli;

import com.claudecode.commands.diff.TurnDiffExtractor;
import com.claudecode.core.diff.StructuredPatchHunk;
import com.claudecode.core.message.Message;
import com.claudecode.gateway.GatewayFileDiffPort;
import org.apache.commons.lang3.StringUtils;

import java.util.List;
import java.util.Optional;
import java.util.function.Function;

/**
 * The changed-files viewer's data plane: resolves a turn's changed files and
 * one file's hunk comparison from a session's transcript.
 */
final class CliFileDiffAdapter {

    private static final int OVERSIZED_BYTES = 1_000_000;

    private static final TurnDiffMemo TURN_DIFFS = new TurnDiffMemo();

    private final Function<String, Optional<List<Message>>> messagesOf;

    /**
     * @param messagesOf resolves a session id to its messages (the gateway
     *                   messages port, already bound to the right roots); a
     *                   blank id must already resolve to the active session,
     *                   which is the messages port's own contract
     */
    CliFileDiffAdapter(Function<String, Optional<List<Message>>> messagesOf) {
        this.messagesOf = messagesOf;
    }

    /**
     * The same adapter reading transcripts from an arbitrary root, for a
     * session another process hosts.
     *
     * <p>This adapter reads a transcript and nothing else, so the only thing a
     * remote session needs is its transcript resolved against the directory
     * its owning process reported — not this process's own project.
     *
     * @param messagesOf resolves a session id to its messages, normally via
     *                   {@code messagesInWorkDir} bound to the owner's directory
     */
    static GatewayFileDiffPort rootedAt(
            Function<String, Optional<List<Message>>> messagesOf) {
        return new CliFileDiffAdapter(messagesOf).port();
    }

    /** The port this adapter implements. */
    GatewayFileDiffPort port() {
        return new GatewayFileDiffPort() {
            @Override
            public Optional<GatewayFileDiffPort.FileDiff> diff(String sessionId, String path) {
                return CliFileDiffAdapter.this.diff(sessionId, path);
            }

            @Override
            public Optional<GatewayFileDiffPort.ChangesSummary> summary(String sessionId, int turn) {
                return CliFileDiffAdapter.this.summary(sessionId, turn);
            }
        };
    }

    private Optional<GatewayFileDiffPort.ChangesSummary> summary(String sessionId, int turn) {
        if (turn < 1) return Optional.empty();
        Optional<List<Message>> messages = messagesOf.apply(sessionId);
        if (messages.isEmpty()) return Optional.empty();
        for (TurnDiffExtractor.TurnDiff candidate : TURN_DIFFS.of(messages.get())) {
            if (candidate.turnIndex() != turn) continue;
            List<GatewayFileDiffPort.ChangedFile> files = candidate.files().stream()
                .map(CliFileDiffAdapter::summarize)
                .toList();
            return Optional.of(new GatewayFileDiffPort.ChangesSummary(
                turn, files, files.size(),
                candidate.stats().linesAdded(), candidate.stats().linesRemoved()));
        }
        return Optional.empty();
    }

    private static GatewayFileDiffPort.ChangedFile summarize(TurnDiffExtractor.TurnFileDiff file) {
        GatewayFileDiffPort.FileDiff projected = project(file);
        return new GatewayFileDiffPort.ChangedFile(
            file.filePath(), file.filePath(),
            file.linesAdded(), file.linesRemoved(),
            projected.kind() == GatewayFileDiffPort.FileDiff.Kind.BINARY,
            projected.kind() == GatewayFileDiffPort.FileDiff.Kind.OVERSIZED);
    }

    private Optional<GatewayFileDiffPort.FileDiff> diff(String sessionId, String path) {
        if (StringUtils.isBlank(path)) return Optional.empty();
        Optional<List<Message>> messages = messagesOf.apply(sessionId);
        if (messages.isEmpty()) return Optional.empty();
        // Most recent turn first: the extractor already returns newest-first,
        // so the first turn that names the path is the file's latest state.
        for (TurnDiffExtractor.TurnDiff turn : TURN_DIFFS.of(messages.get())) {
            for (TurnDiffExtractor.TurnFileDiff file : turn.files()) {
                if (!file.filePath().equals(path)) continue;
                return Optional.of(project(file));
            }
        }
        return Optional.empty();
    }

    private static GatewayFileDiffPort.FileDiff project(TurnDiffExtractor.TurnFileDiff file) {
        List<StructuredPatchHunk> hunks = file.hunks();
        int totalChars = 0;
        boolean binary = false;
        for (StructuredPatchHunk hunk : hunks) {
            for (String line : hunk.lines()) {
                totalChars += line.length();

                if (line.indexOf('\0') >= 0) binary = true;
            }
        }
        if (binary) {
            return GatewayFileDiffPort.FileDiff.of(file.filePath(), GatewayFileDiffPort.FileDiff.Kind.BINARY);
        }
        if (totalChars > OVERSIZED_BYTES) {
            return GatewayFileDiffPort.FileDiff.of(file.filePath(), GatewayFileDiffPort.FileDiff.Kind.OVERSIZED);
        }

        boolean before = !file.isNewFile();
        boolean deleted = !hunks.isEmpty() && hunks.stream().allMatch(hunk -> hunk.newLines() == 0);
        boolean after = !deleted;

        return GatewayFileDiffPort.FileDiff.text(file.filePath(), before, after, hunks, false);
    }
}