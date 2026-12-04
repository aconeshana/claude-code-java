package com.claudecode.gateway;

import com.claudecode.core.annotation.Explanation;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

/**
 * Extends one process's own file-preview port with the sessions other
 * interactive processes host.
 */
@Explanation("The refactor moved the gateway out of each TUI process; this restores the "
    + "remote-session file previews the in-process gateway got for free")
class RemoteWorkspaceFilePort implements GatewayWorkspaceFilePort {

    private final GatewayWorkspaceFilePort local;
    private final RemoteWorkerPool remotes;

    /**
     * @param local   this process's own sessions (its engine and any workspace
     *                root it can resolve itself)
     * @param remotes the pool routing sessions to other processes
     */
    RemoteWorkspaceFilePort(GatewayWorkspaceFilePort local, RemoteWorkerPool remotes) {
        this.local = local;
        this.remotes = remotes;
    }

    /**
     * The addressed file, from this process when it can resolve the session and
     * from the owning process's working directory otherwise.
     *
     * <p>A remote read is anchored at the work directory the owner reported, so
     * the same containment rule applies to it as to a local one: the path must
     * resolve inside that root after symbolic links are followed.
     */
    @Override
    public Optional<TextFile> read(String sessionId, String path) {
        Optional<TextFile> own = local.read(sessionId, path);
        if (own.isPresent()) return own;
        return remotes.workDirOf(sessionId)
            .flatMap(workDir -> GatewayWorkspaceFiles.read(Path.of(workDir), path));
    }

    @Override
    public Optional<DirectoryListing> list(String sessionId, String dir) {
        Optional<DirectoryListing> own = local.list(sessionId, dir);
        if (own.isPresent()) return own;
        return remotes.workDirOf(sessionId)
            .flatMap(workDir -> GatewayWorkspaceFiles.list(Path.of(workDir), dir));
    }

    @Override
    public OpenOutcome openInHost(String sessionId, String path, boolean reveal, String application) {

        OpenOutcome own = local.openInHost(sessionId, path, reveal, application);
        if (own == OpenOutcome.OPENED) return own;
        return remotes.workDirOf(sessionId)
            .map(workDir -> GatewayWorkspaceFiles.openInHost(Path.of(workDir), path, reveal, application))
            .orElse(own);
    }

    /**
     * The desktop applications for a file, from whichever root owns the session.
     *
     * <p>An empty local answer is not a miss here the way it is for a read: a
     * host with no association query answers empty for every path, so falling
     * through would only repeat the same query against the same desktop. The
     * local port is therefore asked once and its answer taken as final.
     */
    @Override
    public List<HostApplication> hostApplications(String sessionId, String path) {
        List<HostApplication> own = local.hostApplications(sessionId, path);
        if (!own.isEmpty()) return own;
        return remotes.workDirOf(sessionId)
            .map(workDir -> GatewayWorkspaceFiles.hostApplications(Path.of(workDir), path))
            .orElseGet(List::of);
    }
}