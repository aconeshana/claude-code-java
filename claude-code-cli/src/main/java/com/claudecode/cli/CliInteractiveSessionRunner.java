package com.claudecode.cli;

import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;

import static com.claudecode.core.config.EnvUtils.isEnvTruthy;

import com.claudecode.api.ApiConfig;
import com.claudecode.api.LlmClient;
import com.claudecode.commands.CommandContext;
import com.claudecode.commands.CommandRegistry;
import com.claudecode.commands.CommandResult;
import com.claudecode.commands.ConfigLiveSetters;
import com.claudecode.commands.context.ContextData;
import com.claudecode.commands.insights.InsightsPort;
import com.claudecode.commands.recap.RecapPort;
import com.claudecode.commands.impl.config.AddDirCommand;
import com.claudecode.commands.impl.config.ModelCommand;
import com.claudecode.commands.impl.integration.McpCommand;
import com.claudecode.commands.impl.integration.ToolsCommand;
import com.claudecode.commands.impl.terminal.CopyCommand;
import com.claudecode.core.config.ClaudePaths;
import com.claudecode.core.effort.EffortHelpers;
import com.claudecode.core.engine.CostCalculator;
import com.claudecode.runtime.interaction.InteractionFeatures;
import com.claudecode.runtime.query.QuerySession;
import com.claudecode.tools.tasks.TaskRegistry;
import com.claudecode.runtime.query.QuerySessionSpec;
import com.claudecode.runtime.query.QuerySessionFactory;
import com.claudecode.core.engine.StreamingClient;
import com.claudecode.core.message.Message;
import com.claudecode.core.message.UserMessage;
import com.claudecode.core.metrics.SessionMetricsSnapshot;
import com.claudecode.core.model.ModelNames;
import com.claudecode.core.pokemon.PokemonProfile;
import com.claudecode.core.model.CustomModelCatalog;
import com.claudecode.core.model.CustomModelConfig;
import com.claudecode.core.model.ModelApiProtocol;
import com.claudecode.core.process.SubprocessEnvironment;
import com.claudecode.core.serialization.JsonUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.claudecode.gateway.GatewaySpinnerVerbsPort;
import com.claudecode.gateway.GatewayHeadlessSessions;
import com.claudecode.gateway.GatewayModelsPort;
import com.claudecode.gateway.GatewayPermissionModePort;
import com.claudecode.gateway.MirrorHub;
import com.claudecode.gateway.GatewaySchedulePort;
import com.claudecode.gateway.GatewaySessionActionsPort;
import com.claudecode.gateway.GatewaySessionCancelPort;
import com.claudecode.gateway.GatewaySessionCatalogPort;
import com.claudecode.gateway.GatewaySessionContextPort;
import com.claudecode.gateway.GatewayFileDiffPort;
import com.claudecode.gateway.GatewaySessionMessagesPort;
import com.claudecode.gateway.GatewayTaskBoardPort;
import com.claudecode.gateway.GatewaySettingsPort;
import com.claudecode.keybindings.UserKeybindingsStore;
import com.claudecode.permissions.PermissionBehavior;
import com.claudecode.permissions.PermissionGate;
import com.claudecode.permissions.PermissionModeListener;
import com.claudecode.permissions.RuleSource;
import com.claudecode.runtime.hooks.HookConfigurationPort;
import com.claudecode.runtime.doctor.DoctorPort;
import com.claudecode.runtime.session.SessionLifecycle;
import com.claudecode.runtime.sessionhost.SessionHostEffortState;
import com.claudecode.runtime.sessionhost.SessionHostModelState;
import com.claudecode.runtime.sessionhost.SessionHostPermissionOptions;
import com.claudecode.runtime.sessionhost.SessionHostPermissionState;
import com.claudecode.runtime.sessionhost.SessionHostSession;
import com.claudecode.runtime.sessionhost.SessionHostRegistry;
import com.claudecode.runtime.tasks.TaskBoardPort;
import com.claudecode.services.agent.AgentSummaryService;
import com.claudecode.services.agent.AwaySummaryService;
import com.claudecode.services.cache.PromptCacheBreakDetection;
import com.claudecode.services.compact.CompactService;
import com.claudecode.services.config.RuntimeSettings;
import com.claudecode.services.config.SettingsEditor;
import com.claudecode.services.config.SettingsReloadOrchestrator;
import com.claudecode.services.config.SettingsSnapshots;
import com.claudecode.services.hooks.HookEngine;
import com.claudecode.services.hooks.FileChangedHookWatcher;
import com.claudecode.services.hooks.HooksSettings;
import com.claudecode.services.insights.InsightsPipeline;
import com.claudecode.services.model.ModelAllowlist;
import com.claudecode.services.model.ModelValidator;
import com.claudecode.services.model.SideQuery;
import com.claudecode.services.outputstyle.OutputStyleService;
import com.claudecode.services.permissions.PermissionExplainerService;
import com.claudecode.services.plugins.marketplace.PluginMarketplaceAdapter;
import com.claudecode.services.tips.ExternalTips;
import com.claudecode.services.titles.SessionTitleGenerator;
import com.claudecode.services.titles.TerminalSessionTitleGenerator;
import com.claudecode.session.SessionManager;
import com.claudecode.session.SessionOperationsService;
import com.claudecode.session.SessionStorage;
import com.claudecode.session.TranscriptRecorder;
import com.claudecode.tools.Tool;
import com.claudecode.tools.ToolRegistry;
import com.claudecode.tools.bash.BashTool;
import com.claudecode.tools.cron.CronScheduler;
import com.claudecode.tools.cron.CronStore;
import com.claudecode.tools.loop.LoopPromptResolver;
import com.claudecode.tools.mcp.McpRuntime;
import com.claudecode.tools.skills.SkillToolProvider;
import com.claudecode.tools.worktree.WorktreeService;
import com.claudecode.ui.lanterna.components.SpinnerVerbs;
import com.claudecode.ui.lanterna.repl.LanternaProgressSink;
import com.claudecode.ui.lanterna.repl.LanternaReplScreen;
import com.claudecode.ui.lanterna.repl.ProjectCatalogPort;
import com.claudecode.ui.lanterna.dialog.TuiSudoPasswordPresenter;
import com.claudecode.ui.lanterna.repl.ReplCommandUiBridge;
import com.claudecode.ui.lanterna.repl.ReplStartupReadiness;
import com.claudecode.ui.lanterna.repl.ReplWiring;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Owns the interactive Lanterna session after the common CLI session is assembled.
 *
 * <ul>
 *   <li>creates the interactive terminal lifecycle
 *       after common setup completes.</li>
 *   <li>builds the command context and screen-bound
 *       callbacks, then binds progress and LSP recommendations after screen creation.</li>
 *   <li>flushes outstanding
 *       asynchronous hooks at interactive session shutdown.</li>
 * </ul>
 */
final class CliInteractiveSessionRunner {

    private static final Logger log = LoggerFactory.getLogger(CliInteractiveSessionRunner.class);

    /**
     * Covers the memory-extractor drain (5s) plus GracefulShutdown's own failsafe budget, which
     * halts the process itself if a SessionEnd hook hangs.
     */
    private static final Duration SHUTDOWN_COMPLETION_TIMEOUT = Duration.ofSeconds(15);

    private CliInteractiveSessionRunner() {}

    /** Explicit runtime dependencies; this runner never reads Picocli fields. */
    record Request(
            QuerySession engine,
            StreamingClient client,
            String resolvedModel,
            boolean teamMemoryEnabled,
            PermissionGate permissionGate,
            McpRuntime mcpRuntime,
            CliPluginRuntimeView pluginRuntime,
            CliSessionLifecycleBootstrap.PromptInventory promptInventory,
            ToolRegistry toolRegistry,
            CompactService compactService,
            SideQuery sideQuery,
            QuerySessionFactory querySessionFactory,
            LlmClient llmClient,
            QuerySessionSpec config,
            TranscriptRecorder transcriptRecorder,
            HookEngine hookEngine,
            SettingsReloadOrchestrator settingsReload,
            SkillToolProvider skillToolProvider,
            TaskBoardPort taskBoard,
            OutputStyleService outputStyleService,
            ApiConfig.ApiProvider resolvedApiProvider,
            String resolvedBaseUrl,
            String apiKey,
            boolean showBuiltInModelFamilies,
            boolean dangerouslySkipPermissions,
            String initialPrompt,
            String initialSessionName,
            String setupTrigger,
            boolean printMode,
            boolean noInteractive,
            boolean restoredSession,
            boolean verbose,
            Supplier<ContextData> contextDataCollector,
            AgentSummaryService agentSummaryService,
            LanternaProgressSink progressSink,
            CliLspIntegration lspIntegration,
            CustomModelCatalog customModelCatalog,
            CliOutput shellOutput,
            CliOutput errorOutput,
            /** Bare {@code -r}: open the session picker once startup gates resolve. */
            boolean startupResumePicker,
            /**
             * Pre-fills that picker's search box with a {@code -r <value>} that matched no single
             * session title, so the unresolved value stays visible instead of being dropped.
             */
            String startupResumeSearchTerm,
            /** Gates the {@code ultracode} effort level, which needs workflow orchestration. */
            boolean workflowsEnabled,
            CliSessionCapabilityService capabilityService) {}

    private record OptionalInteractiveSettings(
            long idlePromptThresholdMs, boolean awaySummaryEnabled) {
    }

    static int run(Request input) {
        QuerySession engine = input.engine();
        StreamingClient client = input.client();
        String resolvedModel = input.resolvedModel();
        boolean teamMemoryEnabled = input.teamMemoryEnabled();
        PermissionGate permissionGate = input.permissionGate();
        McpRuntime mcpRuntime = input.mcpRuntime();
        CliPluginRuntimeView pluginRuntime = input.pluginRuntime();
        CliSessionLifecycleBootstrap.PromptInventory promptInventory = input.promptInventory();
        ToolRegistry toolRegistry = input.toolRegistry();
        CompactService compactService = input.compactService();
        SideQuery sideQuery = input.sideQuery();
        LlmClient llmClient = input.llmClient();
        QuerySessionSpec config = input.config();
        TranscriptRecorder transcriptRecorder = input.transcriptRecorder();
        HookEngine hookEngine = input.hookEngine();
        SettingsReloadOrchestrator settingsReload = input.settingsReload();
        var skillToolProvider = input.skillToolProvider();
        TaskBoardPort taskBoard = input.taskBoard();
        OutputStyleService outputStyleService = input.outputStyleService();
        ApiConfig.ApiProvider resolvedApiProvider = input.resolvedApiProvider();
        String resolvedBaseUrl = input.resolvedBaseUrl();
        String apiKey = input.apiKey();
        boolean showBuiltInModelFamilies = input.showBuiltInModelFamilies();
        boolean dangerouslySkipPermissions = input.dangerouslySkipPermissions();
        String initialPrompt = input.initialPrompt();
        String initialSessionName = input.initialSessionName();
        boolean printMode = input.printMode();
        boolean noInteractive = input.noInteractive();
        boolean restoredSession = input.restoredSession();
        boolean verbose = input.verbose();
        Supplier<ContextData> contextDataCollector = input.contextDataCollector();
        AgentSummaryService agentSummaryService = input.agentSummaryService();
        LanternaProgressSink progressSink = input.progressSink();
        CliLspIntegration lspIntegration = input.lspIntegration();
        CustomModelCatalog customModelCatalog = input.customModelCatalog();
        CliOutput shellOutput = input.shellOutput();

        FileChangedHookWatcher fileWatcher = new FileChangedHookWatcher(hookEngine);
        CompletableFuture<OptionalInteractiveSettings> optionalSettings =
            CliStartupTasks.supply("interactive-optional-settings",
                CliInteractiveSessionRunner::loadOptionalInteractiveSettings);

        // Enter REPL loop — use Lanterna full-screen UI
        try (CliHookEffectSink hookEffects = new CliHookEffectSink(
            engine, transcriptRecorder, skillToolProvider.getSkillLoader(), fileWatcher,
            shellOutput, input.errorOutput(), true, false)) {
            CliInteractiveSessionLauncher.Preparation interactivePreparation =
                CliInteractiveSessionLauncher.prepare(
                    engine, input.querySessionFactory(), client, resolvedModel,
                    () -> teamMemoryEnabled, permissionGate,
                    mcpRuntime, toolRegistry, input.errorOutput());
            CommandRegistry cmdRegistry = interactivePreparation.commandRegistry();
            hookEffects.bindCommandRegistry(cmdRegistry);
            CliInteractiveStartupCoordinator.Result startup =
                CliInteractiveStartupCoordinator.start(
                    engine, hookEngine, fileWatcher, hookEffects,
                    input.setupTrigger(), input.errorOutput(), cmdRegistry,
                    Path.of(System.getProperty("user.dir")), pluginRuntime,
                    promptInventory);
            Function<String, String> sideQuestionRunner =
                interactivePreparation.sideQuestionRunner();
            CliInteractiveReplAssembler.Bindings replBindings =
                CliInteractiveReplAssembler.create(engine, compactService, sideQuestionRunner);
            AtomicReference<LanternaReplScreen> screenRef = replBindings.screenRef();
            CliSessionHostRuntime sessionHostRuntime = CliSessionHostRuntime.prepare(
                engine, screenRef, System.getProperty("user.dir"));
            ReplCommandUiBridge commandUi = replBindings.commandUi();
            Consumer<String> btwLauncher = replBindings.btwLauncher();
            Consumer<String> colorSetter = replBindings.colorSetter();
            Consumer<PokemonProfile> pokemonSetter =
                replBindings.pokemonSetter();
            Consumer<String> effortSetter = replBindings.effortSetter();
            Supplier<String> effortGetter = replBindings.effortGetter();
            Runnable effortLauncher = replBindings.effortLauncher();
            Consumer<String> exportLauncher = replBindings.exportLauncher();
            Consumer<String> themeLauncher = replBindings.themeLauncher();
            BiFunction<CommandContext, String, CommandResult> themeApplyFromDialog =
                replBindings.themeApplyFromDialog();
            Runnable configLauncher = replBindings.configLauncher();
            Runnable statusLauncher = replBindings.statusLauncher();
            Runnable usageLauncher = replBindings.usageLauncher();
            Runnable permissionsLauncher = replBindings.permissionsLauncher();
            Runnable agentsLauncher = replBindings.agentsLauncher();
            Consumer<String> addDirLauncher = replBindings.addDirLauncher();
            CommandContext.AddDirApply addDirApply = replBindings.addDirApply();
            ConfigLiveSetters configLiveSetters = replBindings.configLiveSetters();
            Runnable rewindLauncher = replBindings.rewindLauncher();
            // Reuse the SideQuery installed before the headless exits for
            // rename/session-search/permission-explainer services.
            // llmClient isn't available (offline, cred-less tests).
            Function<List<Message>, String> titleGenerator = null;
            if (sideQuery != null) {
                SessionTitleGenerator gen = new SessionTitleGenerator(sideQuery);
                titleGenerator = gen::generate;
            }
            // First-real-prompt terminal title helper — separate from /rename's
            // fire-and-forget; metadata/config reads and the whole network
            // handshake therefore stay off Lanterna's submit thread.
            Function<String, CompletableFuture<String>> sessionTitleGenerator = null;
            if (llmClient != null
                && !isEnvTruthy(SubprocessEnvironment.get("CLAUDE_CODE_DISABLE_TERMINAL_TITLE"))) {
                TerminalSessionTitleGenerator gen =
                    new TerminalSessionTitleGenerator(llmClient, resolvedModel);
                sessionTitleGenerator = prompt -> {
                    CompletableFuture<String> result = new CompletableFuture<>();
                    Thread.ofVirtual().name("session-title-submit").start(() -> {
                        try {
                            String effort = EffortHelpers.resolveAppliedEffort(
                                resolvedModel, engine.configuration().getConfig().effortValue());
                            String sessionId = engine.conversation().getSessionId();
                            gen.generateAsync(prompt, sessionId,
                                    LlmClientAdapter.requestMetadata(sessionId), effort)
                                .whenComplete((title, failure) -> {
                                    if (failure != null) {
                                        result.complete(null);
                                    } else {
                                        result.complete(title);
                                    }
                                });
                        } catch (RuntimeException _) {
                            result.complete(null);
                        }
                    });
                    return result;
                };
            }
            // Two distinct post-compact durability paths. Auto-compact
            // (QuerySession.postCompactCallback) re-appends session metadata to
            // JSONL EOF so customTitle/agentName/agentColor/tag stay within the
            // 64KB tail-scan window used by readLiteMetadata. Manual /compact
            // (CommandContext) instead records the command message's uuid through
            // the transcript sink, which is what makes that compaction
            // recoverable; it does not re-append metadata.
            Runnable postCompact = () -> {
                LoopPromptResolver.global().resetDeliveredState();
                transcriptRecorder.clearCompactionCaches(engine.conversation().getSessionId(),
                    2_000);
                reAppendSessionMetadata(engine);
            };
            Runnable manualPostCompact = () -> {
                LoopPromptResolver.global().resetDeliveredState();
                var transcript = engine.execution().getTranscriptSink();
                if (transcript != null) {
                    String commandMessageId = engine.conversation().getMessages().stream()
                        .filter(UserMessage.class::isInstance)
                        .map(UserMessage.class::cast)
                        .filter(message -> message.message() != null
                            && message.message().isText()
                            && Strings.CS.startsWith(message.message().text(),
                            "<command-name>/compact"))
                        .map(UserMessage::uuid)
                        .reduce((_, second) -> second)
                        .orElse(null);
                    transcript.prepareManualCompactMetadata(
                        engine.conversation().getSessionId(), commandMessageId);
                    transcriptRecorder.clearCompactionCaches(
                        engine.conversation().getSessionId(), 2_000);
                }
            };
            engine.execution().setPostCompactCallback(postCompact);
            engine.execution().setOnCompactProgress(commandUi::compactProgress);

            // /model: register a ModelCommand with a live current-model
            // supplier (dynamic "(currently X)" description) — overwrites the
            // no-arg one from CommandFactory. Its applyFromDialog binds the
            // picker's confirm path; ModelValidator gives /model <name> a
            // live-API id check (null llmClient → skip, e.g. streaming override).
            ModelCommand modelCmd = new ModelCommand(
                () -> engine.configuration().getConfig().model());
            cmdRegistry.register(modelCmd);
            final ModelValidator modelValidator =
                llmClient != null ? new ModelValidator(llmClient) : null;

            String interactiveCwd = System.getProperty("user.dir");
            CliInteractiveRuntimeAssembler interactiveRuntime =
                new CliInteractiveRuntimeAssembler(cmdRegistry::isBuiltInCommandName);
            CliHeadlessGatewaySessions headlessSessions = new CliHeadlessGatewaySessions(
                new CliHeadlessSessionFactory(
                    client, toolRegistry, input.querySessionFactory(),
                    permissionGate, resolvedModel, customModelCatalog,
                    showBuiltInModelFamilies, null,
                    input.capabilityService(),
                    skillToolProvider.getSkillLoader()),
                interactiveCwd,
                new CliLanProxyAdapter(
                    customModelCatalog, llmClient, resolvedModel, showBuiltInModelFamilies));
            interactiveRuntime.bindHeadlessSessions(headlessSessions);
            CliGatewayRuntime gatewayRuntime = new CliGatewayRuntime(
                sessionHostRuntime.registry(),
                gatewayCatalog(interactiveRuntime.projects()),
                headlessSessions,
                sessionHostRuntime.interactions(),
                headlessSessions.messagesPort(interactiveCwd),
                gatewaySettings(interactiveCwd),
                gatewaySchedule(headlessSessions, interactiveCwd),
                gatewayModels(customModelCatalog),
                CliGatewayPorts.commands(cmdRegistry),
                gatewaySessionContext(sessionHostRuntime.registry(), engine,
                    headlessSessions, interactiveCwd, contextDataCollector,
                    toolRegistry::getContextAnalysisToolDefinitions),
                gatewaySessionActions(),
                gatewayPermissionMode(sessionHostRuntime.registry(), headlessSessions),
                gatewaySpinnerVerbs(),
                CliGatewayPorts.fileSuggestions(interactiveCwd),
                gatewaySessionCancel(sessionHostRuntime.registry(), headlessSessions),
                gatewayTaskBoard(taskBoard, engine.conversation().getSessionId()),
                gatewayFileDiff(headlessSessions.messagesPort(interactiveCwd),
                    engine.conversation().getSessionId()),
                new CliWorkspaceFileReader(sessionId -> {
                    String activeId = engine.conversation().getSessionId();
                    if (StringUtils.isBlank(sessionId) || sessionId.equals(activeId)) {
                        return Optional.of(Path.of(interactiveCwd));
                    }
                    return headlessSessions.projectPathOf(sessionId).map(Path::of);
                }).port(),
                new CliBackgroundTasksPort(
                    TaskRegistry.global(),
                    sessionId -> {
                        Optional<QuerySession> headlessEngine = headlessSessions.liveEngine(sessionId);
                        if (headlessEngine.isPresent()) return headlessEngine;
                        String activeId = engine.conversation().getSessionId();
                        if (StringUtils.isBlank(sessionId) || sessionId.equals(activeId)) {
                            return Optional.of(engine);
                        }
                        return Optional.empty();
                    },
                    () -> toolRegistry));
            DoctorPort doctorPort = CliRuntimeAdapters.newDoctorPort(
                permissionGate, toolRegistry, interactiveCwd, pluginRuntime);
            CliSettingsManagementAdapter settingsManagement =
                new CliSettingsManagementAdapter();
            var pluginMarketplace = PluginMarketplaceAdapter.standard(interactiveCwd, () ->
                pluginRuntime != null
                    ? pluginRuntime.currentSnapshot().errors() : List.of(), () ->
                pluginRuntime != null
                    ? pluginRuntime.currentSnapshot().mcpServers() : List.of());
            gatewayRuntime.setPlugins(CliGatewayPorts.plugins(pluginMarketplace, pluginRuntime));
            var mcpManagement = new CliMcpManagementAdapter(
                Path.of(interactiveCwd), mcpRuntime::clientRuntime,
                toolRegistry, cmdRegistry, pluginMarketplace);
            Supplier<InsightsPort>
                insightsPipelineSupplier = () -> llmClient == null ? null
                : CliHeadlessSessionRunner.insightsAdapter(
                    new InsightsPipeline(llmClient, () -> {
                        String override = RuntimeSettings.loadInsightsModel();
                        if (override != null) {
                            return override;
                        }
                        String env = SubprocessEnvironment.get("ANTHROPIC_DEFAULT_OPUS_MODEL");
                        return StringUtils.isNotBlank(env) ? env
                            : ModelNames.parseUserSpecifiedModel(config.model());
                    }, cmdRegistry::isBuiltInCommandName));

            CommandContext cmdContext =
                CommandContext.builder(
                        resolvedModel,
                        () -> engine.conversation().getMessages(),
                        commandUi::clearConversation,
                        m -> {
                            engine.configuration().setModel(m);
                            LanternaReplScreen s = screenRef.get();
                            if (s != null) {
                                s.applyModelSelection(m);
                            }
                        },
                        engine.execution()::getTotalUsage,
                        // Real cost — prices the running usage by the LIVE model
                        // (re-resolved each call so a /model switch reprices).
                        // Previously stubbed to 0.0, so /cost and /status showed
                        // $0.0000 despite CostCalculator having full pricing.
                        u -> CostCalculator.forModel(ModelNames
                                .parseUserSpecifiedModel(engine.configuration().getConfig().model()))
                            .calculateCost(u),
                        System.getProperty("user.dir"),
                        false)
                    .workingDirectorySupplier(() -> System.getProperty("user.dir"))
                    .modelSupplier(engine.configuration().getConfig()::model)
                    .modelAllowed(ModelAllowlist::isAllowed)
                    .loadMessages(engine.conversation()::loadMessages)
                    .loadCompactedMessages(engine.conversation()::loadCompactedMessages)
                    .currentSessionId(() -> engine.conversation().getSessionId())
                    .permissionCommands(new CliPermissionCommandAdapter(permissionGate))
                    .sessionCommands(new CliSessionCommandAdapter(
                        CliProjectSwitch::currentProjectRoot))
                    .toolingCommands(interactiveRuntime.toolingCommands())
                    .promptShellExecutor(CliHeadlessSessionRunner.newPromptShellExecutor(
                        engine, toolRegistry, permissionGate))
                    .sideQuestionRunner(sideQuestionRunner)
                    .compactService(() -> compactService)
                    .pluginRuntime(pluginRuntime)
                    .doctor(doctorPort)
                    .dream(CliRuntimeAdapters.newDreamPort())

                    .insightsPipeline(insightsPipelineSupplier)
                    .recap(recapPort(client, () -> engine))
                    .settingsManagement(settingsManagement)
                    .mcpManagement(mcpManagement)
                    // disableNonInteractive: hidden in print / --no-interactive mode.
                    .nonInteractive(printMode || noInteractive)
                    .workflowsEnabledSupplier(input::workflowsEnabled)
                    .btwDialogLauncher(btwLauncher)
                    .sessionColorSetter(colorSetter)
                    .pokemonSetter(pokemonSetter)
                    .pokemonStatusPresenter(commandUi::showWelcomePokemon)
                    .pokemonHatchLauncher(commandUi::openPokemonHatch)
                    .effortValueSetter(effortSetter)
                    .effortValueSupplier(effortGetter)
                    .effortDialogLauncher(effortLauncher)
                    .exportDialogLauncher(exportLauncher)
                    .hooksDialogLauncher(commandUi::openHooks)
                    .sandboxDialogLauncher(commandUi::openSandbox)
                    .titleGenerator(titleGenerator)
                    .postCompactCallback(manualPostCompact)
                    .postCompactTranscriptCallback(() -> transcriptRecorder.recordLastPrompt(
                        engine.conversation().getSessionId(), "/compact"))
                    .transcriptRecorder(
                        m -> transcriptRecorder.record(engine.conversation().getSessionId(), m))
                    .openMessageSelector(rewindLauncher)
                    .hookDispatcher(hookEngine)
                    .goalGate(CliRuntimeAdapters.newGoalGate(
                        interactiveCwd, printMode || noInteractive))
                    .messageAppender(engine.conversation()::appendTranscriptMessage)
                    .goalDialogLauncher(commandUi::openGoal)
                    .sessionIdSwitcher(commandUi::switchActiveSession)
                    .resetSessionCost(commandUi::resetSessionCost)
                    .onCompactProgress(commandUi::compactProgress)
                    .verboseSupplier(() -> verbose)
                    .memoryDialogLauncher(commandUi::openMemoryDialog)
                    .openEditor(commandUi::openFileInEditor)
                    .doctorDialogLauncher(commandUi::openDoctor)
                    .apiBaseUrlSupplier(() -> resolvedBaseUrl)
                    .statusRuntimePropertiesSupplier(() ->
                        CliRuntimeAdapters.statusRuntimeProperties(
                            resolvedApiProvider, resolvedBaseUrl, apiKey))
                    .configLiveSetters(configLiveSetters)
                    .themeDialogLauncher(themeLauncher)
                    .configDialogLauncher(configLauncher)
                    .themeApplyFromDialog(themeApplyFromDialog)
                    .statusDialogLauncher(statusLauncher)
                    .usageDialogLauncher(usageLauncher)
                    // /model picker wiring: launcher opens the Lanterna picker,
                    // applyFromDialog is the confirm path (model + optional effort),
                    // modelValidator is the live-API id check for /model <name>.
                    .modelDialogLauncher(commandUi::openModelPicker)
                    .modelApplyFromDialog(modelCmd::applyFromDialog)
                    .modelValidator(name -> {
                        if (!ModelAllowlist.isAllowed(name)) {
                            return ModelAllowlist.rejectionMessage(name);
                        }
                        if (modelValidator == null) {
                            return null;
                        }
                        var r = modelValidator.validate(name);
                        return r.valid() ? null : r.error();
                    })
                    .addDirDialogLauncher(addDirLauncher)
                    .addDirValidator(path -> {
                        var snapshot = new CliPermissionCommandAdapter(permissionGate).snapshot();
                        return AddDirCommand.validate(path, System.getProperty("user.dir"),
                            snapshot.workingDirectories());
                    })
                    .addDirApply(addDirApply)
                    .mcpStatusSupplier(() -> mcpRuntime.clientRuntime().connectionSummary())
                    .permissionsDialogLauncher(permissionsLauncher)
                    .agentsDialogLauncher(agentsLauncher)
                    .resumeLauncher(commandUi::resumeSession)
                    .contextDataCollector(contextDataCollector)
                    .contextVisualizerLauncher(commandUi::showContextVisualization)
                    .copyPickerLauncher(commandUi::openCopyPicker)
                    .copyApplyFromDialog((text, filename, saveAlways, writeOnly) ->
                        CopyCommand.applyCopy(text, filename, saveAlways, writeOnly,
                            settingsManagement.preferences()))
                    .diffDialogLauncher(commandUi::openDiff)
                    .helpDialogLauncher(commandUi::openHelp)
                    .pluginDialogLauncher(commandUi::openPluginPanel)
                    .skillsDialogLauncher(commandUi::openSkills)
                    .statsDialogLauncher(commandUi::openStats)
                    .tagRemovalLauncher(commandUi::openTagRemoval)
                    .gatewayLauncher(_ -> commandUi.startWebGateway())
                    .tasksDialogLauncher(commandUi::openTasks)
                    .workflowsDialogLauncher(commandUi::openWorkflows)
                    .capabilities(input.capabilityService())
                    .build();
            var permissionExplainer = sideQuery != null
                ? new PermissionExplainerService(sideQuery, resolvedModel) : null;
            CliRuntimeAdapters.configureUiSettingsBackend();
            SessionLifecycle sessionLifecycle = CliSessionRestoreCoordinator.newSessionLifecycle(
                engine, transcriptRecorder, permissionGate, settingsReload);
            HookConfigurationPort hookConfiguration =
                CliRuntimeAdapters.newHookConfigurationPort(settingsReload, hookEngine);
            var memoryCatalog = CliRuntimeAdapters.newMemoryCatalog(interactiveCwd);
            var shutdownPort = CliRuntimeAdapters.newShutdownPort(engine, shellOutput);
            WorktreeService.setMemoryFileCacheClearer(memoryCatalog::clearCache);
            mcpRuntime.clientRuntime().setMessageQueue(engine.conversation().getMessageQueue());
            Consumer<String> skillHookRegistrar = rawHooks -> {
                HooksSettings parsed = HooksSettings.fromYaml(rawHooks);
                if (parsed != HooksSettings.EMPTY) {
                    hookEngine.registry().addExtraHooks(parsed);
                }
            };
            var applicationPorts = interactiveRuntime.application(
                commandUi, hookConfiguration, mcpManagement,
                CliRuntimeAdapters.newCompactWarningProvider(compactService),
                sessionLifecycle,
                PromptCacheBreakDetection::resetPromptCacheBreakDetection,
                memoryCatalog,
                outputStyleService,
                doctorPort,
                pluginMarketplace,
                CliRuntimeAdapters.newStatusLinePort(interactiveCwd),
                CliRuntimeAdapters.newStartupTrustPort(permissionGate),
                shutdownPort,
                CliRuntimeAdapters.newTurnAwakeGuard(), taskBoard);
            var featureRuntime = interactiveRuntime.features(
                permissionGate, toolRegistry,
                () -> startup.skills().toCompletableFuture().getNow(List.of()),
                skillHookRegistrar, permissionExplainer);
            DetachedWebGateway detachedWebGateway = new DetachedWebGateway(
                ClaudePaths.WEB_GATEWAY_JSON,
                ClaudePaths.WEB_GATEWAY_JSON.resolveSibling("web-gateway.log"));
            var collaborationBridge =
                WebGatewayCollaborationBridge.standard(detachedWebGateway, interactiveCwd);
            var launchState = interactiveRuntime.launch(
                UserKeybindingsStore.create(), dangerouslySkipPermissions, initialPrompt,
                initialSessionName, restoredSession, sessionTitleGenerator,
                showBuiltInModelFamilies, customModelCatalog,
                ExternalTips::getNextTip,
                sessionHostRuntime.registry(), sessionHostRuntime.interactions(),
                sessionHostRuntime.collaboration(), collaborationBridge,
                detachedWebGateway);
            ReplWiring wiring = interactiveRuntime.assemble(
                applicationPorts, featureRuntime, launchState,
                new ReplStartupReadiness(startup.inputSemanticReady(),
                    promptInventory.timeline()::mark));
            LanternaReplScreen lanternaRepl =
                new LanternaReplScreen(engine, cmdRegistry, cmdContext, wiring);
            screenRef.set(lanternaRepl);
            // The gate is a shared holder: a gateway/webui session on the same
            // gate can change the mode without going through the composer, so
            // mirror every gate change back onto the TUI. Registered before the
            // gateway starts so no early change is missed.
            Runnable permissionModeSync = permissionGate.addModeListener(
                mode -> lanternaRepl.applyPermissionModeFromGate(mode.external()));
            // The other direction: a TUI-side change (Shift+Tab, /permission)
            // reaches a mirror client as a live frame, so the webui chip follows
            // without waiting for its next poll. A change the webui itself made
            // echoes back and the store's session-id guard makes it idempotent.
            Runnable permissionModeBroadcast = permissionModeBroadcast(
                permissionGate, sessionHostRuntime.registry(), gatewayRuntime);
            // The to-do board takes the same route: the board's own change feed
            // reaches a mirror client as a live frame, so the webui dock follows
            // without waiting for its next poll.
            try (AutoCloseable _ = taskBoardBroadcast(
                    taskBoard, sessionHostRuntime.registry(), gatewayRuntime)) {
                hookEffects.bindUi(lanternaRepl::postSystemMessage,
                    lanternaRepl::applyHookSessionTitle);
                CompletableFuture.allOf(optionalSettings, lanternaRepl.sessionHostReady())
                    .thenRun(() -> Thread.ofVirtual()
                        .name("interactive-optional-services")
                        .start(() -> installOptionalInteractiveServices(
                            optionalSettings.getNow(new OptionalInteractiveSettings(60_000, false)),
                            lanternaRepl, hookEngine, client, engine)));
                toolRegistry.get("Bash")
                    .filter(BashTool.class::isInstance)
                    .map(BashTool.class::cast)
                    .ifPresent(bash -> bash.setSudoPasswordInteraction(
                        sessionHostRuntime.interactions()));
                sessionHostRuntime.interactions().register(
                    InteractionFeatures.SUDO_PASSWORD,
                    new TuiSudoPasswordPresenter(
                        sessionHostRuntime.interactions(),
                        lanternaRepl::promptSudoPassword,
                        lanternaRepl::dismissSudoPassword));
                if (input.startupResumePicker()) {
                    lanternaRepl.requestStartupResumePicker(input.startupResumeSearchTerm());
                }
                lanternaRepl.setModel(resolvedModel);
                lanternaRepl.setVerbose(verbose);
                // Bind the progress sink to the REPL (engine config was built earlier,
                // so the sink is late-bound via setScreen).
                progressSink.setScreen(lanternaRepl);
                // Install the REPL-bound LSP recommendation trigger only after
                // the screen exists; its lifecycle and response persistence stay
                // encapsulated in CliLspIntegration.
                lspIntegration.attachRecommendationTrigger(engine, lanternaRepl);
                lanternaRepl.sessionHostReady().thenRunAsync(() -> {
                    try {
                        sessionHostRuntime.start();
                    } catch (RuntimeException failure) {
                        log.warn("Session Host IM endpoint could not start", failure);
                    }
                });
                // Register /mcp and /tools now that the client manager exists (see ReplWiring).
                McpCommand mcpCmd = new McpCommand(mcpManagement);
                mcpCmd.setDialogLauncher(commandUi::openMcp);
                cmdRegistry.registerBuiltIn(mcpCmd);
                cmdRegistry.registerBuiltIn(new ToolsCommand());
                if (input.capabilityService() != null) {
                    input.capabilityService().attachCommandRegistry(cmdRegistry);
                }
                lanternaRepl.setToolNames(toolRegistry.getAll().stream()
                    .map(Tool::name)
                    .collect(Collectors.toList()));
                try {
                    lanternaRepl.run();
                    shutdownPort.awaitCompletion(SHUTDOWN_COMPLETION_TIMEOUT);
                    return 0;
                } finally {
                    permissionModeBroadcast.run();
                    permissionModeSync.run();
                    sessionHostRuntime.close();
                    gatewayRuntime.close();
                }
            }
        } catch (Exception e) {
            log.error("Lanterna UI failed", e);
            Throwable root = e;
            while (root.getCause() != null && root.getCause() != root) {
                root = root.getCause();
            }
            String detail = root.getMessage();
            input.errorOutput().println("Error: " + root.getClass().getSimpleName()
                + (StringUtils.isNotBlank(detail) ? ": " + detail : "")
                + " (see /tmp/claude-code-java.log)");
            return 1;
        } finally {
            finalizeInteractiveSession(agentSummaryService, hookEngine);
        }

    }

    /**
     * Re-appends session metadata to the transcript's JSONL EOF after an
     * auto-compact.
     *
     * <p>Compaction rewrites the head of the transcript, which can push
     * {@code customTitle}/{@code agentName}/{@code agentColor}/{@code tag} out of
     * the 64KB tail-scan window {@code readLiteMetadata} reads, so the session
     * would resume without its title. Appending the metadata record again puts
     * those fields back inside the window. Best-effort: a session that cannot be
     * written stays usable, only its title lookup degrades.
     */
    private static void reAppendSessionMetadata(QuerySession engine) {
        String sid = engine.conversation().getSessionId();
        if (StringUtils.isBlank(sid)) return;
        try {
            new SessionManager(System.getProperty("user.dir")).reAppendSessionMetadata(sid);
        } catch (Exception _) { /* best-effort */ }
    }

    private static OptionalInteractiveSettings loadOptionalInteractiveSettings() {
        long idleThreshold = 60_000;
        boolean awaySummary = false;
        try {
            idleThreshold = RuntimeSettings.loadMessageIdleNotifThresholdMs();
        } catch (RuntimeException failure) {
            log.debug("Idle prompt setting degraded to its default: {}", failure.toString());
        }
        try {
            awaySummary = RuntimeSettings.loadAwaySummaryEnabled();
        } catch (RuntimeException failure) {
            log.debug("Away summary setting degraded to its default: {}", failure.toString());
        }
        return new OptionalInteractiveSettings(idleThreshold, awaySummary);
    }

    /**
     * Projects the TUI project panel's catalog onto the gateway-owned catalog
     * port, so the sessions endpoint serves the same two-level project→session
     * listing the {@code /resume} picker shows.
     */
    private static GatewaySessionCatalogPort gatewayCatalog(
            ProjectCatalogPort projects) {
        return new GatewaySessionCatalogPort() {
            @Override public List<ProjectEntry> listProjects() {
                return listProjects(Integer.MAX_VALUE);
            }
            @Override public List<ProjectEntry> listProjects(int perProjectLimit) {
                int limit = perProjectLimit <= 0 ? Integer.MAX_VALUE : perProjectLimit;
                return projects.listProjects().stream()
                    .map(project -> new ProjectEntry(
                        project.projectPath(), project.projectName(), project.sessionCount(),
                        project.lastActivityMs(),
                        limit >= project.sessions().size()
                            ? sessionEntries(project.sessions())
                            : sessionEntries(project.sessions().subList(0, limit))))
                    .toList();
            }
            @Override public String canonicalizeProjectPath(String workDir) {
                return SessionManager.canonicalizePath(workDir);
            }
            private static List<SessionEntry> sessionEntries(
                    List<ProjectCatalogPort.ProjectSessionEntry> sessions) {
                return sessions.stream()
                    .map(session -> new SessionEntry(
                        session.id(), session.summary(), session.messageCount(),
                        session.lastModified(), session.gitBranch(), session.cwd(),
                        session.customTitle(), session.firstPrompt()))
                    .toList();
            }
        };
    }

    /**
     * Bridges the session row menu's rename/fork/archive/delete actions onto
     * {@link SessionOperationsService}, addressing sessions by bare id
     * (dir left {@code null}) so the gateway need not resolve a project
     * directory itself.
     *
     * <p>The service's {@code SessionNotFoundException} is translated to the
     * port's own {@code UnknownSessionException} here, at the module boundary:
     * the gateway does not depend on {@code claude-code-session}, and without
     * the translation an unwritable-but-present transcript (which surfaces as
     * {@code UncheckedIOException}) is indistinguishable at the handler from an
     * id nothing answers to. Delete needs no translation — the service already
     * answers {@code false} for an absent session.
     */
    private static GatewaySessionActionsPort gatewaySessionActions() {
        SessionOperationsService operations = new SessionOperationsService(ClaudePaths.CLAUDE_HOME);
        return new GatewaySessionActionsPort() {
            @Override public void rename(String sessionId, String title) {
                translatingNotFound(() -> {
                    operations.renameSession(sessionId, title, null);
                    return null;
                });
            }
            @Override public ForkResult fork(String sessionId, String title) {
                return translatingNotFound(() -> new ForkResult(operations.forkSession(
                    sessionId, (String) null, null, title).sessionId()));
            }
            @Override public void archive(String sessionId) {
                translatingNotFound(() -> {
                    operations.archiveSession(sessionId, null);
                    return null;
                });
            }
            @Override public boolean delete(String sessionId) {
                return translatingNotFound(() -> operations.deleteSession(sessionId, null));
            }
        };
    }

    private static <T> T translatingNotFound(Supplier<T> operation) {
        try {
            return operation.get();
        } catch (SessionOperationsService.SessionNotFoundException failure) {
            throw new GatewaySessionActionsPort.UnknownSessionException(failure.getMessage());
        }
    }

    /**
     * Bridges the gateway settings port onto {@code SettingsSnapshots} reads
     * and {@code SettingsEditor} writes, translating the port's wire strings
     * to {@code RuleSource}/{@code PermissionBehavior} so the gateway module
     * stays free of services and permissions types.
     */
    static GatewaySettingsPort gatewaySettings(String cwd) {
        return new GatewaySettingsPort() {
            private String resolveCwd(String requestedCwd) {
                return StringUtils.isBlank(requestedCwd) ? cwd : requestedCwd.trim();
            }
            @Override public ObjectNode effectiveSettings() {
                return SettingsSnapshots.withSources(cwd);
            }
            @Override public ObjectNode effectiveSettings(String requestedCwd) {
                return SettingsSnapshots.withSources(resolveCwd(requestedCwd));
            }
            @Override public void writeUserValue(String key, JsonNode value) {
                SettingsEditor.writeUserValue(key, value == null || value.isNull() ? null
                    : JsonUtils.getMapper().convertValue(value, Object.class));
            }
            @Override public void writeDefaultPermissionMode(String mode, String tier) {
                SettingsEditor.writeDefaultPermissionMode(cwd, mode, ruleSource(tier));
            }
            @Override public void writeDefaultPermissionMode(String requestedCwd, String mode, String tier) {
                SettingsEditor.writeDefaultPermissionMode(resolveCwd(requestedCwd), mode, ruleSource(tier));
            }
            @Override public void replacePermissionRules(String behavior,
                    List<String> rules, String tier) {
                SettingsEditor.replacePermissionRules(cwd, permissionBehavior(behavior),
                    rules, ruleSource(tier));
            }
            @Override public void replacePermissionRules(String requestedCwd, String behavior,
                    List<String> rules, String tier) {
                SettingsEditor.replacePermissionRules(resolveCwd(requestedCwd), permissionBehavior(behavior),
                    rules, ruleSource(tier));
            }
            @Override public void addAdditionalDirectories(List<String> directories,
                    String tier) {
                SettingsEditor.addAdditionalDirectories(cwd, directories, ruleSource(tier));
            }
            @Override public void addAdditionalDirectories(String requestedCwd,
                    List<String> directories, String tier) {
                SettingsEditor.addAdditionalDirectoriesForProject(
                    resolveCwd(requestedCwd), directories, ruleSource(tier));
            }
            @Override public void removeAdditionalDirectories(List<String> directories,
                    String tier) {
                SettingsEditor.removeAdditionalDirectories(cwd, directories, ruleSource(tier));
            }
            @Override public void removeAdditionalDirectories(String requestedCwd,
                    List<String> directories, String tier) {
                SettingsEditor.removeAdditionalDirectoriesForProject(
                    resolveCwd(requestedCwd), directories, ruleSource(tier));
            }
        };
    }

    /**
     * Bridges the gateway schedule port onto {@code CronStore}'s static,
     * process-wide job list, sharing the CronCreate tool's add gate
     * (expression syntax / next-run / capacity) with the webui add form;
     * no cwd is needed.
     */
    private static GatewaySchedulePort gatewaySchedule(
            CliHeadlessGatewaySessions headless, String cwd) {
        return new GatewaySchedulePort() {
            @Override public List<ScheduleEntry> list() {
                return CronStore.list().stream()
                    .map(CliWebCronDaemon::toEntry)
                    .toList();
            }
            @Override public String validateAdd(String cron) {
                return CronStore.validateNewJob(cron);
            }
            @Override public String validateUpdate(String cron) {
                return CronStore.validateCronExpression(cron);
            }
            @Override public String add(String cron, String prompt,
                    boolean recurring, boolean durable, String model) {
                return CronStore.addWithModel(cron, prompt, recurring, durable, model);
            }
            @Override public String add(String cron, String prompt,
                    boolean recurring, boolean durable, TaskOptions options) {
                return CronStore.addWithOptions(cron, prompt, recurring, durable,
                    CliWebCronDaemon.toCronOptions(options));
            }
            @Override public boolean update(String id, String cron, String prompt,
                    boolean recurring, boolean durable, TaskOptions options) {
                return CronStore.update(id, cron, prompt, recurring, durable,
                    CliWebCronDaemon.toCronOptions(options));
            }
            @Override public boolean setEnabled(String id, boolean enabled) {
                return CronStore.setEnabled(id, enabled);
            }
            @Override public boolean remove(String id) {
                return CronStore.removeById(id);
            }
            @Override public boolean runNow(String id) {
                if (headless == null) return false;
                CronStore.CronJob job = CronStore.list().stream()
                    .filter(candidate -> candidate.id().equals(id))
                    .findFirst()
                    .orElse(null);
                if (job == null) return false;
                try (CliWebCronDaemon runner = new CliWebCronDaemon(headless, cwd)) {
                    runner.fireAsync(new CronScheduler.FiredTask(
                        job.id(), job.prompt(), job.prompt(), job.kind(),
                        job.recurring(), job.agentId(), job.model()));
                }
                return true;
            }
        };
    }

    /**
     * Bridges the gateway models port onto the same {@code CustomModelCatalog}
     * instance the {@code /model} command writes to, so webui edits and
     * slash-command edits share one on-disk catalogue.
     */
    static GatewayModelsPort gatewayModels(CustomModelCatalog catalog) {
        return new GatewayModelsPort() {
            @Override public List<ModelEntry> list() {
                Map<String, String> pluginSources = catalog instanceof CliCompositeModelCatalog composite
                    ? composite.pluginSourcesByModel() : Map.of();
                return catalog.list().stream()
                    .map(m -> new ModelEntry(m.modelName(), m.protocol().configValue(), m.baseUrl(),
                        m.apiKey() != null, m.headers(), m.contextWindow(), m.multimodal(),
                        pluginSources.get(m.modelName())))
                    .toList();
            }
            @Override public void save(String modelName, String protocol, String baseUrl,
                    JsonNode apiKey, Map<String, String> headers, Long contextWindow) {
                save(modelName, protocol, baseUrl, apiKey, headers, contextWindow, null);
            }
            @Override public void save(String modelName, String protocol, String baseUrl,
                    JsonNode apiKey, Map<String, String> headers, Long contextWindow,
                    Boolean multimodal) {
                String resolvedKey = apiKey == null || apiKey.isMissingNode()
                    ? catalog.find(modelName).map(CustomModelConfig::apiKey).orElse(null)
                    : apiKey.isNull() ? null : apiKey.asText();
                catalog.save(new CustomModelConfig(modelName,
                    ModelApiProtocol.fromConfigValue(protocol), baseUrl, resolvedKey, headers,
                    contextWindow, multimodal));
            }
            @Override public boolean remove(String modelName) { return catalog.remove(modelName); }
        };
    }

    /**
     * Projects the TUI spinner's resolved verb vocabulary (packaged lists plus
     * the {@code spinnerVerbs} settings splice) onto the gateway, so the
     * webui running status words its row the way the TUI spinner does.
     */
    private static GatewaySpinnerVerbsPort gatewaySpinnerVerbs() {
        return new GatewaySpinnerVerbsPort() {
            @Override public List<String> activeVerbs() { return SpinnerVerbs.activeVerbs(); }
            @Override public Map<String, String> toolVerbs() { return SpinnerVerbs.toolVerbs(); }
        };
    }

    /**
     * Projects the process's sessions onto the gateway's session context
     * port. Every method resolves its target the way the protocol turn
     * runner routes {@code metadata.session_id}: a blank id is the TUI's
     * active session (its live engine and registry controllers — the
     * exact same control path the TUI /model picker and the Session Link
     * remote endpoints drive); an open headless id routes to that
     * session's engine and controllers; any other known id is a
     * transcript-only target (readable usage, no live selection). No
     * resolvable session leaves both halves empty and the gateway
     * renders no seat.
     */
    static GatewaySessionContextPort gatewaySessionContext(
            SessionHostRegistry registry, QuerySession engine,
            GatewayHeadlessSessions headless, String mainCwd,
            Supplier<ContextData> contextDataCollector) {
        return gatewaySessionContext(registry, engine, headless, mainCwd,
            contextDataCollector, null);
    }

    /**
     * Full form: {@code toolDefinitions} is the live registry's
     * model-visible tool list (the same {@code getContextAnalysisToolDefinitions}
     * feed the /context analyzer reads), backing the context browser's tool
     * schema rows. Null leaves the header content without tools.
     */
    static GatewaySessionContextPort gatewaySessionContext(
            SessionHostRegistry registry, QuerySession engine,
            GatewayHeadlessSessions headless, String mainCwd,
            Supplier<ContextData> contextDataCollector,
            Supplier<List<StreamingClient.StreamRequest.ToolDef>> toolDefinitions) {
        // The /context analyzer counts tokens with real count-tokens API
        // calls (each with retries); the gateway's meter GET must never
        // block on that. The breakdown rides a background single-flight
        // refresh: the first GET starts it and serves the single-reading
        // meter form; later GETs serve the last completed snapshot.
        AtomicBoolean breakdownRefreshInFlight = new AtomicBoolean();
        AtomicReference<GatewaySessionContextPort.ContextBreakdown> breakdownSnapshot =
            new AtomicReference<>();
        return new GatewaySessionContextPort() {
            /** The TUI registry's active session, when one is published. */
            private Optional<SessionHostSession> active() {
                return registry.currentActivation()
                    .map(SessionHostRegistry.ActivationResult::session);
            }

            /** The open headless session for {@code sessionId}, when one matches. */
            private Optional<SessionHostSession> headless(String sessionId) {
                if (StringUtils.isBlank(sessionId)) return Optional.empty();
                return headless != null ? headless.find(sessionId) : Optional.empty();
            }

            /**
             * Resolves a live session with model control: an open headless
             * id is that session; a blank id is the active TUI session; and
             * the active TUI session's own id (the registry's published
             * {@link SessionHostInfo#id()}, which is the engine's session
             * id) also resolves to it. The webui addresses its conversation
             * by that id once the sidebar selection lands, so omitting it
             * would blank the model seat a moment after it first renders.
             */
            private Optional<SessionHostSession> liveSession(String sessionId) {
                Optional<SessionHostSession> found = headless(sessionId);
                if (found.isPresent()) return found;
                Optional<SessionHostSession> activeSession = active();
                if (activeSession.isEmpty()) return Optional.empty();
                if (StringUtils.isBlank(sessionId)) return activeSession;
                return activeSession.filter(
                    session -> Strings.CS.equals(session.info().id(), sessionId));
            }

            @Override public Optional<ModelSelection> selection(String sessionId) {
                return liveSession(sessionId)
                    .map(found -> project(found.models().get(), found.efforts().get()));
            }

            @Override public java.util.OptionalLong contextWindow(String model) {
                if (StringUtils.isBlank(model)) return java.util.OptionalLong.empty();
                Long configured = new com.claudecode.api.CustomModelJsonStore()
                    .contextWindow(model);
                return configured != null && configured > 0
                    ? java.util.OptionalLong.of(configured)
                    : java.util.OptionalLong.empty();
            }

            @Override public Optional<ContextBreakdown> breakdown(String sessionId) {
                // Only the TUI's active session has a wired analyzer: the
                // contextDataCollector is the TUI /context analyzer's category
                // accounting, mapped onto dsh's contextBreakdown composition —
                // system-side injections (system prompt, memory files, agents,
                // skills), tool definitions (built-in + MCP), and the
                // conversation messages. Reserved (autocompact/free) categories
                // are buffers, not composition, so they never enter the split.
                // Headless and transcript targets render the single-reading form.
                if (contextDataCollector == null) return Optional.empty();
                if (StringUtils.isNotBlank(sessionId)
                        && headless(sessionId).isPresent()) return Optional.empty();
                refreshBreakdownInBackground(breakdownRefreshInFlight,
                    breakdownSnapshot, contextDataCollector);
                return Optional.ofNullable(breakdownSnapshot.get());
            }

            @Override public Optional<List<Message>> messages(String sessionId) {
                // Same resolution semantics as the messages snapshot port: the
                // live engine wins for its own session (the transcript lags
                // mid-turn) — the blank id is the TUI engine, an open headless
                // id is that session's engine; any other known session id
                // serves its on-disk transcript.
                if (StringUtils.isBlank(sessionId)) {
                    return engine == null
                        ? Optional.empty()
                        : Optional.of(engine.conversation().getMessages());
                }
                Optional<SessionHostSession> open = headless(sessionId);
                if (open.isPresent()) {
                    return headlessMessages(sessionId);
                }
                if (engine != null && Strings.CS.equals(
                        engine.conversation().getSessionId(), sessionId)) {
                    return Optional.of(engine.conversation().getMessages());
                }
                Path file = new SessionManager(mainCwd).getSessionFile(sessionId);
                if (!Files.isRegularFile(file)) return Optional.empty();
                try {
                    return Optional.of(new SessionStorage().readMessages(file));
                } catch (RuntimeException _) {
                    return Optional.empty();
                }
            }

            @Override public Optional<HeaderContent> headerContent(String sessionId) {
                // The header is reconstructible only for a live engine: the
                // base system prompt parts the assembler emits (no CLAUDE.md —
                // memory rides the message stream as injections) plus the
                // registry's model-visible tools. MCP proxies are attributed
                // by their mcp__<server>__<tool> name so the browser can chip
                // them per server, matching dsh-context's tool attribution.
                return metricsEngine(sessionId).map(live -> {
                    List<String> parts;
                    try {
                        parts = live.configuration().assembleSystemPromptParts(null);
                    } catch (RuntimeException _) {
                        parts = List.of();
                    }
                    List<HeaderTool> tools = new ArrayList<>();
                    if (toolDefinitions != null) {
                        for (StreamingClient.StreamRequest.ToolDef def : toolDefinitions.get()) {
                            tools.add(new HeaderTool(def.name(), def.description(),
                                def.inputSchema(), toolSource(def.name())));
                        }
                    }
                    return new HeaderContent(parts, tools);
                });
            }

            @Override public List<LiveSession> liveSessions() {
                // Live = has an engine in this process: the TUI's active
                // session (by its published id, the same id the sidebar
                // routes) and every open headless session. Transcript-only
                // ids are never listed — the dashboard aggregates ledgers,
                // and only live sessions own one.
                List<LiveSession> live = new ArrayList<>();
                active().ifPresent(session -> live.add(new LiveSession(
                    session.info().id(), session.info().summary(),
                    session.info().workDir(), session.info().modifiedAt())));
                if (headless != null) {
                    for (GatewayHeadlessSessions.SessionListing listing : headless.list()) {
                        if (live.stream().anyMatch(row ->
                                Strings.CS.equals(row.id(), listing.sessionId()))) {
                            continue;
                        }
                        String title = headless.find(listing.sessionId())
                            .map(session -> session.info().summary()).orElse("");
                        live.add(new LiveSession(listing.sessionId(), title,
                            listing.projectPath(), listing.openedAt()));
                    }
                }
                return List.copyOf(live);
            }

            @Override public Optional<SessionMetricsSnapshot> metrics(String sessionId) {
                // Same live-engine resolution as messages: the blank id is
                // the TUI engine, an open headless id is that session's
                // engine, and the TUI engine's own id resolves to it. The
                // fold is projected verbatim — the gateway filters
                // INCOMPLETE coverage, and transcript-only ids have no live
                // fold (their metrics were restored when the session was
                // opened, not re-derived here).
                return metricsEngine(sessionId)
                    .map(e -> e.execution().getSessionMetrics());
            }

            /**
             * The live engine that owns the durable fold for
             * {@code sessionId}, or empty for a transcript-only target.
             */
            private Optional<QuerySession> metricsEngine(String sessionId) {
                if (StringUtils.isBlank(sessionId)) {
                    return Optional.ofNullable(engine);
                }
                Optional<QuerySession> open = headlessEngine(sessionId);
                if (open.isPresent()) return open;
                if (engine != null && Strings.CS.equals(
                        engine.conversation().getSessionId(), sessionId)) {
                    return Optional.of(engine);
                }
                return Optional.empty();
            }

            /** The open headless session's live engine, or empty when none is open under that id. */
            private Optional<QuerySession> headlessEngine(String sessionId) {
                // Same concrete-cast seam as headlessMessages: the gateway
                // port speaks SessionHostSession only; the live engine rides
                // the CLI supervisor when the concrete type is wired.
                if (headless instanceof CliHeadlessGatewaySessions concrete) {
                    return concrete.liveEngine(sessionId);
                }
                return Optional.empty();
            }

            /** The open headless session's live engine rows, or empty when none is open under that id. */
            private Optional<List<Message>> headlessMessages(String sessionId) {
                // The gateway port speaks SessionHostSession only; the live
                // engine rows ride the messages-port contract through the
                // headless find double when the concrete CLI type is wired.
                if (headless instanceof CliHeadlessGatewaySessions concrete) {
                    return concrete.liveMessages(sessionId);
                }
                return Optional.empty();
            }

            @Override public SelectionResult selectModel(String sessionId, String model) {
                Optional<SessionHostSession> session = liveSession(sessionId);
                if (session.isEmpty()) {
                    return SelectionResult.rejected(
                        StringUtils.isBlank(sessionId)
                            ? "no active session"
                            : "session is not open: " + sessionId);
                }
                try {
                    return SelectionResult.accepted(
                        project(session.get().models().set(model), session.get().efforts().get()));
                } catch (IllegalArgumentException | UnsupportedOperationException failure) {
                    return SelectionResult.rejected(StringUtils.defaultIfBlank(
                        failure.getMessage(), "model is not available for this session"));
                }
            }
            @Override public SelectionResult selectEffort(String sessionId, String effort) {
                Optional<SessionHostSession> session = liveSession(sessionId);
                if (session.isEmpty()) {
                    return SelectionResult.rejected(
                        StringUtils.isBlank(sessionId)
                            ? "no active session"
                            : "session is not open: " + sessionId);
                }
                try {
                    return SelectionResult.accepted(
                        project(session.get().models().get(),
                            session.get().efforts().set(effort)));
                } catch (IllegalArgumentException | UnsupportedOperationException failure) {
                    return SelectionResult.rejected(StringUtils.defaultIfBlank(
                        failure.getMessage(), "effort is not available for this session"));
                }
            }

            private ModelSelection project(
                    SessionHostModelState models,
                    SessionHostEffortState effortState) {
                List<ModelChoice> choices = models.models().stream()
                    .map(option -> new ModelChoice(option.name(), option.label(),
                        option.description(), option.defaultOption()))
                    .toList();
                SessionHostEffortState efforts =
                    effortState != null ? effortState
                        : active().map(session -> session.efforts().get()).orElse(null);
                return new ModelSelection(models.current(), choices,
                    efforts == null ? "" : efforts.current(),
                    efforts == null ? "" : efforts.effective(),
                    efforts == null ? List.of() : efforts.efforts());
            }
        };
    }

    /**
     * Bridges the gateway permission-mode port onto the same live-session
     * addressing {@link #gatewaySessionContext} uses (open headless id, or
     * blank/matching id for the active TUI session) — a closed session has
     * no live {@code PermissionGate} left to report, so any other id is
     * rejected rather than falling back to a transcript projection.
     */
    static GatewayPermissionModePort gatewayPermissionMode(
            SessionHostRegistry registry, GatewayHeadlessSessions headless) {
        return new GatewayPermissionModePort() {
            private Optional<SessionHostSession> active() {
                return registry.currentActivation()
                    .map(SessionHostRegistry.ActivationResult::session);
            }

            private Optional<SessionHostSession> headlessSession(String sessionId) {
                if (StringUtils.isBlank(sessionId)) return Optional.empty();
                return headless != null ? headless.find(sessionId) : Optional.empty();
            }

            private Optional<SessionHostSession> liveSession(String sessionId) {
                Optional<SessionHostSession> found = headlessSession(sessionId);
                if (found.isPresent()) return found;
                Optional<SessionHostSession> activeSession = active();
                if (activeSession.isEmpty()) return Optional.empty();
                if (StringUtils.isBlank(sessionId)) return activeSession;
                return activeSession.filter(
                    session -> Strings.CS.equals(session.info().id(), sessionId));
            }

            @Override public Optional<SessionHostPermissionState> state(String sessionId) {
                return liveSession(sessionId).map(found -> found.permissions().get());
            }

            @Override public SelectionResult selectMode(String sessionId, String mode) {
                Optional<SessionHostSession> session = liveSession(sessionId);
                if (session.isEmpty()) {
                    return SelectionResult.rejected(
                        StringUtils.isBlank(sessionId)
                            ? "no active session"
                            : "session is not open: " + sessionId);
                }
                try {
                    return SelectionResult.accepted(session.get().permissions().set(mode));
                } catch (IllegalArgumentException | UnsupportedOperationException failure) {
                    return SelectionResult.rejected(StringUtils.defaultIfBlank(
                        failure.getMessage(), "permission mode is not available for this session"));
                }
            }
        };
    }

    /**
     * The webui composer's stop button: resolves the addressed session with
     * the same precedence {@link #gatewayPermissionMode} uses and delegates to
     * its {@link SessionHostCancelController} — which each session kind wires
     * to its engine's {@code interrupt()} (the TUI Ctrl+C path). A blank id
     * that resolves to no active session, or an id no live session answers to,
     * returns false so the endpoint answers 404.
     */
    static GatewaySessionCancelPort gatewaySessionCancel(
            SessionHostRegistry registry, GatewayHeadlessSessions headless) {
        return sessionId -> {
            Optional<SessionHostSession> found = StringUtils.isBlank(sessionId)
                ? Optional.empty()
                : (headless != null ? headless.find(sessionId) : Optional.empty());
            SessionHostSession session = found.orElseGet(() -> registry.currentActivation()
                .map(SessionHostRegistry.ActivationResult::session)
                .filter(active -> StringUtils.isBlank(sessionId)
                    || Strings.CS.equals(active.info().id(), sessionId))
                .orElse(null));
            if (session == null) return false;
            try {
                session.cancel();
            } catch (UnsupportedOperationException _) {
                // A session kind that exposes no stop control: nothing was
                // asked to stop, which the endpoint reports as an unknown
                // target rather than a failed cancellation.
                return false;
            }
            return true;
        };
    }

    /**
     * The to-do board's gateway read: one session's current list, for the
     * webui dock's cold load. The board here is the interactive session's own
     * {@link TaskBoardPort}, so the addressed id only selects between it and
     * "no board"; a mismatch answers empty rather than the active list, because
     * serving another session's to-dos under the requested id would be wrong
     * data rather than a fallback.
     */
    static GatewayTaskBoardPort gatewayTaskBoard(TaskBoardPort taskBoard, String sessionId) {
        return requested -> {
            if (taskBoard == null) return Optional.empty();
            if (!StringUtils.isBlank(requested) && !Strings.CS.equals(requested, sessionId)) {
                return Optional.empty();
            }
            return Optional.of(taskBoard.snapshot());
        };
    }

    /**
     * The changed-files viewer's gateway read: one file's before/after content
     * from a session's own transcript.
     *
     * <p>The turn-aware source is {@code TurnDiffExtractor} in
     * {@code claude-code-commands}, which the gateway cannot depend on, so the
     * extraction happens here and only its result crosses the port. A blank id
     * addresses the active session — the messages port answers nothing for a
     * blank id, so the active id is substituted before the read.
     */
    static GatewayFileDiffPort gatewayFileDiff(
            GatewaySessionMessagesPort messages, String activeSessionId) {
        CliFileDiffAdapter adapter = new CliFileDiffAdapter(
            sessionId -> messages.messages(sessionId, null));
        GatewayFileDiffPort resolved = adapter.port();
        return new GatewayFileDiffPort() {
            @Override
            public Optional<GatewayFileDiffPort.FileDiff> diff(String sessionId, String path) {
                Optional<String> addressed = addressedSession(sessionId);
                return addressed.isEmpty() ? Optional.empty() : resolved.diff(addressed.get(), path);
            }

            @Override
            public Optional<GatewayFileDiffPort.ChangesSummary> summary(String sessionId, int turn) {
                Optional<String> addressed = addressedSession(sessionId);
                return addressed.isEmpty() ? Optional.empty() : resolved.summary(addressed.get(), turn);
            }

            private Optional<String> addressedSession(String sessionId) {
                String addressed = StringUtils.isBlank(sessionId) ? activeSessionId : sessionId;
                return StringUtils.isBlank(addressed) ? Optional.empty() : Optional.of(addressed);
            }
        };
    }

    /**
     * Bridges the shared gate's mode changes onto the gateway mirror stream, so
     * a mirror client (the webui composer chip) follows a TUI-side change live
     * instead of on its next poll. The gate is the same instance the TUI writes
     * through, so one subscription covers both directions; a change the webui
     * itself requested echoes back and the client's session-id guard drops it.
     * Frames are addressed to the active session and dropped when none is live.
     */
    static Runnable permissionModeBroadcast(
            PermissionGate permissionGate, SessionHostRegistry registry,
            CliGatewayRuntime gatewayRuntime) {
        PermissionModeListener listener = _ -> {
            MirrorHub mirror = gatewayRuntime.mirrorOrNull();
            if (mirror == null || permissionGate == null) return;
            registry.currentActivation()
                .map(SessionHostRegistry.ActivationResult::session)
                .ifPresent(session -> mirror.publishPermissionMode(
                    session.info().id(), SessionHostPermissionOptions.build(permissionGate)));
        };
        return permissionGate.addModeListener(listener);
    }

    /**
     * Bridges the task board's snapshots onto the gateway mirror stream, so a
     * mirror client (the webui to-do dock) follows the list the model maintains
     * live instead of on its next poll.
     *
     * <p>The port is the runtime's non-owning view: {@code TaskToolProvider}
     * owns the concrete board, so this subscription only holds its own
     * {@link TaskBoardPort#subscribe} token and releases exactly that. The
     * returned {@link Runnable} unsubscribes; callers run it during teardown.
     *
     * <p>The board's first emission on subscribe (the current snapshot) means a
     * client that connects mid-session still receives the standing list without
     * waiting for the model to touch it again. Frames are addressed to the
     * active session and dropped when none is live.
     */
    static AutoCloseable taskBoardBroadcast(
            TaskBoardPort taskBoard, SessionHostRegistry registry,
            CliGatewayRuntime gatewayRuntime) {
        if (taskBoard == null) return () -> { };
        return taskBoard.subscribe(snapshot -> {
            MirrorHub mirror = gatewayRuntime.mirrorOrNull();
            if (mirror == null) return;
            registry.currentActivation()
                .map(SessionHostRegistry.ActivationResult::session)
                .ifPresent(session -> mirror.publishTaskBoard(session.info().id(), snapshot));
        });
    }

    /**
     * The context browser's tool attribution: MCP proxies are named
     * {@code mcp__<server>__<tool>} by the registry, everything else is a
     * first-party built-in.
     */
    private static String toolSource(String toolName) {
        if (toolName == null || !Strings.CS.startsWith(toolName, "mcp__")) return "builtin";
        String rest = toolName.substring("mcp__".length());
        int split = rest.indexOf("__");
        return "mcp:" + (split > 0 ? rest.substring(0, split) : rest);
    }

    /**
     * Starts one background analyzer pass when none is running and no
     * snapshot has landed yet; the gateway's meter GET serves whatever
     * the last completed pass produced. The analyzer counts tokens with
     * real count-tokens API calls, so it can take seconds (or hang on a
     * broken endpoint) — it must never run on the request path.
     */
    private static void refreshBreakdownInBackground(
            AtomicBoolean inFlight,
            AtomicReference<GatewaySessionContextPort.ContextBreakdown> snapshot,
            Supplier<ContextData> collector) {
        if (snapshot.get() != null || !inFlight.compareAndSet(false, true)) return;
        Thread.startVirtualThread(() -> {
            try {
                ContextData data;
                try {
                    data = collector.get();
                } catch (RuntimeException _) {
                    return;
                }
                if (data == null) return;
                long system = 0, tools = 0, messages = 0;
                for (ContextData.Category category : data.categories()) {
                    if (category.isReserved()) continue;
                    switch (category.name()) {
                        case "System prompt", "Memory files", "Custom agents", "Skills" ->
                            system += category.tokens();
                        case "System tools", "MCP tools" -> tools += category.tokens();
                        case "Messages" -> messages += category.tokens();
                        default -> { /* unmodeled category: not part of the split */ }
                    }
                }
                if (system != 0 || tools != 0 || messages != 0) {
                    snapshot.set(new GatewaySessionContextPort.ContextBreakdown(
                        system, tools, messages));
                }
            } finally {
                inFlight.set(false);
            }
        });
    }

    private static RuleSource ruleSource(String tier) {
        return switch (StringUtils.defaultString(tier)) {
            case "user" -> RuleSource.USER_SETTINGS;
            case "project" -> RuleSource.PROJECT_SETTINGS;
            case "local" -> RuleSource.LOCAL_SETTINGS;
            default -> throw new IllegalArgumentException("unknown settings tier: " + tier);
        };
    }

    private static PermissionBehavior permissionBehavior(String behavior) {
        return switch (StringUtils.defaultString(behavior)) {
            case "allow" -> PermissionBehavior.ALLOW;
            case "deny" -> PermissionBehavior.DENY;
            case "ask" -> PermissionBehavior.ASK;
            default -> throw new IllegalArgumentException(
                "unknown permission behavior: " + behavior);
        };
    }

    private static void installOptionalInteractiveServices(
            OptionalInteractiveSettings settings,
            LanternaReplScreen screen,
            HookEngine hooks,
            StreamingClient client,
            QuerySession engine) {
        screen.configureIdlePromptNotification(
            settings.idlePromptThresholdMs(),
            () -> hooks.dispatchNotification(
                "Claude is waiting for your input", null, "idle_prompt"));
        if (!settings.awaySummaryEnabled()) return;
        AwaySummaryService awaySummary = new AwaySummaryService(client, () -> engine);
        // Generation boundary for the focus-driven trigger (236 bQg): the
        // conversation gates (et0/hQg) live in the service, publishing and the
        // disable-hint counter live in the UI-side trigger.
        screen.configureAwaySummary(
            () -> engine.conversation().getMessages(),
            messages -> awaySummary.shouldRecap(messages)
                && !awaySummary.lastMessageIsAwaySummary(messages)
                ? awaySummary.generateAwaySummary(messages)
                : null);
    }

    /**
     * Adapter from the model-facing away-summary generation to the
     * {@link RecapPort} consumed by {@code /recap}.
     *
     * <p>The recap runs as a fork of the main loop's own request — full system
     * prompt and tool catalog — so it needs the live session, not just a bare
     * client: a fork that dropped the tool catalog would be rejected outright by
     * any conversation that had already called a tool. The service's prompt and
     * 400-char cap stay the single point of truth shared with the idle watcher.
     */
    static RecapPort recapPort(StreamingClient client, Supplier<QuerySession> engineSupplier) {
        if (client == null || engineSupplier == null) return RecapPort.none();
        AwaySummaryService awaySummary = new AwaySummaryService(client, engineSupplier);
        return (messages, abort) -> {
            AwaySummaryService.RecapResult result = awaySummary.synthesizeRecap(messages, abort);
            return switch (result.kind()) {
                case OK -> RecapPort.Outcome.ok(result.text());
                case NO_TURN -> RecapPort.Outcome.noTurn();
                case FAILED -> RecapPort.Outcome.failed();
                case ABORTED -> RecapPort.Outcome.aborted();
            };
        };
    }

    static boolean showBuiltInModelFamilies(
            ApiConfig.ApiProvider provider, String resolvedBaseUrl,
            ConfigLoader.Credentials credentials) {
        return new ModelAvailability(provider, resolvedBaseUrl, credentials, null)
            .showBuiltInModelFamilies();
    }

    /** Runs the exit cleanup for both normal and exceptional REPL termination. */
    static void finalizeInteractiveSession(
            AgentSummaryService agentSummaryService, HookEngine hookEngine) {

        // and the remaining cleanup still runs.
        try {
            // The JVM shutdown hook is only a fallback for headless paths; an
            // interactive return must release the shared summary scheduler now.
            if (agentSummaryService != null) agentSummaryService.close();
        } catch (RuntimeException e) {
            log.warn("Failed to close agent summary service", e);
        }
        if (hookEngine == null) return;
        try {

            hookEngine.setForceSyncExecution(true);
            hookEngine.finalizePendingAsyncHooks();
        } catch (RuntimeException e) {
            log.warn("Failed to finalize pending async hooks", e);
        }
    }
}
