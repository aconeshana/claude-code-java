package com.claudecode.services.git;

import org.apache.commons.lang3.Strings;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.claudecode.core.process.ProcessRunner;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * Best-effort helper that keeps a settings file pattern out of git by appending it to the user's
 * <b>global</b> gitignore ({@code ~/.config/git/ignore}) rather than the per-project
 * {@code.gitignore} — done once, it applies to every repo on the machine.
 */
public final class GitignoreHelper {

    private static final Logger LOG = LoggerFactory.getLogger(GitignoreHelper.class);
    private static final Duration GIT_TIMEOUT = Duration.ofSeconds(3);

    private GitignoreHelper() {}

    /**
     * Ensures {@code relativePath} is covered by the global gitignore belonging
     * to {@code home}.
     *
     * <p>The home directory is a parameter rather than a hidden read of
     * {@code user.home} so the write target and the {@code HOME} handed to git
     * are provably the same value: the reader and writer of the global ignore
     * file cannot drift apart, and a caller with an authoritative home (for
     * example a session that resolved its configuration directory explicitly)
     * does not have to mutate a global system property to be honored.
     */
    public static void addFileGlobRuleToGitignore(String relativePath, String cwd, Path home) {
        try {
            if (home == null || cwd == null) return;
            Path workingDir = Path.of(cwd);
            if (!Files.isDirectory(workingDir)) return;
            if (!isInsideGitRepo(cwd, home)) return;
            if (isPathGitignored(relativePath, cwd, home)) return;
            // Re-check after git subprocesses return so an async helper cannot
            // recreate files inside a temporary workspace that was already torn down.
            if (!Files.isDirectory(workingDir)) return;

            String entry = "**/" + relativePath;
            Path globalGitignore = home.resolve(".config").resolve("git").resolve("ignore");
            Files.createDirectories(globalGitignore.getParent());
            if (Files.isReadable(globalGitignore)) {
                String content = Files.readString(globalGitignore);
                if (Strings.CS.contains(content, entry)) return;
                Files.writeString(globalGitignore, "\n" + entry + "\n", StandardOpenOption.APPEND);
            } else {
                Files.writeString(globalGitignore, entry + "\n");
            }
        } catch (Exception e) {
            LOG.warn("Failed to add {} to global gitignore: {}", relativePath, e.getMessage());
        }
    }

    private static boolean isInsideGitRepo(String cwd, Path home) {
        var result = ProcessRunner.run(List.of("git", "rev-parse", "--is-inside-work-tree"),
            Path.of(cwd), GIT_TIMEOUT, Map.of("HOME", home.toString()));
        return result.succeeded() && Strings.CS.equals("true", result.stdout().strip());
    }

    private static boolean isPathGitignored(String relativePath, String cwd, Path home) {
        return ProcessRunner.run(List.of("git", "check-ignore", "--", relativePath),
            Path.of(cwd), GIT_TIMEOUT, Map.of("HOME", home.toString())).succeeded();
    }
}
