package com.claudecode.gateway;

import com.claudecode.core.annotation.Explanation;
import com.claudecode.runtime.webworker.WebWorkerDirectory;
import com.claudecode.session.SessionInfo;
import com.claudecode.session.SessionOperationsService;
import java.nio.file.Path;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import org.apache.commons.lang3.StringUtils;

/**
 * Extends one process's own session-actions port with the sessions it does not
 * host, answered from the transcript those sessions wrote to disk.
 */
@Explanation("The refactor moved the gateway out of each TUI process; this restores the "
    + "session row menu actions the in-process gateway got for free")
final class TranscriptSessionActions implements GatewaySessionActionsPort {

    private final GatewaySessionActionsPort local;
    private final SessionOperationsService transcripts;

    private final Set<String> deleted = ConcurrentHashMap.newKeySet();

    /**
     * @param local      this process's own sessions; its answer wins whenever
     *                   it can give one
     * @param configHome the configuration home whose {@code projects/} tree
     *                   holds every session's transcript, including the
     *                   transcripts of sessions this process does not host
     */
    TranscriptSessionActions(GatewaySessionActionsPort local, Path configHome) {
        this.local = local;
        this.transcripts = new SessionOperationsService(configHome);
    }

    /**
     * The configuration home a worker directory implies: it is by definition
     * {@code <configuration home>/web-workers} (see {@link WebWorkerDirectory}),
     * so its parent holds the {@code projects/} tree the transcripts live under.
     */
    static Path configurationHomeOf(WebWorkerDirectory workers) {
        Path directory = workers.directory();
        return Objects.requireNonNullElse(directory.getParent(), directory);
    }

    @Override
    public void rename(String sessionId, String title) {
        try {
            local.rename(sessionId, title);
        } catch (UnsupportedOperationException _) {
            translate(() -> {
                transcripts.renameSession(sessionId, title, null);
                return null;
            });
        }
    }

    @Override
    public ForkResult fork(String sessionId, String title) {
        try {
            return local.fork(sessionId, title);
        } catch (UnsupportedOperationException _) {
            return translate(() -> new ForkResult(
                transcripts.forkSession(sessionId, (String) null, null, title).sessionId()));
        }
    }

    @Override
    public ForkResult fork(String sessionId, String upToMessageId, String title) {
        if (StringUtils.isBlank(upToMessageId)) {
            return fork(sessionId, title);
        }
        return translate(() -> new ForkResult(
            transcripts.forkSession(sessionId, upToMessageId.trim(), null, title).sessionId()));
    }

    @Override
    public void archive(String sessionId) {
        try {
            local.archive(sessionId);
        } catch (UnsupportedOperationException _) {
            translate(() -> {
                transcripts.archiveSession(sessionId, null);
                return null;
            });
        }
    }

    @Override
    public boolean delete(String sessionId) {
        // The removal is recorded on the same terms for both routes: a local
        // delete also removes the transcript the listing reads, and the row it
        // leaves behind a live handle must not be listed back.
        boolean removed;
        try {
            removed = local.delete(sessionId);
        } catch (UnsupportedOperationException _) {
            // False for an id no transcript answers to: deletion is idempotent
            // and the handler renders it as 404, not as a failed operation.
            removed = translate(() -> transcripts.deleteSession(sessionId, null));
        }
        if (removed) deleted.add(sessionId);
        return removed;
    }

    /**
     * Whether {@code sessionId}'s transcript carries the archived marker.
     *
     * <p>Archiving leaves the file in place and appends the marker the catalog
     * reads, so the marker is the whole answer here. A transcript that is not
     * there is <em>not</em> archived: absence is the ordinary state of a
     * session created before its first write, and answering "retired" for it
     * hid every brand-new session from the listing. Deletion is a separate
     * fact with its own evidence; see {@link #wasDeleted}.
     */
    boolean retired(String sessionId) {
        try {
            return transcripts.getSessionInfo(sessionId, (String) null)
                .map(SessionInfo::archived)
                .orElse(false);
        } catch (RuntimeException _) {
            // An unreadable projects tree: "could not prove it exists" is the
            // conservative answer for the merge, which then lists the row.
            return false;
        }
    }

    /**
     * Whether this port deleted {@code sessionId} and its live handle outlived
     * the transcript. The one piece of evidence a missing file cannot give.
     */
    boolean wasDeleted(String sessionId) {
        return deleted.contains(sessionId);
    }

    private static <T> T translate(Supplier<T> operation) {
        try {
            return operation.get();
        } catch (SessionOperationsService.SessionNotFoundException missing) {
            throw new UnknownSessionException(missing.getMessage());
        }
    }
}