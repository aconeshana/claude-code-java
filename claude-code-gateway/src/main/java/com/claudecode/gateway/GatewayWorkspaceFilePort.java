package com.claudecode.gateway;

import java.util.List;
import java.util.Optional;

/**
 * Consumer-owned boundary for reading one workspace file's content — the
 * transport the webui file-preview tab loads through.
 *
 * <p>The gateway holds no filesystem access of its own. The CLI composition
 * root resolves the path against the session's workspace and answers here.
 *
 * <p>Addressing mirrors {@link GatewayFileDiffPort}: a blank session id means
 * the active TUI session.
 */
public interface GatewayWorkspaceFilePort {

    /**
     * The addressed file's content, or empty when the session or the file does
     * not resolve inside its workspace.
     *
     * @param sessionId the session to read, or {@code null} for the active one
     * @param path      the file path, absolute or relative to the workspace
     * @return the file, or empty when it cannot be served
     */
    Optional<TextFile> read(String sessionId, String path);

    /**
     * One workspace directory's immediate children, or empty when the session or
     * directory does not resolve inside its workspace.
     *
     * @param sessionId the session to inspect, or {@code null} for the active one
     * @param dir       relative directory path, or blank for the workspace root
     * @return the directory listing, or empty when it cannot be served
     */
    default Optional<DirectoryListing> list(String sessionId, String dir) {
        return Optional.empty();
    }

    /**
     * Opens or reveals a file in the local desktop host's default application or
     * file manager.
     *
     * <p>No workspace containment applies here, deliberately. Handing a path to
     * the desktop is not the same act as reading it into a remote client: the
     * file is consumed by the user's own applications on the user's own machine,
     * granting the caller no capability it did not already have. Upstream draws
     * the same line — its `fs-local` backend maps host paths straight through,
     * and only a `fs-sandbox` backend refuses them. A tool that wrote an absolute
     * path outside the workspace (a scratch file under `/tmp`) therefore stays
     * openable, which is why a delivered-file row offers the action at all.
     *
     * @param sessionId the session to resolve a relative path against, or
     *     {@code null} for the active one
     * @param path      an absolute path, or one relative to the session workspace
     * @param reveal    {@code true} to reveal in the OS file manager, {@code false} to open in default app
     * @return how the gesture settled
     */
    default OpenOutcome openInHost(String sessionId, String path, boolean reveal) {
        return OpenOutcome.UNRESOLVED_PATH;
    }

    /**
     * Opens {@code path} through one explicitly chosen application, or reveals it.
     *
     * <p>The identifier is one {@link #hostApplications} returned for the same
     * path. A host that cannot honour an explicit choice may fall back to its own
     * association resolution.
     *
     * @param sessionId   the session to resolve a relative path against, or
     *     {@code null} for the active one
     * @param path        an absolute path, or one relative to the session workspace
     * @param reveal      {@code true} to reveal in the OS file manager
     * @param application the application identifier to open with, or {@code null}
     *     for the host's own default
     * @return how the gesture settled
     */
    default OpenOutcome openInHost(
            String sessionId, String path, boolean reveal, String application) {
        return openInHost(sessionId, path, reveal);
    }

    /**
     * How one host-open gesture settled, so the caller can report the reason.
     *
     * <p>The two failures are kept apart because they read differently to a user:
     * a path that names no file is a fact about the transcript (the tool wrote
     * nothing, or something removed it), while a launcher that would not start is
     * a fault on this machine and worth retrying.
     */
    enum OpenOutcome {
        /** The OS launcher accepted the path. */
        OPENED,
        /**
         * The path does not name an existing regular file on this host — the
         * usual cause being a file that was written and later removed, or a path
         * that never resolved to one at all. Workspace membership is not part of
         * this test.
         */
        UNRESOLVED_PATH,
        /** The path resolves but the desktop launcher could not be started. */
        LAUNCH_FAILED
    }

    /**
     * The desktop applications that may open {@code path} on this host, in the
     * order the OS prefers them.
     *
     * <p>This backs the delivery card's split button: the primary half needs a
     * named target, and the menu half lists the alternatives. A host that cannot
     * enumerate associations answers an empty list, which the control renders as
     * a plain "reveal in file manager" action rather than hiding itself.
     *
     * @param sessionId the session to resolve, or {@code null} for the active one
     * @param path      workspace-relative or absolute path inside the workspace
     * @return the applications, default first; empty when the host cannot
     *     enumerate them or the path does not resolve inside the workspace
     */
    default List<HostApplication> hostApplications(String sessionId, String path) {
        return List.of();
    }

    /**
     * One application registered to open a file, as the host reports it.
     *
     * @param id      stable identifier the open request echoes back
     * @param name    display name the menu row and primary label name
     * @param icon    icon URL, or {@code null} when the host offers none
     * @param defaultApplication whether the host marks this the default for the file
     */
    record HostApplication(String id, String name, String icon, boolean defaultApplication) {}

    /**
     * One entry inside a workspace directory listing.
     *
     * @param name      base entry name
     * @param path      workspace-relative POSIX path
     * @param directory whether this entry is a directory
     * @param size      file size in bytes, or 0 for directories
     */
    record DirectoryEntry(String name, String path, boolean directory, long size) {}

    /**
     * One workspace directory listing.
     *
     * @param path    workspace-relative POSIX path of the listed directory (empty for root)
     * @param entries immediate children, directories first
     */
    record DirectoryListing(String path, List<DirectoryEntry> entries) {
        public DirectoryListing {
            path = path != null ? path : "";
            entries = entries != null ? List.copyOf(entries) : List.of();
        }
    }

    /**
     * One file's content as the preview renders it.
     *
     * @param path the path as requested
     * @param kind how the viewer should render this file
     * @param text the decoded UTF-8 content; empty unless {@code kind} is {@link Kind#TEXT}
     */
    record TextFile(String path, Kind kind, String text) {

        public TextFile {
            text = text != null ? text : "";
        }

        /** How the viewer renders one file. */
        public enum Kind {
            /** Readable UTF-8 text. */
            TEXT,
            /** Not readable as UTF-8 text. */
            BINARY,
            /** Beyond the size budget; not read. */
            OVERSIZED
        }
    }

    /**
     * A port that serves nothing.
     *
     * @return a port answering empty for every request
     */
    static GatewayWorkspaceFilePort none() {
        return (_, _) -> Optional.empty();
    }
}
