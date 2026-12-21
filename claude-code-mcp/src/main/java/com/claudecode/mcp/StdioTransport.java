package com.claudecode.mcp;

import com.claudecode.core.engine.AbortController;
import com.claudecode.core.engine.AbortException;
import com.claudecode.core.platform.Platform;
import com.claudecode.core.process.ExecutableFinder;
import com.claudecode.core.process.SubprocessEnvironment;
import com.claudecode.core.serialization.JsonUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.nio.file.Path;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** MCP transport over subprocess stdin/stdout using JSON-RPC 2.0. */
public class StdioTransport implements McpTransport {

    private static final Logger LOG = LoggerFactory.getLogger(StdioTransport.class);

    private final McpServerConfig config;
    private Process process;
    private BufferedWriter writer;
    private BufferedReader reader;
    private volatile Thread readThread;
    private volatile Thread stderrThread;
    private final AtomicInteger requestId = new AtomicInteger(0);

    private final Map<Integer, CompletableFuture<JsonNode>> pending = new ConcurrentHashMap<>();
    private final Map<String, ServerRequestHandler> serverRequestHandlers = new ConcurrentHashMap<>();
    private final Map<String, NotificationHandler> notificationHandlers = new ConcurrentHashMap<>();

    private volatile boolean closed = false;

    private static final int MAX_STDERR_LINES = 20;
    private static final int MAX_STDERR_CHARS = 2048;
    private static final long CLOSE_PROCESS_WAIT_MS = 500L;
    private static final long CLOSE_READER_JOIN_MS = 100L;
    private final Deque<String> recentStderr = new ArrayDeque<>();

    /** Test hook: overrides both request timeouts when > 0. */
    long requestTimeoutOverrideMs = 0;

    public StdioTransport(McpServerConfig config) {
        this.config = config;
    }

    /**
     * Starts the MCP server subprocess plus the stdout reader and stderr
     * drain threads.
     */
    public void start() {
        try {
            List<String> command = new ArrayList<>();
            command.add(config.command());
            command.addAll(config.args());

            ProcessBuilder pb = new ProcessBuilder(command);
            pb.redirectErrorStream(false);

            // Merge environment variables
            Map<String, String> processEnv = pb.environment();
            SubprocessEnvironment.applyTo(processEnv);
            processEnv.putAll(config.env());

            process = pb.start();
            writer = new BufferedWriter(
                new OutputStreamWriter(process.getOutputStream(), StandardCharsets.UTF_8));
            reader = new BufferedReader(
                new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8));

            readThread = Thread.ofVirtual().name("mcp-stdio-read-" + config.name()).start(this::readLoop);
            stderrThread = Thread.ofVirtual().name("mcp-stdio-err-" + config.name()).start(this::drainStderr);

            LOG.debug("Started MCP server '{}': {} {}", config.name(), config.command(), config.args());
        } catch (IOException e) {
            throw new McpException(startFailureMessage(e, config.name(), config.command(),
                Platform.IS_WINDOWS,
                ExecutableFinder::find), e);
        }
    }

    /**
     * Builds the start-failure message. Under CreateProcess a bare command name
     * resolves only .exe, so a .cmd/.bat shim (npx, npm, pnpm) on the PATH still
     * fails with error=2 even though naming it explicitly — npx.cmd — would
     * launch. The remedy official Claude Code documents for Windows is wrapping
     * it with {@code cmd /c}; surface that when the PATH resolution maps the
     * command to such a shim. The finder is injected for tests.
     */
    static String startFailureMessage(IOException cause, String serverName, String command,
                                      boolean windows, Function<String, Optional<Path>> finder) {
        StringBuilder message = new StringBuilder("Failed to start MCP server '")
            .append(serverName).append('\'');
        if (windows) {
            String shim = cmdShim(command, finder);
            if (shim != null) {
                message.append(" — \"").append(command).append("\" resolves to \"")
                    .append(shim).append("\", which Windows cannot launch directly. ")
                    .append("Wrap it with cmd /c: command=\"cmd\", args=[\"/c\", \"")
                    .append(command).append("\", ...] (as official Claude Code documents for Windows)");
            }
        }
        return message.toString();
    }

    private static String cmdShim(String command, Function<String, Optional<Path>> finder) {
        if (StringUtils.isBlank(command)) return null;
        return finder.apply(command)
            .filter(p -> {
                String name = p.getFileName().toString().toLowerCase(Locale.ROOT);
                return Strings.CS.endsWith(name, ".cmd") || Strings.CS.endsWith(name, ".bat");
            })
            .map(Path::toString)
            .orElse(null);
    }

    private void readLoop() {
        try {
            String line;
            while (!closed && (line = reader.readLine()) != null) {
                if (StringUtils.isBlank(line)) continue;
                JsonNode msg;
                try {
                    msg = JsonUtils.getMapper().readTree(line);
                } catch (Exception _) {
                    // Some launchers (npx installing on first run) write plain
                    // text to stdout before the server speaks JSON-RPC — skip,
                    // don't kill the connection over it.
                    LOG.debug("Skipping non-JSON stdout line from '{}': {}",
                        config.name(), line.substring(0, Math.min(120, line.length())));
                    continue;
                }
                McpMessageDispatcher.dispatch(msg, pending,
                    serverRequestHandlers, notificationHandlers, this::writeReply);
            }
        } catch (IOException e) {
            if (!closed) {
                LOG.debug("MCP stdout read loop for '{}' ended: {}", config.name(), e.getMessage());
            }
        } finally {
            BufferedReader r = reader;
            if (r != null) {
                try {
                    r.close();
                } catch (IOException _) {
                    // Best-effort pipe cleanup on exit.
                }
            }
            failAllPending(closed
                ? "MCP server '" + config.name() + "' connection closed"
                : buildExitReason());
        }
    }

    private void drainStderr() {
        try (BufferedReader err = new BufferedReader(
                new InputStreamReader(process.getErrorStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = err.readLine()) != null) {
                LOG.debug("[{} stderr] {}", config.name(), line);
                String trimmed = line.strip();
                if (!trimmed.isEmpty()) {
                    synchronized (recentStderr) {
                        if (recentStderr.size() >= MAX_STDERR_LINES) {
                            recentStderr.removeFirst();
                        }
                        recentStderr.addLast(trimmed);
                    }
                }
            }
        } catch (IOException _) {
            // Process exit closes the pipe — normal shutdown path.
        }
    }

    private String buildExitReason() {
        Process proc = process;
        Integer exitCode = null;
        if (proc != null) {
            if (proc.isAlive()) {
                try {
                    proc.waitFor(250, TimeUnit.MILLISECONDS);
                } catch (InterruptedException _) {
                    Thread.currentThread().interrupt();
                }
            }
            if (!proc.isAlive()) {
                exitCode = proc.exitValue();
                Thread errThread = stderrThread;
                if (errThread != null && errThread != Thread.currentThread()) {
                    try {
                        errThread.join(250);
                    } catch (InterruptedException _) {
                        Thread.currentThread().interrupt();
                    }
                }
            }
        }
        String stderrSummary;
        synchronized (recentStderr) {
            if (recentStderr.isEmpty()) {
                stderrSummary = "";
            } else {
                String joined = String.join(" | ", recentStderr);
                stderrSummary = joined.length() > MAX_STDERR_CHARS
                    ? joined.substring(0, MAX_STDERR_CHARS) + "..."
                    : joined;
            }
        }
        StringBuilder sb = new StringBuilder("MCP server '").append(config.name()).append('\'');
        if (exitCode != null) {
            sb.append(" exited with code ").append(exitCode);
        } else {
            sb.append(" closed connection");
        }
        if (!stderrSummary.isEmpty()) {
            sb.append(": ").append(stderrSummary);
        }
        return sb.toString();
    }

    private void failAllPending(String reason) {
        for (Integer id : pending.keySet()) {
            CompletableFuture<JsonNode> f = pending.remove(id);
            if (f != null) f.completeExceptionally(new McpException(reason));
        }
    }

    private void writeReply(ObjectNode reply) {
        try {
            writeLine(JsonUtils.getMapper().writeValueAsString(reply));
        } catch (IOException e) {
            throw writeFailure("Failed to reply to server request on '" + config.name() + "'", e);
        }
    }

    private McpException writeFailure(String defaultMessage, IOException cause) {
        Process proc = process;
        if (!closed && proc != null) {
            if (proc.isAlive()) {
                try {
                    proc.waitFor(250, TimeUnit.MILLISECONDS);
                } catch (InterruptedException _) {
                    Thread.currentThread().interrupt();
                }
            }
            if (!proc.isAlive()) {
                return new McpException(buildExitReason(), cause);
            }
        }
        return new McpException(defaultMessage, cause);
    }

    private synchronized void writeLine(String line) throws IOException {
        writer.write(line);
        writer.newLine();
        writer.flush();
    }

    private long requestTimeoutMs(String method) {
        if (requestTimeoutOverrideMs > 0) return requestTimeoutOverrideMs;
        return McpTimeouts.operationTimeout(method).toMillis();
    }

    @Override
    public JsonNode sendRequest(String method, JsonNode params) {
        return sendRequest(method, params, null);
    }

    @Override
    public JsonNode sendRequest(String method, JsonNode params, AbortController abortController) {
        if (abortController != null && abortController.isAborted()) {
            throw new AbortException("Operation was aborted");
        }
        if (!isConnected()) {
            if (process != null && !process.isAlive() && !closed) {
                throw new McpException(buildExitReason());
            }
            throw new McpException("Transport not connected for server '" + config.name() + "'");
        }

        McpJsonRpcRequests.Prepared prepared =
            McpJsonRpcRequests.prepare(requestId, method, params);
        int id = prepared.id();
        ObjectNode request = prepared.request();

        CompletableFuture<JsonNode> future = new CompletableFuture<>();
        pending.put(id, future);
        AutoCloseable abortRegistration = abortController == null
            ? null
            : abortController.registerOnAbort(() -> {
                pending.remove(id);
                try {
                    ObjectNode cancelParams = JsonUtils.getMapper().createObjectNode();
                    cancelParams.put("requestId", id);
                    cancelParams.put("reason", "Operation was aborted");
                    sendNotification("notifications/cancelled", cancelParams);
                } catch (RuntimeException _) {
                    // Best-effort cancellation notification
                }
                future.completeExceptionally(new AbortException("Operation was aborted"));
            });
        try {
            try {
                writeLine(JsonUtils.getMapper().writeValueAsString(request));
            } catch (IOException e) {
                pending.remove(id);
                throw writeFailure("Communication error with MCP server '" + config.name() + "'", e);
            }

            long timeoutMs = requestTimeoutMs(method);
            try {
                return future.get(timeoutMs, TimeUnit.MILLISECONDS);
            } catch (ExecutionException e) {
                if (e.getCause() instanceof AbortException abort) throw abort;
                if (e.getCause() instanceof McpException mcp) throw mcp;
                throw new McpException("MCP request " + method + " to '" + config.name()
                    + "' failed: " + e.getCause(), e.getCause());
            } catch (TimeoutException _) {
                pending.remove(id);
                throw new McpException("MCP request " + method + " to '" + config.name()
                    + "' timed out after " + timeoutMs + "ms");
            } catch (InterruptedException _) {
                pending.remove(id);
                if (abortController != null && abortController.isAborted()) {
                    throw new AbortException("Operation was aborted");
                }
                Thread.currentThread().interrupt();
                throw new McpException("Interrupted waiting for MCP response from '"
                    + config.name() + "'");
            }
        } finally {
            if (abortRegistration != null) {
                try {
                    abortRegistration.close();
                } catch (Exception _) {
                    // Best-effort cleanup
                }
            }
        }
    }

    @Override
    public void sendNotification(String method, JsonNode params) {
        if (!isConnected()) {
            if (process != null && !process.isAlive() && !closed) {
                throw new McpException(buildExitReason());
            }
            throw new McpException("Transport not connected for server '" + config.name() + "'");
        }
        try {
            ObjectNode notif = JsonUtils.getMapper().createObjectNode();
            notif.put("jsonrpc", "2.0");
            notif.put("method", method);
            if (params != null) notif.set("params", params);
            writeLine(JsonUtils.getMapper().writeValueAsString(notif));
        } catch (IOException e) {
            throw writeFailure("Failed to send notification " + method
                + " to '" + config.name() + "'", e);
        }
    }

    @Override
    public void onServerRequest(String method, ServerRequestHandler handler) {
        if (method == null || handler == null) return;
        serverRequestHandlers.put(method, handler);
    }

    @Override
    public void onNotification(String method, NotificationHandler handler) {
        if (method == null || handler == null) return;
        notificationHandlers.put(method, handler);
    }

    @Override
    public boolean isConnected() {
        return process != null && process.isAlive();
    }

    @Override
    public void close() throws Exception {
        closed = true;
        failAllPending("MCP server '" + config.name() + "' connection closed");
        // Kill the subprocess tree BEFORE closing streams: calling reader.close()
        // while readLoop() is blocked inside readLine() contends on BufferedReader's
        // internal monitor and stalls exit until the child shuts down on its own.
        Process proc = process;
        if (proc != null) {
            terminateProcessTree(proc);
        }
        BufferedWriter out = writer;
        if (out != null) {
            try {
                out.close();
            } catch (IOException _) {
                // Best-effort stdin cleanup after process termination.
            }
        }
        if (proc != null) {
            try {
                proc.waitFor(CLOSE_PROCESS_WAIT_MS, TimeUnit.MILLISECONDS);
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
        }
        Thread readerWorker = readThread;
        if (readerWorker != null && readerWorker != Thread.currentThread()) {
            try {
                readerWorker.join(CLOSE_READER_JOIN_MS);
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
        }
        LOG.debug("Closed MCP server '{}'", config.name());
    }

    private static void terminateProcessTree(Process proc) {
        // Snapshot descendants before terminating the direct child so Unix
        // reparenting to PID 1 does not hide grandchildren that inherited stdio pipes.
        List<ProcessHandle> descendants = List.of();
        try {
            descendants = proc.descendants().toList();
        } catch (RuntimeException _) {
            // Fall through to terminating the direct child.
        }
        for (ProcessHandle descendant : descendants) {
            try {
                descendant.destroyForcibly();
            } catch (RuntimeException _) {
                // Process may have already exited.
            }
        }
        proc.destroyForcibly();
    }
}
