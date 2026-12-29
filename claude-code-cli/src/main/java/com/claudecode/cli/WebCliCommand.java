package com.claudecode.cli;

import com.claudecode.commands.CommandRegistry;
import com.claudecode.commands.bootstrap.CommandFactory;
import com.claudecode.core.config.ClaudePaths;
import com.claudecode.core.model.CustomModelCatalog;
import com.claudecode.core.telemetry.TelemetryBridge;
import com.claudecode.gateway.GatewayFileDiffPort;
import com.claudecode.gateway.GatewayPermissionModePort;
import com.claudecode.gateway.GatewaySessionActionsPort;
import com.claudecode.gateway.GatewaySessionCatalogPort;
import com.claudecode.gateway.GatewaySessionContextPort;
import com.claudecode.gateway.GatewaySessionMessagesPort;
import com.claudecode.gateway.GatewaySpinnerVerbsPort;
import com.claudecode.core.message.Message;
import com.claudecode.runtime.interaction.InteractionCoordinator;
import com.claudecode.runtime.sessionhost.SessionHostInfo;
import com.claudecode.runtime.sessionhost.SessionHostRegistry;
import com.claudecode.runtime.sessionhost.SessionHostSession;
import com.claudecode.runtime.sessionhost.SessionOpenRequest;
import com.claudecode.runtime.webworker.WebWorkerDirectory;
import com.claudecode.runtime.webworker.WebWorkerRegistration;
import com.claudecode.services.config.ManagedEnvironmentApplier;
import com.claudecode.services.plugins.marketplace.PluginMarketplaceAdapter;
import com.claudecode.services.telemetry.Telemetry;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Callable;
import com.claudecode.tools.skills.InvokedSkillRegistry;
import com.claudecode.tools.tasks.TaskRegistry;
import org.apache.commons.lang3.StringUtils;
import com.claudecode.tools.mcp.ManagedMcpRuntime;
import com.claudecode.tools.mcp.McpToolProvider;
import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

/** {@code claude web}: runs the single global web gateway as its own process. */
@Command(
    name = "web",
    description = "Run the global web gateway that lists every running Claude Code session",
    mixinStandardHelpOptions = true,
    subcommands = {WebCliStopCommand.class, WebCliStatusCommand.class, WebCliRestartCommand.class}
)
public class WebCliCommand implements Callable<Integer> {

    private static final Duration READY_TIMEOUT = Duration.ofSeconds(10);

    private final CliOutput out = CliOutput.systemOut();
    private final CliOutput err = CliOutput.systemErr();

    @Option(names = {"-d", "--detach"},
        description = "Start the gateway in the background and return; end it with 'claude web stop'")
    boolean detach;

    @CommandLine.Mixin
    ThinkingDisplayOption thinkingDisplayOption;

    /**
     * Runs {@code call()} and flushes the streams before its result decides the
     * process exit code.
     *
     * <p>{@code ClaudeCodeCli.main} ends with {@code System.exit(exitCode)},
     * which does not drain a {@code PrintStream}'s buffer. Every branch below
     * prints far less than the 8 KB capacity, so nothing is measurably lost
     * today — but the buffer is unbounded from this class's point of view, and
     * the cost of the guarantee is two virtual calls on one path. It is kept as
     * insurance rather than a fix for an observed failure.
     */
    @Override
    public Integer call() throws Exception {
        try {
            return run();
        } finally {
            out.flush();
            err.flush();
        }
    }

    private Integer run() throws Exception {
        Optional<WebGatewayRecord> running = WebGatewayRecord.readLive(ClaudePaths.WEB_GATEWAY_JSON);
        if (running.isPresent()) {
            WebCliLifecycle.describeReuse(running.get(), out);
            return 0;
        }
        if (detach) {
            // The child is a plain `claude web`: it takes the start lock and
            // hosts in the foreground of its own session, so concurrent starts
            // still converge on one gateway.
            Path log = ClaudePaths.WEB_GATEWAY_JSON.resolveSibling("web-gateway.log");
            return WebCliLifecycle.detach(
                new DetachedWebGateway(ClaudePaths.WEB_GATEWAY_JSON, log,
                    thinkingDisplayOption.forwardedArgs()),
                log, out, err);
        }
        Path lockFile = ClaudePaths.WEB_GATEWAY_JSON.resolveSibling("web-gateway.lock");
        Files.createDirectories(lockFile.getParent());
        try (FileChannel channel = FileChannel.open(lockFile,
                StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             FileLock lock = channel.tryLock()) {
            if (lock == null) {
                return reuseWhenPublished();
            }
            Optional<WebGatewayRecord> racing = WebGatewayRecord.readLive(ClaudePaths.WEB_GATEWAY_JSON);
            if (racing.isPresent()) {
                WebCliLifecycle.describeReuse(racing.get(), out);
                return 0;
            }
            return hostUntilStopped();
        }
    }

    private Integer reuseWhenPublished() throws IOException, InterruptedException {
        Optional<WebGatewayRecord> published =
            WebGatewayRecord.awaitLive(ClaudePaths.WEB_GATEWAY_JSON, READY_TIMEOUT);
        if (published.isPresent()) {
            WebCliLifecycle.describeReuse(published.get(), out);
            return 0;
        }
        err.println("Another claude web is starting but did not publish its gateway in time.");
        return 1;
    }

    private Integer hostUntilStopped() throws Exception {
        try (ManagedMcpRuntime mcpRuntime = new McpToolProvider();
             CliResourceScope resources = new CliResourceScope()) {
            String cwd = System.getProperty("user.dir");
            ManagedEnvironmentApplier.applySafeConfigEnvironmentVariables(cwd);
            Telemetry.initialize(
                false,
                ManagedEnvironmentApplier.resolveTrustedOtelHeadersHelper(cwd),
                null,
                Path.of(cwd),
                "web-gateway");
            ManagedEnvironmentApplier.emitManagedSettingsTelemetry(cwd);
            TelemetryBridge.recordSessionStart("web");
            resources.own(Telemetry::shutdown);
            InteractionCoordinator interactions =
                new InteractionCoordinator(CliHeadlessSessionFactory::currentSessionIdOrEmpty);
            CliHeadlessGatewaySessions headless =
                WebHeadlessSessions.create(mcpRuntime, resources, interactions,
                    thinkingDisplayOption.value(), err);
            CustomModelCatalog modelCatalog = headless.modelCatalog();
            CliPluginRuntimeView pluginRuntime = headless.pluginRuntime();
            try (CliWebCronDaemon cronDaemon = new CliWebCronDaemon(headless, cwd);
                 CliCcConnectManager ccConnectManager = new CliCcConnectManager(cwd);
                 CliWebRuntimeControl runtimeControl = new CliWebRuntimeControl(
                     cronDaemon, modelCatalog, () -> {
                         ccConnectManager.reloadConfig();
                         if (pluginRuntime != null) {
                             pluginRuntime.refresh();
                         }
                     })) {
                cronDaemon.start();
                CommandRegistry commandRegistry = webCommands();
                if (pluginRuntime != null) {
                    pluginRuntime.attachCommandRegistry(commandRegistry);
                    pluginRuntime.reloadSkills();
                }
                var pluginPort = PluginMarketplaceAdapter.standard(cwd,
                    () -> pluginRuntime != null
                        ? pluginRuntime.currentSnapshot().errors() : List.of(),
                    () -> pluginRuntime != null
                        ? pluginRuntime.currentSnapshot().mcpServers() : List.of());
                GatewaySessionMessagesPort sessionMessages = headless.messagesPort(cwd);
                CliGatewayRuntime runtime = new CliGatewayRuntime(
                    emptyRegistry(), new GatewaySessionCatalogPort() {}, headless,
                    interactions,
                    sessionMessages,
                    CliInteractiveSessionRunner.gatewaySettings(cwd),
                    cronDaemon.port(),
                CliInteractiveSessionRunner.gatewayModels(modelCatalog),
                CliGatewayPorts.commands(commandRegistry),
                sessionContext(headless, cwd),
                new GatewaySessionActionsPort() {},
                permissionMode(headless),
                new GatewaySpinnerVerbsPort() {},
                CliGatewayPorts.fileSuggestions(cwd),
                // Headless sessions opened inside claude web support interrupt/cancel;
                // remote TUI sessions are intercepted by GatewayServer's remote decorator first.
                CliInteractiveSessionRunner.gatewaySessionCancel(emptyRegistry(), headless),
                _ -> headless.taskBoard() == null
                    ? Optional.empty()
                    : Optional.of(headless.taskBoard().snapshot()),
                remoteFileDiff(sessionMessages),
                // Headless sessions resolve workspace files against their own projectPath;
                // remote TUI sessions are intercepted by RemoteWorkspaceFilePort first.
                new CliWorkspaceFileReader(sessionId ->
                    headless.projectPathOf(sessionId).map(Path::of)).port(),
                new CliBackgroundTasksPort(
                    TaskRegistry.global(),
                    headless::liveEngine,
                    headless::toolRegistry));
            runtime.setRuntimeControl(runtimeControl);
            runtime.setCcConnect(ccConnectManager);
            runtime.setPlugins(CliGatewayPorts.plugins(pluginPort, pluginRuntime));
            AutoCloseable taskBoardSub = headless.taskBoard() == null
                ? () -> { }
                : headless.taskBoard().subscribe(snapshot -> {
                    var mirror = runtime.mirrorOrNull();
                    if (mirror == null) return;
                    String activeId = CliHeadlessSessionFactory.currentSessionIdOrEmpty();
                    if (StringUtils.isNotBlank(activeId)) {
                        mirror.publishTaskBoard(activeId, snapshot);
                        return;
                    }
                    for (var listing : headless.list()) {
                        mirror.publishTaskBoard(listing.sessionId(), snapshot);
                    }
                });
                // Both the shutdown hook and a cooperative Windows stop must
                // close the same resources before the process exits.
                try (CliResourceScope shutdown = new CliResourceScope()) {
                    shutdown.own(runtime);
                    shutdown.own(ccConnectManager);
                    shutdown.own(cronDaemon);
                    shutdown.own(taskBoardSub);
                    CountDownLatch stopped = new CountDownLatch(1);
                    Runtime.getRuntime().addShutdownHook(Thread.ofPlatform().unstarted(() -> {
                        shutdown.close();
                        stopped.countDown();
                    }));
                    out.println(runtime.start().url());
                    WebCliLifecycle.awaitStop(ClaudePaths.WEB_GATEWAY_JSON, stopped);
                    return 0;
                }
            }
        }
    }

    private static GatewayFileDiffPort remoteFileDiff(GatewaySessionMessagesPort transcript) {
        return new GatewayFileDiffPort() {
            @Override
            public Optional<ChangesSummary> summary(String sessionId, int turn) {
                return messagesOf(sessionId, transcript)
                    .flatMap(messages -> CliFileDiffAdapter.rootedAt(_ -> Optional.of(messages))
                        .summary(sessionId, turn));
            }

            @Override
            public Optional<FileDiff> diff(String sessionId, String path) {
                return messagesOf(sessionId, transcript)
                    .flatMap(messages -> CliFileDiffAdapter.rootedAt(_ -> Optional.of(messages))
                        .diff(sessionId, path));
            }
        };
    }

    private static Optional<List<Message>> messagesOf(String sessionId,
            GatewaySessionMessagesPort transcript) {
        Optional<List<Message>> own = transcript.messages(sessionId, null);
        if (own.isPresent()) return own;
        return workers().stream()
            .map(WebWorkerRegistration::workDir)
            .flatMap(workDir -> transcript.messagesInWorkDir(sessionId, workDir).stream())
            .findFirst();
    }

    private static List<WebWorkerRegistration> workers() {
        return new WebWorkerDirectory(ClaudePaths.WEB_WORKERS_DIR).scan();
    }

    /**
     * The model seat of every session this process opened itself. A session a
     * TUI hosts never reaches this port: the gateway's remote decorator routes
     * it over that TUI's Session Link first. What is left is this process's own
     * headless sessions, which carry live model and effort controllers — an
     * empty port here left a new web session's composer with no model to pick.
     *
     * <p>There is no TUI engine in this process, so the registry is empty and
     * the engine and {@code /context} collector are absent.
     */
    static GatewaySessionContextPort sessionContext(CliHeadlessGatewaySessions headless, String cwd) {
        return CliInteractiveSessionRunner.gatewaySessionContext(
            emptyRegistry(), null, headless, cwd, null);
    }

    /**
 * The permission-mode seat of this process's own sessions, addressed as {@link #sessionContext}.
 */
    static GatewayPermissionModePort permissionMode(CliHeadlessGatewaySessions headless) {
        return CliInteractiveSessionRunner.gatewayPermissionMode(emptyRegistry(), headless);
    }

    private static CommandRegistry webCommands() {
        return CommandFactory.createDefault(
            new CliSettingsManagementAdapter(),
            CliToolingCommandAdapter.create(TaskRegistry.global(), InvokedSkillRegistry.global()));
    }

    private static SessionHostRegistry emptyRegistry() {
        return new SessionHostRegistry(new SessionHostRegistry.Activator() {
            @Override
            public CompletableFuture<SessionHostSession> activate(SessionOpenRequest request) {
                return CompletableFuture.failedFuture(new UnsupportedOperationException(
                    "claude web cannot activate a TUI session; open it from the TUI"));
            }

            @Override
            public List<SessionHostInfo> list() {
                return List.of();
            }
        });
    }
}
