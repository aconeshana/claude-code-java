package com.claudecode.cli;

import com.claudecode.core.state.CwdState;
import com.claudecode.permissions.PermissionGate;
import com.claudecode.runtime.query.QuerySession;
import com.claudecode.runtime.query.QuerySessionEnvironment;
import com.claudecode.services.config.SettingsReloadOrchestrator;
import com.claudecode.session.TranscriptRecorder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Moves a running session from one project root to another so a session belonging to a
 * different directory can be resumed in place instead of being handed back to the user as a
 * {@code cd … && claude --resume …} command.
 */
final class CliProjectSwitch {

    private static final Logger log = LoggerFactory.getLogger(CliProjectSwitch.class);

    private final QuerySession engine;
    private final TranscriptRecorder transcriptRecorder;
    private final PermissionGate permissionGate;
    private final SettingsReloadOrchestrator settingsReload;

    private final AtomicReference<PendingGitStatus> pendingGitStatus = new AtomicReference<>();

    private record PendingGitStatus(String cwd, String snapshot) {}

    /**
     * @param transcriptRecorder {@code null} when session persistence is off — nothing to move
     */
    CliProjectSwitch(QuerySession engine,
                     TranscriptRecorder transcriptRecorder,
                     PermissionGate permissionGate,
                     SettingsReloadOrchestrator settingsReload) {
        this.engine = engine;
        this.transcriptRecorder = transcriptRecorder;
        this.permissionGate = permissionGate;
        this.settingsReload = settingsReload;
    }

    /**
     * The project the session currently belongs to, read live rather than captured, so
     * assembly-time wiring keeps resolving correctly after a switch.
     */
    static String currentProjectRoot() {
        Path original = CwdState.getOriginalCwd();
        return original != null ? original.toString() : System.getProperty("user.dir");
    }

    /**
     * Blocking half: rejects an unusable target before anything is committed, and runs the git
     * subprocesses the target's status block needs. The result is staged, not installed.
     *
     * @throws IOException if the target is not an existing, readable directory
     */
    void prepare(String targetCwd) throws IOException {
        Path target = normalize(targetCwd);
        if (!Files.isDirectory(target)) {
            throw new IOException("Project directory no longer exists: " + targetCwd);
        }
        if (!Files.isReadable(target)) {
            throw new IOException("Project directory is not readable: " + targetCwd);
        }
        String resolved = target.toString();
        pendingGitStatus.set(new PendingGitStatus(
            resolved, QuerySessionEnvironment.computeGitStatusSnapshot(resolved)));
    }

    /**
     * Event-loop half: flips the three cwd values and repoints the singletons that hold a
     * root. The git subprocesses already ran in {@link #prepare}; what remains is field
     * assignments, object swaps, and the settings re-read.
     */
    void apply(String targetCwd) {
        Path target = normalize(targetCwd);
        String resolved = target.toString();
        PendingGitStatus staged = pendingGitStatus.getAndSet(null);

        Path previous = Path.of(currentProjectRoot());
        if (previous.equals(target)) return;

        // Project identity first: everything below reads it back through CwdState.
        CwdState.setOriginalCwd(target);
        // Shell cwd, user.dir, and the CwdChanged hook — the same channel a Bash `cd` uses.
        engine.configuration().workingDirectoryController().update(previous, target);
        engine.configuration().getConfig().setGitStatusWorkingDirectory(resolved);
        if (staged != null && staged.cwd().equals(resolved)) {
            QuerySessionEnvironment.publishGitStatusSnapshot(staged.snapshot());
        }

        if (transcriptRecorder != null) transcriptRecorder.retargetProject(resolved);

        if (permissionGate != null) {
            permissionGate.retargetProject(target,
                CliToolchainAssembler.newPermissionPathContext(target, target));
        }

        if (settingsReload != null) {
            try {
                settingsReload.retargetProject(resolved);
            } catch (IOException e) {
                // The gate and hook engine already hold the target project's merged view;
                // only the file watcher failed to re-arm, so hot reload degrades to none.
                log.warn("Settings hot-reload not re-armed for {}: {}", resolved, e.getMessage());
            }
        }
    }

    private static Path normalize(String cwd) {
        return Path.of(cwd).toAbsolutePath().normalize();
    }
}
