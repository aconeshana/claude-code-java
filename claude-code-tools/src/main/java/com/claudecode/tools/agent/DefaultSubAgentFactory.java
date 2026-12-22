package com.claudecode.tools.agent;

import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;
import com.claudecode.core.agent.BuiltInAgentDefinitions;
import com.claudecode.core.text.FormatUtils;
import com.claudecode.core.serialization.JsonUtils;
import com.claudecode.core.engine.AbortController;
import com.claudecode.core.engine.CacheSharingForkBuilder;
import com.claudecode.core.engine.CostCalculator;
import com.claudecode.core.engine.HookDispatcher;
import com.claudecode.core.engine.NoOpToolExecutor;
import com.claudecode.runtime.query.QuerySession;
import com.claudecode.runtime.query.QuerySessionSpec;
import com.claudecode.runtime.query.PreparedQueryRequest;
import com.claudecode.runtime.query.QuerySessionFactory;
import com.claudecode.core.engine.SessionIdentity;
import com.claudecode.core.engine.StreamingClient;
import com.claudecode.core.engine.SubmitOptions;
import com.claudecode.core.engine.ToolExecutionContext;
import com.claudecode.core.engine.ToolExecutor;
import com.claudecode.core.message.*;
import com.claudecode.core.queue.MessageQueueManager;
import com.claudecode.core.engine.SubAgentLifecycleListener;
import com.claudecode.core.engine.SubAgentProgressSummarizer;
import com.claudecode.core.engine.SubAgentCompactServiceFactory;
import com.claudecode.core.attachment.AttachmentService;
import com.claudecode.core.attachment.FeatureFlag;
import com.claudecode.core.attachment.FeatureFlagRegistry;
import com.claudecode.core.attachment.PlanModeReminderAttachmentProvider;
import com.claudecode.core.attachment.SkillListingAttachmentProvider;
import com.claudecode.core.engine.MessageCompactor;
import com.claudecode.session.TeamInfo;
import com.claudecode.tools.tasks.teammate.TeammateContext;
import com.claudecode.tools.tasks.teammate.TeammateContextHolder;
import com.claudecode.core.effort.EffortHelpers;
import com.claudecode.core.prompt.SystemPromptRuntime;
import com.claudecode.core.telemetry.OtelNames;
import com.claudecode.core.telemetry.TelemetryAgentContext;
import com.claudecode.core.telemetry.TelemetryBridge;
import com.claudecode.core.telemetry.TelemetrySpan;
import com.claudecode.core.util.AgentId;
import com.claudecode.core.message.SkillListingEntry;
import com.claudecode.core.model.ModelSkillVisibility;
import com.claudecode.core.model.PermissionModeKind;
import com.claudecode.session.SessionManager;
import com.claudecode.session.TranscriptRecorder;
import com.claudecode.tools.worktree.WorktreeService;
import com.claudecode.tools.worktree.WorktreeSession;
import com.claudecode.tools.skills.Skill;
import com.fasterxml.jackson.databind.JsonNode;

import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import com.claudecode.tools.plan.PlanFiles;
import com.claudecode.tools.tasks.TaskRegistry;
import com.claudecode.tools.worktree.WorktreeInfo;

/** Default implementation of SubAgentFactory. */
public class DefaultSubAgentFactory implements SubAgentFactory {

    private static final Logger log = LoggerFactory.getLogger(DefaultSubAgentFactory.class);

    private final StreamingClient llmClient;
    private final ToolExecutor toolExecutor;
    private final String workingDirectory;
    private final SubAgentProgressSummarizer agentSummarizer;
    private final SessionIdentity sessionIdentity;
    private final SubAgentLifecycleListener lifecycleListener;
    private final Path claudeHomeOverride;
    private final SubAgentCompactServiceFactory compactFactory;
    private volatile QuerySessionFactory querySessionFactory;
    private volatile Supplier<List<SkillListingEntry>> skillListingSupplier;
    private final Supplier<List<Skill>> skillSupplier;
    private volatile Supplier<Boolean> includeGitInstructionsSupplier;
    private volatile Function<Path, String> claudeMdContentLoader;
    private volatile boolean usingThirdPartyServices;
    private volatile Supplier<JsonNode> effectiveSettingsSupplier;
    private volatile SubAgentModelPolicy modelPolicy = SubAgentModelPolicy.permissive();
    private volatile boolean unrestricted;

    @Override
    public boolean supportsFirstModelRequestSignal() {
        return true;
    }

    public DefaultSubAgentFactory(StreamingClient llmClient, ToolExecutor toolExecutor, String workingDirectory) {
        this(llmClient, toolExecutor, workingDirectory, null, null, null, (Path) null, null, null);
    }

    /**
     * Full constructor that also threads the parent session's {@link SessionIdentity} into every
     * sub-agent's {@link QuerySession}.
     */
    public DefaultSubAgentFactory(StreamingClient llmClient, ToolExecutor toolExecutor,
                                  String workingDirectory, SubAgentProgressSummarizer summarizer,
                                  SessionIdentity sessionIdentity) {
        this(llmClient, toolExecutor, workingDirectory, summarizer, sessionIdentity, null, (Path) null, null, null);
    }

    /**
     * Production constructor that also wires a {@link SubAgentLifecycleListener} (core interface) fired
     * once each sub-agent invocation ends — used to release per-agent resources in higher layers.
     */
    public DefaultSubAgentFactory(StreamingClient llmClient, ToolExecutor toolExecutor,
                                  String workingDirectory, SubAgentProgressSummarizer summarizer,
                                  SessionIdentity sessionIdentity, SubAgentLifecycleListener lifecycleListener) {
        this(llmClient, toolExecutor, workingDirectory, summarizer, sessionIdentity, lifecycleListener, (Path) null, null, null);
    }

    public DefaultSubAgentFactory(StreamingClient llmClient, ToolExecutor toolExecutor,
                                  String workingDirectory, SubAgentProgressSummarizer summarizer,
                                  SessionIdentity sessionIdentity, SubAgentLifecycleListener lifecycleListener,
                                  SubAgentCompactServiceFactory compactFactory) {
        this(llmClient, toolExecutor, workingDirectory, summarizer, sessionIdentity, lifecycleListener, null, compactFactory, null);
    }

    /**
     * Test-only constructor: also overrides the {@code ~/.claude} home
     * directory used to root the sidechain transcript's {@link SessionManager}
     * ({@link com.claudecode.core.config.ClaudePaths#CLAUDE_HOME} is a
     * {@code static final} field computed once per JVM fork from
     * {@code user.home} — {@code System.setProperty} redirection is
     * unreliable if it runs after that class's first load in the same fork,
     * see {@link com.claudecode.session.SessionManager#SessionManager(Path, String)}'s own
     * test-injection point). Pass {@code null} for the real default (every non-test constructor does).
     */
    DefaultSubAgentFactory(StreamingClient llmClient, ToolExecutor toolExecutor,
                           String workingDirectory, SubAgentProgressSummarizer summarizer,
                           SessionIdentity sessionIdentity, SubAgentLifecycleListener lifecycleListener,
                           Path claudeHomeOverride, SubAgentCompactServiceFactory compactFactory) {
        this(llmClient, toolExecutor, workingDirectory, summarizer, sessionIdentity,
            lifecycleListener, claudeHomeOverride, compactFactory, null);
    }

    /** Test-only home override constructor retained for existing package tests. */
    DefaultSubAgentFactory(StreamingClient llmClient, ToolExecutor toolExecutor,
                           String workingDirectory, SubAgentProgressSummarizer summarizer,
                           SessionIdentity sessionIdentity, SubAgentLifecycleListener lifecycleListener,
                           Path claudeHomeOverride, SubAgentCompactServiceFactory compactFactory,
                           Supplier<List<Skill>> skillSupplier) {
        this.llmClient = Objects.requireNonNull(llmClient, "llmClient is required");
        this.toolExecutor = toolExecutor != null ? toolExecutor : new NoOpToolExecutor();
        this.workingDirectory = workingDirectory != null ? workingDirectory : System.getProperty("user.dir");
        this.agentSummarizer = summarizer;
        this.sessionIdentity = sessionIdentity;
        this.lifecycleListener = lifecycleListener;
        this.claudeHomeOverride = claudeHomeOverride;
        this.compactFactory = compactFactory;
        this.skillListingSupplier = null;
        this.skillSupplier = skillSupplier;
        this.includeGitInstructionsSupplier = () -> true;
        this.claudeMdContentLoader = null;
        this.usingThirdPartyServices = false;
        this.effectiveSettingsSupplier = () -> null;
    }

    /** Injects the process-wide runtime query-session factory. */
    public void setQuerySessionFactory(QuerySessionFactory factory) {
        this.querySessionFactory = Objects.requireNonNull(factory, "querySessionFactory");
    }

    /** Production constructor with the process' live Skill inventory. */
    public DefaultSubAgentFactory(StreamingClient llmClient, ToolExecutor toolExecutor,
                                  String workingDirectory, SubAgentProgressSummarizer summarizer,
                                  SessionIdentity sessionIdentity, SubAgentLifecycleListener lifecycleListener,
                                  SubAgentCompactServiceFactory compactFactory,
                                  Supplier<List<SkillListingEntry>> skillListingSupplier) {
        this(llmClient, toolExecutor, workingDirectory, summarizer, sessionIdentity,
            lifecycleListener, null, compactFactory, null);
        this.skillListingSupplier = skillListingSupplier;
    }

    /** Production constructor with both live skill inventory and full skill bodies. */
    public DefaultSubAgentFactory(StreamingClient llmClient, ToolExecutor toolExecutor,
                                  String workingDirectory, SubAgentProgressSummarizer summarizer,
                                  SessionIdentity sessionIdentity, SubAgentLifecycleListener lifecycleListener,
                                  SubAgentCompactServiceFactory compactFactory,
                                  Supplier<List<SkillListingEntry>> skillListingSupplier,
                                  Supplier<List<Skill>> skillSupplier) {
        this(llmClient, toolExecutor, workingDirectory, summarizer, sessionIdentity,
            lifecycleListener, null, compactFactory, skillSupplier);
        this.skillListingSupplier = skillListingSupplier;
    }

    /** Production constructor with the live Git gate and all-scope memory loader. */
    public DefaultSubAgentFactory(StreamingClient llmClient, ToolExecutor toolExecutor,
                                  String workingDirectory, SubAgentProgressSummarizer summarizer,
                                  SessionIdentity sessionIdentity, SubAgentLifecycleListener lifecycleListener,
                                  SubAgentCompactServiceFactory compactFactory,
                                  Supplier<List<SkillListingEntry>> skillListingSupplier,
                                  Supplier<List<Skill>> skillSupplier,
                                  Supplier<Boolean> includeGitInstructionsSupplier,
                                  Function<Path, String> claudeMdContentLoader) {
        this(llmClient, toolExecutor, workingDirectory, summarizer, sessionIdentity,
            lifecycleListener, compactFactory, skillListingSupplier, skillSupplier);
        this.includeGitInstructionsSupplier = includeGitInstructionsSupplier != null
            ? includeGitInstructionsSupplier : () -> true;
        this.claudeMdContentLoader = claudeMdContentLoader;
    }

    /** Production constructor with the complete guide-agent runtime context. */
    public DefaultSubAgentFactory(StreamingClient llmClient, ToolExecutor toolExecutor,
                                  String workingDirectory, SubAgentProgressSummarizer summarizer,
                                  SessionIdentity sessionIdentity, SubAgentLifecycleListener lifecycleListener,
                                  SubAgentCompactServiceFactory compactFactory,
                                  Supplier<List<SkillListingEntry>> skillListingSupplier,
                                  Supplier<List<Skill>> skillSupplier,
                                  Supplier<Boolean> includeGitInstructionsSupplier,
                                  Function<Path, String> claudeMdContentLoader,
                                  boolean usingThirdPartyServices,
                                  Supplier<JsonNode> effectiveSettingsSupplier) {
        this(llmClient, toolExecutor, workingDirectory, summarizer, sessionIdentity,
            lifecycleListener, compactFactory, skillListingSupplier, skillSupplier,
            includeGitInstructionsSupplier, claudeMdContentLoader);
        this.usingThirdPartyServices = usingThirdPartyServices;
        this.effectiveSettingsSupplier = effectiveSettingsSupplier != null
            ? effectiveSettingsSupplier : () -> null;
    }

    @Override
    public SubAgentResult runSubAgent(SubAgentRequest request) {
        String parentModel = request.parentContext() != null
            ? request.parentContext().currentModel() : null;
        SubAgentModelPolicy.Decision decision;
        try {
            decision = modelPolicy.resolve(request.model(), parentModel);
        } catch (RuntimeException failure) {
            return SubAgentResult.error("Sub-agent model policy failed: " + failure.getMessage());
        }
        if (decision.outcome() == SubAgentModelPolicy.Outcome.REJECT) {
            return SubAgentResult.error(decision.message());
        }
        if (decision.outcome() == SubAgentModelPolicy.Outcome.INHERIT_PARENT) {
            log.warn(decision.message());
        }
        SubAgentRequest effectiveRequest = request.toBuilder().model(decision.model()).build();
        try {
            return executeSubAgent(effectiveRequest);
        } catch (Exception e) {
            log.error("Sub-agent execution failed", e);
            return SubAgentResult.error("Sub-agent failed: " + e.getMessage());
        }
    }

    /** Defense-in-depth guard for every sub-agent entry point, including workflows. */
    public void setModelAvailabilityPredicate(Predicate<String> predicate) {
        Predicate<String> effective = predicate != null ? predicate : _ -> true;
        setSubAgentModelPolicy(new SubAgentModelPolicy() {
            @Override
            public Decision resolve(String requestedModel, String parentModel) {
                String selected = StringUtils.isBlank(requestedModel)
                    || Strings.CI.equals("inherit", requestedModel) ? parentModel : requestedModel;
                String resolved = resolvedSubAgentModel(selected);
                return effective.test(resolved) ? Decision.use(resolved)
                    : Decision.reject(resolved, "Sub-agent model is not available with the current "
                        + "model provider and authentication: " + resolved);
            }

            @Override
            public List<String> advertisedModels() {
                return List.of("sonnet", "opus", "haiku", "fable");
            }
        });
    }

    /** Installs the shared session policy used by Agent and Workflow entry points. */
    public void setSubAgentModelPolicy(SubAgentModelPolicy policy) {
        modelPolicy = policy != null ? policy : SubAgentModelPolicy.permissive();
    }

    /**
     * Inheritance for {@code --unrestricted}. A delegated turn must keep the parent's delivery
     * contract: a sub-agent that silently falls back to the restricted prompt would refuse
     * mid-task, after the parent has already committed to the work. Sub-agent prompts are
     * synthesized here rather than assembled by {@code SystemPromptService}, so the contract
     * block is appended directly in {@link #buildSystemPrompt}. Sub-agent prompts never carried
     * the cyber-risk instruction, so there is nothing to omit on this path.
     */
    public void setUnrestricted(boolean unrestricted) {
        this.unrestricted = unrestricted;
    }

    /**
     * Flattens the sub-agent's structured progress into the single status string the parent's
     * callback accepts.
     *
     * <p>UI-affordance events are dropped rather than flattened. They carry no displayable text
     * by design, and the parent's callback writes whatever it receives into the task's progress
     * summary — which the coordinator panel, the agents panel, and the teammate tree all render
     * as the task's description, and which nothing ever resets. Letting the "press Ctrl+B"
     * affordance through would replace a backgrounded task's description with it permanently.
     */
    static ToolExecutionContext.ProgressSink flatteningProgressSink(
            SubAgentRequest.ProgressCallback callback) {
        if (callback == null) return ToolExecutionContext.ProgressSink.NOOP;
        return update -> {
            if (update.uiAffordanceOnly()) return;
            callback.onProgress(
                update.message() == null ? "" : update.message(), update.progress());
        };
    }

    /**
     * Builds the sub-engine's config — split out from {@link #executeSubAgent}
     * so tests can assert the {@code sessionIdentity} sharing contract (see
     * this class's Javadoc) without running a full sub-agent turn.
     */
    QuerySessionSpec buildSubEngineConfig(SubAgentRequest request) {
        return buildSubEngineConfig(request, null);
    }

    /**
     * @param cwdOverride when non-null (an {@code isolation: "worktree"} agent
     *   worktree path), the sub-engine runs there instead of the inherited cwd.
     */
    QuerySessionSpec buildSubEngineConfig(SubAgentRequest request, String cwdOverride) {
        return buildSubEngineConfig(request, cwdOverride, null);
    }

    /**
     * @param cwdOverride when non-null (an {@code isolation: "worktree"} agent worktree path), the
     * sub-engine runs there instead of the inherited cwd.
     */
    QuerySessionSpec buildSubEngineConfig(SubAgentRequest request, String cwdOverride, String agentId) {
        return buildSubEngineConfig(request, cwdOverride, agentId, null);
    }

    /**
     * @param progressSink when non-null, threaded onto the sub-engine config so nested tool progress
     * (e.g.
     */
    QuerySessionSpec buildSubEngineConfig(SubAgentRequest request, String cwdOverride,
                                           String agentId, ToolExecutionContext.ProgressSink progressSink) {
        // The public Agent schema carries model aliases (haiku/sonnet/opus),
        // while the Anthropic request must contain the resolved concrete model

        // the sub-query; using the raw alias here made custom agents silently
        // fall back to the parent/main-loop model in the wire adapter.
        String model = resolvedSubAgentModel(request.model());
        double budgetUsd = request.budgetUsd();
        int maxTurns = request.maxTurns() != null ? request.maxTurns() : 0;

        String resolvedCwd = cwdOverride != null ? cwdOverride : resolveWorkingDirectory(request);
        String parentSessionId = request.parentContext() != null
            ? request.parentContext().sessionId() : null;
        SessionIdentity effectiveSessionIdentity = StringUtils.isNotBlank(parentSessionId)
            ? SessionIdentity.of(parentSessionId)
            : (sessionIdentity != null ? sessionIdentity : SessionIdentity.newRandom());
        boolean sdkSubAgent = request.async()
            || Boolean.parseBoolean(System.getProperty("claude.code.nonInteractive", "false"));
        List<String> effectiveToolNames = effectiveToolNames(request, model);
        ToolExecutionContext toolDefinitionContext = toolDefinitionSnapshotContext(
            request, effectiveSessionIdentity.get(), resolvedCwd, model,
            effectiveToolNames, agentId);
        ToolExecutor restrictedExecutor = createRestrictedToolExecutor(
            request, effectiveToolNames, toolDefinitionContext);
        restrictedExecutor.restoreToolResultBudget(
            request.priorMessages() == null ? List.of() : request.priorMessages(),
            request.contentReplacements(),
            effectiveSessionIdentity.get(),
            resolvedCwd, agentId);

        QuerySessionSpec.Builder builder = QuerySessionSpec.builder()
            .llmClient(withFirstModelRequestSignal(
                llmClient, request.beforeFirstModelRequest(),
                request.awaitParentToolResultEmission()))
            .model(model)
            .systemPrompt(buildSystemPrompt(request))

            .criticalSystemReminder(request.criticalSystemReminder())
            // Claude 4 sub-agents use the model-family default (32k for
            // Haiku/Sonnet 4, 64k for Opus 4.6), not the old 4096 fallback.
            .maxTokens(defaultSubAgentMaxTokens(model))
            .maxTurns(maxTurns)
            .maxBudgetUsd(budgetUsd)
            .tools(effectiveToolNames)
            .toolExecutor(restrictedExecutor)
            .workingDirectory(resolvedCwd)

            // TaskRegistry.killAgent abort the sub-engine's query loop.
            .abortController(request.abortController() != null ? request.abortController() : new AbortController())

            // read-before-write cache (cloned so the two sessions don't share
            // mutable state); a plain sub-agent always starts with an empty

            // createFileStateCacheWithSizeLimit() for the non-fork path.
            // Fork routing in Java also forces async (AgentTool.buildRequest folds

            // now carry the parent's file cache, rendered system prompt, full
            // conversation prefix and exact tool catalogue through AgentTool;
            // ordinary sub-agents still start with a fresh conversation/cache.
            .initialFileStateCache(request.fork() && request.parentContext() != null
                ? request.parentContext().fileStateCache().copy() : null)
            .sessionIdentity(effectiveSessionIdentity)
            .agentId(agentId)
            .agentDepth(Math.max(0, request.agentDepth()))
            .subagentMaxDepthSnapshot(request.teammate()
                ? null : SubAgentToolRestrictions.normalizedMaxDepth(request.subagentMaxDepthSnapshot()))
            .messageQueue(request.parentQueue())

            .promptRuntimeSupplier(() -> new SystemPromptRuntime(
                null,
                skillListingSupplier != null && hasSkills(),
                null,
                sdkSubAgent,
                List.of(), List.of(), false, null, null))

            .attachmentService(new AttachmentService(
                List.of(
                    new SkillListingAttachmentProvider(),
                    new SubAgentListingAttachmentProvider(),
                    new PlanModeReminderAttachmentProvider(
                        () -> request.permissionMode() == null
                            ? PermissionModeKind.DEFAULT
                            : request.permissionMode().kind(),
                        () -> PlanFiles.activatePlan(
                            effectiveSessionIdentity.get(), agentId)),
                    new AgentPendingMessageAttachmentProvider(TaskRegistry.global())),
                FeatureFlagRegistry.builder()
                    .enable(FeatureFlag.AGENT_LISTING_DELTA)
                    .build()))
            .activeAgentsSupplier(() -> {
                try {
                    return AgentDefinitionLoader.getActive(resolvedCwd).stream()
                        .filter(agent -> modelPolicy.resolveAgent(
                            agent, null, request.model()).outcome()
                            != SubAgentModelPolicy.Outcome.REJECT)
                        .toList();
                } catch (Throwable _) {
                    return List.of();
                }
            })
            .skillListingSupplier(() -> skillListingSupplier == null
                ? List.of() : ModelSkillVisibility.filter(safeSkillListing(), request.model()))
            // Inherit the parent's team-memory guard setting so a sub-agent is subject to the same
            // secret-write block when it writes into the team-memory directory.
            .teamMemoryEnabledSupplier(() ->
                request.parentContext() != null && request.parentContext().teamMemoryEnabled())
            // Multi-turn history: seed the sub-engine with the prior conversation.
            .initialMessages(request.priorMessages() != null ? request.priorMessages() : List.of());
        if (claudeMdContentLoader != null) {
            builder.claudeMdContentSupplier(() -> loadClaudeMdContent(Path.of(resolvedCwd)));
        }
        if (progressSink != null) {
            builder.progressSink(progressSink);
        }
        QuerySessionSpec config = builder.build();
        if (request.permissionMode() != null) {
            config.setPermissionModeSupplier(() -> request.permissionMode().kind());
        }

        // The child runs with the parent's thinking state (adaptive by default);
        // forcing thinking:{type:"disabled"} here gets every sub-agent request
        // rejected by endpoints that refuse disabled thinking for the model.
        ToolExecutionContext parent = request.parentContext();
        if (parent != null) {
            config.setThinkingBudgetTokens(parent.thinkingEnabled()
                ? parent.thinkingBudgetTokens() : Integer.valueOf(0));
            config.setThinkingDisplay(parent.thinkingDisplay());
        }
        return config;
    }

    private String loadClaudeMdContent(Path cwd) {
        try {
            String content = claudeMdContentLoader.apply(cwd);
            return content != null ? content : "";
        } catch (RuntimeException _) {
            return "";
        }
    }

    private boolean hasSkills() {
        return !safeSkillListing().isEmpty();
    }

    private List<SkillListingEntry> safeSkillListing() {
        try {
            List<SkillListingEntry> skills = skillListingSupplier != null
                ? skillListingSupplier.get() : List.of();
            return skills == null ? List.of() : skills;
        } catch (RuntimeException _) {
            return List.of();
        }
    }

    private static int defaultSubAgentMaxTokens(String model) {
        String m = model == null ? "" : model.toLowerCase(Locale.ROOT);
        if (Strings.CS.contains(m, "opus-5") || Strings.CS.contains(m, "opus-4-6")) return 64_000;
        if (Strings.CS.contains(m, "claude-3-opus") || Strings.CS.contains(m, "claude-3-haiku")) return 4_096;
        if (Strings.CS.contains(m, "claude-3-sonnet") || Strings.CS.contains(m, "3-5-sonnet") || Strings.CS.contains(m, "3-5-haiku")) {
            return 8_192;
        }
        return 32_000;
    }

    /**
     * Builds the sub-agent's sidechain transcript sink — split out from {@link #executeSubAgent} so
     * tests can assert the wiring contract without letting a real turn run (constructing one is cheap;
     * nothing is written to disk until {@link TranscriptRecorder#record} is actually called on a
     * completed turn).
     */
    TranscriptRecorder buildSidechainTranscriptSink() {
        return buildSidechainTranscriptSink(AgentId.create());
    }

    /**
     * @param agentId the SAME id passed to {@link #buildSubEngineConfig(SubAgentRequest, String, String)}
     *   for this sub-agent invocation — one call = one agentId, used consistently
     *   for both the config's {@code agentId} gate and the sidechain file name.
     */
    TranscriptRecorder buildSidechainTranscriptSink(String agentId) {
        return buildSidechainTranscriptSink(agentId, null);
    }

    TranscriptRecorder buildSidechainTranscriptSink(String agentId,
                                                     String transcriptSubdir) {
        return buildSidechainTranscriptSink(agentId, transcriptSubdir, null);
    }

    TranscriptRecorder buildSidechainTranscriptSink(String agentId,
                                                     String transcriptSubdir,
                                                     String attributionAgent) {
        return buildSidechainTranscriptSink(agentId, transcriptSubdir, attributionAgent, null);
    }

    TranscriptRecorder buildSidechainTranscriptSink(String agentId,
                                                     String transcriptSubdir,
                                                     String attributionAgent,
                                                     String parentSessionId) {
        return transcriptSupport().buildSidechainTranscriptSink(
            agentId, transcriptSubdir, attributionAgent, parentSessionId);
    }

    private SubAgentTranscriptSupport transcriptSupport() {
        return new SubAgentTranscriptSupport(sessionIdentity, claudeHomeOverride, workingDirectory);
    }

    private SubAgentPromptAssembler promptAssembler() {
        return new SubAgentPromptAssembler(
            claudeHomeOverride, skillSupplier, includeGitInstructionsSupplier, effectiveSettingsSupplier);
    }

    private SubAgentResult executeSubAgent(SubAgentRequest request) {
        // isolation: "worktree" — create a dedicated agent worktree up front so it becomes the
        // sub-engine's cwd, then clean it up after the run (remove if unchanged, keep + surface the
        // path if the agent made changes).

        WorktreeService.AgentWorktree agentWorktree = null;
        if (request.worktreeIsolation()) {
            try {
                String slug = "agent-" + AgentId.create().substring(0, 8);
                agentWorktree = WorktreeService.createAgentWorktree(slug, resolveWorkingDirectory(request));
            } catch (RuntimeException e) {
                return SubAgentResult.error("Failed to create agent worktree: " + e.getMessage());
            }
        }
        // One agentId per sub-agent invocation, shared by the engine config,
        // sidechain transcript, and agent-exit cleanup. Mint it outside the
        // turn body so the lifecycle hook also runs after exceptional exits.
        String agentId = (request.agentId() != null) ? request.agentId()
            : Strings.CS.equals("hook-agent", request.subagentType())
                ? "hook-agent-" + AgentId.create()
                : AgentId.create();
        String parentAgentId = request.parentContext() != null ? request.parentContext().agentId() : null;
        String parentSid = request.parentContext() != null
            ? request.parentContext().sessionId()
            : (sessionIdentity != null ? sessionIdentity.get() : null);
        TelemetryAgentContext agentCtx = TelemetryAgentContext.forSubagent(
            parentSid, agentId, parentAgentId, request.subagentType());
        TelemetrySpan spawnSpan = startSubAgentSpawnSpan(request, agentId, parentAgentId, agentCtx);
        AtomicBoolean cleaned = new AtomicBoolean(false);
        try (TelemetrySpan.Scope _ = spawnSpan.makeCurrent()) {
            SubAgentResult result = runSubAgentTurn(request, agentWorktree, cleaned, agentId);
            if (spawnSpan.isRecording()) {
                spawnSpan.setAttribute("success", !result.isError());
                if (result.isError()) {
                    spawnSpan.setStatusError(result.output());
                }
            }
            return result;
        } catch (RuntimeException e) {
            spawnSpan.setStatusError(e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
            throw e;
        } finally {
            spawnSpan.end();
            // Exception path (runSubAgentTurn threw before its own cleanup): keep the
            // worktree on disk — we can't safely verify whether the agent made changes.
            if (agentWorktree != null && !cleaned.get()) {
                log.debug("Agent worktree left in place after abnormal sub-agent exit: {}",
                    agentWorktree.worktreePath());
            }
            if (lifecycleListener != null) {
                lifecycleListener.onSubAgentComplete(agentId);
            }
        }
    }

    private static TelemetrySpan startSubAgentSpawnSpan(
            SubAgentRequest request, String agentId, String parentAgentId, TelemetryAgentContext agentCtx) {
        if (!TelemetryBridge.isTracingEnabled()) {
            return TelemetrySpan.NOOP;
        }
        Map<String, Object> attrs = new LinkedHashMap<>();
        attrs.put("agent_type", request.subagentType() != null ? request.subagentType() : "general-purpose");
        attrs.put("is_async", request.async());
        attrs.put("is_fork", request.fork());
        if (StringUtils.isNotBlank(agentId)) {
            attrs.put(OtelNames.ATTR_AGENT_ID, agentId);
        }
        if (StringUtils.isNotBlank(parentAgentId)) {
            attrs.put(OtelNames.ATTR_PARENT_AGENT_ID, parentAgentId);
        }
        return TelemetryBridge.startSpan(
            OtelNames.SPAN_SUBAGENT_SPAWN, "subagent.spawn", attrs, agentCtx);
    }

    private SubAgentResult runSubAgentTurn(SubAgentRequest request, WorktreeService.AgentWorktree agentWorktree,
                                           AtomicBoolean cleaned, String agentId) {
        SubAgentRequest effectiveRequest = withSubAgentStartContext(request, agentId);
        SubAgentRequest.ProgressCallback progressCallback = effectiveRequest.progressCallback();

        String cwdOverride = agentWorktree != null ? agentWorktree.worktreePath() : null;
        // Thread the sub-agent's live tool progress (e.g. nested Bash output)

        // onProgress re-emission. Falls back to NOOP when the parent supplied
        // no progressCallback (e.g. headless).
        // The sub-engine's own ToolExecution will stamp toolUseId onto each

        ToolExecutionContext.ProgressSink baseSink = flatteningProgressSink(progressCallback);
        ToolExecutionContext.ProgressSink nestedSink = (baseSink == ToolExecutionContext.ProgressSink.NOOP)
            ? baseSink
            : update -> baseSink.accept(update.withIdentity(update.toolUseId(), agentId));

        QuerySessionSpec config = buildSubEngineConfig(effectiveRequest, cwdOverride, agentId, nestedSink);

        // Give the sub-agent its own scoped compact service when one is wired in (composition root
        // injects SubAgentCompactServiceImpl).

        String model = resolvedSubAgentModel(effectiveRequest.model());
        final QuerySession[] engineBox = new QuerySession[1];
        MessageCompactor subCompact = compactFactory != null
            ? compactFactory.createForSubAgent(agentId, sessionIdentity,
                () -> engineBox[0].forks().getFileStateCache(),

                new CacheSharingForkBuilder() {
                    @Override
                    public StreamingClient.StreamRequest build(
                            List<Message> messages, String prompt, String querySource) {

                        return engineBox[0].forks()
                            .buildCacheSharingRequest(messages, prompt, querySource);
                    }

                    @Override
                    public StreamingClient.StreamRequest buildWithoutTools(
                            List<Message> messages, String prompt, String querySource) {
                        return engineBox[0].forks()
                            .buildWithoutTools(messages, prompt, querySource);
                    }
                })
            : null;
        QuerySessionFactory factory = Objects.requireNonNull(
            querySessionFactory, "QuerySessionFactory is not wired");
        engineBox[0] = factory.create(config.attachMessageCompactor(subCompact));
        QuerySession subEngine = engineBox[0];
        ToolExecutionContext parentContext = effectiveRequest.parentContext();
        if (parentContext != null && parentContext.permissionAskCallback() != null) {
            subEngine.execution().setPermissionAskCallback(
                parentContext.permissionAskCallback());
        }

        String parentSessionId = parentContext != null ? parentContext.sessionId() : null;
        TranscriptRecorder sidechainRecorder = buildSidechainTranscriptSink(
            agentId, effectiveRequest.transcriptSubdir(), effectiveRequest.subagentType(),
            parentSessionId);
        if (sidechainRecorder != null) {
            TeamInfo teamInfo = currentTeamInfo();
            if (StringUtils.isNotBlank(teamInfo.teamName())
                    || StringUtils.isNotBlank(teamInfo.agentName())) {
                sidechainRecorder.setTeamInfoResolver(_ -> teamInfo);
            }
            subEngine.execution().setTranscriptSink(sidechainRecorder);
            String effectiveSid = StringUtils.isNotBlank(parentSessionId)
                ? parentSessionId
                : (sessionIdentity != null ? sessionIdentity.get() : null);
            if (StringUtils.isNotBlank(effectiveSid)) {

                sidechainRecorder.recordPromptStart(effectiveSid, null);
            }
            if (effectiveRequest.fork() && StringUtils.isNotBlank(effectiveSid)
                    && effectiveRequest.parentContext() != null
                    && effectiveRequest.priorMessages() != null) {
                List<Message> parentContextMessages =
                    effectiveRequest.parentContext().conversationMessages();
                if (!parentContextMessages.isEmpty()
                        && effectiveRequest.priorMessages().size()
                            >= parentContextMessages.size()) {
                    Message parentLast = parentContextMessages.getLast();
                    sidechainRecorder.recordForkContextRef(
                        effectiveSid, agentId, effectiveSid,
                        parentLast.uuid(), parentContextMessages.size());
                    // submitPrepared receives parent-prefix + fork directive as
                    // one prepared list and therefore does not run the ordinary
                    // prompt writer. Persist only the sidechain-owned suffix.
                    for (int i = parentContextMessages.size();
                            i < effectiveRequest.priorMessages().size(); i++) {
                        sidechainRecorder.record(
                            sessionIdentity.get(), effectiveRequest.priorMessages().get(i));
                    }
                }
            }
            if (effectiveRequest.transcriptSubdir() != null) {
                transcriptSupport().writeWorkflowAgentMetadata(agentId, effectiveRequest);
            } else {
                transcriptSupport().writeAgentMetadata(agentId, effectiveRequest, agentWorktree);
            }
        }

        if (lifecycleListener != null && !isHookAgent(effectiveRequest, agentId)) {
            BuiltInAgentDefinitions.AgentDefinition definition =
                SubAgentPromptAssembler.resolveAgentDefinition(
                    effectiveRequest, resolveWorkingDirectory(effectiveRequest));
            var configuredMode = config.permissionModeSupplier() == null
                ? null : config.permissionModeSupplier().get();
            String permissionMode = configuredMode == null
                ? null : configuredMode.wireValue();
            String effort = EffortHelpers.resolveAppliedEffort(
                config.model(), effectiveRequest.effort());
            Path transcriptPath = transcriptSupport().sidechainTranscriptPath(
                agentId, effectiveRequest.transcriptSubdir(), parentSessionId);
            HookDispatcher childHooks = lifecycleListener.createSubAgentHookDispatcher(
                new SubAgentLifecycleListener.SubAgentHookContext(
                    agentId,
                    effectiveRequest.subagentType() == null ? "" : effectiveRequest.subagentType(),
                    config.workingDirectory(),
                    transcriptPath == null ? null : transcriptPath.toString(),
                    permissionMode,
                    effort,
                    definition == null ? null : definition.hooks(),
                    () -> subEngine.conversation().getMessages(),
                    sidechainRecorder == null || sessionIdentity == null
                        ? () -> null
                        : () -> sidechainRecorder.currentPromptId(sessionIdentity.get())));
            if (childHooks != null) {
                subEngine.execution().setHookDispatcher(childHooks);
            }
        }

        String errorMessage = null;
        SubAgentTermination termination = SubAgentTermination.FAILED;
        String stopReason = null;
        JsonNode structuredOutput = null;
        double progressPercent = 0;
        long startTime = System.currentTimeMillis();
        String taskId = progressCallback != null
            ? "subagent-" + UUID.randomUUID().toString().substring(0, 8)
            : null;

        Runnable stopSummarization = null;
        if (agentSummarizer != null) {
            stopSummarization = agentSummarizer.startSummarization(
                taskId,
                () -> subEngine.conversation().getMessages(),
                (_, text) -> emitProgress(progressCallback, "subagent: " + text, progressPercent));
        }

        emitProgress(progressCallback, "Starting sub-agent...", 0);

        Iterator<SDKMessage> iterator;
        if (effectiveRequest.fork()
                && effectiveRequest.priorMessages() != null
                && !effectiveRequest.priorMessages().isEmpty()) {
            // The fork messages already contain the parent assistant turn,
            // placeholder tool_results and the fork directive. Use the direct
            // QueryParams path so submitMessage does not append a second user

            PreparedQueryRequest forkParams = new PreparedQueryRequest(
                effectiveRequest.priorMessages(),
                buildSystemPrompt(effectiveRequest),
                model,
                config.fallbackModel(),
                "agent",
                null,
                config.maxTurns(),
                null,
                null,
                false,
                buildSubmitOptions(effectiveRequest));
            iterator = subEngine.submission().submitPrepared(forkParams);
        } else {
            iterator = subEngine.submission().submitMessage(
                buildAgentPrompt(effectiveRequest), buildSubmitOptions(effectiveRequest));
        }

        int asyncToolUseCount = 0;
        PendingToolAssistant pendingToolAssistant = null;
        String pendingPlainAssistantUuid = null;

        MessageQueueManager asyncParentQueue = effectiveRequest.parentQueue();
        String parentToolUseId = effectiveRequest.parentContext() == null
            ? null : effectiveRequest.parentContext().toolUseId();
        String sdkTaskId = effectiveRequest.agentId() != null
            ? effectiveRequest.agentId() : agentId;

        while (iterator.hasNext()) {
            SDKMessage msg = iterator.next();

            if (msg instanceof SDKMessage.Error(Exception exception)) {
                errorMessage = exception.getMessage();
                termination = effectiveRequest.abortController() != null
                        && effectiveRequest.abortController().isAborted()
                    ? SubAgentTermination.INTERRUPTED
                    : SubAgentTermination.FAILED;
                emitProgress(progressCallback, "Error: " + errorMessage, progressPercent);
                break;
            }

            if (msg instanceof SDKMessage.Progress(
                ProgressMessage message
            )) {
                emitProgress(progressCallback, message.content(), progressPercent);
            } else if (msg instanceof SDKMessage.StreamEvent(String eventType, Object data)) {
                if (Strings.CS.equals(
                        SDKMessage.ASSISTANT_USAGE_FINALIZED_EVENT, eventType)
                        && pendingToolAssistant != null
                        && Strings.CS.equals(
                            pendingToolAssistant.messageUuid(), String.valueOf(data))) {
                    AssistantMessage finalized = findAssistantMessage(
                        subEngine, pendingToolAssistant.messageUuid());
                    if (finalized != null) {
                        emitAgentUsage(progressCallback, finalized);
                        enqueueAsyncTaskProgress(asyncParentQueue, sdkTaskId,
                            parentToolUseId, effectiveRequest,
                            pendingToolAssistant.toolUse(),
                            pendingToolAssistant.toolUseCount(), startTime,
                            List.of(finalized));
                        asyncParentQueue.enqueueSdkEvent(new SDKMessage.Assistant(
                            finalized, finalized.message().usage(),
                            finalized.message().model(), parentToolUseId,
                            effectiveRequest.subagentType(),
                            effectiveRequest.description()));
                    }
                    pendingToolAssistant = null;
                } else if (Strings.CS.equals(
                        SDKMessage.ASSISTANT_USAGE_FINALIZED_EVENT, eventType)
                        && pendingPlainAssistantUuid != null
                        && Strings.CS.equals(
                            pendingPlainAssistantUuid, String.valueOf(data))) {
                    AssistantMessage finalized = findAssistantMessage(
                        subEngine, pendingPlainAssistantUuid);
                    emitAgentUsage(progressCallback, finalized);
                    if (finalized != null && asyncParentQueue != null) {
                        asyncParentQueue.enqueuePendingTerminalAssistant(
                            sdkTaskId, new SDKMessage.Assistant(
                                finalized, finalized.message().usage(),
                                finalized.message().model(), parentToolUseId,
                                effectiveRequest.subagentType(),
                                effectiveRequest.description()));
                    }
                    pendingPlainAssistantUuid = null;
                } else if (Strings.CS.equals("thinking", eventType)) {
                    emitProgress(progressCallback, "Thinking...", progressPercent);
                } else if (Strings.CS.equals("tool_use", eventType)) {
                    emitProgress(progressCallback, "Using tool...", progressPercent);
                }
            } else if (msg instanceof SDKMessage.Assistant assistant) {
                emitAgentUsage(progressCallback, assistant.message());
                if (progressCallback != null && assistant.message() != null
                        && containsAgentProgressContent(assistant.message().message().content())) {
                    progressCallback.onAgentMessage(assistant.message(), sdkTaskId);
                }

                if (asyncParentQueue != null) {
                    ToolUseBlock lastToolUse = null;
                    if (assistant.message() != null
                            && assistant.message().message() != null
                            && assistant.message().message().content() != null) {
                        for (ContentBlock block : assistant.message().message().content()) {
                            if (block instanceof ToolUseBlock toolUse) {
                                asyncToolUseCount++;
                                lastToolUse = toolUse;
                            }
                        }
                    }
                    if (lastToolUse != null) {
                        // QueryLoop yields the completed tool block before its message_delta usage
                        // update.
                        pendingToolAssistant = new PendingToolAssistant(
                            assistant.message().uuid(), lastToolUse, asyncToolUseCount);
                    } else if (effectiveRequest.async() && assistant.message() != null) {
                        pendingPlainAssistantUuid = assistant.message().uuid();
                    }
                }
            } else if (msg instanceof SDKMessage.User user) {
                if (progressCallback != null && user.message() != null
                        && containsAgentProgressContent(user.message().message().blocks())) {
                    progressCallback.onAgentMessage(user.message(), sdkTaskId);
                }

                if (asyncParentQueue != null && user.message() != null && !user.isReplay()
                        && !user.message().isMeta()) {
                    asyncParentQueue.enqueueSdkEvent(new SDKMessage.User(
                        user.message(), false, parentToolUseId,
                        effectiveRequest.subagentType(), effectiveRequest.description(),
                        user.isSynthetic()));
                }
            } else if (msg instanceof SDKMessage.Result result) {
                stopReason = result.stopReason();
                termination = terminationFrom(result, effectiveRequest);
                if (termination != SubAgentTermination.COMPLETED) {
                    errorMessage = result.errors() != null && !result.errors().isEmpty()
                        ? String.join("; ", result.errors())
                        : result.resultText();
                }
                if (effectiveRequest.parentContext() != null
                        && effectiveRequest.parentContext().permissionDenialSink() != null) {
                    result.permissionDenials().forEach(
                        effectiveRequest.parentContext().permissionDenialSink());
                }
                if (result.structuredOutput() != null) {
                    structuredOutput = result.structuredOutput();
                }
                emitProgress(progressCallback, "Finalizing...", 95);

            }
        }

        if (pendingPlainAssistantUuid != null && asyncParentQueue != null) {
            AssistantMessage finalized = findAssistantMessage(
                subEngine, pendingPlainAssistantUuid);
            if (finalized != null) {
                asyncParentQueue.enqueuePendingTerminalAssistant(
                    sdkTaskId, new SDKMessage.Assistant(
                        finalized, finalized.message().usage(),
                        finalized.message().model(), parentToolUseId,
                        effectiveRequest.subagentType(),
                        effectiveRequest.description()));
            }
        }

        if (stopSummarization != null) stopSummarization.run();

        if (sidechainRecorder != null && sessionIdentity != null
                && !sidechainRecorder.awaitPendingWrites(sessionIdentity.get(), 5_000)) {
            log.warn("Timed out waiting for sub-agent {} transcript writes", agentId);
        }
        if (sidechainRecorder != null && sessionIdentity != null
                && !sidechainRecorder.releaseSessionState(sessionIdentity.get(), 5_000)) {
            log.warn("Timed out releasing sub-agent {} transcript state", agentId);
        }

        // Clean up the isolated agent worktree: remove if unchanged, keep + surface the path if the
        // agent made changes.
        Optional<String> keptWorktreePath = WorktreeService.cleanupAgentWorktree(agentWorktree);
        cleaned.set(true);
        if (agentWorktree != null && keptWorktreePath.isEmpty()
                && effectiveRequest.transcriptSubdir() == null) {
            transcriptSupport().writeAgentMetadata(agentId, effectiveRequest, null);
        }

        // Hand the full post-turn conversation back so a multi-turn caller (the
        // in-process teammate) can thread it into the next runSubAgent call.
        List<Message> conversation = new ArrayList<>(subEngine.conversation().getMessages());
        FinalAssistantResult finalAssistant = finalizeAssistantResult(conversation, errorMessage);
        String output = structuredOutput != null
            ? JsonUtils.toJson(structuredOutput)
            : finalAssistant.output();
        if (termination == SubAgentTermination.COMPLETED
                && structuredOutput == null
                && StringUtils.isBlank(output)
                && endsWithUnresolvedToolUse(conversation)) {
            termination = SubAgentTermination.FAILED;
            errorMessage = "Sub-agent stopped before completing its final tool call.";
        }
        Usage totalUsage = finalAssistant.usage();

        long durationMs = System.currentTimeMillis() - startTime;
        double cost = CostCalculator.forModel(config.model()).calculateCost(totalUsage);

        emitProgress(progressCallback,
            termination == SubAgentTermination.COMPLETED
                ? "Complete. Tokens: " + totalUsage.totalTokens()
                    + ", Cost: " + FormatUtils.formatCost(cost)
                : "Stopped: " + termination.name().toLowerCase(Locale.ROOT),
            100);

        // blocks across all assistant messages in the conversation (the old code
        // left this at 0 because the local turnCount was never incremented).
        int toolUseCount = countToolUses(conversation);

        WorktreeInfo worktree = keptWorktreePath
            .map(path -> new WorktreeInfo(path,
                agentWorktree != null ? agentWorktree.worktreeBranch() : null))
            .orElse(null);

        if (TelemetryBridge.isEnabled()) {
            String subagentType = effectiveRequest.subagentType() != null
                ? effectiveRequest.subagentType() : "general-purpose";
            boolean builtIn = BuiltInAgentDefinitions.getBuiltInAgents().stream()
                .anyMatch(def -> Strings.CI.equals(def.agentType(), subagentType));
            String requestedModel = effectiveRequest.model();
            String finalModel = config.model();
            Map<String, Object> subAttrs = new LinkedHashMap<>();
            subAttrs.put("agent_type", subagentType);
            subAttrs.put("is_built_in", builtIn);
            subAttrs.put("is_async", effectiveRequest.async());
            subAttrs.put("total_tokens", totalUsage.totalTokens());
            subAttrs.put("total_tool_uses", toolUseCount);
            subAttrs.put("duration_ms", durationMs);
            if (StringUtils.isNotBlank(requestedModel)) {
                subAttrs.put("model", requestedModel);
            }
            if (StringUtils.isNotBlank(finalModel)) {
                subAttrs.put("final_model", finalModel);
            }
            subAttrs.put("model_swapped",
                StringUtils.isNotBlank(requestedModel)
                    && StringUtils.isNotBlank(finalModel)
                    && !Strings.CS.equals(requestedModel, finalModel));
            subAttrs.put("termination", termination.name().toLowerCase(Locale.ROOT));
            String parentAid = parentContext != null ? parentContext.agentId() : null;
            TelemetryBridge.emitEvent(
                OtelNames.EVENT_SUBAGENT_COMPLETED,
                subAttrs,
                TelemetryAgentContext.forSubagent(parentSessionId, agentId, parentAid, subagentType));
        }

        return AgentExecutionResult.builder(output.trim())
            .tokensUsed(totalUsage.totalTokens())
            .outputTokens(totalUsage.outputTokens())
            .costUsd(cost)
            .toolUseCount(toolUseCount)
            .durationMs(durationMs)
            .agentId(agentId)
            .worktree(worktree)
            .conversationMessages(conversation)
            .termination(termination)
            .terminalError(errorMessage)
            .stopReason(stopReason)
            .structuredOutputPresent(structuredOutput != null)
            .usage(totalUsage)
            .resolvedModel(config.model())
            .progressTokens(progressTokenCount(conversation))
            .build();
    }

    private static ToolExecutionContext toolDefinitionSnapshotContext(
            SubAgentRequest request, String sessionId, String workingDirectory,
            String model, List<String> effectiveToolNames, String agentId) {
        ToolExecutionContext parent = request.parentContext();

        if (request.fork() && parent != null) return parent;
        ToolExecutionContext.Builder builder = parent != null
            ? parent.toBuilder()
            : ToolExecutionContext.builder(
                request.abortController() != null
                    ? request.abortController() : new AbortController(),
                sessionId);
        return builder
            .workingDirectory(workingDirectory)
            .currentModel(model)
            .enabledTools(effectiveToolNames)
            .agentId(agentId)
            .agentDepth(Math.max(0, request.agentDepth()))
            .subagentMaxDepthSnapshot(request.teammate()
                ? null : SubAgentToolRestrictions.normalizedMaxDepth(request.subagentMaxDepthSnapshot()))
            .build();
    }

    static TeamInfo currentTeamInfo() {
        TeammateContext teammate = TeammateContextHolder.get();
        return teammate != null && StringUtils.isNotBlank(teammate.teamId())
            ? new TeamInfo(teammate.teamId(), teammate.name())
            : TeamInfo.EMPTY;
    }

    private static SubAgentTermination terminationFrom(
            SDKMessage.Result result, SubAgentRequest request) {
        if (request.abortController() != null && request.abortController().isAborted()) {
            return SubAgentTermination.INTERRUPTED;
        }
        return switch (result.resultType()) {
            case SDKMessage.Result.SUCCESS -> SubAgentTermination.COMPLETED;
            case SDKMessage.Result.ERROR_MAX_BUDGET -> SubAgentTermination.MAX_BUDGET;
            case SDKMessage.Result.ERROR_MAX_TURNS -> SubAgentTermination.MAX_TURNS;
            default -> SubAgentTermination.FAILED;
        };
    }

    private static boolean endsWithUnresolvedToolUse(List<Message> conversation) {
        if (conversation == null || conversation.isEmpty()) return false;
        Message last = conversation.getLast();
        if (!(last instanceof AssistantMessage assistant)) return false;
        return assistant.message().content().stream().anyMatch(ToolUseBlock.class::isInstance);
    }

    private static boolean containsAgentProgressContent(List<ContentBlock> content) {
        if (content == null) return false;
        return content.stream().anyMatch(block ->
            block instanceof ToolUseBlock || block instanceof ToolResultBlock);
    }

    private static String activityDescription(ToolUseBlock toolUse, String fallback) {
        if (toolUse == null) return fallback;
        JsonNode input = toolUse.input();
        if (Strings.CS.equals("Bash", toolUse.name())) {
            if (input == null || StringUtils.isBlank(input.path("command").asText(""))) {
                return "Running command";
            }
            String description = input.path("description").asText("");
            if (StringUtils.isBlank(description)) description = input.path("command").asText("");
            return "Running " + description;
        }
        return StringUtils.isBlank(fallback) ? "Using " + toolUse.name() : fallback;
    }

    private static void enqueueAsyncTaskProgress(
            MessageQueueManager queue, String taskId, String parentToolUseId,
            SubAgentRequest request, ToolUseBlock toolUse, int toolUseCount,
            long startTime, List<Message> conversation) {
        Map<String, Object> usage = new LinkedHashMap<>();
        usage.put("total_tokens", progressTokenCount(conversation));
        usage.put("tool_uses", toolUseCount);
        usage.put("duration_ms", Math.max(0L, System.currentTimeMillis() - startTime));
        queue.enqueueSdkEvent(new SDKMessage.TaskProgress(
            taskId, parentToolUseId,
            activityDescription(toolUse, request.description()),
            request.subagentType(), usage, toolUse.name()));
    }

    private static AssistantMessage findAssistantMessage(QuerySession engine, String uuid) {
        if (engine == null || uuid == null) return null;
        for (Message message : engine.conversation().getMessages()) {
            if (message instanceof AssistantMessage assistant
                    && Strings.CS.equals(uuid, assistant.uuid())) {
                return assistant;
            }
        }
        return null;
    }

    private record PendingToolAssistant(
        String messageUuid, ToolUseBlock toolUse, int toolUseCount
    ) {}

    private static StreamingClient withFirstModelRequestSignal(
            StreamingClient delegate, Runnable signal, Runnable awaitParentResult) {
        if (signal == null) return delegate;
        AtomicBoolean firstRequest = new AtomicBoolean(false);
        return new StreamingClient() {
            @Override
            public Iterator<StreamingEvent> createStream(StreamRequest request) {
                Iterator<StreamingEvent> stream = delegate.createStream(request);
                if (firstRequest.compareAndSet(false, true)) signal.run();
                if (awaitParentResult != null) awaitParentResult.run();
                return stream;
            }

            @Override
            public String getModel() {
                return delegate.getModel();
            }
        };
    }

    private record FinalAssistantResult(String output, Usage usage) {}

    private static long progressTokenCount(List<Message> messages) {
        long latestInput = 0L;
        long cumulativeOutput = 0L;
        for (Message message : messages) {
            if (!(message instanceof AssistantMessage assistant)
                    || assistant.message() == null || assistant.message().usage() == null) {
                continue;
            }
            Usage usage = assistant.message().usage();
            latestInput = usage.inputTokens()
                + usage.cacheCreationInputTokens()
                + usage.cacheReadInputTokens();
            cumulativeOutput += usage.outputTokens();
        }
        return latestInput + cumulativeOutput;
    }

    private static FinalAssistantResult finalizeAssistantResult(
            List<Message> messages, String terminalError) {
        AssistantMessage lastAssistant = null;
        for (int i = messages.size() - 1; i >= 0; i--) {
            if (messages.get(i) instanceof AssistantMessage assistant) {
                lastAssistant = assistant;
                break;
            }
        }
        if (lastAssistant == null) {
            // A child whose first request was rejected has no assistant turn;
            // report the request failure rather than the missing turn it caused.
            throw new IllegalStateException(StringUtils.isNotBlank(terminalError)
                ? terminalError : "No assistant messages found");
        }

        String output = assistantText(lastAssistant);
        if (output.isEmpty()) {
            for (int i = messages.size() - 1; i >= 0; i--) {
                if (messages.get(i) instanceof AssistantMessage assistant) {
                    String fallback = assistantText(assistant);
                    if (!fallback.isEmpty()) {
                        output = fallback;
                        break;
                    }
                }
            }
        }
        Usage usage = lastAssistant.message() != null && lastAssistant.message().usage() != null
            ? lastAssistant.message().usage()
            : Usage.EMPTY;
        return new FinalAssistantResult(output, usage);
    }

    private static String assistantText(AssistantMessage assistant) {
        if (assistant.message() == null || assistant.message().content() == null) {
            return "";
        }
        StringBuilder text = new StringBuilder();
        for (var block : assistant.message().content()) {
            if (block instanceof TextBlock(String text1)) {
                text.append(text1);
            }
        }
        return text.toString();
    }

    private static boolean isHookAgent(SubAgentRequest request, String agentId) {
        return (request != null && Strings.CS.equals("hook-agent", request.subagentType()))
            || Strings.CS.startsWith(agentId, "hook-agent-");
    }

    private SubAgentRequest withSubAgentStartContext(SubAgentRequest request, String agentId) {
        if (lifecycleListener == null || isHookAgent(request, agentId)) {
            return request;
        }
        try {
            HookDispatcher.HookOutcome outcome = lifecycleListener.onSubAgentStart(
                agentId, request.subagentType() == null ? "" : request.subagentType());
            if (outcome == null) {
                return request;
            }
            List<String> contexts = outcome.additionalContexts().stream()
                .filter(Objects::nonNull)
                .filter(context -> !StringUtils.isBlank(context))
                .toList();
            if (contexts.isEmpty()) {
                return request;
            }

            List<Message> initialMessages = new ArrayList<>(
                request.priorMessages() == null ? List.of() : request.priorMessages());
            initialMessages.add(new AttachmentMessage(
                UUID.randomUUID().toString(),
                new HookAdditionalContextAttachment(
                    contexts,
                    "SubagentStart",
                    UUID.randomUUID().toString(),
                    "SubagentStart")));
            return request.withPriorMessages(List.copyOf(initialMessages));
        } catch (RuntimeException error) {
            // Hooks are advisory at this boundary.
            log.warn("SubagentStart hook failed for agent {}", agentId, error);
            return request;
        }
    }

    private void emitProgress(SubAgentRequest.ProgressCallback callback, String status, double progress) {
        if (callback != null) {
            try {
                callback.onProgress(status, progress);
            } catch (Exception e) {
                log.debug("Progress callback failed: {}", e.getMessage());
            }
        } else {
            log.info("[SubAgent] {} ({}%)", status, (int) progress);
        }
    }

    private void emitAgentUsage(SubAgentRequest.ProgressCallback callback,
                                AssistantMessage assistant) {
        if (callback == null || assistant == null || assistant.message() == null
                || assistant.message().usage() == null) {
            return;
        }
        try {
            callback.onAgentUsage(assistant.uuid(), assistant.message().usage());
        } catch (Exception e) {
            log.debug("Agent usage callback failed: {}", e.getMessage());
        }
    }

    private static int countToolUses(List<Message> messages) {
        int count = 0;
        for (Message m : messages) {
            if (m instanceof AssistantMessage am) {
                for (var block : am.message().content()) {
                    if (block instanceof ToolUseBlock) {
                        count++;
                    }
                }
            }
        }
        return count;
    }

    Object buildAgentPrompt(SubAgentRequest request) {
        return promptAssembler().buildAgentPrompt(request, resolveWorkingDirectory(request));
    }

    // Package-private (not private) so SubAgentTypeRoutingTest can exercise
    // it directly without threading a fake StreamingClient through the full
    // runSubAgent -> QuerySession pipeline just to inspect the prompt string.
    String buildSystemPrompt(SubAgentRequest request) {
        return promptAssembler().buildSystemPrompt(
            request, resolveWorkingDirectory(request), usingThirdPartyServices, unrestricted);
    }

    private static String resolvedSubAgentModel(String requested) {
        return SubAgentPromptAssembler.resolvedSubAgentModel(requested);
    }

    static SubmitOptions buildSubmitOptions(SubAgentRequest request) {
        SubmitOptions options = request.jsonSchema() != null
            ? SubmitOptions.withSchema("user", request.jsonSchema())
            : SubmitOptions.DEFAULT;
        return StringUtils.isNotBlank(request.effort())
            ? options.withPromptOverrides(null, request.effort())
            : options;
    }

    ToolExecutor createRestrictedToolExecutor(SubAgentRequest request) {
        String resolvedModel = resolvedSubAgentModel(request.model());
        List<String> effectiveToolNames = effectiveToolNames(request, resolvedModel);
        ToolExecutionContext context = toolDefinitionSnapshotContext(
            request, request.parentContext() != null
                ? request.parentContext().sessionId() : "subagent-tool-snapshot",
            resolveWorkingDirectory(request), resolvedModel,
            effectiveToolNames, request.agentId());
        return createRestrictedToolExecutor(request, effectiveToolNames, context);
    }

    private ToolExecutor createRestrictedToolExecutor(
            SubAgentRequest request, List<String> effectiveToolNames,
            ToolExecutionContext toolDefinitionContext) {
        return SubAgentToolRestrictions.createRestrictedToolExecutor(
            toolExecutor, request, effectiveToolNames, toolDefinitionContext);
    }

    private List<String> effectiveToolNames(SubAgentRequest request, String resolvedModel) {
        return SubAgentToolRestrictions.effectiveToolNames(toolExecutor, request, resolvedModel);
    }

    private String resolveWorkingDirectory(SubAgentRequest request) {
        // Explicit cwd input overrides the inherited cwd / session worktree

        if (StringUtils.isNotBlank(request.cwd())) {
            return request.cwd();
        }
        if (request.parentContext() != null
                && StringUtils.isNotBlank(request.parentContext().workingDirectory())) {
            return request.parentContext().workingDirectory();
        }
        WorktreeSession active = WorktreeService.getCurrentWorktreeSession();
        return active != null ? active.worktreePath() : workingDirectory;
    }

}
