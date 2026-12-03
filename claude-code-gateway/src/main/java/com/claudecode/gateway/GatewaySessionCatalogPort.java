package com.claudecode.gateway;

import java.util.List;

/**
 * Consumer-owned boundary for the gateway's two-level project→session listing.
 *
 * <p>The sessions endpoint mirrors the data shape of the TUI's project→session
 * picker ({@code /resume} two-level menu and the project catalog panel), but
 * the gateway must not depend on the session module or UI types: the CLI
 * composition root injects an adapter, the same seam
 * {@code ProjectCatalogPort} uses for the UI panel.
 */
public interface GatewaySessionCatalogPort {

    /** One session row under a project. */
    record SessionEntry(
        String id,
        String summary,
        int messageCount,
        long lastModifiedMs,
        String gitBranch,
        String cwd,
        String customTitle,
        String firstPrompt) {}

    /** One project row with its sessions, most recently active first. */
    record ProjectEntry(
        String projectPath,
        String projectName,
        int sessionCount,
        long lastActivityMs,
        List<SessionEntry> sessions) {

        public ProjectEntry {
            sessions = sessions != null ? List.copyOf(sessions) : List.of();
        }
    }

    /** The fingerprint-validated listing; may block on transcript reads. */
    default List<ProjectEntry> listProjects() { return List.of(); }

    /**
     * The listing with each project's sessions truncated to its most recent
     * {@code perProjectLimit} rows ({@code sessionCount} keeps the total).
     * Paged listings keep the per-request enrichment bounded on a large
     * history; {@code <= 0} means unlimited. The default ignores paging —
     * implementations that serve real catalogs override both.
     */
    default List<ProjectEntry> listProjects(int perProjectLimit) {
        return listProjects();
    }

    /**
     * Maps a session's working directory onto the {@code projectPath} form this catalog groups by.
     *
     * <p>The gateway needs it to decide whether a live session belongs to a project already in the
     * listing, and it cannot compute it itself: the canonical form is owned by the session module,
     * which the gateway must not depend on. The identity default is correct for any implementation
     * that reports raw directories.
     */
    default String canonicalizeProjectPath(String workDir) {
        return workDir;
    }

    default boolean isConfigured() {
        return false;
    }

    /**
     * Signals that an on-disk session mutation (rename, fork, archive, delete) just completed so
     * any short-lived listing cache revalidates before the next read.
     */
    default void invalidate() {
        // Default no-op for uncached or test implementations.
    }
}
