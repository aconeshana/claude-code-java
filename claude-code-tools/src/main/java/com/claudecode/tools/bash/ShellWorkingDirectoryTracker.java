package com.claudecode.tools.bash;

import com.claudecode.core.engine.ToolExecutionContext;
import com.claudecode.core.engine.WorkingDirectoryController;
import com.claudecode.permissions.WorkingDirectoryPaths;
import com.claudecode.tools.tasks.TaskOutputPaths;
import com.claudecode.core.config.EnvUtils;
import com.claudecode.core.io.FileUtils;
import com.claudecode.core.io.PathUtils;
import com.claudecode.core.platform.Platform;
import com.claudecode.core.process.SubprocessEnvironment;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.function.Function;

import org.apache.commons.lang3.StringUtils;

/**
 * Captures a successful foreground Bash command's physical {@code pwd -P} and
 * publishes the resulting session cwd before the caller continues.
 *
 * <ul>
 *   <li>appends
 *       {@code pwd -P} to a Claude temp file.</li>
 *   <li>consumes the file synchronously after the
 *       command and updates only foreground/main-session cwd state.</li>
 *   <li>restores
 *       original cwd for maintain mode or when the observed cwd is outside all
 *       allowed working directories.</li>
 * </ul>
 */
public final class ShellWorkingDirectoryTracker {

    private final Path previous;
    private final Path trackingFile;
    private final WorkingDirectoryController controller;
    private final Function<String, String> envLookup;

    private ShellWorkingDirectoryTracker(Path previous, Path trackingFile,
                                         WorkingDirectoryController controller,
                                         Function<String, String> envLookup) {
        this.previous = previous;
        this.trackingFile = trackingFile;
        this.controller = controller;
        this.envLookup = envLookup;
    }

    /**
     * Outcome of checking whether the shell's working directory still exists before spawning a
     * child process, mirroring official Claude Code 2.1.311's missing-cwd recovery chain
     * ({@code [originalCwd, homeDir, tmpDir]}).
     */
    sealed interface CwdRecovery {
        /** Directory is intact and usable as-is. */
        record Intact(Path cwd) implements CwdRecovery {}
        /** Directory was deleted, but recovered cleanly to {@code originalCwd} so execution may proceed. */
        record Recovered(Path cwd) implements CwdRecovery {}
        /** Command must not execute yet (either fell back beyond {@code originalCwd} or no candidate exists). */
        record Refused(String message) implements CwdRecovery {}
    }

    /**
     * Verifies {@code context.workingDirectory()} exists before launching a shell subprocess.
     *
     * <p>When the directory has been deleted or moved, searches {@code [originalCwd, homeDir, tmpDir]}
     * in order:
     * <ul>
     *   <li>If {@code originalCwd} (index 0) exists, updates the session cwd and proceeds directly.</li>
     *   <li>If {@code originalCwd} is also gone and recovery falls back to {@code homeDir} or
     *       {@code tmpDir} (index &gt; 0), updates the session cwd and returns a refusal message asking
     *       the caller to re-issue the command from the recovered directory.</li>
     *   <li>If no candidate exists, returns a refusal asking the user to restart from an existing
     *       directory.</li>
     * </ul>
     */
    static CwdRecovery recoverIfMissing(
            ToolExecutionContext context, Function<String, String> envLookup) {
        Path requested = Path.of(context.workingDirectory());
        return recoverIfMissing(requested, context.workingDirectoryController(),
            envLookup != null ? envLookup : SubprocessEnvironment::get,
            System.getProperty("user.home"), System.getProperty("java.io.tmpdir"));
    }

    static CwdRecovery recoverIfMissing(
            Path requested, WorkingDirectoryController controller,
            Function<String, String> envLookup, String homeDirProp, String tmpDirProp) {
        if (resolveExistingDirectory(requested) != null) {
            return new CwdRecovery.Intact(requested);
        }
        WorkingDirectoryController actual = controller != null
            ? controller : WorkingDirectoryController.NOOP;
        Path original = actual.originalDirectory();
        Path home = StringUtils.isNotBlank(homeDirProp) ? Path.of(homeDirProp) : null;
        String envTmp = envLookup != null ? envLookup.apply("CLAUDE_CODE_TMPDIR") : null;
        Path tmp = StringUtils.isNotBlank(envTmp)
            ? Path.of(envTmp)
            : (StringUtils.isNotBlank(tmpDirProp) ? Path.of(tmpDirProp) : Path.of("/tmp"));

        List<Path> candidates = List.of(
            original != null ? original : Path.of(""),
            home != null ? home : Path.of(""),
            tmp);
        Path recovered = null;
        int recoveredIndex = -1;
        for (int i = 0; i < candidates.size(); i++) {
            Path candidate = candidates.get(i);
            if (candidate.toString().isEmpty()) continue;
            Path resolved = resolveExistingDirectory(candidate);
            if (resolved != null) {
                recovered = resolved;
                recoveredIndex = i;
                break;
            }
        }
        if (recovered == null) {
            return new CwdRecovery.Refused(
                "Working directory \"" + requested + "\" no longer exists. "
                    + "Please restart Claude from an existing directory.");
        }
        if (actual.mutable()) {
            actual.update(requested.toAbsolutePath().normalize(), recovered);
        } else if (recoveredIndex > 0) {
            return new CwdRecovery.Refused(
                "Working directory \"" + requested + "\" no longer exists.");
        }
        if (recoveredIndex > 0) {
            return new CwdRecovery.Refused(
                "Working directory \"" + requested + "\" was deleted; shell cwd recovered to \""
                    + recovered + "\". Re-issue your command (it will run from the recovered directory).");
        }
        return new CwdRecovery.Recovered(recovered);
    }

    private static Path resolveExistingDirectory(Path candidate) {
        if (candidate == null) return null;
        try {
            Path real = candidate.toRealPath();
            return Files.isDirectory(real) ? real : null;
        } catch (IOException | RuntimeException _) {
            return null;
        }
    }

    public static ShellWorkingDirectoryTracker start(
            ToolExecutionContext context, Function<String, String> envLookup) throws IOException {
        return start(Path.of(context.workingDirectory()),
            context.workingDirectoryController(), envLookup);
    }

    public static ShellWorkingDirectoryTracker start(
            Path cwd, WorkingDirectoryController controller,
            Function<String, String> envLookup) throws IOException {
        WorkingDirectoryController actual = controller != null
            ? controller : WorkingDirectoryController.NOOP;
        if (!actual.mutable()) {
            return new ShellWorkingDirectoryTracker(cwd, null, actual, envLookup);
        }
        Path dir = TaskOutputPaths.claudeTempDir();
        Files.createDirectories(dir);
        Path file = Files.createTempFile(dir, "claude-pwd-", ".tmp");
        return new ShellWorkingDirectoryTracker(cwd.toAbsolutePath().normalize(), file,
            actual, envLookup != null ? envLookup : SubprocessEnvironment::get);
    }

    /** Returns the command with cwd capture appended, or the original command when disabled. */
    public String wrap(String command) {
        if (trackingFile == null) return command;
        String shellPath = Platform.IS_WINDOWS
            ? PathUtils.windowsPathToPosixPath(trackingFile.toString())
            : trackingFile.toString();
        // On Windows git-bash renders pwd -P through its MSYS mount table, which
        // is not invertible from the Java side (custom mounts like /tmp → D:\Temp
        // turn the real path into /tmp/... and the converted result points at a
        // nonexistent location). Git-for-Windows' pwd builtin supports -W, which
        // prints the Windows form directly.
        String pwd = Platform.IS_WINDOWS ? "pwd -W" : "pwd -P";
        return command + " && " + pwd + " >| " + shellQuote(shellPath);
    }

    /**
     * Applies the final cwd and returns the user-visible reset warning, if any.
     * Always removes the tracking file.
     */
    public String finish() {
        if (trackingFile == null) return null;
        try {
            String raw = Files.readString(trackingFile, StandardCharsets.UTF_8).trim();
            if (raw.isEmpty()) return null;
            // On Windows the capture uses pwd -W, so raw is already the Windows
            // form (with forward slashes, which Path.of accepts as-is); the old
            // POSIX→Windows conversion misread MSYS-mounted pwds (/tmp → D:\Temp).
            Path observed = Path.of(raw).toRealPath();
            if (observed.equals(previous)) return null;

            boolean maintain = EnvUtils.isEnvTruthy(
                envLookup.apply("CLAUDE_BASH_MAINTAIN_PROJECT_WORKING_DIR"));
            boolean outsideAllowed = !isWithinAllowedDirectories(
                observed, controller.allowedDirectories());
            Path original = controller.originalDirectory();
            if (original == null) original = previous;
            original = original.toAbsolutePath().normalize();
            Path finalDirectory = maintain || outsideAllowed ? original : observed;
            controller.update(previous, finalDirectory);
            return outsideAllowed && !maintain
                ? "Shell cwd was reset to " + original
                : null;
        } catch (IOException | RuntimeException _) {
            return null;
        } finally {
            discard();
        }
    }

    /** Removes the tracking file without publishing a cwd (timeout/spawn failure). */
    public void discard() {
        if (trackingFile == null) return;
        try {
            Files.deleteIfExists(trackingFile);
        } catch (IOException _) {
            // Best-effort cleanup only.
        }
    }

    private static boolean isWithinAllowedDirectories(Path candidate, List<Path> allowed) {
        if (allowed == null || allowed.isEmpty()) return false;
        for (Path checked : FileUtils.pathsForPermissionCheck(candidate)) {
            boolean contained = false;
            for (Path root : allowed) {
                if (root != null && WorkingDirectoryPaths.isWithin(checked, root)) {
                    contained = true;
                    break;
                }
            }
            if (!contained) return false;
        }
        return true;
    }

    private static String shellQuote(String value) {
        return "'" + value.replace("'", "'\\''") + "'";
    }
}
