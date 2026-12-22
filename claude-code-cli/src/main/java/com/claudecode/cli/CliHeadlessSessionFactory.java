package com.claudecode.cli;

import com.claudecode.api.ApiMessage;
import com.claudecode.api.CreateMessageRequest;
import com.claudecode.api.Delta;
import com.claudecode.api.LlmClient;
import com.claudecode.api.MessageDeltaData;
import com.claudecode.api.StreamEvent;
import com.claudecode.commands.CommandContext;
import com.claudecode.commands.CommandOutputChannel;
import com.claudecode.commands.CommandRegistry;
import com.claudecode.commands.CommandResult;
import com.claudecode.commands.bootstrap.CommandFactory;
import com.claudecode.core.attachment.AgentListingDeltaAttachmentProvider;
import com.claudecode.core.attachment.AtMentionedFilesProvider;
import com.claudecode.core.attachment.AttachmentService;
import com.claudecode.core.attachment.ChangedFilesProvider;
import com.claudecode.core.attachment.DateChangeAttachmentProvider;
import com.claudecode.core.attachment.DeferredToolsDeltaAttachmentProvider;
import com.claudecode.core.attachment.FeatureFlag;
import com.claudecode.core.attachment.FeatureFlagRegistry;
import com.claudecode.core.attachment.McpInstructionsDeltaAttachmentProvider;
import com.claudecode.core.attachment.McpResourceAttachmentProvider;
import com.claudecode.core.attachment.SkillListingAttachmentProvider;
import com.claudecode.core.config.ClaudePaths;
import com.claudecode.core.effort.EffortHelpers;
import com.claudecode.core.engine.AbortController;
import com.claudecode.core.engine.CompactProgressEvent;
import com.claudecode.core.engine.CostCalculator;
import com.claudecode.core.engine.SessionCostState;
import com.claudecode.core.engine.SessionIdentity;
import com.claudecode.core.engine.StreamingClient;
import com.claudecode.core.message.*;
import com.claudecode.core.model.CustomModelCatalog;
import com.claudecode.core.model.CustomModelConfig;
import com.claudecode.core.model.ModelCatalog;
import com.claudecode.core.model.ModelNames;
import com.claudecode.core.prompt.SystemPromptConstants;
import com.claudecode.core.prompt.SystemPromptRuntime;
import com.claudecode.core.queue.QueuePriority;
import com.claudecode.core.queue.QueuedCommand;
import com.claudecode.core.state.CwdState;
import com.claudecode.permissions.PermissionGate;
import com.claudecode.permissions.PermissionMode;
import com.claudecode.permissions.ToolPermissionContext;
import com.claudecode.runtime.interaction.InteractionCoordinator;
import com.claudecode.runtime.interaction.InteractionFeatures;
import com.claudecode.runtime.query.QuerySession;
import com.claudecode.runtime.query.QuerySessionFactory;
import com.claudecode.runtime.query.QuerySessionSpec;
import com.claudecode.runtime.sessionhost.RemoteAttachmentStore;
import com.claudecode.runtime.sessionhost.QuerySessionRewindService;
import com.claudecode.runtime.sessionhost.SessionHostCompactController;
import com.claudecode.runtime.sessionhost.SessionHostCompactResult;
import com.claudecode.runtime.sessionhost.SessionHostEffortController;
import com.claudecode.runtime.sessionhost.SessionHostEffortState;
import com.claudecode.runtime.sessionhost.SessionHostInfo;
import com.claudecode.runtime.sessionhost.SessionHostModelController;
import com.claudecode.runtime.sessionhost.SessionHostModelOptions;
import com.claudecode.runtime.sessionhost.SessionHostModelState;
import com.claudecode.runtime.sessionhost.SessionHostPermissionController;
import com.claudecode.runtime.sessionhost.SessionHostPermissionOptions;
import com.claudecode.runtime.sessionhost.SessionHostPermissionState;
import com.claudecode.runtime.sessionhost.SessionHostSession;
import com.claudecode.runtime.sessionhost.SessionHostSubmission;
import com.claudecode.runtime.turn.SessionEventHub;
import com.claudecode.runtime.turn.SessionSink;
import com.claudecode.runtime.turn.TurnOutcome;
import com.claudecode.runtime.turn.UserInput;
import com.claudecode.services.claudemd.MemoryFileScanner;
import com.claudecode.services.claudemd.MemoryPromptBuilder;
import com.claudecode.services.claudemd.MemoryType;
import com.claudecode.services.compact.CompactService;
import com.claudecode.services.compact.LlmCompactSummarizer;
import com.claudecode.services.config.HookSettings;
import com.claudecode.services.config.PermissionSettings;
import com.claudecode.services.config.RuntimeSettings;
import com.claudecode.services.config.SettingsParseException;
import com.claudecode.services.config.WorkspaceSettings;
import com.claudecode.services.cost.CostStatePersistence;
import com.claudecode.services.hooks.HookEngine;
import com.claudecode.services.hooks.HooksSettings;
import com.claudecode.services.hooks.HttpHookPolicy;
import com.claudecode.services.model.SideQuery;
import com.claudecode.services.session.SessionFileHistorySink;
import com.claudecode.services.titles.TerminalSessionTitleGenerator;
import com.claudecode.session.SessionManager;
import com.claudecode.session.SessionStorage;
import com.claudecode.session.TranscriptRecorder;
import com.claudecode.tools.Tool;
import com.claudecode.tools.ToolRegistry;
import com.claudecode.tools.skills.InvokedSkillRegistry;
import com.claudecode.tools.skills.SkillLoader;
import com.claudecode.tools.tasks.TaskRegistry;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.concurrent.CompletableFuture;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;

import java.lang.System.Logger;
import java.lang.System.Logger.Level;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/**
 * Assembles one parallel headless {@code QuerySession} for the web gateway.
 *
 * <p>The spec follows the sub-agent assembly shape ({@code
 * DefaultSubAgentFactory.buildSubEngineConfig}): a full tool registry, an
 * arbitrary working directory, its own abort controller, and a claude.md
 * supplier bound to the session's own project rather than the process-wide
 * project switch. The transcript records into the session's own project
 * directory, so the TUI {@code /resume} and {@code /api/sessions} listings
 * see it like any other session.
 */
final class CliHeadlessSessionFactory {

    private static final Logger log =
        System.getLogger(CliHeadlessSessionFactory.class.getName());

    /** Binds the active headless session id while raising a permission/question ask. */
    static final ScopedValue<String> CURRENT_SESSION_ID = ScopedValue.newInstance();

    static String currentSessionIdOrEmpty() {
        return CURRENT_SESSION_ID.isBound() ? CURRENT_SESSION_ID.get() : "";
    }

    private final StreamingClient client;
    private final ToolRegistry toolRegistry;
    private final QuerySessionFactory querySessionFactory;
    private final PermissionGate sharedGate;
    private final Supplier<String> defaultModel;
    private final CustomModelCatalog customModels;
    private final boolean showBuiltInModelFamilies;
    private final InteractionCoordinator interactions;
    private final CliSessionCapabilityService capabilityService;
    private final SkillLoader skillLoader;
    private final TerminalSessionTitleGenerator titleGenerator;
    /** Explicit {@code --thinking-display} override, or null to resolve from settings. */
    private final String thinkingDisplay;

    CliHeadlessSessionFactory(
            StreamingClient client,
            ToolRegistry toolRegistry,
            QuerySessionFactory querySessionFactory,
            PermissionGate sharedGate,
            String resolvedModel,
            CustomModelCatalog customModels,
            boolean showBuiltInModelFamilies) {
        this(client, toolRegistry, querySessionFactory, sharedGate, resolvedModel,
            customModels, showBuiltInModelFamilies, null, null, null);
    }

    CliHeadlessSessionFactory(
            StreamingClient client,
            ToolRegistry toolRegistry,
            QuerySessionFactory querySessionFactory,
            PermissionGate sharedGate,
            String resolvedModel,
            CustomModelCatalog customModels,
            boolean showBuiltInModelFamilies,
            InteractionCoordinator interactions) {
        this(client, toolRegistry, querySessionFactory, sharedGate, resolvedModel,
            customModels, showBuiltInModelFamilies, interactions, null, null);
    }

    CliHeadlessSessionFactory(
            StreamingClient client,
            ToolRegistry toolRegistry,
            QuerySessionFactory querySessionFactory,
            PermissionGate sharedGate,
            String resolvedModel,
            CustomModelCatalog customModels,
            boolean showBuiltInModelFamilies,
            InteractionCoordinator interactions,
            CliSessionCapabilityService capabilityService,
            SkillLoader skillLoader) {
        this(client, toolRegistry, querySessionFactory, sharedGate, () -> resolvedModel,
            customModels, showBuiltInModelFamilies, interactions, capabilityService, skillLoader);
    }

    /**
     * @param defaultModel the model a newly assembled session starts on, asked
     *     once per {@link #assemble}. A long-lived {@code claude web} daemon
     *     passes a fresh settings read here rather than its launch-time value:
     *     a session it takes over from a TUI (which may have run {@code /model}
     *     since the daemon started) must start where a TUI launched now would.
     */
    CliHeadlessSessionFactory(
            StreamingClient client,
            ToolRegistry toolRegistry,
            QuerySessionFactory querySessionFactory,
            PermissionGate sharedGate,
            Supplier<String> defaultModel,
            CustomModelCatalog customModels,
            boolean showBuiltInModelFamilies,
            InteractionCoordinator interactions,
            CliSessionCapabilityService capabilityService,
            SkillLoader skillLoader) {
        this(client, toolRegistry, querySessionFactory, sharedGate, defaultModel,
            customModels, showBuiltInModelFamilies, interactions, capabilityService, skillLoader,
            null);
    }

    CliHeadlessSessionFactory(
            StreamingClient client,
            ToolRegistry toolRegistry,
            QuerySessionFactory querySessionFactory,
            PermissionGate sharedGate,
            Supplier<String> defaultModel,
            CustomModelCatalog customModels,
            boolean showBuiltInModelFamilies,
            InteractionCoordinator interactions,
            CliSessionCapabilityService capabilityService,
            SkillLoader skillLoader,
            TerminalSessionTitleGenerator titleGenerator) {
        this(client, toolRegistry, querySessionFactory, sharedGate, defaultModel,
            customModels, showBuiltInModelFamilies, interactions, capabilityService, skillLoader,
            titleGenerator, null);
    }

    CliHeadlessSessionFactory(
            StreamingClient client,
            ToolRegistry toolRegistry,
            QuerySessionFactory querySessionFactory,
            PermissionGate sharedGate,
            Supplier<String> defaultModel,
            CustomModelCatalog customModels,
            boolean showBuiltInModelFamilies,
            InteractionCoordinator interactions,
            CliSessionCapabilityService capabilityService,
            SkillLoader skillLoader,
            TerminalSessionTitleGenerator titleGenerator,
            String thinkingDisplay) {
        this.client = client;
        this.toolRegistry = toolRegistry;
        this.querySessionFactory = querySessionFactory;
        this.sharedGate = sharedGate;
        this.defaultModel = defaultModel;
        this.customModels = customModels;
        this.showBuiltInModelFamilies = showBuiltInModelFamilies;
        this.interactions = interactions;
        this.capabilityService = capabilityService;
        this.skillLoader = skillLoader;
        this.titleGenerator = titleGenerator;
        this.thinkingDisplay = thinkingDisplay;
    }

    /** One assembled headless session: the host record plus its engine. */
    record Assembled(
            SessionHostSession host,
            QuerySession engine,
            AbortController abort,
            String projectPath,
            Supplier<String> liveSummary) {

        Assembled(SessionHostSession host, QuerySession engine, AbortController abort,
                String projectPath) {
            this(host, engine, abort, projectPath, () -> "");
        }

        String currentSummary() {
            return liveSummary != null ? StringUtils.defaultString(liveSummary.get()) : "";
        }
    }

    /** Tool registry shared by headless sessions assembled by this factory. */
    ToolRegistry toolRegistry() {
        return toolRegistry;
    }

    /**
     * The interaction coordinator these sessions raise permission asks through,
     * or empty when the factory was built without one.
     *
     * <p>Absent means a session cannot be driven from IM: a permission ask has
     * nowhere to go, so nothing should offer it as a target. See
     * {@code CliHeadlessGatewaySessions.publishForCollaboration}.
     */
    Optional<InteractionCoordinator> interactions() {
        return Optional.ofNullable(interactions);
    }

    CliSessionCapabilityService capabilityService() {
        return capabilityService;
    }

    /** Releases per-session state bound in the shared {@link ToolRegistry}. */
    void releaseSession(String sessionId) {
        toolRegistry.clearSessionPermissionGate(sessionId);
    }

    /**
     * Assembles one headless session bound to {@code projectPath}, optionally
     * resuming {@code priorMessages}.
     */
    Assembled assemble(String sessionId, String rawProjectPath, List<Message> priorMessages) {
        return assemble(sessionId, rawProjectPath, priorMessages, null);
    }

    Assembled assemble(String sessionId, String rawProjectPath,
            SessionStorage.RestoreSnapshot restoreSnapshot) {
        List<Message> priorMessages = restoreSnapshot != null ? restoreSnapshot.messages() : List.of();
        return assemble(sessionId, rawProjectPath, priorMessages, restoreSnapshot);
    }

    private Assembled assemble(String sessionId, String rawProjectPath, List<Message> priorMessages,
            SessionStorage.RestoreSnapshot restoreSnapshot) {
        String projectPath = StringUtils.isNotBlank(rawProjectPath)
            ? SessionManager.canonicalizePath(rawProjectPath)
            : rawProjectPath;
        SessionIdentity identity = SessionIdentity.of(sessionId);
        AbortController abort = new AbortController();
        SessionEventHub events = new SessionEventHub(new NoopSink(), failure ->
            log.log(Level.WARNING, "headless session observer failed", failure));

        if (capabilityService != null) {
            capabilityService.bindSessionProject(sessionId, projectPath);
        }

        AtomicReference<QuerySession> engineRef = new AtomicReference<>();
        String startModel = resolveResumedModel(priorMessages).orElseGet(defaultModel);
        String effectiveWorkDir = StringUtils.defaultIfBlank(
            projectPath, System.getProperty("user.dir", "."));
        Path effectiveWorkDirPath = Path.of(effectiveWorkDir);
        HooksSettings hooksSettings = loadHooksSettingsForProject(effectiveWorkDirPath);
        HookEngine hookEngine = new HookEngine(hooksSettings, effectiveWorkDir, identity);
        hookEngine.http().replacePolicy(loadHttpHookPolicyForProject(effectiveWorkDirPath));
        List<String> initialTools = capabilityService != null
            ? List.copyOf(toolRegistry.getFrozenInitialEagerToolNames(sessionId, startModel))
            : toolRegistry.getAll().stream()
                .filter(t -> t.isEnabled(startModel))
                .map(Tool::name)
                .toList();

        QuerySessionSpec.Builder builder = QuerySessionSpec.builder()
            .llmClient(client)
            .model(startModel)
            .customModel(name -> customModels != null && customModels.find(name).isPresent())
            .tools(initialTools)
            .toolExecutor(toolRegistry)
            .workingDirectory(projectPath)
            .fileHistoryEnabled(true)
            .abortController(abort)
            .sessionIdentity(identity)
            .claudeMdContentSupplier(() -> loadClaudeMd(Path.of(projectPath)));

        // Every session this factory assembles is driven through the gateway by the
        // Web UI (the `claude web` daemon, or a TUI-hosted gateway the browser
        // attached to), so it asks for summarized thinking the way pi-ai does for
        // dsh. A terminal TUI session leaves the field unset instead — see
        // CliEngineAssembler. An explicit showThinkingSummaries still wins.
        builder.thinkingDisplay(
            CliEngineAssembler.resolveSessionThinkingDisplay(thinkingDisplay, true));
        if (capabilityService != null) {
            FeatureFlagRegistry flags = FeatureFlagRegistry.builder()
                .enable(FeatureFlag.DEFERRED_TOOLS_DELTA)
                .enable(FeatureFlag.MCP_INSTRUCTIONS_DELTA)
                .enable(FeatureFlag.AGENT_LISTING_DELTA)
                .build();
            AttachmentService attachments = new AttachmentService(List.of(
                new AtMentionedFilesProvider(),
                new McpResourceAttachmentProvider(),
                new DateChangeAttachmentProvider(),
                new ChangedFilesProvider(),
                new DeferredToolsDeltaAttachmentProvider(),
                new AgentListingDeltaAttachmentProvider(),
                new McpInstructionsDeltaAttachmentProvider(),
                new SkillListingAttachmentProvider()), flags);
            builder
                .featureFlags(flags)
                .attachmentService(attachments)
                .initialToolBaselineSupplier(() -> {
                    String currentModel = CliEngineAssembler.resolveLiveRuntimeModel(
                        engineRef.get(), startModel);
                    return List.copyOf(
                        toolRegistry.getFrozenInitialEagerToolNames(sessionId, currentModel));
                })
                .liveToolNamesSupplier(() -> {
                    String currentModel = CliEngineAssembler.resolveLiveRuntimeModel(
                        engineRef.get(), startModel);
                    return toolRegistry.getLiveSessionToolNames(sessionId, currentModel);
                })
                .mcpServerInstructionsSupplier(() -> {
                    try {
                        return capabilityService.sessionMcpInstructions(sessionId);
                    } catch (Throwable _) {
                        return Map.of();
                    }
                })
                .promptRuntimeSupplier(() -> new SystemPromptRuntime(
                    null, true, null, true, List.of(), List.of(), false));
            if (skillLoader != null) {
                builder.skillListingSupplier(() -> {
                    try {
                        QuerySession live = engineRef.get();
                        String currentModel = live != null
                            ? live.configuration().getConfig().model() : startModel;
                        return CliPromptInventoryAssembler.skillListingEntries(
                            skillLoader.loadEnabled(sessionId), currentModel);
                    } catch (Throwable _) {
                        return List.of();
                    }
                });
            }
        }
        if (priorMessages != null && !priorMessages.isEmpty()) {
            builder.initialMessages(priorMessages);
        }
        SessionCostState costState = SessionCostState.create();
        if (StringUtils.isNotBlank(projectPath)) {
            SessionCostState.Snapshot savedCost =
                CostStatePersistence.readForSession(sessionId, Path.of(projectPath));
            if (savedCost != null) {
                costState.restore(savedCost);
            }
        }
        InvokedSkillRegistry sessionInvokedSkills = new InvokedSkillRegistry();
        CompactService compactService = new CompactService(
            TokenEstimator.getInstance(),
            new LlmCompactSummarizer(client, engineRef::get),
            RuntimeSettings.loadAutoCompactEnabled());
        compactService.setReactiveCompactEnabled(RuntimeSettings.loadReactiveCompactEnabled());
        compactService.setInvokedSkillRegistry(sessionInvokedSkills);
        if (customModels != null) {
            compactService.setCustomModelContextWindowResolver(customModels::contextWindow);
        }
        QuerySession engine = querySessionFactory.create(
            builder.build().attachMessageCompactor(compactService));
        engineRef.set(engine);
        compactService.setFileStateCacheSupplier(engine.forks()::getFileStateCache);
        compactService.setSessionIdentity(identity);
        compactService.setToolNamesSupplier(() -> engine.configuration().getConfig().tools());

        TranscriptRecorder recorder = new TranscriptRecorder(
            new SessionManager(projectPath), new SessionStorage(), projectPath, false);
        Path sessionFile = new SessionManager(projectPath).getSessionFile(sessionId);
        if (StringUtils.isNotBlank(projectPath)) {
            compactService.setTranscriptPathSupplier(sessionFile::toString);
        }

        if (restoreSnapshot != null) {
            engine.execution().restoreSessionMetrics(sessionId,
                restoreSnapshot.sessionMetrics(), restoreSnapshot.metricTurnIds());
        } else if (Files.isRegularFile(sessionFile)) {
            SessionStorage storage = new SessionStorage();
            engine.execution().restoreSessionMetrics(sessionId,
                storage.readSessionMetrics(sessionFile), storage.readMetricTurnIds(sessionFile));
        }
        // A brand-new session skips the restore entirely: with no file the
        // tracker is already fresh-complete, and the sink install below emits
        // exactly one session/start row.
        engine.execution().setTranscriptSink(recorder);
        if (engine.conversation().getFileHistoryManager() != null) {
            engine.conversation().getFileHistoryManager().setSnapshotSink(
                new SessionFileHistorySink(new SessionStorage(), recorder::sessionManager));
        }

        PermissionGate gate = gateFor(projectPath);
        engine.configuration().getConfig().setPermissionModeSupplier(() -> gate.currentMode().kind());
        toolRegistry.setSessionPermissionGate(sessionId, gate);
        if (interactions != null) {
            engine.execution().setPermissionAskCallback(context -> {
                var feature = Strings.CS.equals("AskUserQuestion", context.toolName())
                    ? InteractionFeatures.USER_QUESTION
                    : InteractionFeatures.PERMISSION;
                return ScopedValue.where(CURRENT_SESSION_ID, sessionId)
                    .call(() -> interactions.request(feature, context));
            });
        }

        var sessionQueue = engine.conversation().getMessageQueue();
        LlmClient sideLlmClient = resolveLlmClient(client);
        SideQuery sideQuery = sideLlmClient != null ? new SideQuery(sideLlmClient) : null;
        hookEngine.llm().bindSideQuery(sideQuery);
        hookEngine.llm().bindModelSupplier(() -> engine.configuration().getConfig().model());
        hookEngine.goalEvaluator().bind(
            () -> SystemPromptConstants.AGENT_SDK_SYSPROMPT_PREFIX,
            () -> LlmClientAdapter.requestMetadata(engine.conversation().getSessionId()),
            () -> engine.configuration().getConfig().effortValue() != null
                ? engine.configuration().getConfig().effortValue()
                : RuntimeSettings.loadEffortLevel(),
            List::of);
        if (customModels != null) {
            hookEngine.goalEvaluator().setContextWindowResolver(customModels::contextWindow);
        }
        hookEngine.effects().setMessageQueue(sessionQueue);
        hookEngine.context().bindPermissionMode(() -> gate.currentMode().external());
        hookEngine.context().bindMessages(() -> engine.conversation().getMessages());
        hookEngine.context().bindBackgroundTasks(
            () -> TaskRegistry.global().snapshotBackgroundTasksForHook(sessionQueue));
        hookEngine.goals().setTokenCountSupplier(() -> totalTokens(engine.execution().getTotalUsage()));
        hookEngine.goals().setBackgroundTasksRunningSupplier(
            () -> !TaskRegistry.global().listInFlightSessionWork(sessionQueue).isEmpty());
        hookEngine.goals().setIdleCheckinWakeCallback(nudge -> {
            if (sessionQueue != null) {
                sessionQueue.enqueuePendingNotification(new QueuedCommand(
                    MessageConstants.wrapInSystemReminder(nudge),
                    null, "task-notification", QueuePriority.LATER,
                    false, null, false, false, null, null, null));
            }
        });
        engine.execution().setHookDispatcher(hookEngine);
        if (priorMessages != null && !priorMessages.isEmpty()
                && !areGoalHooksRestrictedForProject(effectiveWorkDirPath)) {
            hookEngine.restoreGoalFromTranscript(
                priorMessages, totalTokens(engine.execution().getTotalUsage()));
        }

        CliSettingsManagementAdapter settingsManagement = new CliSettingsManagementAdapter();
        var toolingCommands = CliToolingCommandAdapter.create(
            TaskRegistry.global(), sessionInvokedSkills);
        CommandRegistry commandRegistry = CommandFactory.createDefault(
            settingsManagement, toolingCommands);
        if (skillLoader != null && StringUtils.isNotBlank(projectPath)) {
            CliSkillCommandSync.syncForProject(
                commandRegistry, skillLoader, Path.of(projectPath));
        }
        if (capabilityService != null) {
            capabilityService.attachCommandRegistry(commandRegistry);
        }
        if (StringUtils.isNotBlank(projectPath)) {
            CliHeadlessSessionRunner.syncWorkflowCommands(
                commandRegistry, Path.of(projectPath), null);
        }
        Runnable postCompact = () -> {
            recorder.clearCompactionCaches(sessionId, 2_000);
            try {
                recorder.flushCachedLastPrompt(sessionId);
                recorder.awaitPendingWrites(sessionId, 2_000);
                if (StringUtils.isNotBlank(projectPath)) {
                    new SessionManager(projectPath).reAppendSessionMetadata(sessionId);
                }
            } catch (Exception _) {
                // Metadata repair is best-effort after compaction.
            }
        };
        CommandContext commandContext = CommandContext.builder(
                startModel,
                engine.conversation()::getMessages,
                () -> {
                    engine.conversation().loadMessages(List.of());
                    costState.reset();
                    sessionInvokedSkills.clearForNewSession(Set.of());
                    hookEngine.clearGoal();
                    hookEngine.registry().clearSessionSkillHooks();
                },
                engine.configuration()::setModel,
                engine.execution()::getTotalUsage,
                usage -> CostCalculator.forModel(ModelNames.parseUserSpecifiedModel(
                    engine.configuration().getConfig().model())).calculateCost(usage),
                effectiveWorkDir,
                false)
            .modelSupplier(engine.configuration().getConfig()::model)
            .modelAllowed(engine.configuration().getConfig()::isModelAllowed)
            .loadMessages(engine.conversation()::loadMessages)
            .currentSessionId(engine.conversation()::getSessionId)
            .hookDispatcher(hookEngine)
            .goalGate(CliRuntimeAdapters.newGoalGate(effectiveWorkDir, true))
            .permissionCommands(new CliPermissionCommandAdapter(gate))
            .sessionCommands(new CliSessionCommandAdapter(effectiveWorkDir))
            .toolingCommands(toolingCommands)
            .promptShellExecutor(CliHeadlessSessionRunner.newPromptShellExecutor(
                engine, toolRegistry, gate))
            .compactService(() -> compactService)
            .doctor(CliRuntimeAdapters.newDoctorPort(gate, toolRegistry, effectiveWorkDir, null))
            .dream(CliRuntimeAdapters.newDreamPort())
            .settingsManagement(settingsManagement)
            .capabilities(capabilityService)
            .transcriptRecorder(message -> recorder.record(sessionId, message))
            .postCompactCallback(postCompact)
            .onCompactProgress(event -> {
                if (event instanceof CompactProgressEvent.CompactStart) {
                    events.onMessage(new SDKMessage.Status("compacting", null, null));
                } else if (event instanceof CompactProgressEvent.CompactEnd) {
                    events.onMessage(new SDKMessage.Status(null, null, null));
                }
            })
            .messageAppender(engine.conversation()::appendTranscriptMessage)
            .nonInteractive(true)
            .workflowsEnabledSupplier(CliEngineAssembler::workflowsEnabled)
            .build();

        AtomicReference<String> liveSummary = new AtomicReference<>("");
        HeadlessSessionTitleCoordinator titleCoordinator = titleGenerator != null
            ? HeadlessSessionTitleCoordinator.create(engine, titleGenerator, projectPath, null)
            : null;
        Instant initialModifiedAt = priorMessages.isEmpty()
            ? Instant.now()
            : latestMessageTimestamp(priorMessages);
        SessionHostInfo info = new SessionHostInfo(
            sessionId, projectPath, "", priorMessages.size(), initialModifiedAt, "");
        HeadlessTurnDriver driver = new HeadlessTurnDriver(engine, events,
            file -> RemoteAttachmentStore.persist(projectPath, sessionId,
                submissionMessageId(file), file).toString(),
            () -> gate.currentMode().external(),
            recorder,
            sessionId,
            costState,
            commandRegistry,
            commandContext,
            titleCoordinator,
            liveSummary::set,
            gate);
        if (sessionQueue != null) driver.bindNotificationWakeup(sessionQueue);
        SessionHostCompactController compactController = instructions ->
            CompletableFuture.supplyAsync(() -> {
                try {
                    return SessionCostState.callWith(costState, () -> {
                        String normalized = instructions == null ? "" : instructions.trim();
                        String slashInput = normalized.isEmpty()
                            ? "/compact" : "/compact " + normalized;
                        CommandResult result = commandRegistry.dispatch(slashInput, commandContext);
                        if (result.outputChannel() == CommandOutputChannel.STDERR) {
                            throw new IllegalStateException(result.output());
                        }
                        if (StringUtils.isNotEmpty(result.output())) {
                            events.onMessage(new SDKMessage.System(
                                MessageFactory.createCommandInputMessage(result.output())));
                        }
                        return new SessionHostCompactResult(result.output());
                    });
                } catch (RuntimeException e) {
                    throw e;
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            }, Thread.ofVirtual().name("headless-compact-", 0)::start);
        SessionHostSession host = new SessionHostSession(
            info, events, driver::submit,
            new SessionHostModelController() {
                @Override public SessionHostModelState get() {
                    return modelState(engine);
                }

                @Override public SessionHostModelState set(String selected) {
                    SessionHostModelState available = modelState(engine);
                    if (!SessionHostModelOptions.isSelectable(
                            available.models(), selected)) {
                        throw new IllegalArgumentException(
                            "model is not available for this session");
                    }
                    // Clearing the preference lets requests resolve the concrete
                    // default — the same preference semantics as the TUI picker.
                    String preference = Strings.CS.equals(
                        SessionHostModelOptions.DEFAULT_SELECTION, selected) ? null : selected;
                    engine.configuration().setModel(preference);
                    return modelState(engine);
                }
            },
            new SessionHostEffortController() {
                @Override public SessionHostEffortState get() {
                    return effortState(engine);
                }

                @Override public SessionHostEffortState set(String selected) {
                    SessionHostEffortState available = effortState(engine);
                    if (!available.efforts().contains(selected)) {
                        throw new IllegalArgumentException(
                            "effort is not available for this session");
                    }
                    String configured = Strings.CS.equals("auto", selected)
                        ? null : selected;
                    engine.configuration().getConfig().setEffortValue(configured);
                    return effortState(engine);
                }
            },
            compactController,
            new SessionHostPermissionController() {
                @Override public SessionHostPermissionState get() {
                    return SessionHostPermissionOptions.build(gate);
                }

                @Override public SessionHostPermissionState set(String selected) {
                    if (!SessionHostPermissionOptions.isSelectable(selected)) {
                        throw new IllegalArgumentException(
                            "permission mode is not available for this session");
                    }
                    PermissionMode parsed = PermissionGate.parseMode(selected);
                    if (parsed == PermissionMode.BYPASS_PERMISSIONS) {
                        if (gate.isBypassPermissionsModeDisabledByPolicy()) {
                            throw new IllegalArgumentException(
                                "Cannot set permission mode to bypassPermissions "
                                    + "because it is disabled by settings or configuration");
                        }
                        if (!gate.isBypassPermissionsModeAvailable()) {
                            gate.setBypassPermissionsModeAvailable(true);
                        }
                    }
                    gate.setMode(parsed);
                    return SessionHostPermissionOptions.build(gate);
                }
            },
            // Same engine interrupt the TUI Ctrl+C and the SDK interrupt
            // control request drive (reason user-cancel); a no-op when the
            // headless turn already ended.
            () -> engine.submission().interrupt(),
            new QuerySessionRewindService(engine, recorder, null));
        return new Assembled(host, engine, abort, projectPath, liveSummary::get);
    }

    private SessionHostModelState modelState(QuerySession engine) {
        QuerySessionSpec config = engine.configuration().getConfig();
        String preference = config.modelPreference();
        List<CustomModelConfig> custom =
            customModels != null ? customModels.list() : List.of();
        return new SessionHostModelState(
            SessionHostModelOptions.currentSelection(preference, config.model()),
            SessionHostModelOptions.build(preference, config::isModelAllowed, custom,
                showBuiltInModelFamilies));
    }

    private SessionHostEffortState effortState(QuerySession engine) {
        String model = engine.configuration().getConfig().model();
        if (!EffortHelpers.modelSupportsEffort(model)) {
            return new SessionHostEffortState("auto", "", List.of());
        }
        String configured = engine.configuration().getEffortOverride() != null
            ? engine.configuration().getEffortOverride()
            : engine.configuration().getConfig().effortValue();
        String current = StringUtils.isBlank(configured) ? "auto" : configured;
        boolean customModel = engine.configuration().getConfig().isCustomModel(model);
        // One shared projection so webui offers and renders ultracode exactly as the TUI does;
        // effective stays folded to the real level that reaches the wire (empty for custom models
        // left on auto, matching the TUI HUD).
        EffortHelpers.EffortProjection projection = EffortHelpers.projectEffort(
            model, configured, CliEngineAssembler.workflowsEnabled(), null, customModel);
        List<String> choices = new ArrayList<>();
        choices.add("auto");
        choices.addAll(projection.choices());
        return new SessionHostEffortState(current, projection.effective(), choices);
    }

    private static String submissionMessageId(
        SessionHostSubmission.Attachment file) {
        return StringUtils.isBlank(file.fileName())
            ? "remote" : file.fileName();
    }

    /**
     * Dedicated permission gate for one headless session in {@code projectPath}.
     *
     * <p>Every parallel headless session receives its own {@link PermissionGate}
     * instance so switching permission mode in Session A (e.g. {@code plan} or
     * {@code acceptEdits}) never mutates concurrent Session B in the same workspace.
     */
    PermissionGate gateFor(String projectPath) {
        Path cwdPath = Path.of(projectPath).toAbsolutePath().normalize();
        PermissionGate gate = new PermissionGate(
            ToolPermissionContext.builder()
                .workingDirectory(cwdPath)
                .pathContext(CliToolchainAssembler.newPermissionPathContext(
                    cwdPath, settingsRootFor(cwdPath)))
                .build());
        String normalizedProject = cwdPath.toString();
        boolean bypassDisabledByPolicy =
            PermissionSettings.isBypassPermissionsModeDisabled(normalizedProject);
        PermissionMode initialMode =
            resolveDefaultPermissionMode(normalizedProject, bypassDisabledByPolicy);
        boolean bypassLaunchAllowed = initialMode == PermissionMode.BYPASS_PERMISSIONS
            || (sharedGate != null && sharedGate.isBypassPermissionsModeAvailable());
        gate.configureBypassPermissionsMode(bypassLaunchAllowed, bypassDisabledByPolicy);
        gate.setMode(initialMode);
        return gate;
    }

    private PermissionMode resolveDefaultPermissionMode(
            String projectRoot, boolean bypassDisabledByPolicy) {
        String persisted = PermissionSettings.loadDefaultPermissionMode(projectRoot);
        if (StringUtils.isNotBlank(persisted)) {
            PermissionMode parsed = PermissionMode.fromString(persisted);
            if (parsed != PermissionMode.BYPASS_PERMISSIONS || !bypassDisabledByPolicy) {
                return parsed;
            }
        }
        if (sharedGate != null) {
            PermissionMode inherited = sharedGate.currentMode();
            if (inherited != PermissionMode.BYPASS_PERMISSIONS || !bypassDisabledByPolicy) {
                return inherited;
            }
        }
        return PermissionMode.DEFAULT;
    }

    private static Path settingsRootFor(Path cwdPath) {
        if (cwdPath != null) return cwdPath;
        Path original = CwdState.getOriginalCwd();
        return original != null ? original : Path.of(System.getProperty("user.dir", "."));
    }

    private Optional<String> resolveResumedModel(List<Message> priorMessages) {
        if (priorMessages == null || priorMessages.isEmpty()) return Optional.empty();
        for (int i = priorMessages.size() - 1; i >= 0; i--) {
            Message msg = priorMessages.get(i);
            if (msg instanceof AssistantMessage assistant
                    && assistant.message() != null
                    && StringUtils.isNotBlank(assistant.message().model())) {
                String candidate = assistant.message().model().strip();
                if (isResumableModel(candidate)) {
                    return Optional.of(candidate);
                }
            }
        }
        return Optional.empty();
    }

    private boolean isResumableModel(String candidate) {
        if (StringUtils.isBlank(candidate) || Strings.CS.equals("<synthetic>", candidate)) {
            return false;
        }
        if (customModels != null && customModels.find(candidate).isPresent()) {
            return true;
        }
        return showBuiltInModelFamilies
            && ModelCatalog.isBuiltInSelection(candidate);
    }

    private static String loadClaudeMd(Path cwd) {
        try {
            var scanner = MemoryFileScanner.forConfigHome(
                ClaudePaths.CLAUDE_HOME,
                WorkspaceSettings.loadClaudeMdExcludes(
                    CliToolchainAssembler.settingsRootForSubAgent(cwd)), null);
            return new MemoryPromptBuilder(scanner).build(cwd, List.of(),
                Set.of(MemoryType.USER, MemoryType.PROJECT, MemoryType.LOCAL), null);
        } catch (RuntimeException failure) {
            log.log(Level.WARNING, "headless memory content load failed: {0}",
                failure.getMessage());
            return "";
        }
    }

    /** A fresh session id for open requests without one. */
    static String newSessionId() {
        return UUID.randomUUID().toString();
    }

    private static Instant latestMessageTimestamp(List<Message> messages) {
        Instant latest = null;
        for (Message message : messages) {
            if (message == null) continue;
            Instant ts = message.timestamp().orElse(null);
            if (ts != null && (latest == null || ts.isAfter(latest))) {
                latest = ts;
            }
        }
        return latest;
    }

    private static long totalTokens(Usage usage) {
        if (usage == null) return 0L;
        return usage.inputTokens() + usage.outputTokens()
            + usage.cacheCreationInputTokens() + usage.cacheReadInputTokens();
    }

    private static HooksSettings loadHooksSettingsForProject(Path projectRoot) {
        try {
            return HookSettings.loadHooksSettingsForProject(projectRoot);
        } catch (SettingsParseException failure) {
            log.log(Level.WARNING, "headless hooks settings load failed: {0}",
                failure.getMessage());
            return HooksSettings.EMPTY;
        }
    }

    private static HttpHookPolicy loadHttpHookPolicyForProject(Path projectRoot) {
        try {
            return HookSettings.loadHttpHookPolicyForProject(projectRoot);
        } catch (SettingsParseException _) {
            return new HttpHookPolicy(null, null);
        }
    }

    private static boolean areGoalHooksRestrictedForProject(Path projectRoot) {
        try {
            return HookSettings.areGoalHooksRestrictedForProject(projectRoot);
        } catch (SettingsParseException _) {
            return false;
        }
    }

    private static LlmClient resolveLlmClient(StreamingClient streamingClient) {
        if (streamingClient == null) return null;
        if (streamingClient instanceof LlmClientAdapter adapter) {
            return adapter.llmClient();
        }
        return new StreamingClientSideQueryBridge(streamingClient);
    }

    /** Bridges a pure {@link StreamingClient} (such as test doubles) into {@link LlmClient} for {@link SideQuery}. */
    private static final class StreamingClientSideQueryBridge implements LlmClient {
        private final StreamingClient delegate;

        private StreamingClientSideQueryBridge(StreamingClient delegate) {
            this.delegate = delegate;
        }

        @Override
        public Iterator<StreamEvent> createMessageStream(CreateMessageRequest request) {
            List<StreamingClient.StreamRequest.RequestMessage> msgs = request.messages() == null
                ? List.of()
                : request.messages().stream()
                    .map(m -> new StreamingClient.StreamRequest.RequestMessage(m.role(), m.content()))
                    .toList();
            JsonNode schema = request.outputConfig() != null ? request.outputConfig().format() : null;
            String effort = request.outputConfig() != null ? request.outputConfig().effort() : null;
            boolean thinking = request.thinking() == null
                || !Strings.CS.equals("disabled", request.thinking().type());
            StreamingClient.StreamRequest sr = new StreamingClient.StreamRequest(
                request.model(),
                request.maxTokens(),
                request.systemPrompt(),
                msgs,
                true,
                List.of(),
                schema,
                effort,
                null,
                null,
                null,
                null,
                null,
                thinking,
                null,
                null,
                false,
                request.querySource(),
                null);
            Iterator<StreamingClient.StreamingEvent> it = delegate.createStream(sr);
            List<StreamEvent> converted = new ArrayList<>();
            while (it.hasNext()) {
                StreamingClient.StreamingEvent ev = it.next();
                switch (ev) {
                    case StreamingClient.StreamingEvent.MessageStartEvent start ->
                        converted.add(new StreamEvent.MessageStart(ApiMessage.builder()
                            .id(start.messageId())
                            .model(start.model())
                            .usage(start.usage() != null ? start.usage() : Usage.EMPTY)
                            .build()));
                    case StreamingClient.StreamingEvent.ContentBlockStartEvent blockStart ->
                        converted.add(new StreamEvent.ContentBlockStart(
                            blockStart.index(),
                            blockStart.block() != null ? blockStart.block() : new TextBlock("")));
                    case StreamingClient.StreamingEvent.ContentBlockDeltaEvent delta -> {
                        if (Strings.CS.equals("text_delta", delta.deltaType()) && delta.deltaText() != null) {
                            converted.add(new StreamEvent.ContentBlockDelta(
                                delta.index(), new Delta.TextDelta(delta.deltaText())));
                        }
                    }
                    case StreamingClient.StreamingEvent.ContentBlockStopEvent stop ->
                        converted.add(new StreamEvent.ContentBlockStop(stop.index()));
                    case StreamingClient.StreamingEvent.MessageDeltaEvent msgDelta ->
                        converted.add(new StreamEvent.MessageDelta(
                            new MessageDeltaData(msgDelta.stopReason(), null),
                            msgDelta.usage() != null ? msgDelta.usage() : Usage.EMPTY));
                    case StreamingClient.StreamingEvent.MessageStopEvent _ ->
                        converted.add(new StreamEvent.MessageStop());
                    default -> {
                        // Other blocks ignored in one-shot text side query.
                    }
                }
            }
            return converted.iterator();
        }

        @Override
        public ApiMessage createMessage(CreateMessageRequest request) {
            Iterator<StreamEvent> stream = createMessageStream(request);
            StringBuilder sb = new StringBuilder();
            while (stream.hasNext()) {
                if (stream.next() instanceof StreamEvent.ContentBlockDelta(_, Delta.TextDelta(String t), _)) {
                    sb.append(t);
                }
            }
            return ApiMessage.stub(request.model(), sb.toString());
        }

        @Override
        public String getModel() {
            return delegate.getModel();
        }
    }

    private record NoopSink() implements SessionSink {
        @Override public void onTurnStart(UserInput input) {}
        @Override public void onMessage(SDKMessage msg) {}
        @Override public void onError(Throwable error, boolean userCancel) {}
        @Override public void onTurnComplete(TurnOutcome outcome) {}
        @Override public void onIdle() {}
    }
}
