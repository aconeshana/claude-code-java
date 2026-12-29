package com.claudecode.lsp;

import com.claudecode.core.process.ExecutableFinder;
import com.claudecode.core.process.ProcessResult;
import com.claudecode.core.process.ProcessRunner;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

final class GitignoreFilter {

    private static final Duration PROCESS_TIMEOUT = Duration.ofSeconds(10);

    private GitignoreFilter() {}

    /**
     * Returns the subset of {@code filePaths} that git considers ignored, relative to {@code repoRoot}.
     */
    static Set<String> ignoredPaths(Path repoRoot, List<String> filePaths) {
        if (repoRoot == null || filePaths.isEmpty()) return Set.of();
        // Without -z, Git quotes backslashes and non-ASCII bytes, breaking
        // equality with the original LSP path. Stdin also avoids argv limits.
        ProcessResult result = ProcessRunner.runWithInput(
            List.of(ExecutableFinder.pathOrName("git"), "check-ignore", "--stdin", "-z"),
            repoRoot, PROCESS_TIMEOUT, String.join("\0", filePaths) + '\0');
        if (!result.succeeded() || result.stdout().isEmpty()) return Set.of();
        Set<String> ignored = new HashSet<>();
        Collections.addAll(ignored, result.stdout().split("\0"));
        return ignored;
    }
}
