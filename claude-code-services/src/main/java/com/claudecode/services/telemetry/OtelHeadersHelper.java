package com.claudecode.services.telemetry;

import com.claudecode.core.process.ProcessTreeTerminator;
import com.claudecode.core.platform.Platform;
import com.claudecode.core.process.ExecutableFinder;
import com.claudecode.core.serialization.JsonUtils;
import com.fasterxml.jackson.databind.JsonNode;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Dynamic OpenTelemetry header provider executing the user/managed {@code otelHeadersHelper}
 * command with TTL caching, matching Claude Code 2.1.311 ({@code mod#169} {@code $8r}).
 */
public final class OtelHeadersHelper {

    private static final Logger log = LoggerFactory.getLogger(OtelHeadersHelper.class);
    private static final long EXEC_TIMEOUT_SECONDS = 30L;
    private static final long MAX_FAILURE_BACKOFF_MS = 30_000L;
    private static final int MAX_CAPTURE_BYTES = 1024 * 1024;

    private final String command;
    private final long debounceMs;
    private final long failureBackoffMs;
    private final Path workingDirectory;
    private final LongSupplier clock;

    private Map<String, String> cachedHeaders;
    private long cachedAtMs;
    private long lastFailureAtMs;
    private String lastFailure;

    public OtelHeadersHelper(String command, long debounceMs, Path workingDirectory) {
        this(command, debounceMs, workingDirectory, System::currentTimeMillis);
    }

    OtelHeadersHelper(String command, long debounceMs, Path workingDirectory, LongSupplier clock) {
        this.command = StringUtils.trimToNull(command);
        this.debounceMs = Math.max(1_000L, debounceMs);
        this.failureBackoffMs = Math.min(this.debounceMs, MAX_FAILURE_BACKOFF_MS);
        this.workingDirectory = workingDirectory;
        this.clock = clock;
    }

    public boolean isConfigured() {
        return command != null;
    }

    public synchronized Map<String, String> resolveHeaders() {
        if (command == null) {
            return Map.of();
        }
        long now = clock.getAsLong();
        if (cachedHeaders != null && (now - cachedAtMs) < debounceMs) {
            return cachedHeaders;
        }
        if (lastFailureAtMs > 0L && (now - lastFailureAtMs) < failureBackoffMs) {
            return cachedHeaders != null ? cachedHeaders : Map.of();
        }
        try {
            Map<String, String> fresh = executeHelper();
            cachedHeaders = Collections.unmodifiableMap(fresh);
            cachedAtMs = clock.getAsLong();
            lastFailureAtMs = 0L;
            lastFailure = null;
            return cachedHeaders;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            recordFailure(e);
            return cachedHeaders != null ? cachedHeaders : Map.of();
        } catch (Exception e) {
            recordFailure(e);
            return cachedHeaders != null ? cachedHeaders : Map.of();
        }
    }

    private void recordFailure(Exception e) {
        lastFailureAtMs = clock.getAsLong();
        String msg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
        if (!Strings.CS.equals(lastFailure, msg)) {
            lastFailure = msg;
            log.warn("[3P telemetry] otelHeadersHelper failed (OpenTelemetry export headers unavailable): {}", msg);
        }
    }

    public synchronized String lastFailure() {
        return lastFailure;
    }

    public synchronized void clearCache() {
        cachedHeaders = null;
        cachedAtMs = 0L;
        lastFailureAtMs = 0L;
        lastFailure = null;
    }

    private Map<String, String> executeHelper() throws IOException, InterruptedException {
        ProcessBuilder pb = buildProcess(command, workingDirectory);
        pb.redirectErrorStream(false);
        Process process = pb.start();
        AtomicReference<String> stdoutRef = new AtomicReference<>("");
        AtomicReference<String> stderrRef = new AtomicReference<>("");
        Thread stdoutDrainer = Thread.ofVirtual().start(() ->
            stdoutRef.set(drainBounded(process.getInputStream())));
        Thread stderrDrainer = Thread.ofVirtual().start(() ->
            stderrRef.set(drainBounded(process.getErrorStream())));
        boolean finished;
        try {
            finished = process.waitFor(EXEC_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            ProcessTreeTerminator.terminateNow(process);
            throw e;
        }
        if (!finished) {
            ProcessTreeTerminator.terminateNow(process);
            stdoutDrainer.join(1_000L);
            stderrDrainer.join(1_000L);
            throw new IOException("otelHeadersHelper timed out after " + EXEC_TIMEOUT_SECONDS + "s");
        }
        stdoutDrainer.join(2_000L);
        stderrDrainer.join(2_000L);
        String stdout = stdoutRef.get().trim();
        String stderr = stderrRef.get().trim();
        int exitCode = process.exitValue();
        if (exitCode != 0) {
            throw new IOException("exited " + exitCode + (stderr.isEmpty() ? "" : ": " + stderr));
        }
        if (stdout.isEmpty()) {
            throw new IOException("otelHeadersHelper did not return a valid value");
        }
        JsonNode root;
        try {
            root = JsonUtils.getMapper().readTree(stdout);
        } catch (Exception e) {
            throw new IOException("otelHeadersHelper did not return valid JSON", e);
        }
        if (root == null || !root.isObject()) {
            throw new IOException("otelHeadersHelper must return a JSON object with string key-value pairs");
        }
        Map<String, String> headers = new LinkedHashMap<>();
        for (var entry : root.properties()) {
            if (!entry.getValue().isTextual()) {
                throw new IOException("otelHeadersHelper returned non-string value for key \""
                    + entry.getKey() + "\"");
            }
            headers.put(entry.getKey(), entry.getValue().asText());
        }
        return headers;
    }

    static ProcessBuilder buildProcess(String command, Path cwd) {
        // Mirror 2.1.311: if command points directly to an existing executable file, exec directly;
        // otherwise execute through the platform shell.
        Path candidate = resolveCandidatePath(command, cwd);
        ProcessBuilder pb;
        if (candidate != null && Files.isRegularFile(candidate) && Files.isExecutable(candidate)) {
            pb = new ProcessBuilder(candidate.toString());
        } else {
            pb = Platform.IS_WINDOWS
                ? new ProcessBuilder(ExecutableFinder.pathOrName("cmd.exe"), "/c", command)
                : new ProcessBuilder("/bin/sh", "-c", command);
        }
        if (cwd != null && Files.isDirectory(cwd)) {
            pb.directory(cwd.toFile());
        }
        return pb;
    }

    private static Path resolveCandidatePath(String command, Path cwd) {
        try {
            return cwd != null ? cwd.resolve(command) : Path.of(command);
        } catch (InvalidPathException _) {
            return null;
        }
    }

    private static String drainBounded(InputStream in) {
        if (in == null) {
            return "";
        }
        try (InputStream stream = in; ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int remaining = MAX_CAPTURE_BYTES;
            int read;
            while ((read = stream.read(buf)) != -1) {
                if (remaining > 0) {
                    int toWrite = Math.min(read, remaining);
                    out.write(buf, 0, toWrite);
                    remaining -= toWrite;
                }
            }
            return out.toString(StandardCharsets.UTF_8);
        } catch (IOException _) {
            return "";
        }
    }

    static String normalizeHeaderKey(String key) {
        return key == null ? "" : key.trim().toLowerCase(Locale.ROOT);
    }
}
