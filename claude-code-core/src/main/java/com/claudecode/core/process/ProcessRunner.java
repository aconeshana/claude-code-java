package com.claudecode.core.process;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/** Generic, throw-safe external-process runner shared across modules. */
public final class ProcessRunner {

    private ProcessRunner() {}

    /**
     * Runs {@code command} (program first) in {@code cwd}, returning a
     * {@link ProcessResult} that is never null and never throws.
     *
     * @param command full argv, non-null
     * @param cwd working directory, or {@code null} for the current one
     * @param timeout max wall-clock time, or zero/negative for no limit
     */
    public static ProcessResult run(List<String> command, Path cwd, Duration timeout) {
        return run(command, cwd, timeout, Map.of());
    }

    public static ProcessResult run(
        List<String> command, Path cwd, Duration timeout, Map<String, String> env) {
        return run(command, cwd, timeout, env, null);
    }

    /** Writes UTF-8 input concurrently with both output drains, within the same timeout. */
    public static ProcessResult runWithInput(
            List<String> command, Path cwd, Duration timeout, String input) {
        return run(command, cwd, timeout, Map.of(), input);
    }

    private static ProcessResult run(List<String> command, Path cwd, Duration timeout,
                                     Map<String, String> env, String input) {
        ProcessBuilder pb = new ProcessBuilder(command);
        if (cwd != null) pb.directory(cwd.toAbsolutePath().toFile());
        SubprocessEnvironment.applyTo(pb.environment());
        if (env != null && !env.isEmpty()) pb.environment().putAll(env);
        Process process;
        try {
            process = pb.start();
        } catch (IOException _) {
            return ProcessResult.failure();
        }
        try {
            try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
                if (input == null) {
                    try { process.getOutputStream().close(); } catch (IOException _) {}
                } else {
                    executor.submit(() -> {
                        try (var stream = process.getOutputStream()) {
                            stream.write(input.getBytes(StandardCharsets.UTF_8));
                        } catch (IOException _) {
                            // The child may reject input and exit early. Keep its exit status.
                        }
                    });
                }
                Future<String> stdout = executor.submit(() ->
                    new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
                Future<String> stderr = executor.submit(() ->
                    new String(process.getErrorStream().readAllBytes(), StandardCharsets.UTF_8));
                boolean finished;
                try {
                    finished = waitFor(process, timeout);
                } catch (InterruptedException _) {
                    Thread.currentThread().interrupt();
                    ProcessTreeTerminator.terminateNow(process);
                    return ProcessResult.failure();
                }
                if (!finished) {
                    ProcessTreeTerminator.terminateNow(process);
                    return ProcessResult.timeout();
                }
                try {
                    return new ProcessResult(stdout.get(), stderr.get(), process.exitValue(), false);
                } catch (InterruptedException _) {
                    Thread.currentThread().interrupt();
                    process.destroyForcibly();
                    return ProcessResult.failure();
                } catch (ExecutionException _) {
                    process.destroyForcibly();
                    return ProcessResult.failure();
                }
            }
        } finally {
            process.destroyForcibly();
        }
    }

    private static boolean waitFor(Process process, Duration timeout) throws InterruptedException {
        if (timeout == null || timeout.isZero() || timeout.isNegative()) {
            process.waitFor();
            return true;
        }
        return process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS);
    }
}
