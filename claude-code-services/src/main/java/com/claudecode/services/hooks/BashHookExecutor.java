package com.claudecode.services.hooks;

import com.claudecode.core.io.PathUtils;
import com.claudecode.core.process.ProcessTreeTerminator;
import com.claudecode.core.annotation.Explanation;
import com.claudecode.core.engine.AsyncHookResponse;
import com.claudecode.core.process.SubprocessEnvironment;
import com.claudecode.core.serialization.JsonUtils;
import com.claudecode.services.process.PlatformShellCommand;
import com.fasterxml.jackson.databind.JsonNode;
import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Runs {@code type:"command"} hooks as shell subprocesses: synchronous
 * execution with the exit-code / JSON-stdout contract, the output-driven
 * {@code {"async":true}} handshake, config-declared async hooks, background
 * completion with the {@code asyncTimeout} kill floor, and {@code asyncRewake}
 * model wake-ups.
 */
final class BashHookExecutor {

    private static final Logger LOG = LoggerFactory.getLogger(BashHookExecutor.class);

    /** Default timeout for normal tool hooks. */
    static final int TOOL_HOOK_TIMEOUT_SECONDS = 600;  // 10 minutes

    private static final Pattern MISSING_HOOK_SCRIPT_STDERR = Pattern.compile(
        "no such file|can't open|cannot open|command not found|not recognized as an internal or external command",
        Pattern.CASE_INSENSITIVE);

    private static final ScopedValue<OutputDrivenAsyncCapture> OUTPUT_DRIVEN_ASYNC_CAPTURE =
        ScopedValue.newInstance();

    static final class OutputDrivenAsyncCapture {
        private boolean backgrounded;
        private String initialOutput;

        void background(String output) {
            backgrounded = true;
            initialOutput = output;
        }

        boolean backgrounded() {
            return backgrounded;
        }

        String initialOutput() {
            return initialOutput;
        }
    }

    private record RunningBashHook(
        Process process,
        StringBuilder stderr,
        Thread stderrDrain,
        BufferedReader stdoutReader
    ) {}

    private final HookSessionContext context;
    private final HookRegistry registry;
    private final HookEffects effects;
    private final HookOutputParser parser;

    private final AsyncHookRegistry asyncHooks = new AsyncHookRegistry();

    private volatile boolean forceSync;

    BashHookExecutor(HookSessionContext context, HookRegistry registry, HookEffects effects,
                     HookOutputParser parser) {
        this.context = context;
        this.registry = registry;
        this.effects = effects;
        this.parser = parser;
    }

    void setForceSyncExecution(boolean value) {
        this.forceSync = value;
    }

    boolean forceSync() {
        return forceSync;
    }

    /** Runs {@code body} with a fresh capture visible to {@link #execute}. */
    static HookResult capturing(OutputDrivenAsyncCapture capture, Supplier<HookResult> body) {
        return ScopedValue.where(OUTPUT_DRIVEN_ASYNC_CAPTURE, capture).call(body::get);
    }

    // ---- async registry passthrough ----

    List<AsyncHookResponse> checkForAsyncHookResponses() {
        return asyncHooks.checkForAsyncHookResponses();
    }

    void removeDeliveredAsyncHooks(List<String> processIds) {
        asyncHooks.removeDeliveredAsyncHooks(processIds);
    }

    void finalizePendingAsyncHooks() {
        asyncHooks.finalizePendingAsyncHooks();
    }

    // ---- execution ----

    /**
     * Fire-and-forget launch of a config-declared {@code async} / {@code asyncRewake} hook on a
     * background virtual thread. The caller records a backgrounded Skip.
     */
    void launchDetached(BashCommandHook bash, HookInput input) {
        Thread.ofVirtual().start(() -> {
            try {
                RunningBashHook h = startProcess(bash, input);
                long asyncTimeoutMs = bash.timeoutSeconds().orElse(TOOL_HOOK_TIMEOUT_SECONDS) * 1000L;
                String pid = registerPending(bash, input, asyncTimeoutMs, h);
                completeInBackground(h, bash, asyncTimeoutMs, input, pid, true);
            } catch (IOException e) {
                LOG.debug("Config-async hook launch failed: {}", e.getMessage());
            }
        });
    }

    HookResult execute(BashCommandHook cmd, HookInput input, long defaultTimeoutMillis) {
        long timeoutMillis = cmd.timeoutSeconds()
            .map(seconds -> seconds * 1000L)
            .orElse(defaultTimeoutMillis);

        try {

            RunningBashHook h = startProcess(cmd, input);

            FutureTask<HookOutput> read = new FutureTask<>(() -> readForeground(h));
            Thread.ofVirtual().name("hook-output").start(read);
            HookOutput response;
            try {
                // Waiting for a first line or for EOF must share the process deadline.
                response = read.get(timeoutMillis, TimeUnit.MILLISECONDS);
            } catch (InterruptedException | ExecutionException | TimeoutException failure) {
                read.cancel(true);
                ProcessTreeTerminator.terminateNow(h.process);
                if (failure instanceof InterruptedException interrupted) throw interrupted;
                LOG.debug("Bash hook timed out or failed reading output", failure);
                return HookResult.skip();
            }
            if (response.async()) {
                long asyncTimeoutMs = resolveAsyncTimeout(response.text(), timeoutMillis);
                String pid = registerPending(cmd, input, asyncTimeoutMs, h);
                completeInBackground(h, cmd, asyncTimeoutMs, input, pid, true);
                if (OUTPUT_DRIVEN_ASYNC_CAPTURE.isBound()) {
                    OUTPUT_DRIVEN_ASYNC_CAPTURE.get().background(response.text());
                }
                return HookResult.skip();
            }
            h.stderrDrain.join(1000);

            int exitCode = h.process.exitValue();
            String output = response.text().trim();
            String rawErr = h.stderr.toString();
            String err = rawErr.trim();

            if (cmd.asyncRewake() && exitCode == 2) {
                effects.rewakeModel(HookOutcomes.hookEventName(input), err.isEmpty() ? output : err);
                return new HookResult.Message("Hook requested model rewake");
            }

            // JSON stdout takes precedence over the exit code.
            if (Strings.CS.startsWith(output, "{")) {
                return parser.parse(output, input.event());
            }

            // Exit 2 — blocking feedback built from stderr. HookMatcher/BashCommandHook
            // don't model a hook name, so the command string stands in for it.
            // 2.1.311 e4n: missing script on Stop/SubagentStop/TaskCompleted/TeammateIdle
            // with empty stdout downgrades from blocking error to non-blocking diagnostic.
            if (exitCode == 2) {
                if (shouldDowngradeMissingHookScript(input.event(), output, rawErr)) {
                    effects.nonBlockingError(
                        HookOutcomes.hookEventName(input),
                        err.isEmpty() ? "Exit code 2" : err,
                        output,
                        input.toolUseId().orElseGet(() -> UUID.randomUUID().toString()),
                        input.event().displayName(),
                        cmd.command(),
                        0L);
                    return HookResult.skip();
                }
                return new HookResult.Block(
                    "[" + cmd.command() + "]: "
                        + (rawErr.isEmpty() ? "No stderr output" : rawErr));
            }

            // Other non-zero — non-blocking error, ignore.
            if (exitCode != 0) {
                return HookResult.skip();
            }

            return output.isEmpty() ? HookResult.allow() : new HookResult.Allow(output);
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            LOG.debug("Bash hook execution error: {}", e.getMessage());
            return HookResult.skip();
        }
    }

    private record HookOutput(String text, boolean async) {}

    private HookOutput readForeground(RunningBashHook hook) throws IOException, InterruptedException {
        String first = hook.stdoutReader.readLine();
        boolean handshake = first != null && isAsyncHandshake(first);
        // The background consumer takes ownership of this reader after the handshake.
        if (handshake && !forceSync) return new HookOutput(first, true);
        StringBuilder text = new StringBuilder();
        try (BufferedReader reader = hook.stdoutReader) {
            if (first != null && !handshake) text.append(first).append('\n');
            String line;
            while ((line = reader.readLine()) != null) text.append(line).append('\n');
        }
        hook.process.waitFor();
        return new HookOutput(text.toString(), false);
    }

    private static boolean shouldDowngradeMissingHookScript(
            HookEvent event, String stdout, String stderr) {
        if (!stdout.isEmpty() || StringUtils.isBlank(stderr)) {
            return false;
        }
        boolean eligibleEvent = event == HookEvent.STOP
            || event == HookEvent.SUBAGENT_STOP
            || event == HookEvent.TASK_COMPLETED
            || event == HookEvent.TEAMMATE_IDLE;
        return eligibleEvent && MISSING_HOOK_SCRIPT_STDERR.matcher(stderr).find();
    }

    private static boolean isAsyncHandshake(String firstLineJson) {
        try {
            JsonNode n = JsonUtils.getMapper().readTree(firstLineJson);
            return n.has("async") && n.get("async").asBoolean(false);
        } catch (Exception _) {
            return false;
        }
    }

    @Explanation("Enforces the asyncTimeout supplied by an asynchronous hook handshake")
    private static long resolveAsyncTimeout(String firstLineJson, long commandTimeoutMillis) {
        long fromHandshake = -1;
        try {
            JsonNode n = JsonUtils.getMapper().readTree(firstLineJson);
            if (n.has("asyncTimeout")) {
                fromHandshake = n.get("asyncTimeout").asLong(-1);
            }
        } catch (Exception _) {
            /* fall through to defaults */
        }
        if (fromHandshake > 0) {
            return fromHandshake;
        }
        return commandTimeoutMillis;
    }

    private void completeInBackground(RunningBashHook h, BashCommandHook cmd,
            long asyncTimeoutMs, HookInput input, String processId, boolean registerIntoRegistry) {
        Thread.ofVirtual().start(() -> {
            try {

                StringBuilder rest = new StringBuilder();
                Thread stdoutDrain = Thread.ofVirtual().start(() -> {
                    try {
                        String line;
                        while ((line = h.stdoutReader.readLine()) != null) {
                            rest.append(line).append('\n');
                        }
                    } catch (IOException _) {
                        /* best-effort */
                    }
                });
                boolean done;
                try {

                    done = h.process.waitFor(asyncTimeoutMs, TimeUnit.MILLISECONDS);
                    if (!done) {
                        ProcessTreeTerminator.terminateNow(h.process);   // asyncTimeout floor: kill a hung hook
                    }
                    h.stderrDrain.join(1000);
                    stdoutDrain.join(2000);
                } catch (InterruptedException _) {
                    Thread.currentThread().interrupt();
                    ProcessTreeTerminator.terminateNow(h.process);
                    try {
                        h.stderrDrain.join(1000);
                        stdoutDrain.join(1000);
                    } catch (InterruptedException _) {
                        /* best-effort */
                    }
                    done = false;
                }
                int exitCode = h.process.exitValue();
                String stdout = rest.toString();
                String stderr = h.stderr.toString();
                if (registerIntoRegistry) {
                    asyncHooks.complete(processId, stdout, stderr, exitCode,
                        done ? AsyncHookRegistry.AsyncStatus.COMPLETED
                            : AsyncHookRegistry.AsyncStatus.KILLED);
                }
                if (cmd.asyncRewake() && exitCode == 2) {
                    effects.rewakeModel(HookOutcomes.hookEventName(input),
                        stderr.isEmpty() ? stdout : stderr);
                }
                // Plain async (no rewake): the process finishes in the background and its result
                // does not re-wake the model; it is recorded in the registry for later re-injection
                // as an attachment.
                LOG.debug("Async hook completed (exit {}): {}", exitCode, cmd.command());
            } catch (Exception e) {
                LOG.debug("Async hook background completion failed: {}", e.getMessage());
            } finally {
                try {
                    h.stdoutReader.close();
                } catch (IOException _) {
                    /* best-effort */
                }
                if (h.process.isAlive()) {
                    ProcessTreeTerminator.terminateNow(h.process);   // double safety net against orphan processes
                }
            }
        });
    }

    private RunningBashHook startProcess(BashCommandHook cmd, HookInput input) throws IOException {
        Path skillRoot = registry.skillRoot(cmd);
        String command = cmd.command();
        if (skillRoot != null) {
            command = command.replace("${CLAUDE_PLUGIN_ROOT}", PathUtils.toForwardSlashes(skillRoot));
        }
        ProcessBuilder pb = new ProcessBuilder(
            PlatformShellCommand.resolve(cmd.shell().orElse(null), command));
        SubprocessEnvironment.applyTo(pb.environment());

        // The live cwd may momentarily point at a deleted path. Only set the
        // subprocess directory when it still exists.
        File hookCwd = Path.of(context.cwd()).toFile();
        if (hookCwd.isDirectory()) {
            pb.directory(hookCwd);
        } else {
            LOG.debug("Hook cwd {} does not exist; inheriting JVM cwd", hookCwd);
        }
        String json = input.toJson();
        pb.environment().put("HOOK_INPUT", json);
        if (skillRoot != null) {
            pb.environment().put("CLAUDE_PLUGIN_ROOT", skillRoot.toString());
        }
        pb.redirectErrorStream(false);

        Process process = pb.start();
        Thread.ofVirtual().name("hook-stdin").start(() -> {
            try (var stdin = process.getOutputStream()) {
                stdin.write((json + "\n").getBytes(StandardCharsets.UTF_8));
            } catch (IOException stdinErr) {
                LOG.debug("Hook stdin write failed (process likely exited early): {}", stdinErr.getMessage());
            }
        });

        StringBuilder stderr = new StringBuilder();
        Thread stderrDrain = Thread.ofVirtual().start(() -> {
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(process.getErrorStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    stderr.append(line).append('\n');
                }
            } catch (IOException _) { /* best-effort capture */ }
        });

        BufferedReader stdoutReader = new BufferedReader(
            new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8));
        return new RunningBashHook(process, stderr, stderrDrain, stdoutReader);
    }

    private String registerPending(BashCommandHook cmd, HookInput input,
                                   long asyncTimeoutMs, RunningBashHook h) {
        String hookEvent = HookOutcomes.hookEventName(input);
        return asyncHooks.register(
            hookEvent, cmd.command(), hookEvent, input.toolName().orElse(null), null,
            asyncTimeoutMs, h.process);
    }
}
