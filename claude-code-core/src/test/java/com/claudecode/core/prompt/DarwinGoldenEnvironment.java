package com.claudecode.core.prompt;

import com.claudecode.core.process.SubprocessEnvironment;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.Map;

/**
 * Stubs the platform identity the frozen TS goldens were captured with
 * ({@code Platform: darwin}, {@code Shell: zsh}, {@code OS Version: Darwin 23.5.0}).
 */
final class DarwinGoldenEnvironment {

    private static final String CAPTURED_KERNEL_RELEASE = "23.5.0";

    private static String osName;
    private static String osVersion;
    private static Path stubBinDir;

    private DarwinGoldenEnvironment() {}

    static void stub() {
        osName = System.setProperty("os.name", "Mac OS X");
        osVersion = System.setProperty("os.version", CAPTURED_KERNEL_RELEASE);
        stubBinDir = createUnameStub();
        SubprocessEnvironment.updateRuntime(Map.of(
            "SHELL", "/bin/zsh",
            "PATH", stubBinDir + ":" + SubprocessEnvironment.get("PATH")));
    }

    private static Path createUnameStub() {
        try {
            Path dir = Files.createTempDirectory("darwin-golden-bin");
            Path uname = dir.resolve("uname");
            Files.writeString(uname, "#!/bin/sh\necho " + CAPTURED_KERNEL_RELEASE + "\n",
                StandardCharsets.UTF_8);
            // A non-executable stub would silently fall through to the host's
            // uname and fail the goldens with a confusing kernel-string diff, so
            // surface the cause here instead.
            if (!uname.toFile().setExecutable(true, false)) {
                throw new IOException("cannot mark the uname stub executable: " + uname);
            }
            return dir;
        } catch (IOException e) {
            throw new UncheckedIOException("cannot create the uname stub", e);
        }
    }

    static void restore() {
        if (osName == null) System.clearProperty("os.name");
        else System.setProperty("os.name", osName);
        if (osVersion == null) System.clearProperty("os.version");
        else System.setProperty("os.version", osVersion);
        SubprocessEnvironment.clearRuntimeOverrides();
        deleteStubBinDir();
        osName = null;
        osVersion = null;
    }

    private static void deleteStubBinDir() {
        if (stubBinDir == null) return;
        try (var entries = Files.walk(stubBinDir)) {
            entries.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException _) {
                    // A leaked temp dir must not fail the suite.
                }
            });
        } catch (IOException _) {
            // Same: best-effort cleanup only.
        }
        stubBinDir = null;
    }
}