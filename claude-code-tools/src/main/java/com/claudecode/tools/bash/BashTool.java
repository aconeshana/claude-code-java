package com.claudecode.tools.bash;

import com.claudecode.core.engine.AbortController;
import com.claudecode.core.engine.FileStateCache;
import com.claudecode.core.engine.SandboxConfig;
import com.claudecode.core.engine.SandboxDecision;
import com.claudecode.core.engine.ToolExecutionContext;
import com.claudecode.core.engine.ToolResult;
import com.claudecode.core.io.FileTextUtils;
import com.claudecode.core.io.FileUtils;
import com.claudecode.core.imagestore.ImageResizer;
import com.claudecode.core.message.ImageBlock;
import com.claudecode.core.model.ModelNames;
import com.claudecode.core.platform.Platform;
import com.claudecode.core.process.DetachedSession;
import com.claudecode.core.process.ExecutableFinder;
import com.claudecode.core.process.ShellArguments;
import com.claudecode.core.process.ProcessTreeTerminator;
import com.claudecode.core.process.SubprocessEnvironment;
import com.claudecode.core.telemetry.OtelNames;
import com.claudecode.core.telemetry.TelemetryAgentContext;
import com.claudecode.core.telemetry.TelemetryBridge;
import com.claudecode.core.telemetry.TelemetrySpan;
import com.claudecode.core.telemetry.ToolTelemetryHelper;
import com.claudecode.core.text.StringUtils;
import com.claudecode.permissions.PermissionDecision;
import com.claudecode.permissions.ToolPermissionContext;
import com.claudecode.runtime.interaction.SudoPasswordInteraction;
import com.claudecode.session.SessionManager;
import com.claudecode.tools.AnnotatedTool;
import com.claudecode.tools.BuiltInTool;
import com.claudecode.tools.ToolCallResult;
import com.claudecode.tools.ToolTexts;
import com.claudecode.tools.files.FileReadTool;
import com.claudecode.tools.files.RipGrepUtil;
import com.claudecode.tools.hints.ClaudeCodeHint;
import com.claudecode.tools.hints.ClaudeCodeHintStore;
import com.claudecode.tools.hints.ClaudeCodeHints;
import com.claudecode.tools.hints.ClaudeCodeHints.HintExtraction;
import com.claudecode.tools.monitor.MonitorFeatureGate;
import com.claudecode.tools.sandbox.PlatformSandboxManager;
import com.claudecode.tools.sandbox.SandboxManager;
import com.claudecode.tools.shell.OutputLimits;
import com.claudecode.tools.tasks.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.apache.commons.lang3.Strings;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Shell command execution tool. */
@BuiltInTool(
    name = "Bash",
    strict = true,
    maxResultSizeChars = 30_000
)
public class BashTool extends AnnotatedTool<JsonNode, Object> {

    private static final Logger log = LoggerFactory.getLogger(BashTool.class);

    @Override
    public String searchHint() {
        return "execute shell commands";
    }

    private static final long PROGRESS_THRESHOLD_MS = 2_000L;
    private static final long PROGRESS_INTERVAL_MS = 1_000L;

    private static final String GIT_INSTRUCTIONS_MARKER =
        "\n\n\n# Committing changes with git\n";

    private static final int MAX_OUTPUT_SIZE = StringUtils.MAX_STRING_LENGTH;

    private static final int MAX_INLINE_LINES = 10000;

    /** Maximum file size (bytes) read during best-effort shell read caching. */
    static final long MAX_SHELL_READ_CACHE_BYTES = FileReadTool.MAX_FILE_SIZE;

    // Read-only / search commands that don't modify the filesystem
    private static final Set<String> SEARCH_READ_COMMANDS = Set.of(
        "grep", "egrep", "fgrep", "rg", "ag", "ack",
        "find", "fd", "locate",
        "ls", "dir", "tree", "exa",
        "cat", "bat", "less", "more", "head", "tail",
        "wc", "file", "which", "whereis", "whence", "type",
        "stat", "du", "df",
        "echo", "printf",
        "diff", "comm", "sort", "uniq", "cut", "tr", "awk", "sed",
        "jq", "yq", "xmllint",
        "git log", "git show", "git diff", "git status", "git branch",
        "git tag", "git remote", "git rev-parse", "git ls-files",
        "git blame", "git shortlog",
        "pwd", "env", "printenv", "id", "whoami", "hostname", "uname",
        "date", "cal"
    );

    private static final Set<String> TASK_ACTIVITY_SEARCH_COMMANDS = Set.of(
        "find", "grep", "rg", "ag", "ack", "locate", "which", "whereis");
    private static final Set<String> TASK_ACTIVITY_READ_COMMANDS = Set.of(
        "cat", "head", "tail", "less", "more", "wc", "stat", "file", "strings",
        "jq", "awk", "cut", "sort", "uniq", "tr");
    private static final Set<String> TASK_ACTIVITY_LIST_COMMANDS = Set.of(
        "ls", "tree", "du");

    // Task 56.8: Git operation patterns
    private static final Set<String> GIT_WRITE_COMMANDS = Set.of(
        "git commit", "git push", "git pull", "git merge", "git rebase",
        "git reset", "git checkout", "git switch", "git stash",
        "git clean", "git rm", "git mv", "git tag -d",
        "git branch -d", "git branch -D"
    );

    private static final Set<String> SILENT_COMMANDS = Set.of(
        "mv", "cp", "rm", "mkdir", "rmdir", "chmod", "chown", "chgrp",
        "touch", "ln", "cd", "export", "unset", "wait");

    private static final Set<String> SEMANTIC_NEUTRAL_COMMANDS = Set.of(
        "echo", "printf", "true", "false", ":");

    private static final Pattern INCOMPLETE_COMMAND_PATTERN =
        Pattern.compile("(\\|\\s*|&&\\s*|\\|\\|\\s*)$");

    private static final Pattern SLEEP_PATTERN = Pattern.compile("^sleep\\s+(\\d+)\\s*$");

    // Task 56.9: Claude Code hints — the parser + single-slot store live in

    // Hints are STRIPPED from tool output (the model never sees the raw tag) and
    // surfaced to the user as a plugin-install prompt; they are NOT appended to
    // the model-visible output.

    private static final Pattern DATA_URI_RE =
        Pattern.compile("^data:([^;]+);base64,(.+)$", Pattern.DOTALL);

    private final Function<String, String> envLookup;
    private final JsonNode inputSchema;
    private final Supplier<Boolean> includeGitInstructionsSupplier;
    private final BiFunction<String, String, Path> toolResultsDirectoryResolver;

    private final SandboxManager sandboxManager;
    private volatile Supplier<String> modelSupplier = () -> ModelNames.DEFAULT_MAIN_LOOP_MODEL;
    private volatile Supplier<JsonNode> attributionSettingsSupplier = () -> null;
    private volatile SudoPasswordInteraction sudoPasswordInteraction =
        SudoPasswordInteraction.UNAVAILABLE;

    public BashTool() {
        this(SubprocessEnvironment::get, PlatformSandboxManager.create(), () -> true);
    }

    /** Test seam: inject an env lookup instead of the real process environment. */
    public BashTool(Function<String, String> envLookup) {
        this(envLookup, PlatformSandboxManager.create(), () -> true);
    }

    /** Test seam: inject both an env lookup and a sandbox manager (e.g. NoopBackend). */
    public BashTool(Function<String, String> envLookup, SandboxManager sandboxManager) {
        this(envLookup, sandboxManager, () -> true);
    }

    public BashTool(Function<String, String> envLookup, SandboxManager sandboxManager,
             Supplier<Boolean> includeGitInstructionsSupplier) {
        this(envLookup, sandboxManager, includeGitInstructionsSupplier,
            (cwd, sessionId) -> new SessionManager(cwd).getToolResultsDir(sessionId));
    }

    BashTool(Function<String, String> envLookup, SandboxManager sandboxManager,
             Supplier<Boolean> includeGitInstructionsSupplier,
             BiFunction<String, String, Path> toolResultsDirectoryResolver) {
        this.envLookup = envLookup != null ? envLookup : SubprocessEnvironment::get;
        this.inputSchema = buildSchema(BashTimeouts.maxTimeoutMs(this.envLookup));
        this.sandboxManager = sandboxManager != null
            ? sandboxManager : PlatformSandboxManager.create();
        this.includeGitInstructionsSupplier = includeGitInstructionsSupplier != null
            ? includeGitInstructionsSupplier : () -> true;
        this.toolResultsDirectoryResolver = toolResultsDirectoryResolver != null
            ? toolResultsDirectoryResolver
            : (cwd, sessionId) -> new SessionManager(cwd).getToolResultsDir(sessionId);
    }

    /** Injects the live main-loop model used by the description's attribution. */
    public void setModelSupplier(Supplier<String> modelSupplier) {
        this.modelSupplier = modelSupplier != null
            ? modelSupplier : () -> ModelNames.DEFAULT_MAIN_LOOP_MODEL;
    }

    public void setAttributionSettingsSupplier(Supplier<JsonNode> attributionSettingsSupplier) {
        this.attributionSettingsSupplier = attributionSettingsSupplier != null
            ? attributionSettingsSupplier : () -> null;
    }

    /** Installs the local-only phase-one sudo credential prompt. */
    public void setSudoPasswordInteraction(SudoPasswordInteraction interaction) {
        sudoPasswordInteraction = interaction != null
            ? interaction : SudoPasswordInteraction.UNAVAILABLE;
    }

    @Override
    public String description() {

        String template = ToolTexts.description("Bash");
        if (!includeGitInstructions()) {
            int optionalSection = template.indexOf(GIT_INSTRUCTIONS_MARKER);
            if (optionalSection >= 0) {
                template = template.substring(0, optionalSection + 1);
            }
        }
        AttributionTexts attribution = attributionTexts();
        long defaultTimeoutMs = BashTimeouts.defaultTimeoutMs(envLookup);
        long maxTimeoutMs = BashTimeouts.maxTimeoutMs(envLookup);
        return applyAttribution(template, attribution)
            .replace("up to 600000ms / 10 minutes", "up to " + maxTimeoutMs
                + "ms / " + (maxTimeoutMs / 60_000) + " minutes")
            .replace("after 120000ms (2 minutes)", "after " + defaultTimeoutMs
                + "ms (" + (defaultTimeoutMs / 60_000) + " minutes)");
    }

    @Override
    public String description(JsonNode input, ToolExecutionContext context) {
        String requested = input == null ? "" : input.path("description").asText("");
        return org.apache.commons.lang3.StringUtils.isBlank(requested) ? "Run shell command" : requested;
    }

    private boolean includeGitInstructions() {
        try {
            return !Boolean.FALSE.equals(includeGitInstructionsSupplier.get());
        } catch (RuntimeException _) {
            return true;
        }
    }

    private AttributionTexts attributionTexts() {
        String defaultCommit = "Co-Authored-By: " + attributionModelName(modelSupplier.get())
            + " <noreply@anthropic.com>";
        String defaultPr = "🤖 Generated with [Claude Code](https://claude.com/claude-code)";
        JsonNode settings;
        try {
            settings = attributionSettingsSupplier.get();
        } catch (RuntimeException _) {
            settings = null;
        }
        JsonNode configured = settings == null ? null : settings.get("attribution");
        if (configured != null && configured.isObject()) {
            return new AttributionTexts(
                configured.hasNonNull("commit") ? configured.path("commit").asText() : defaultCommit,
                configured.hasNonNull("pr") ? configured.path("pr").asText() : defaultPr);
        }
        if (settings != null && settings.path("includeCoAuthoredBy").isBoolean()
                && !settings.path("includeCoAuthoredBy").asBoolean()) {
            return new AttributionTexts("", "");
        }
        return new AttributionTexts(defaultCommit, defaultPr);
    }

    private static String applyAttribution(String template, AttributionTexts attribution) {
        String commit = attribution.commit();
        String pr = attribution.pr();
        String withCommit = template
            .replace("Create the commit with a message ending with:\n"
                    + "   Co-Authored-By: Claude Sonnet 4.6 <noreply@anthropic.com>",
                commit.isEmpty() ? "Create the commit with a message."
                    : "Create the commit with a message ending with:\n   " + commit)
            .replace("""
                       Commit message here.

                       Co-Authored-By: Claude Sonnet 4.6 <noreply@anthropic.com>\
                    """,
                commit.isEmpty() ? "   Commit message here."
                    : "   Commit message here.\n\n   " + commit);
        return withCommit.replace(
            """
                [Bulleted markdown checklist of TODOs for testing the pull request...]

                🤖 Generated with [Claude Code](https://claude.com/claude-code)""",
            pr.isEmpty()
                ? "[Bulleted markdown checklist of TODOs for testing the pull request...]"
                : "[Bulleted markdown checklist of TODOs for testing the pull request...]\n\n" + pr);
    }

    private record AttributionTexts(String commit, String pr) {}

    private static String attributionModelName(String model) {

        // rather than exposing a model generation in the Bash instructions.
        if (model != null && (Strings.CI.contains(model, "haiku-3")
                || Strings.CI.contains(model, "claude-3-haiku"))) {
            return "Claude";
        }
        String displayName = ModelNames.displayName(model);
        boolean knownPublic = model != null
            && !Strings.CS.equals("unknown", displayName)
            && !displayName.equals(model);
        if (!knownPublic) {
            return "Claude Opus 5";
        }
        return "Claude " + displayName.replace(" (1M context)", "");
    }

    @Override
    public JsonNode inputSchema() {
        return inputSchema;
    }

    @Override
    public Object call(JsonNode input, ToolExecutionContext context) {
        return callWithResult(input, context).rawResult();
    }

    @Override
    public ToolCallResult<Object> callWithResult(JsonNode input, ToolExecutionContext context) {
        String command = input.has("command") ? input.get("command").asText("") : "";

        long defaultTimeoutMs = BashTimeouts.defaultTimeoutMs(envLookup);
        long maxTimeoutMs = BashTimeouts.maxTimeoutMs(envLookup);
        long timeoutMs = input.has("timeout")
            ? input.get("timeout").asLong(defaultTimeoutMs) : defaultTimeoutMs;
        if (timeoutMs <= 0) timeoutMs = defaultTimeoutMs;
        timeoutMs = Math.min(timeoutMs, maxTimeoutMs);
        boolean runInBackground = input.has("run_in_background") && input.get("run_in_background").asBoolean(false);

        boolean dangerouslyDisableSandbox =
            input.has("dangerouslyDisableSandbox") && input.get("dangerouslyDisableSandbox").asBoolean(false);

        if (context == null) {
            context = ToolExecutionContext.of(new AbortController(), "unknown");
        }
        if (input.has("_simulatedSedEdit") && input.get("_simulatedSedEdit").isObject()) {
            return applySimulatedSedEdit(input.get("_simulatedSedEdit"), context);
        }
        SandboxConfig sandboxConfig = context.sandboxConfig();
        SandboxDecision decision = sandboxManager.decide(command, dangerouslyDisableSandbox, sandboxConfig);
        if (decision.isReject()) {
            return failure("Error: " + decision.rejectReason());
        }

        if (org.apache.commons.lang3.StringUtils.isBlank(command)) {
            return failure("Error: command is empty");
        }

        // F2: block a leading `sleep N` (N >= 2s) that would stall the assistant.
        if (!runInBackground && !BackgroundTaskGate.disabled()
                && MonitorFeatureGate.systemEnabled()) {
            String sleepBlock = detectBlockedSleepPattern(command);
            if (sleepBlock != null) {
                return failure("Blocked: " + sleepBlock
                    + ". Run blocking commands in the background with run_in_background: true — "
                    + "you'll get a completion notification when done. For streaming events "
                    + "(watching logs, polling APIs), use the Monitor tool. If you genuinely need "
                    + "a delay (rate limiting, deliberate pacing), keep it under 2 seconds.");
            }
        }

        ShellWorkingDirectoryTracker.CwdRecovery cwdRecovery =
            ShellWorkingDirectoryTracker.recoverIfMissing(context, envLookup);
        if (cwdRecovery instanceof ShellWorkingDirectoryTracker.CwdRecovery.Refused(String message)) {
            return failure("Error: " + message);
        }
        Path effectiveCwd = switch (cwdRecovery) {
            case ShellWorkingDirectoryTracker.CwdRecovery.Intact(Path cwd) -> cwd;
            case ShellWorkingDirectoryTracker.CwdRecovery.Recovered(Path cwd) -> cwd;
            case ShellWorkingDirectoryTracker.CwdRecovery.Refused _ ->
                throw new AssertionError("unreachable");
        };

        BackgroundHint backgroundHint = new BackgroundHint(context);
        try {
            if (runInBackground) {
                return new ToolCallResult<>(
                    executeBackgroundCommand(command, effectiveCwd, context, decision), null);
            }
            return executeCommand(command, effectiveCwd, timeoutMs, context, decision, backgroundHint);
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            return failure("Error: command was interrupted", true);
        } catch (IOException e) {
            return failure("Error: " + e.getMessage());
        } finally {
            // Upstream tears the affordance down in a finally around the whole run, so
            // completion, timeout, interrupt, and failure are all covered by one statement.
            backgroundHint.clear();
        }
    }

    private static ToolCallResult<Object> failure(String message) {
        return failure(message, false);
    }

    private static ToolCallResult<Object> failure(String message, boolean interrupted) {
        ToolResult result = ToolResult.error(message).withToolUseResult(Map.of(
            "stdout", "", "stderr", message, "interrupted", interrupted,
            "isImage", false, "noOutputExpected", false));
        return new ToolCallResult<>(message, result);
    }

    private static ToolCallResult<Object> applySimulatedSedEdit(JsonNode simulated,
                                                ToolExecutionContext context) {
        String rawPath = simulated.path("filePath").asText("");
        String newContent = simulated.path("newContent").asText("");
        Path path = Path.of(context.workingDirectory()).resolve(rawPath)
            .toAbsolutePath().normalize();
        final FileTextUtils.TextFile original;
        try {
            original = FileTextUtils.readWithMetadata(path);
        } catch (NoSuchFileException _) {
            return failure("sed: " + rawPath + ": No such file or directory\nExit code 1");
        } catch (IOException error) {
            return failure("Error: " + error.getMessage());
        }
        try {
            if (context.fileHistoryManager() != null) {
                context.fileHistoryManager().trackEdit(
                    path.toString(), context.currentUserMessageId());
            }
            String toWrite = FileTextUtils.restoreLineEndings(newContent, original.lineEnding());
            Files.writeString(path, toWrite, original.charset(),
                StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
            context.fileStateCache().set(path.toString(),
                new FileStateCache.FileState(
                    newContent, FileUtils.modificationTimeMillis(path),
                    null, null, false));
            return new ToolCallResult<>("", null);
        } catch (IOException error) {
            return failure("Error: " + error.getMessage());
        }
    }

    public static boolean isSilentBashCommand(String command) {
        List<ShellQuoteParse.Token> tokens;
        try {
            tokens = ShellQuoteParse.parse(command);
        } catch (RuntimeException _) {
            return false;
        }
        if (tokens.isEmpty()) return false;

        List<String> parts = new ArrayList<>();
        StringBuilder segment = new StringBuilder();
        for (ShellQuoteParse.Token token : tokens) {
            if (token instanceof ShellQuoteParse.Op(String op1)
                    && Set.of(">", ">>", ">&", "||", "&&", "|", ";").contains(op1)) {
                if (!segment.isEmpty()) {
                    parts.add(segment.toString());
                    segment.setLength(0);
                }
                parts.add(op1);
            } else if (org.apache.commons.lang3.StringUtils.isNotBlank(token.asString())) {
                if (!segment.isEmpty()) segment.append(' ');
                segment.append(token.asString());
            }
        }
        if (!segment.isEmpty()) parts.add(segment.toString());
        if (parts.isEmpty()) return false;

        boolean hasNonFallbackCommand = false;
        String lastOperator = null;
        boolean skipNextAsRedirectTarget = false;
        for (String part : parts) {
            if (skipNextAsRedirectTarget) {
                skipNextAsRedirectTarget = false;
                continue;
            }
            if (Strings.CS.equals(part, ">") || Strings.CS.equals(part, ">>") || Strings.CS.equals(part, ">&")) {
                skipNextAsRedirectTarget = true;
                continue;
            }
            if (Strings.CS.equals(part, "||") || Strings.CS.equals(part, "&&") || Strings.CS.equals(part, "|") || Strings.CS.equals(part, ";")) {
                lastOperator = part;
                continue;
            }
            String baseCommand = part.trim().split("\\s+")[0];
            if (baseCommand.isEmpty()) continue;
            if (Strings.CS.equals("||", lastOperator) && SEMANTIC_NEUTRAL_COMMANDS.contains(baseCommand)) {
                continue;
            }
            hasNonFallbackCommand = true;
            if (!SILENT_COMMANDS.contains(baseCommand)) return false;
        }
        return hasNonFallbackCommand;
    }

    private ToolCallResult<Object> executeCommand(String command, Path effectiveCwd, long timeoutMs,
                                   ToolExecutionContext context,
                                   SandboxDecision decision,
                                   BackgroundHint backgroundHint) throws IOException, InterruptedException {
        TelemetrySpan bashSpan = startBashSubprocessSpan(command, timeoutMs, decision, context);
        try (TelemetrySpan.Scope _ = bashSpan.makeCurrent()) {
            return executeCommandTraced(command, effectiveCwd, timeoutMs, context, decision, backgroundHint, bashSpan);
        } catch (IOException | InterruptedException | RuntimeException | Error e) {
            bashSpan.setStatusError(e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
            throw e;
        } finally {
            bashSpan.end();
        }
    }

    private static TelemetrySpan startBashSubprocessSpan(
            String command, long timeoutMs, SandboxDecision decision, ToolExecutionContext context) {
        if (!TelemetryBridge.isTracingEnabled()) {
            return TelemetrySpan.NOOP;
        }
        Map<String, Object> attrs = new LinkedHashMap<>();
        attrs.put("shell.type", "bash");
        attrs.put("command_length", command != null ? command.length() : 0);
        attrs.put("timeout_ms", timeoutMs);
        attrs.put("sandboxed", decision != null && decision.isSandboxed());
        if (TelemetryBridge.contentPolicy().logToolDetails() && command != null) {
            attrs.put("command", TelemetryBridge.contentPolicy().truncate(command).content());
        }
        TelemetryAgentContext agentCtx = context != null
            ? TelemetryAgentContext.forSessionAgent(context.sessionId(), context.agentId())
            : TelemetryAgentContext.MAIN;
        return TelemetryBridge.startSpan(
            OtelNames.SPAN_BASH_SUBPROCESS, "bash.subprocess", attrs, agentCtx);
    }

    private ToolCallResult<Object> executeCommandTraced(String command, Path effectiveCwd, long timeoutMs,
                                        ToolExecutionContext context,
                                        SandboxDecision decision,
                                        BackgroundHint backgroundHint,
                                        TelemetrySpan bashSpan) throws IOException, InterruptedException {
        SudoCommandAdapter.Result sudoResult =
            SudoCommandAdapter.prepare(command, sudoPasswordInteraction);
        if (sudoResult instanceof SudoCommandAdapter.Result.Rejected(var message)) {
            return failure(message);
        }
        SudoCommandAdapter.Result.Prepared sudoCommand =
            sudoResult instanceof SudoCommandAdapter.Result.Prepared prepared ? prepared : null;

        // Task 56.8: Track git operations
        trackGitOperation(command, effectiveCwd.toString());

        SandboxConfig sandboxConfig = context.sandboxConfig();
        ShellWorkingDirectoryTracker cwdTracker =
            ShellWorkingDirectoryTracker.start(effectiveCwd, context.workingDirectoryController(), envLookup);
        String commandToExecute = sudoCommand == null ? command : sudoCommand.command();
        String executableCommand = cwdTracker.wrap(commandToExecute);
        List<String> argv = resolveCommandLine(executableCommand, effectiveCwd, decision, sandboxConfig);
        ProcessBuilder pb = new ProcessBuilder(argv);
        SubprocessEnvironment.applyTo(pb.environment());
        RipGrepUtil.ensureInPath(pb.environment());
        if (Platform.IS_WINDOWS) {
            pb.environment().put("SHELL", ExecutableFinder.bashExecutable());
        }
        pb.directory(effectiveCwd.toFile());

        if (decision.isSandboxed()) {
            pb.environment().putAll(sandboxManager.sandboxEnvironment(sandboxConfig));
        }
        pb.redirectErrorStream(false);

        // Snapshot bare-repo files present now so we can scrub any planted during
        // the (sandboxed) command — prevents a later unsandboxed git from being
        // fooled into treating cwd as a bare repo (anthropics/claude-code#29316).
        Set<Path> bareGitBefore = decision.isSandboxed()
            ? SandboxManager.bareGitFilesSnapshot(effectiveCwd) : Set.of();

        Process process;
        try {
            process = DetachedSession.apply(pb).start();
        } catch (IOException | RuntimeException e) {
            if (sudoCommand != null) sudoCommand.close();
            cwdTracker.discard();
            throw e;
        }
        try {
            if (sudoCommand != null) {
                sudoCommand.writePasswordTo(process.getOutputStream());
            }
        } catch (IOException e) {
            ProcessTreeTerminator.terminate(process, Duration.ZERO);
            cwdTracker.discard();
            throw e;
        } finally {
            if (sudoCommand != null) sudoCommand.close();
            // Non-interactive commands still see EOF immediately; sudo receives
            // exactly one password line before the same close.
            try { process.getOutputStream().close(); } catch (IOException _) {}
        }

        // Register abort handler
        context.abortController().onAbort(() -> {
            if (process.isAlive()) {
                ProcessTreeTerminator.terminate(process, Duration.ofMillis(250));
            }
        });

        // Read stdout and stderr in parallel using virtual threads
        // Bounded accumulators synchronize progress-tail reads with process drains.
        StringUtils.EndTruncatingAccumulator stdout =
            new StringUtils.EndTruncatingAccumulator(MAX_OUTPUT_SIZE);
        StringUtils.EndTruncatingAccumulator stderr =
            new StringUtils.EndTruncatingAccumulator(MAX_OUTPUT_SIZE);
        final AtomicLong totalBytes = new AtomicLong(0);
        final AtomicLong stderrBytes = new AtomicLong(0);
        final AtomicInteger lineCount = new AtomicInteger(0);
        Object outputLock = new Object();
        AtomicReference<OutputStream> detachedOutput = new AtomicReference<>();
        TaskRegistry foregroundRegistry = BackgroundTaskGate.disabled()
            ? null : TaskRegistry.global();
        AtomicReference<ForegroundShellTask> foregroundHandle = new AtomicReference<>();

        Thread stdoutThread = Thread.ofVirtual().start(() -> {
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    totalBytes.addAndGet(line.length() + 1);
                    lineCount.incrementAndGet();
                    // Task 56.4: Large output persistence
                    synchronized (outputLock) {
                        String chunk = line + '\n';
                        stdout.append(chunk);
                        writeDetachedOutput(detachedOutput.get(), chunk);
                    }
                }
            } catch (IOException _) {
                // Process may have been destroyed
            }
        });

        Thread stderrThread = Thread.ofVirtual().start(() -> {
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(process.getErrorStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    stderrBytes.addAndGet(line.length() + 1);
                    synchronized (outputLock) {
                        String chunk = line + '\n';
                        stderr.append(chunk);
                        writeDetachedOutput(detachedOutput.get(), chunk);
                    }
                }
            } catch (IOException _) {
                // Process may have been destroyed
            }
        });

        final long progressStartNanos = System.nanoTime();
        final boolean[] progressDone = {false};
        ScheduledExecutorService progressScheduler =
            Executors.newSingleThreadScheduledExecutor(Thread.ofVirtual().factory());
        ScheduledFuture<?> progressFuture = progressScheduler.scheduleAtFixedRate(() -> {
            if (progressDone[0] || !process.isAlive()) return;
            long elapsedNanos = Math.max(0L, System.nanoTime() - progressStartNanos);
            long elapsedSec = TimeUnit.NANOSECONDS.toSeconds(elapsedNanos);

            // lines -> fullOutput, both taken from the trailing PROGRESS_TAIL_CHARS
            // window of the live buffer.
            String window = stdout.tail(StringUtils.PROGRESS_TAIL_CHARS);
            var t = StringUtils.progressTail(window);
            String summary = String.format(
                "bash · %d lines · %d bytes · %ds",
                lineCount.get(), totalBytes.get(), elapsedSec);

            context.reportProgress(ToolExecutionContext.ProgressUpdate.of(
                0.0, summary, "bash_progress", null, null,
                t.last5(), t.last100(), lineCount.get(), totalBytes.get(),
                elapsedNanos / 1_000_000_000.0, timeoutMs, false));
        }, PROGRESS_THRESHOLD_MS, PROGRESS_INTERVAL_MS, TimeUnit.MILLISECONDS);

        long waitStartedNanos = System.nanoTime();
        boolean completed = false;
        while (!completed) {
            long elapsed = TimeUnit.NANOSECONDS.toMillis(Math.max(0L, System.nanoTime() - waitStartedNanos));
            long remaining = Math.max(0L, timeoutMs - elapsed);
            if (remaining == 0L) break;
            completed = process.waitFor(Math.min(remaining, 50L), TimeUnit.MILLISECONDS);
            if (!completed && process.isAlive() && foregroundRegistry != null
                    && context.progressSink() != ToolExecutionContext.ProgressSink.NOOP
                    && foregroundHandle.get() == null
                    && TimeUnit.NANOSECONDS.toMillis(Math.max(0L, System.nanoTime() - progressStartNanos))
                        >= PROGRESS_THRESHOLD_MS) {
                TaskState foregroundTask = foregroundRegistry.store().create(
                    TaskType.LOCAL_BASH, command, context.agentId());
                if (context.toolUseId() != null) {
                    foregroundTask = foregroundRegistry.store().updateToolUseId(
                        foregroundTask.id(), context.toolUseId());
                }
                foregroundRegistry.store().updateStatus(foregroundTask.id(),
                    TaskStatus.RUNNING);
                Path outputPath = TaskOutputPaths.outputPath(foregroundTask.id(), context);
                ForegroundShellTask registered = new ForegroundShellTask(
                    foregroundTask, foregroundRegistry.store(), outputPath, () -> {
                        synchronized (outputLock) {
                            if (detachedOutput.get() != null) return;
                            try {
                                Files.createDirectories(outputPath.getParent());
                                OutputStream stream = Files.newOutputStream(outputPath,
                                    StandardOpenOption.CREATE,
                                    StandardOpenOption.TRUNCATE_EXISTING);
                                stream.write(stdout.toString().getBytes(StandardCharsets.UTF_8));
                                stream.write(stderr.toString().getBytes(StandardCharsets.UTF_8));
                                stream.flush();
                                detachedOutput.set(stream);
                            } catch (IOException e) {
                                throw new IllegalStateException(
                                    "Failed to open background output: " + e.getMessage(), e);
                            }
                        }
                    });
                registered.setProcess(process);
                foregroundHandle.set(registered);
                foregroundRegistry.registerShellForeground(registered);
                backgroundHint.show();
            }
            ForegroundShellTask liveForegroundHandle = foregroundHandle.get();
            if (!completed && liveForegroundHandle != null
                    && liveForegroundHandle.backgroundSignal().isDone()) {
                long detachedRemaining = Math.max(0L,
                    timeoutMs - TimeUnit.NANOSECONDS.toMillis(
                        Math.max(0L, System.nanoTime() - waitStartedNanos)));
                Thread.ofVirtual().name("fg-shell-detached-" + liveForegroundHandle.getTaskId())
                    .start(() -> finishDetachedShell(process, stdoutThread, stderrThread,
                        progressDone, progressFuture, progressScheduler, detachedOutput,
                        decision, effectiveCwd, bareGitBefore, cwdTracker,
                        liveForegroundHandle, detachedRemaining));
                backgroundHint.disarm();
                context.reportProgress(ToolExecutionContext.ProgressUpdate.builder()
                    .complete(true)
                    .build());
                if (bashSpan.isRecording()) {
                    bashSpan.setAttribute("backgrounded", true);
                    bashSpan.setAttribute("stdout_bytes", totalBytes.get());
                    bashSpan.setAttribute("stderr_bytes", stderrBytes.get());
                }
                return new ToolCallResult<>("Command was manually backgrounded by user with ID: "
                    + liveForegroundHandle.getTaskId()
                    + ". Output is being written to: "
                    + liveForegroundHandle.getOutputPath(), null);
            }
        }
        progressDone[0] = true;
        progressFuture.cancel(true);
        progressScheduler.shutdownNow();

        if (!completed) {
            ProcessTreeTerminator.terminate(process, Duration.ofMillis(500));
            process.waitFor(5, TimeUnit.SECONDS);
            stdoutThread.join(1000);
            stderrThread.join(1000);
            if (decision.isSandboxed()) {
                SandboxManager.scrubBareGitRepoFiles(effectiveCwd, bareGitBefore);
            }
            cwdTracker.discard();
            ForegroundShellTask liveForegroundHandle = foregroundHandle.get();
            if (foregroundRegistry != null && liveForegroundHandle != null) {
                foregroundRegistry.unregisterForegroundShell(liveForegroundHandle.getTaskId());
            }
            if (bashSpan.isRecording()) {
                bashSpan.setAttribute("timed_out", true);
                bashSpan.setAttribute("interrupted", true);
                bashSpan.setAttribute("stdout_bytes", totalBytes.get());
                bashSpan.setAttribute("stderr_bytes", stderrBytes.get());
                bashSpan.setStatusError(timeoutMessage(timeoutMs));
            }
            return failure("Error: " + timeoutMessage(timeoutMs) + "\n"
                    + stdout + stderr, true);
        }

        stdoutThread.join(5000);
        stderrThread.join(5000);

        int exitCode = process.exitValue();
        if (bashSpan.isRecording()) {
            bashSpan.setAttribute("exit_code", exitCode);
            bashSpan.setAttribute("stdout_bytes", totalBytes.get());
            bashSpan.setAttribute("stderr_bytes", stderrBytes.get());
            bashSpan.setAttribute("interrupted", context.abortController().isAborted());
            bashSpan.setAttribute("backgrounded", false);
        }
        if (exitCode == 0 && TelemetryBridge.isEnabled()) {
            int commits = ToolTelemetryHelper.detectGitCommitCount(command);
            if (commits > 0) {
                TelemetryBridge.recordCommitCreated(commits);
            }
            int prs = ToolTelemetryHelper.detectPullRequestCreatedCount(command);
            if (prs > 0) {
                TelemetryBridge.recordPullRequestCreated(prs);
            }
        }
        ForegroundShellTask liveForegroundHandle = foregroundHandle.get();
        if (foregroundRegistry != null && liveForegroundHandle != null
                && !foregroundRegistry.unregisterForegroundShell(
                    liveForegroundHandle.getTaskId())) {
            closeDetachedOutput(detachedOutput.get());
            liveForegroundHandle.complete(exitCode);
            if (decision.isSandboxed()) {
                SandboxManager.scrubBareGitRepoFiles(effectiveCwd, bareGitBefore);
            }
            cwdTracker.finish();
            return new ToolCallResult<>("Command was manually backgrounded by user with ID: "
                + liveForegroundHandle.getTaskId()
                + ". Output is being written to: "
                + liveForegroundHandle.getOutputPath(), null);
        }
        String rawOutput = stdout.toString();
        String cwdResetWarning = cwdTracker.finish();

        // URI, return a real image block so the model sees the image — not a text note.
        ToolResult imageResult = exitCode == 0 ? tryImageResult(rawOutput) : null;
        if (imageResult != null) {
            return new ToolCallResult<>(imageResult, imageResult);
        }

        HintExtraction outExtraction = ClaudeCodeHints.extractClaudeCodeHints(rawOutput, command);
        HintExtraction errExtraction =
            ClaudeCodeHints.extractClaudeCodeHints(stderr.toString(), command);
        for (ClaudeCodeHint hint : outExtraction.hints()) {
            ClaudeCodeHintStore.getInstance().recordPluginHint(hint);
        }
        for (ClaudeCodeHint hint : errExtraction.hints()) {
            ClaudeCodeHintStore.getInstance().recordPluginHint(hint);
        }

        // BASH_MAX_OUTPUT_LENGTH truncation — applied to the stripped output so hint lines never
        // reach the model.
        String strippedOutput = OutputLimits.stripEmptyLines(outExtraction.stripped());
        String strippedErrors = errExtraction.stripped();
        boolean inlineOutputTruncated = OutputLimits.wouldTruncate(strippedOutput, envLookup)
            || OutputLimits.wouldTruncate(strippedErrors, envLookup);
        String output = OutputLimits.formatOutput(strippedOutput, envLookup);
        String errors = OutputLimits.formatOutput(strippedErrors, envLookup);
        if (cwdResetWarning != null) {
            errors = org.apache.commons.lang3.StringUtils.isBlank(errors) ? cwdResetWarning : errors.stripTrailing() + "\n" + cwdResetWarning;
        }

        StringBuilder result = new StringBuilder();
        if (!output.isEmpty()) {
            result.append(output);
        }
        if (!errors.isEmpty()) {
            if (!result.isEmpty()) result.append('\n');
            result.append(errors);
        }

        // "no matches" result, find/diff/test/[ exit 1 as a non-error status,
        // and only their higher codes as failures. Keep the model-visible
        // output free of a misleading Exit code line for those statuses.
        CommandSemantics.Interpretation interpretation =
            CommandSemantics.bash(command, exitCode, output, errors);
        if (interpretation.isError()) {
            result.append("\nExit code: ").append(exitCode);
        } else {
            cacheShellReadFiles(command, context);
        }

        // Persist raw stdout and stderr in the original session-scoped tool-results
        // directory, not a fabricated project .claude/tool-results directory.
        if (inlineOutputTruncated || totalBytes.get() > MAX_INLINE_LINES * 200) {
            Path toolResultsDir = toolResultsDirectoryResolver.apply(
                context.workingDirectory(), context.sessionId());
            Files.createDirectories(toolResultsDir);
            Path outputFile = toolResultsDir.resolve(
                TaskIdGenerator.generate(TaskType.LOCAL_BASH) + ".txt");
            String rawErrors = stderr.toString();
            String separator = rawErrors.isEmpty() || rawOutput.isEmpty()
                || Strings.CS.endsWith(rawOutput, "\n") ? "" : "\n";
            String persistedOutput = rawOutput + separator + rawErrors;
            Files.writeString(outputFile, persistedOutput, StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
            result.append("\n\n[Output truncated: ").append(persistedOutput.length()).append(" chars. Full output saved to: ")
                  .append(outputFile).append("]");
        }

        if (decision.isSandboxed()) {
            SandboxManager.scrubBareGitRepoFiles(effectiveCwd, bareGitBefore);
        }
        return interpretation.isError() ? failure(result.toString())
            : new ToolCallResult<>(result.toString(), null);
    }

    private static void finishDetachedShell(
            Process process, Thread stdoutThread, Thread stderrThread,
            boolean[] progressDone, ScheduledFuture<?> progressFuture,
            ScheduledExecutorService progressScheduler,
            AtomicReference<OutputStream> detachedOutput,
            SandboxDecision decision, Path bareGitCwd, Set<Path> bareGitBefore,
            ShellWorkingDirectoryTracker cwdTracker, ForegroundShellTask handle,
            long timeoutMs) {
        try {
            boolean completed = timeoutMs > 0
                && process.waitFor(timeoutMs, TimeUnit.MILLISECONDS);
            if (!completed) {
                ProcessTreeTerminator.terminate(process, Duration.ofMillis(500));
                process.waitFor(5, TimeUnit.SECONDS);
            }
            stdoutThread.join(5_000);
            stderrThread.join(5_000);
            progressDone[0] = true;
            progressFuture.cancel(true);
            progressScheduler.shutdownNow();
            closeDetachedOutput(detachedOutput.get());
            if (decision.isSandboxed()) {
                SandboxManager.scrubBareGitRepoFiles(bareGitCwd, bareGitBefore);
            }
            if (completed) {
                cwdTracker.finish();
                handle.complete(process.exitValue());
            } else {
                cwdTracker.discard();
                handle.fail(timeoutMessage(timeoutMs));
            }
        } catch (Exception e) {
            closeDetachedOutput(detachedOutput.get());
            cwdTracker.discard();
            handle.fail(e.getMessage());
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
        }
    }

    private static void writeDetachedOutput(OutputStream output, String chunk) {
        if (output == null) return;
        try {
            output.write(chunk.getBytes(StandardCharsets.UTF_8));
            output.flush();
        } catch (IOException _) {
            // Task status remains authoritative when the output file fails.
        }
    }

    private static void closeDetachedOutput(OutputStream output) {
        if (output == null) return;
        try {
            output.close();
        } catch (IOException _) {
            // Best-effort close after process completion.
        }
    }

    private static void cacheShellReadFiles(String command, ToolExecutionContext context) {
        FileStateCache cache = context.fileStateCache();
        if (cache == null) {
            return;
        }
        Path cwd = Path.of(context.workingDirectory());
        for (Path path : BashPermissions.extractReadableFilePaths(command, cwd)) {
            try {
                String content = readSmallUtf8TextFile(path, MAX_SHELL_READ_CACHE_BYTES);
                if (content == null) {
                    continue;
                }
                long timestamp = FileUtils.modificationTimeMillis(path);
                cache.set(path.toString(),
                    new FileStateCache.FileState(
                        content, timestamp, null, null, false));
            } catch (IOException | RuntimeException | OutOfMemoryError _) {
                // The command already completed successfully; cache enrichment is best-effort.
            }
        }
    }

    /**
     * Reads a small, non-binary UTF-8 text file with a strict byte cap that stays
     * bounded even if the file grows concurrently (TOCTOU). Returns {@code null} when
     * the file exceeds {@code maxBytes}, contains NUL bytes, or is not valid UTF-8.
     */
    private static String readSmallUtf8TextFile(Path path, long maxBytes) throws IOException {
        long size = Files.size(path);
        if (size < 0 || size > maxBytes) {
            return null;
        }
        int readCap = (int) Math.min(maxBytes, Integer.MAX_VALUE - 1) + 1;
        byte[] bytes;
        try (InputStream in = Files.newInputStream(path)) {
            bytes = in.readNBytes(readCap);
        }
        if (bytes.length > maxBytes) {
            return null;
        }
        for (byte b : bytes) {
            if (b == 0) {
                return null;
            }
        }
        CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT);
        try {
            return decoder.decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException _) {
            return null;
        }
    }

    /**
     * Resolve the argv to exec for a command, wrapping it in the native sandbox
     * when {@code decision} says sandboxed (otherwise a plain {@code bash -c}).
     * Pure (no process launch) so it is unit-testable without spawning processes.
     */
    List<String> resolveCommandLine(String command, Path cwd,
                                            SandboxDecision decision, SandboxConfig cfg) {
        if (decision.isSandboxed()) {
            return sandboxManager.wrap(command, cwd, cfg);
        }
        return ShellArguments.bash(command);
    }

    static String timeoutMessage(long timeoutMs) {
        return "command timed out after " + (timeoutMs % 1000 == 0
            ? timeoutMs / 1000 + (timeoutMs == 1000 ? " second" : " seconds")
            : timeoutMs + " milliseconds");
    }

    private String executeBackgroundCommand(String command,
                                             Path effectiveCwd,
                                             ToolExecutionContext context,
                                             SandboxDecision decision) throws IOException {
        TaskRegistry registry = TaskRegistry.global();
        // Stamp the task with the current agent id (null on the main thread) so its
        // completion/stall notifications are routed to the owning agent instead of the coordinator.
        TaskState task = registry.store().create(TaskType.LOCAL_BASH, command, context.agentId());
        LocalShellTask handle = new LocalShellTask(task, command, registry.store(),
            TaskOutputPaths.outputPath(task.id(), context), sandboxManager, decision, context.sandboxConfig(),
            context.progressSink());

        try {
            handle.start(effectiveCwd.toString());
        } catch (IOException | RuntimeException e) {

            registry.store().remove(task.id());
            throw e;
        }
        registry.registerShell(handle);

        return "Command running in background with ID: " + task.id()
            + ". Output is being written to: " + handle.getOutputPath();
    }

    private void trackGitOperation(String command, String workingDirectory) {
        if (!Strings.CS.startsWith(command, "git ")) return;

        // Check if this is a write operation
        for (String writeCmd : GIT_WRITE_COMMANDS) {
            if (Strings.CS.startsWith(command, writeCmd)) {
                // Could notify LSP or other watchers here
                break;
            }
        }

        // Check for .git/index.lock
        Path lockFile = Path.of(workingDirectory, ".git", "index.lock");
        if (Files.exists(lockFile)) {
            // Another git operation is in progress
            log.warn(".git/index.lock exists; another git operation may be in progress");
        }
    }

    private ToolResult tryImageResult(String output) {

        String body = output.strip();
        Matcher m = DATA_URI_RE.matcher(body);
        if (!m.find()) return null;
        String mediaType = m.group(1);
        if (!Strings.CS.startsWith(mediaType, "image/")) return null;
        try {
            String b64 = m.group(2).replaceAll("\\s+", "");
            var rr = ImageResizer.maybeResizeAndDownsampleBase64(b64, mediaType);
            ObjectNode source = mapper().createObjectNode();
            source.put("type", "base64");
            source.put("media_type", rr.mediaType());
            source.put("data", Base64.getEncoder().encodeToString(rr.buffer()));

            return new ToolResult(List.of(new ImageBlock(source)), false);
        } catch (RuntimeException _) {
            // Decode/resize failed — send text instead of an image.
            return null;
        }
    }

    /* Live-progress tail helper shared with {@code LocalShellTask} lives in StringUtils.progressTail(String). */

    @Override
    public PermissionDecision checkPermissions(JsonNode input, ToolPermissionContext permCtx) {
        String command = input.has("command") ? input.get("command").asText("") : "";
        return BashPermissions.check(command, permCtx);
    }

    @Override
    public Object toAutoClassifierInput(JsonNode input) {
        return input != null ? input.path("command").asText("") : "";
    }

    @Override
    public boolean isConcurrencySafe(JsonNode input) {
        if (input == null || !input.has("command")) return false;
        if (input.has("run_in_background") && input.get("run_in_background").asBoolean(false)) {
            return false;
        }
        String command = input.get("command").asText("");
        if (org.apache.commons.lang3.StringUtils.isBlank(command)) return false;

        return isReadOnlyCommand(command);
    }

    private boolean isReadOnlyCommand(String command) {
        if (hasOutputRedirection(command)) return false;
        List<String> segments = segmentLeadingCommands(command);
        for (String seg : segments) {
            if (!isSingleReadCommand(seg)) return false;
        }
        return true;
    }

    /** Determines if a command is a search or read-only command. */
    public static boolean isSearchOrReadCommand(String command) {
        if (org.apache.commons.lang3.StringUtils.isBlank(command)) return false;
        List<String> segments = segmentLeadingCommands(command);
        for (String seg : segments) {
            if (!isSingleReadCommand(seg)) return false;
        }
        return true;
    }

    /** Released task-progress classification used by the teammate task board. */
    public static SearchReadClassification classifySearchOrReadCommand(String command) {
        if (org.apache.commons.lang3.StringUtils.isBlank(command)) {
            return SearchReadClassification.NONE;
        }
        boolean search = false;
        boolean read = false;
        boolean list = false;
        boolean classifiedAny = false;
        for (String segment : segmentLeadingCommands(command)) {
            String[] words = segment.trim().split("\\s+");
            if (words.length == 0 || words[0].isEmpty()) continue;
            String executable = words[0];
            if (SEMANTIC_NEUTRAL_COMMANDS.contains(executable)) continue;
            classifiedAny = true;
            boolean segmentSearch = TASK_ACTIVITY_SEARCH_COMMANDS.contains(executable);
            boolean segmentRead = TASK_ACTIVITY_READ_COMMANDS.contains(executable);
            boolean segmentList = TASK_ACTIVITY_LIST_COMMANDS.contains(executable);
            if (!segmentSearch && !segmentRead && !segmentList) {
                return SearchReadClassification.NONE;
            }
            search |= segmentSearch;
            read |= segmentRead;
            list |= segmentList;
        }
        return classifiedAny
            ? new SearchReadClassification(search, read, list)
            : SearchReadClassification.NONE;
    }

    public record SearchReadClassification(boolean isSearch, boolean isRead, boolean isList) {
        private static final SearchReadClassification NONE =
            new SearchReadClassification(false, false, false);
    }

    private static boolean hasOutputRedirection(String command) {
        for (ShellQuoteParse.Token t : ShellQuoteParse.parse(command)) {
            if (t instanceof ShellQuoteParse.Op(String o)) {
              if (Strings.CS.equals(o, ">") || Strings.CS.equals(o, ">>") || Strings.CS.equals(o, ">&")) {
                    return true;
                }
            }
        }
        return false;
    }

    private static List<String> segmentLeadingCommands(String command) {
        List<String> segments = new ArrayList<>();
        List<String> curWords = new ArrayList<>();
        for (ShellQuoteParse.Token t : ShellQuoteParse.parse(command)) {
            if (t instanceof ShellQuoteParse.Op(String o)) {
              if (Strings.CS.equals(o, "|") || Strings.CS.equals(o, ";") || Strings.CS.equals(o, "&&") || Strings.CS.equals(o, "||")) {
                    if (!curWords.isEmpty()) {
                        segments.add(joinLeading(curWords));
                        curWords.clear();
                    }
                }
                // '>', '>>', '>&', '<', '<(', '<<<' → redirections: stripped (ignored)
            } else if (t instanceof ShellQuoteParse.Word(String value)) {
                if (curWords.size() < 2) curWords.add(value);
            } else if (t instanceof ShellQuoteParse.Glob(String pattern)) {
                if (curWords.size() < 2) curWords.add(pattern);
            }
            // Comment → rest of line already consumed by the tokenizer
        }
        if (!curWords.isEmpty()) {
            segments.add(joinLeading(curWords));
        }
        return segments;
    }

    private static String joinLeading(List<String> words) {
        if (words.isEmpty()) return "";
        return words.size() >= 2 ? words.getFirst() + " " + words.get(1) : words.getFirst();
    }

    private static boolean isSingleReadCommand(String command) {
        if (org.apache.commons.lang3.StringUtils.isBlank(command)) return false;
        String cmd = command.trim();

        // Extract the base command (first word)
        String baseCmd = cmd.split("\\s+")[0];

        // Check direct match
        if (SEARCH_READ_COMMANDS.contains(baseCmd)) return true;

        // Check two-word commands (e.g., "git log")
        String[] words = cmd.split("\\s+");
        if (words.length >= 2) {
            String twoWord = words[0] + " " + words[1];
            return SEARCH_READ_COMMANDS.contains(twoWord);
        }

        return false;
    }

    /** Checks if a command appears incomplete (trailing pipe, &&, etc.). */
    public static boolean isIncompleteCommand(String command) {
        if (org.apache.commons.lang3.StringUtils.isBlank(command)) return false;
        return INCOMPLETE_COMMAND_PATTERN.matcher(command.trim()).find();
    }

    private static String detectBlockedSleepPattern(String command) {
        StringBuilder first = new StringBuilder();
        StringBuilder rest = new StringBuilder();
        boolean afterSep = false;
        for (ShellQuoteParse.Token t : ShellQuoteParse.parse(command)) {
            if (t instanceof ShellQuoteParse.Op(String o)) {
              if (Strings.CS.equals(o, "|") || Strings.CS.equals(o, ";") || Strings.CS.equals(o, "&&") || Strings.CS.equals(o, "||")) {
                    if (afterSep) {
                        // already collecting the trailing rest; record the
                        // separator so the rest reconstruction reads naturally.
                        if (!rest.isEmpty()) rest.append(' ');
                        rest.append(o);
                    }
                    afterSep = true;
                    continue;
                }
                // other ops (redirection etc.) → ignore within the leading segment
            } else if (t instanceof ShellQuoteParse.Word(String value)) {
                if (afterSep) {
                    if (!rest.isEmpty()) rest.append(' ');
                    rest.append(value);
                } else {
                    if (!first.isEmpty()) first.append(' ');
                    first.append(value);
                }
            } else if (t instanceof ShellQuoteParse.Glob(String pattern)) {
                if (afterSep) {
                    if (!rest.isEmpty()) rest.append(' ');
                    rest.append(pattern);
                } else {
                    if (!first.isEmpty()) first.append(' ');
                    first.append(pattern);
                }
            }
        }
        String firstSeg = first.toString().trim();
        Matcher m = SLEEP_PATTERN.matcher(firstSeg);
        if (!m.find()) return null;
        int secs = Integer.parseInt(m.group(1));
        if (secs < 2) return null;
        String restText = rest.toString().trim();
        return restText.isEmpty() ? "standalone sleep " + secs : "sleep " + secs + " followed by: " + restText;
    }

    private static JsonNode buildSchema(long maxTimeoutMs) {
        ObjectNode schema = mapper().createObjectNode();
        schema.put("type", "object");

        ObjectNode properties = schema.putObject("properties");

        ObjectNode commandProp = properties.putObject("command");
        commandProp.put("description", "The command to execute");
        commandProp.put("type", "string");

        ObjectNode timeoutProp = properties.putObject("timeout");
        timeoutProp.put("description",
            "Optional timeout in milliseconds (max " + maxTimeoutMs + ")");
        timeoutProp.put("type", "number");

        ObjectNode descProp = properties.putObject("description");
        descProp.put("description",
            """
                Clear, concise description of what this command does in active voice. \
                Never use words like "complex" or "risk" in the description - just \
                describe what it does.

                For simple commands (git, npm, standard CLI \
                tools), keep it brief (5-10 words):
                - ls → "List files in current \
                directory"
                - git status → "Show working tree status"
                - npm install \
                → "Install package dependencies"

                For commands that are harder to \
                parse at a glance (piped commands, obscure flags, etc.), add enough \
                context to clarify what it does:
                - find . -name "*.tmp" -exec rm {} \
                \\; → "Find and delete all .tmp files recursively"
                - git reset \
                --hard origin/main → "Discard all local changes and match remote \
                main"
                - curl -s url | jq '.data[]' → "Fetch JSON from URL and \
                extract data array elements\"""");
        descProp.put("type", "string");

        if (!BackgroundTaskGate.disabled()) {
            ObjectNode bgProp = properties.putObject("run_in_background");
            bgProp.put("description", "Set to true to run this command in the background.");
            bgProp.put("type", "boolean");
        }

        ObjectNode sandboxProp = properties.putObject("dangerouslyDisableSandbox");
        sandboxProp.put("description",
            "Set this to true to dangerously override sandbox mode and run commands "
            + "without sandboxing.");
        sandboxProp.put("type", "boolean");

        ArrayNode required = schema.putArray("required");
        required.add("command");

        return schema;
    }
}
