package com.claudecode.runtime.query;

import com.claudecode.core.attachment.AttachmentContext;
import com.claudecode.core.attachment.FeatureFlag;
import com.claudecode.core.effort.EffortHelpers;
import com.claudecode.core.engine.AbortController;
import com.claudecode.core.engine.AbortException;
import com.claudecode.core.engine.CompactProgressEvent;
import com.claudecode.core.engine.FallbackTriggeredError;
import com.claudecode.core.engine.FileHistoryManager;
import com.claudecode.core.engine.HookDispatcher;
import com.claudecode.core.engine.MessageCompactor;
import com.claudecode.core.engine.ProcessedInput;
import com.claudecode.core.engine.RefusalFallbackPrompt;
import com.claudecode.core.engine.SdkEventSequencedIterator;
import com.claudecode.core.engine.SessionCostState;
import com.claudecode.core.engine.StreamingClient;
import com.claudecode.core.engine.SubmitOptions;
import com.claudecode.core.engine.ToolCallInfo;
import com.claudecode.core.engine.ToolExecutionContext;
import com.claudecode.core.engine.ToolResultBudget;
import com.claudecode.core.engine.ToolSearchGate;
import com.claudecode.core.engine.TranscriptSink;
import com.claudecode.core.error.ErrorUtils;
import com.claudecode.core.feature.CompactFeatureGate;
import com.claudecode.core.imagestore.ImageResizer;
import com.claudecode.core.model.ModelContextWindows;
import com.claudecode.core.imagestore.ImageStore;
import com.claudecode.core.message.AgentListingDeltaAttachment;
import com.claudecode.core.message.ApiErrorMessages;
import com.claudecode.core.message.AssistantContent;
import com.claudecode.core.message.AssistantMessage;
import com.claudecode.core.message.AttachmentMessage;
import com.claudecode.core.message.ContentBlock;
import com.claudecode.core.message.DeferredToolsDeltaAttachment;
import com.claudecode.core.message.GoalStatusAttachment;
import com.claudecode.core.message.HookAdditionalContextAttachment;
import com.claudecode.core.message.HookNonBlockingErrorAttachment;
import com.claudecode.core.message.HookSystemMessageAttachment;
import com.claudecode.core.message.HumanTurns;
import com.claudecode.core.message.ImageBlock;
import com.claudecode.core.message.Message;
import com.claudecode.core.message.MessageConstants;
import com.claudecode.core.message.MessageContent;
import com.claudecode.core.message.MessageFactory;
import com.claudecode.core.message.ToolResultBlock;
import com.claudecode.core.message.MessageOrigin;
import com.claudecode.core.message.PastedContent;
import com.claudecode.core.message.QueuedCommandAttachment;
import com.claudecode.core.message.RefusalErrorMessage;
import com.claudecode.core.message.RefusalFallbackAnnouncement;
import com.claudecode.core.message.RefusalFallbackDecision;
import com.claudecode.core.message.RefusalFallbackFeature;
import com.claudecode.core.message.RefusalFallbackPromptCopy;
import com.claudecode.core.message.SDKMessage;
import com.claudecode.core.message.StopDetails;
import com.claudecode.core.message.SystemMessage;
import com.claudecode.core.message.TextBlock;
import com.claudecode.core.message.ToolUseBlock;
import com.claudecode.core.message.ToolUseSummaryMessage;
import com.claudecode.core.message.Usage;
import com.claudecode.core.message.UserMessage;
import com.claudecode.core.message.WireMessages;
import com.claudecode.core.metrics.LlmRequestTraceCollector;
import com.claudecode.core.metrics.TrajectoryHeaderCache;
import com.claudecode.core.model.ApiProviderScope;
import com.claudecode.core.model.RefusalFallbackTarget;
import com.claudecode.core.paste.ImagePaste;
import com.claudecode.core.paste.PastedRefParser;
import com.claudecode.core.process.SubprocessEnvironment;
import com.claudecode.core.queue.MessageQueueManager;
import com.claudecode.core.serialization.JsonUtils;
import com.claudecode.core.telemetry.TelemetryBridge;
import com.claudecode.core.telemetry.TelemetryContext;
import com.claudecode.core.telemetry.TelemetrySpan;
import com.claudecode.core.text.FormatUtils;
import com.claudecode.runtime.metrics.SessionMetricsTracker;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

class QueryLoop implements SdkEventSequencedIterator {

    private static final Logger log = LoggerFactory.getLogger(QueryLoop.class);

    private static final int MAX_OUTPUT_TOKENS_RECOVERY_LIMIT = 3;

    /** The abort reason a user who chose to rewrite a refused prompt is given. */
    static final String REFUSAL_FALLBACK_EDIT = AbortController.REFUSAL_FALLBACK_EDIT;

    private final BlockingQueue<SequencedOutput> queue = new LinkedBlockingQueue<>();
    private final MessageQueueManager messageQueue;
    private SequencedOutput nextMessage;
    private long lastDeliveredSdkEventSequence;
    private boolean done = false;

    private final ToolRunner toolRunner;
    private final LoopTraceObserver traceObserver;

    private final Object prompt;
    private final SubmitOptions options;

    private Usage queryUsage = Usage.EMPTY;

    private HookAdditionalContextAttachment pendingUserPromptHookContext;

    private UserMessage pendingImageMetadataMessage;

    private AttachmentMessage pendingCommandPermissions;

    private String effectiveSystemPrompt;
    private boolean firstRequestLatencyLogged;
    private boolean firstStreamLatencyLogged;

    private final TombstoneEmitter retraction = new TombstoneEmitter();
    private final TrajectoryHeaderCache trajectoryHeaderCache = new TrajectoryHeaderCache();
    private String lastHeaderSystem;
    private List<StreamingClient.StreamRequest.ToolDef> lastHeaderTools;
    private String lastHeaderSha256;

    public QueryLoop(DefaultQuerySession engine, QueryParams params) {
        this(engine, params, null, SubmitOptions.DEFAULT);
    }

    public QueryLoop(DefaultQuerySession engine, QueryParams params, Object prompt, SubmitOptions options) {
        this.toolRunner = params.deps() != null ? params.deps().toolRunner() : ToolRunner.resolve();
        this.traceObserver = params.deps() != null ? params.deps().traceObserver() : LoopTraceObserver.NOOP;
        this.prompt = prompt;
        this.options = options;
        this.messageQueue = engine.getMessageQueue();
        SessionCostState boundCostState = SessionCostState.currentOrNull();
        TelemetryContext parentTelemetryCtx = TelemetryBridge.currentContext();
        TelemetrySpan parentSpan = TelemetryBridge.currentSpan();
        Thread.ofVirtual().name("query-loop-v2").start(() ->
            SessionCostState.runWith(boundCostState, () ->
                TelemetryBridge.runWithContext(parentTelemetryCtx, () ->
                    TelemetryBridge.runWithSpan(parentSpan, () -> {
                        try {
                            runLoop(engine, params);
                        } catch (Throwable failure) {
                            Exception reported = ErrorUtils.asException(failure);
                            log.error("[QUERY] Query loop failed unexpectedly [sessionId={}, model={}, "
                                    + "querySource={}, agentId={}, failureType={}]",
                                engine.getSessionId(), params.model(), params.querySource(),
                                engine.getConfig().agentId(), failure.getClass().getName(),
                                ErrorUtils.redactedForLogging(failure));
                            repairOrphanedToolUsesOnCrash(engine, reported);
                            emit(SDKMessage.error(reported));
                            if (ErrorUtils.isFatalJvmError(failure)) {
                                throw (Error) failure;
                            }
                        } finally {
                            emit(SDKMessage.SENTINEL);
                        }
                    }))));
    }

    /**
     * Synthesizes, emits, and persists {@code is_error} {@code tool_result} messages for any
     * trailing unanswered {@code tool_use} blocks left behind when {@link #runLoop} aborts with
     * an unexpected {@link Throwable}, preventing silent orphaned tool rows and broken next-turn
     * transcripts.
     */
    private void repairOrphanedToolUsesOnCrash(DefaultQuerySession engine, Exception failure) {
        try {
            List<Message> snapshot = List.copyOf(engine.getMutableMessages());
            List<AssistantMessage> trailingAssistants = new ArrayList<>();
            for (int i = snapshot.size() - 1; i >= 0; i--) {
                Message msg = snapshot.get(i);
                if (msg instanceof AssistantMessage am) {
                    trailingAssistants.add(am);
                } else if (msg instanceof UserMessage um && !isToolResultOnlyUserMessage(um)) {
                    break;
                }
            }
            if (trailingAssistants.isEmpty()) {
                return;
            }
            String errorText = "Tool execution failed: " + ErrorUtils.message(failure);
            for (AssistantMessage assistantMsg : trailingAssistants.reversed()) {
                if (assistantMsg.message() == null || assistantMsg.message().content() == null) {
                    continue;
                }
                for (ContentBlock block : assistantMsg.message().content()) {
                    if (block instanceof ToolUseBlock tub && !QueryHelpers.hasToolResultFor(engine, tub.id())) {
                        UserMessage errMsg = new UserMessage(
                            UUID.randomUUID().toString(),
                            MessageContent.ofToolResult(tub.id(),
                                List.of(new TextBlock(errorText)), true),
                            false, false, null, MessageOrigin.USER, null, Instant.now(),
                            null, null, null, assistantMsg.uuid());
                        engine.getMutableMessages().add(errMsg);
                        emit(new SDKMessage.User(errMsg));
                        QueryHelpers.recordTranscript(engine, errMsg);
                    }
                }
            }
        } catch (Throwable repairFailure) {
            log.warn("[QUERY] Failed to repair orphaned tool_use blocks after query crash "
                    + "[sessionId={}, failureType={}]",
                engine.getSessionId(), repairFailure.getClass().getName(),
                ErrorUtils.redactedForLogging(repairFailure));
        }
    }

    private static boolean isToolResultOnlyUserMessage(UserMessage userMessage) {
        if (userMessage.message() == null || userMessage.message().blocks() == null
                || userMessage.message().blocks().isEmpty()) {
            return false;
        }
        for (ContentBlock block : userMessage.message().blocks()) {
            if (!(block instanceof ToolResultBlock)) {
                return false;
            }
        }
        return true;
    }

    @Override
    public boolean hasNext() {
        if (done) return false;
        if (nextMessage != null) return true;
        try {
            nextMessage = queue.take();
            if (nextMessage.message() instanceof SDKMessage.Sentinel) {
                done = true;
                nextMessage = null;
                return false;
            }
            return true;
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            done = true;
            return false;
        }
    }

    @Override
    public SDKMessage next() {
        if (!hasNext()) throw new NoSuchElementException();
        SequencedOutput output = nextMessage;
        nextMessage = null;
        lastDeliveredSdkEventSequence = output.sdkEventSequence();
        return output.message();
    }

    private void emit(SDKMessage msg) {
        queue.add(new SequencedOutput(msg, messageQueue.sdkEventSequence()));
    }

    private void emitToolFrame(SDKMessage msg) {
        if (msg instanceof SDKMessage.User user) retraction.recordUser(user.message());
        emit(msg);
    }

    @Override
    public long sdkEventSequenceForLastMessage() {
        return lastDeliveredSdkEventSequence;
    }

    private record SequencedOutput(SDKMessage message, long sdkEventSequence) {}

    private void emitResult(DefaultQuerySession engine, Terminal terminal, Exception error,
                            int numTurns, String stopReason, long loopStartTime) {
        try {
            QueryHelpers.emitResult(engine, queryUsage, terminal, error, numTurns, stopReason,
                loopStartTime, null, SessionCostState.get().apiDurationMs(), this::emit);
        } finally {
            engine.clearMcpAttribution();
        }
    }

    private void emitResult(DefaultQuerySession engine, Terminal terminal,
                            int numTurns, String stopReason, long loopStartTime,
                            JsonNode structuredOutput) {
        try {
            QueryHelpers.emitResult(engine, queryUsage, terminal, null, numTurns, stopReason,
                loopStartTime, structuredOutput, SessionCostState.get().apiDurationMs(), this::emit);
        } finally {
            engine.clearMcpAttribution();
        }
    }

    private enum AutoCompactOutcome {
        NONE,
        NOT_NEEDED,
        COMPACTED,
        FAILED,
        RAPID_REFILL_BREAKER
    }

    private record AutoCompactStep(QueryState state, boolean compacted,
                                   AutoCompactOutcome outcome, String compactFailureDetail) {
        AutoCompactStep(QueryState state, boolean compacted) {
            this(state, compacted,
                compacted ? AutoCompactOutcome.COMPACTED : AutoCompactOutcome.NONE, null);
        }
    }

    private record StreamResult(
        List<ContentBlock> toolUseBlocks,
        List<AssistantMessage> assistantMessages,
        AssistantMessage apiErrorMessage,
        Usage turnUsage,
        boolean streamError,
        boolean abortedDuringStream,
        Exception lastError,
        String lastStopReason,
        String fallbackModel,
        StopDetails stopDetails,
        String requestId,
        Long ttftMs
    ) {

        private static StreamResult fallback(List<ContentBlock> toolUseBlocks,
                                             List<AssistantMessage> assistantMessages,
                                             Usage turnUsage,
                                             Exception lastError,
                                             String lastStopReason,
                                             String fallbackModel) {
            return new StreamResult(toolUseBlocks, assistantMessages, null, turnUsage,
                false, false, lastError, lastStopReason, fallbackModel, null, null, null);
        }
    }

    private void collectAttachments(DefaultQuerySession engine, String input, String querySource) {
        var svc = engine.getAttachmentService();
        if (svc == null) return;
        List<String> liveTools = engine.getConfig().liveToolNames();
        List<Message> contextMessages = engine.getAttachmentContextMessages();
        List<String> previousTools = resolvePreviousTurnTools(engine, contextMessages);
        AttachmentContext ctx = AttachmentContext
            .builder(engine.getConfig().workingDirectory())
            .messages(contextMessages)
            .input(input)
            .fileStateCache(engine.getFileStateCache())
            .fileReadDenied(engine.getConfig().fileReadDeniedPredicate())
            .loadedNestedMemoryPaths(engine.getLoadedNestedMemoryPaths())
            .nestedMemoryAttachmentTriggers(engine.getNestedMemoryAttachmentTriggers())
            .hookDispatcher(engine.getHookDispatcher())
            .agentId(engine.getConfig().agentId())
            .querySource(querySource)
            .toolNames(liveTools)
            .criticalSystemReminder(engine.getConfig().criticalSystemReminder())
            .activeAgents(engine.getConfig().activeAgentsSupplier().get())
            .mcpServerInstructions(engine.getConfig().mcpServerInstructionsSupplier().get())
            .previousTurnTools(previousTools)
            .compactionOccurred(engine.hasCompactionOccurred())
            .outputStyle(engine.getConfig().outputStyleSupplier() != null
                ? engine.getConfig().outputStyleSupplier().get() : null)
            .todos(engine.getConfig().todosSupplier() != null
                ? engine.getConfig().todosSupplier().get() : null)
            .planModeExit(engine.getConfig().planModeExitSupplier() != null
                ? engine.getConfig().planModeExitSupplier().get() : null)
            .dynamicSkillDirTriggers(engine.getConfig().dynamicSkillDirTriggersSupplier() != null
                ? engine.getConfig().dynamicSkillDirTriggersSupplier().get() : Set.of())
            .skills(engine.getConfig().skillListingSupplier() != null
                ? engine.getConfig().skillListingSupplier().get() : null)
            .mcpResourceReader(engine.getConfig().mcpResourceReader())
            .usage(engine.getConfig().usageSupplier() != null
                ? engine.getConfig().usageSupplier().get() : null)
            .build();
        var attachments = svc.collect(ctx);
        for (var payload : attachments) {
            // Native JSONL normally records the typed attachment event as well as rendering it into
            // the request's merged user message.
            AttachmentMessage attachment =
                new AttachmentMessage(UUID.randomUUID().toString(), payload);
            engine.getMutableMessages().add(attachment);
            boolean transientSubAgentAttachment = engine.getConfig().agentId() != null
                && (payload instanceof AgentListingDeltaAttachment
                    || payload instanceof QueuedCommandAttachment queued
                        && Strings.CS.equals("agent-message", queued.mode()));
            if (!transientSubAgentAttachment) {
                QueryHelpers.recordTranscript(engine, attachment);
            }
        }
        engine.clearNestedMemoryAttachmentTriggers();
        // Snapshot this turn's announced tools so next turn's deferred_tools_delta can diff against
        // them.
        engine.setPreviousTurnTools(liveTools);
    }

    private static List<String> resolvePreviousTurnTools(
            DefaultQuerySession engine, List<Message> contextMessages) {
        List<String> inMemory = engine.getPreviousTurnTools();
        if (inMemory != null) {
            return inMemory;
        }
        var baselineSupplier = engine.getConfig().initialToolBaselineSupplier();
        if (baselineSupplier == null) {
            return null;
        }
        List<String> baseline = baselineSupplier.get();
        LinkedHashSet<String> reconstructed = new LinkedHashSet<>(
            baseline != null ? baseline : List.of());
        if (contextMessages != null) {
            for (Message msg : contextMessages) {
                if (msg instanceof AttachmentMessage am
                        && am.payload() instanceof DeferredToolsDeltaAttachment(var addedNames, _, var removedNames)) {
                    if (addedNames != null) reconstructed.addAll(addedNames);
                    if (removedNames != null) removedNames.forEach(reconstructed::remove);
                }
            }
        }
        return List.copyOf(reconstructed);
    }

    private enum LoopAction {
        CONTINUE,
        TERMINATED,
        COMPLETE_NORMAL
    }

    private enum PhaseOutcome {
        PROCEED,
        CONTINUE,
        TERMINATED
    }

    private sealed interface ModelCallOutcome {
        record ContinueLoop() implements ModelCallOutcome {}
        record Terminated() implements ModelCallOutcome {}
        record Completed(StreamResult streamResult) implements ModelCallOutcome {}
    }

    private record PreparedCall(
        StreamingClient.StreamRequest request,
        List<StreamingClient.StreamRequest.RequestMessage> requestMessages,
        List<StreamingClient.StreamRequest.ToolDef> toolDefs,
        int effectiveRequestMaxTokens
    ) {}

    private static final class LoopContext {
        final DefaultQuerySession engine;
        final QueryParams params;
        final QuerySessionSpec config;
        final MessageCompactor compactService;
        final long loopStartTime;
        final HeadlessTurnProfiler profiler;
        final SessionMetricsTracker sessionMetrics;
        final String claudeMdUserContext;
        final String systemPrompt;
        final boolean hasTurnModelOverride;
        final int maxStructuredOutputRetries;
        final int initialStructuredOutputCalls;
        final int maxTurns;

        QueryState state;
        String currentModel;
        boolean fallbackActive;
        List<StreamingClient.StreamRequest.RequestMessage> fallbackRetryMessages;
        List<StreamingClient.StreamRequest.ToolDef> fallbackRetryToolDefs;
        String lastStopReason;
        Exception lastError;
        int loopTurns = 1;
        int stopHookBlockingCount;
        boolean hasAttemptedReactiveCompact;
        boolean firstTurn = true;
        String turnUserContext;
        Long apiRetryChainStartMs;
        LoopTraceObserver.StateSnapshot iterationBeforeState;

        LoopContext(DefaultQuerySession engine,
                    QueryParams params,
                    long loopStartTime,
                    HeadlessTurnProfiler profiler,
                    SessionMetricsTracker sessionMetrics,
                    String claudeMdUserContext,
                    String systemPrompt,
                    QueryState state,
                    boolean hasTurnModelOverride,
                    String currentModel,
                    int maxStructuredOutputRetries,
                    int initialStructuredOutputCalls,
                    int maxTurns) {
            this.engine = engine;
            this.params = params;
            this.config = engine.getConfig();
            this.compactService = engine.getCompactService();
            this.loopStartTime = loopStartTime;
            this.profiler = profiler;
            this.sessionMetrics = sessionMetrics;
            this.claudeMdUserContext = claudeMdUserContext;
            this.systemPrompt = systemPrompt;
            this.state = state;
            this.hasTurnModelOverride = hasTurnModelOverride;
            this.currentModel = currentModel;
            this.maxStructuredOutputRetries = maxStructuredOutputRetries;
            this.initialStructuredOutputCalls = initialStructuredOutputCalls;
            this.maxTurns = maxTurns;
        }
    }

    private void runLoop(DefaultQuerySession engine, QueryParams params) {
        QuerySessionSpec config = engine.getConfig();
        long loopStartTime = System.currentTimeMillis();
        HeadlessTurnProfiler profiler = config.headlessTurnProfiler();
        profiler.checkpoint("query_started");
        engine.resetQueryTiming();

        // Entry via submitMessage(prompt, options): run the
        // (minimal) query preamble before the turn loop.
        if (prompt != null) {
            Terminal early = runPreamble(engine, params);
            if (early != null) {
                emitResult(engine, early, null, 1, null, loopStartTime);
                profiler.finishTurn();
                return;
            }
        }

        SessionMetricsTracker sessionMetrics = engine.sessionMetricsTracker();
        String rawTurnId = engine.getCurrentTurnMessageId();
        String metricsTurnId = StringUtils.isBlank(rawTurnId) ? UUID.randomUUID().toString() : rawTurnId;
        sessionMetrics.beginTurn(metricsTurnId);
        boolean isRootTurn = prompt != null && StringUtils.isBlank(config.agentId());
        String turnPromptText = prompt != null ? promptText(prompt) : "";
        String activeOpId = "turn-" + metricsTurnId;
        TelemetryContext inheritedTelemetryCtx = TelemetryBridge.currentContext();
        String turnSessionId = StringUtils.firstNonBlank(
            engine.getSessionId(), inheritedTelemetryCtx.sessionId());
        String turnPromptId = isRootTurn ? metricsTurnId : inheritedTelemetryCtx.promptId();
        TelemetryContext turnTelemetryCtx = TelemetryContext.of(turnSessionId, turnPromptId);
        TelemetryBridge.runWithContext(turnTelemetryCtx, () -> {
            TelemetrySpan interactionSpan = TelemetrySpan.NOOP;
            if (isRootTurn) {
                TelemetryBridge.activeTime().recordUserActivity();
                interactionSpan = QueryOtelInstrumentation.startInteractionSpan(
                    engine, turnPromptText, metricsTurnId);
            }
            TelemetryBridge.activeTime().startCliActivity(activeOpId);
            try (TelemetrySpan.Scope _ = interactionSpan.makeCurrent()) {
                if (isRootTurn) {
                    QueryOtelInstrumentation.emitUserPrompt(engine, turnPromptText, metricsTurnId);
                }
                LoopContext ctx = createLoopContext(engine, params, loopStartTime, profiler, sessionMetrics);
                while (true) {
                    LoopAction action = runIteration(ctx);
                    if (action == LoopAction.TERMINATED) {
                        return;
                    }
                    if (action == LoopAction.COMPLETE_NORMAL) {
                        break;
                    }
                }
                emitResult(engine, new Terminal.Normal(), ctx.state.turnCount(), ctx.lastStopReason,
                    loopStartTime, ctx.state.structuredOutput());
            } finally {
                TelemetryBridge.activeTime().endCliActivity(activeOpId);
                interactionSpan.end();
                profiler.finishTurn();
                sessionMetrics.endTurn();
            }
        });
    }

    private LoopContext createLoopContext(DefaultQuerySession engine,
                                          QueryParams params,
                                          long loopStartTime,
                                          HeadlessTurnProfiler profiler,
                                          SessionMetricsTracker sessionMetrics) {
        QuerySessionSpec config = engine.getConfig();
        // CLAUDE.md + currentDate context is computed once and prepended to
        // every API call via buildRequestMessages (matches production line 390).
        String claudeMdUserContext = QueryHelpers.buildClaudeMdUserContext(engine);
        String systemPrompt = this.effectiveSystemPrompt != null
            ? this.effectiveSystemPrompt
            : (params.systemPrompt() != null ? params.systemPrompt() : "");

        QueryState state = QueryState.initial();
        if (params.maxOutputTokensOverride() != null) {
            state = state.withMaxOutputTokensOverride(params.maxOutputTokensOverride());
        }
        if (state.autoCompactTracking() == null) {
            state = state.withAutoCompactTracking(AutoCompactTrackingState.initial());
        }

        boolean hasTurnModelOverride = StringUtils.isNotBlank(options.modelOverride());
        String currentModel = hasTurnModelOverride
            ? params.model() : QueryHelpers.resolveRuntimeModel(engine);

        // how many StructuredOutput calls are
        // allowed before erroring, so a model that never satisfies the Stop hook
        // cannot loop forever in JSON-schema mode.
        int maxStructuredOutputRetries = parseMaxStructuredOutputRetries();
        int initialStructuredOutputCalls = options.hasJsonSchema()
            ? MessageConstants.countToolCalls(engine.getMutableMessages(), "StructuredOutput", null)
            : 0;
        int maxTurns = params.maxTurns() != null ? params.maxTurns() : config.maxTurns();

        return new LoopContext(engine, params, loopStartTime, profiler, sessionMetrics,
            claudeMdUserContext, systemPrompt, state, hasTurnModelOverride, currentModel,
            maxStructuredOutputRetries, initialStructuredOutputCalls, maxTurns);
    }

    private LoopAction runIteration(LoopContext ctx) {
        ctx.iterationBeforeState = snapshotState(ctx);
        if (!prepareIteration(ctx)) {
            return LoopAction.TERMINATED;
        }

        ModelCallOutcome callOutcome = executeModelCall(ctx);
        StreamResult sr;
        switch (callOutcome) {
            case ModelCallOutcome.ContinueLoop _ -> {
                return LoopAction.CONTINUE;
            }
            case ModelCallOutcome.Terminated _ -> {
                return LoopAction.TERMINATED;
            }
            case ModelCallOutcome.Completed(StreamResult result) -> sr = result;
        }

        PhaseOutcome refusalOutcome = handleRefusal(ctx, sr);
        if (refusalOutcome == PhaseOutcome.CONTINUE) {
            return LoopAction.CONTINUE;
        }
        if (refusalOutcome == PhaseOutcome.TERMINATED) {
            return LoopAction.TERMINATED;
        }

        flushPendingToolUseSummary(ctx);

        AssistantMessage assistantMsg = sr.assistantMessages().isEmpty()
            ? null : sr.assistantMessages().getLast();
        if (isMaxBudgetExceededAfterTurn(ctx, assistantMsg)) {
            return LoopAction.TERMINATED;
        }

        if (!sr.toolUseBlocks().isEmpty()) {
            return handleToolUse(ctx, sr.toolUseBlocks(), assistantMsg);
        }
        if (sr.apiErrorMessage() != null) {
            return handleApiErrorMessage(ctx, sr.apiErrorMessage(), sr.turnUsage());
        }
        return handleNaturalTurnEnd(ctx);
    }

    private boolean prepareIteration(LoopContext ctx) {
        DefaultQuerySession engine = ctx.engine;
        QuerySessionSpec config = ctx.config;
        MessageCompactor compactService = ctx.compactService;

        AutoCompactTrackingState trackingAtTop = ctx.state.autoCompactTracking();
        if (trackingAtTop != null && trackingAtTop.compacted()) {
            ctx.state = ctx.state.withAutoCompactTracking(
                trackingAtTop.withTurnCounter(trackingAtTop.turnCounter() + 1));
        }
        for (SystemMessage pending : engine.drainNotifications()) {
            emit(new SDKMessage.System(pending));
        }

        if (!ctx.fallbackActive) {
            ctx.currentModel = ctx.hasTurnModelOverride
                ? ctx.params.model() : QueryHelpers.resolveRuntimeModel(engine);
        }

        if (config.maxBudgetUsd() > 0) {
            double cost = engine.getCostCalculator().calculateCost(engine.getTotalUsage());
            if (cost >= config.maxBudgetUsd()) {
                clearGoalOnUnrecoverableError(engine, "max budget exceeded");
                Terminal terminal = new Terminal.MaxBudget(cost);
                recordTraceDone(ctx, new LoopTraceObserver.EventSnapshot.BudgetExceeded(), terminal);
                emitResult(engine, terminal, null,
                    ctx.state.turnCount(), ctx.lastStopReason, ctx.loopStartTime);
                return false;
            }
        }

        emit(new SDKMessage.StreamRequestStart(ctx.currentModel, engine.getMessages().size()));

        if (compactService != null) {
            List<Message> currentMessages = engine.getMutableMessages();
            MessageCompactor.MicrocompactResult mcResult =
                compactService.microcompactMessages(currentMessages, /* liveMainThread */ true);
            List<Message> compacted = mcResult.messages();
            if (compacted != currentMessages) {
                currentMessages.clear();
                currentMessages.addAll(compacted);
            }
        }

        AutoCompactStep acStep = runAutoCompactPhase(engine, ctx.params, ctx.state, false);
        ctx.state = acStep.state();
        boolean compactionHappened = acStep.compacted();
        if (compactionHappened) {
            engine.setCompactionOccurred(true);
        }

        // 2.1.311 blocking-limit pre-check. The check is suppressed when reactive
        // compaction is available and the window comes from an explicit source
        // (settings/model.json/env), when the query source is a suppressed side
        // query, or when the plain-heron / gentle-anchor bypass applies — in all
        // of those cases the provider decides and reactive compaction recovers.
        if (!compactionHappened && compactService != null) {
            String querySource = ctx.params.querySource();
            boolean suppressedSource = CompactFeatureGate.isSuppressedQuerySource(querySource);
            if (!suppressedSource
                    && !Strings.CS.equals("compact", querySource)
                    && !Strings.CS.equals("session_memory", querySource)) {
                boolean autoCompactAndRemote =
                    compactService.isAutoCompactEnabled() && CompactFeatureGate.remoteAllowed();
                boolean autoWindowSource =
                    Strings.CS.equals("auto", compactService.getAutoCompactSource(config.model()));
                boolean skipPreempt = autoCompactAndRemote && autoWindowSource;
                if (!skipPreempt
                        && compactService.isAtBlockingLimit(
                            engine.getMutableMessages(), config.model())
                        && !(autoCompactAndRemote
                            && (canBypassBlockingPreempt(ctx)
                                || isCompactNotNeededAtBlockingLimit(ctx, acStep)))) {
                    AssistantMessage errorMessage =
                        MessageFactory.createAssistantAPIErrorMessage(
                            blockingLimitErrorContent(acStep), null, "invalid_request");
                    engine.getMutableMessages().add(errorMessage);
                    emit(new SDKMessage.Assistant(errorMessage, engine.getTotalUsage()));
                    QueryHelpers.recordTranscript(engine, errorMessage);
                    QueryHelpers.dispatchStopFailure(engine);
                    clearGoalOnUnrecoverableError(engine, "context limit reached");
                    Terminal terminal = new Terminal.PromptTooLong();
                    recordTraceDone(ctx, new LoopTraceObserver.EventSnapshot.BlockingLimitReached(), terminal);
                    emitResult(engine, terminal, null,
                        ctx.state.turnCount(), ctx.lastStopReason, ctx.loopStartTime);
                    return false;
                }
            }
        }

        if (ctx.firstTurn) {
            runFirstTurnSetup(ctx);
        }
        return true;
    }

    private void runFirstTurnSetup(LoopContext ctx) {
        DefaultQuerySession engine = ctx.engine;
        ctx.turnUserContext = ctx.claudeMdUserContext;
        if (!options.suppressInitialAttachments()) {
            collectAttachments(engine, promptText(prompt), ctx.params.querySource());
        }
        appendPendingImageMetadata(engine);
        if (pendingUserPromptHookContext != null) {
            AttachmentMessage hookContext = new AttachmentMessage(
                UUID.randomUUID().toString(), pendingUserPromptHookContext);
            engine.getMutableMessages().add(hookContext);
            QueryHelpers.recordTranscript(engine, hookContext);
            pendingUserPromptHookContext = null;
        }
        if (pendingCommandPermissions != null) {
            engine.getMutableMessages().add(pendingCommandPermissions);
            QueryHelpers.recordTranscript(engine, pendingCommandPermissions);
            pendingCommandPermissions = null;
        }
        appendAdditionalUserMessages(engine, options);
        ctx.firstTurn = false;
    }

    private PreparedCall prepareModelCall(LoopContext ctx) {
        DefaultQuerySession engine = ctx.engine;
        QuerySessionSpec config = ctx.config;
        boolean replayingFallbackRequest = ctx.fallbackRetryMessages != null;
        List<StreamingClient.StreamRequest.ToolDef> toolDefs = replayingFallbackRequest
            ? ctx.fallbackRetryToolDefs
            : resolveToolDefinitions(engine, ctx.currentModel);
        List<StreamingClient.StreamRequest.RequestMessage> requestMessages;
        if (replayingFallbackRequest) {
            requestMessages = ctx.fallbackRetryMessages;
            ctx.fallbackRetryMessages = null;
            ctx.fallbackRetryToolDefs = null;
        } else {
            List<Message> requestConversation = applyToolResultBudget(engine, config);
            requestMessages = QueryHelpers.buildRequestMessages(
                engine, requestConversation, ctx.turnUserContext,
                ctx.currentModel, List.of(), toolDefs);
        }

        String resolvedEffort = resolveAppliedEffort(engine, ctx.currentModel);
        Integer maxOutputTokensOverride = ctx.state.maxOutputTokensOverride();
        int effectiveRequestMaxTokens = maxOutputTokensOverride != null
            ? maxOutputTokensOverride : config.maxTokens();
        StreamingClient.StreamRequest request = new StreamingClient.StreamRequest(
            ctx.currentModel, config.maxTokens(), ctx.systemPrompt, requestMessages, true, toolDefs,
            options.hasJsonSchema() ? options.jsonSchema() : null, resolvedEffort, config.fallbackModel(),
            maxOutputTokensOverride, ctx.params.taskBudget(), null, null,
            config.isThinkingEnabled(), engine.getSessionId(), config.agentId(), ctx.params.skipCacheWrite(),
            ctx.params.querySource(), engine.getAbortController(), config.thinkingBudgetTokens(),
            config.fastModeController().isFastRequest(ctx.currentModel),
            config.fastModeController().failureHandler(), config.thinkingDisplay());
        return new PreparedCall(request, requestMessages, toolDefs, effectiveRequestMaxTokens);
    }

    private ModelCallOutcome executeModelCall(LoopContext ctx) {
        DefaultQuerySession engine = ctx.engine;
        ctx.sessionMetrics.beginStep();

        PreparedCall call = prepareModelCall(ctx);
        long apiStartMs = System.currentTimeMillis();
        if (ctx.apiRetryChainStartMs == null) ctx.apiRetryChainStartMs = apiStartMs;
        ctx.profiler.checkpoint("api_request_sent");
        engine.markQueryRequestStarted();
        long requestHandshakeStartNanos = System.nanoTime();
        String headerSha256 = cacheTrajectoryHeader(ctx.systemPrompt, call.toolDefs());
        LlmRequestTraceCollector traceCollector = new LlmRequestTraceCollector(apiStartMs);
        long traceTurn = ctx.sessionMetrics.currentTurn();
        long traceStep = ctx.sessionMetrics.currentStep();
        TelemetrySpan llmSpan = QueryOtelInstrumentation.startLlmRequestSpan(
            engine, ctx.currentModel, ctx.params.querySource(),
            call.request().fastMode(), call.request().effort());
        try {
            return executeModelCallWithSpan(
                ctx, call, apiStartMs, requestHandshakeStartNanos, headerSha256,
                traceCollector, traceTurn, traceStep, llmSpan);
        } finally {
            llmSpan.end();
        }
    }

    private ModelCallOutcome executeModelCallWithSpan(
            LoopContext ctx,
            PreparedCall call,
            long apiStartMs,
            long requestHandshakeStartNanos,
            String headerSha256,
            LlmRequestTraceCollector traceCollector,
            long traceTurn,
            long traceStep,
            TelemetrySpan llmSpan) {
        DefaultQuerySession engine = ctx.engine;
        QuerySessionSpec config = ctx.config;

        Iterator<StreamingClient.StreamingEvent> stream;
        try (TelemetrySpan.Scope _ = llmSpan.makeCurrent()) {
            stream = LlmRequestTraceCollector.observe(
                traceCollector, () -> ctx.params.deps().callModel(call.request()));
            if (!firstRequestLatencyLogged) {
                firstRequestLatencyLogged = true;
                long responseHeadersMs =
                    (System.nanoTime() - requestHandshakeStartNanos) / 1_000_000L;
                log.debug("[QUERY_LATENCY] request_ready_ms={} response_headers_ms={} messages={} tools={}",
                    engine.getQueryTimeToRequestMs(), responseHeadersMs,
                    call.requestMessages().size(), call.toolDefs().size());
            }
        } catch (FallbackTriggeredError fte) {
            QueryOtelInstrumentation.finishLlmRequestError(
                llmSpan, engine, ctx.currentModel, fte,
                System.currentTimeMillis() - apiStartMs, traceCollector,
                call.request().fastMode(), ctx.params.querySource(), call.request().effort());
            recordLlmTrace(engine, traceCollector, traceTurn, traceStep, "assistant",
                ctx.currentModel, headerSha256, "failed", fte);
            String fallback = !ctx.fallbackActive
                ? QueryHelpers.handleFallback(engine, fte, this::emit) : null;
            if (fallback != null) {
                activateModelFallback(ctx, fallback, call.requestMessages(), call.toolDefs());
                recordTraceNext(ctx, new LoopTraceObserver.EventSnapshot.ModelFallbackAttempt(true));
                return new ModelCallOutcome.ContinueLoop();
            }
            log.warn("[QUERY] Model request fallback failed [sessionId={}, model={}, "
                    + "querySource={}, agentId={}, failureType={}]",
                engine.getSessionId(), ctx.currentModel, ctx.params.querySource(),
                config.agentId(), fte.getClass().getName(),
                ErrorUtils.redactedForLogging(fte));
            emit(SDKMessage.error(fte));
            QueryHelpers.dispatchStopFailure(engine);
            Terminal terminal = new Terminal.StreamError(fte.getMessage(), fte);
            recordTraceDone(ctx, new LoopTraceObserver.EventSnapshot.ModelFallbackAttempt(false), terminal);
            emitResult(engine, terminal, fte,
                ctx.state.turnCount(), ctx.lastStopReason, ctx.loopStartTime);
            return new ModelCallOutcome.Terminated();
        } catch (Exception e) {
            QueryOtelInstrumentation.finishLlmRequestError(
                llmSpan, engine, ctx.currentModel, e,
                System.currentTimeMillis() - apiStartMs, traceCollector,
                call.request().fastMode(), ctx.params.querySource(), call.request().effort());
            return handleRequestException(ctx, e, traceCollector, traceTurn, traceStep, headerSha256);
        }

        StreamResult sr;
        try (TelemetrySpan.Scope _ = llmSpan.makeCurrent()) {
            sr = consumeStream(stream, engine, ctx.lastStopReason, ctx.lastError,
                call.effectiveRequestMaxTokens(), !ctx.fallbackActive, apiStartMs);
        }
        if (sr.fallbackModel() != null) {
            llmSpan.end();
            activateModelFallback(ctx, sr.fallbackModel(), call.requestMessages(), call.toolDefs());
            recordTraceNext(ctx, new LoopTraceObserver.EventSnapshot.ModelFallbackAttempt(true));
            return new ModelCallOutcome.ContinueLoop();
        }

        ctx.lastError = sr.lastError();
        ctx.lastStopReason = sr.lastStopReason();
        if (sr.streamError()) {
            QueryOtelInstrumentation.finishLlmRequestError(
                llmSpan, engine, ctx.currentModel, ctx.lastError,
                System.currentTimeMillis() - apiStartMs, traceCollector,
                call.request().fastMode(), ctx.params.querySource(), call.request().effort());
            return handleStreamError(ctx, traceCollector, traceTurn, traceStep, headerSha256);
        }

        recordTurnCompletion(ctx, stream, sr, apiStartMs, traceCollector, traceTurn, traceStep,
            headerSha256, llmSpan, call.request().fastMode(), call.request().effort());

        if (sr.abortedDuringStream() || engine.getAbortController().isAborted()) {
            for (AssistantMessage message : sr.assistantMessages()) {
                QueryHelpers.synthesizeMissingToolResults(
                    engine, message, "Interrupted by user", this::emit);
            }
            int resultTurns = emitVisibleInterruption(
                engine, ctx.state.turnCount(), false);
            Terminal terminal = new Terminal.Aborted("aborted_streaming");
            recordTraceDone(ctx, new LoopTraceObserver.EventSnapshot.Aborted(), terminal);
            emitResult(engine, terminal, null,
                resultTurns, ctx.lastStopReason, ctx.loopStartTime);
            return new ModelCallOutcome.Terminated();
        }

        return new ModelCallOutcome.Completed(sr);
    }

    private void activateModelFallback(LoopContext ctx,
                                       String fallbackModel,
                                       List<StreamingClient.StreamRequest.RequestMessage> requestMessages,
                                       List<StreamingClient.StreamRequest.ToolDef> toolDefs) {
        ctx.fallbackRetryMessages = List.copyOf(requestMessages);
        ctx.fallbackRetryToolDefs = List.copyOf(toolDefs);
        ctx.currentModel = fallbackModel;
        ctx.fallbackActive = true;
        ctx.state = ctx.state.withTransition(new Continue.ModelFallback());
        stripSignatureBlocksIfThinking(ctx.engine, ctx.config);
    }

    private static void stripSignatureBlocksIfThinking(DefaultQuerySession engine, QuerySessionSpec config) {
        if (config.isThinkingEnabled()) {
            List<Message> stripped = MessageConstants.stripSignatureBlocks(engine.getMutableMessages());
            engine.getMutableMessages().clear();
            engine.getMutableMessages().addAll(stripped);
        }
    }

    private ModelCallOutcome handleRequestException(LoopContext ctx,
                                                    Exception e,
                                                    LlmRequestTraceCollector traceCollector,
                                                    long traceTurn,
                                                    long traceStep,
                                                    String headerSha256) {
        DefaultQuerySession engine = ctx.engine;
        if (engine.getAbortController().isAborted()) {
            recordLlmTrace(engine, traceCollector, traceTurn, traceStep, "assistant",
                ctx.currentModel, headerSha256, "aborted", null);
            int resultTurns = emitVisibleInterruption(engine, ctx.state.turnCount(), false);
            Terminal terminal = new Terminal.Aborted("aborted_streaming");
            recordTraceDone(ctx, new LoopTraceObserver.EventSnapshot.Aborted(), terminal);
            emitResult(engine, terminal, null,
                resultTurns, ctx.lastStopReason, ctx.loopStartTime);
            return new ModelCallOutcome.Terminated();
        }
        recordLlmTrace(engine, traceCollector, traceTurn, traceStep, "assistant",
            ctx.currentModel, headerSha256, "failed", e);
        ModelCallOutcome reactive = tryReactiveCompact(ctx, e);
        if (reactive != null) {
            return reactive;
        }
        log.warn("[QUERY] Model request failed [sessionId={}, model={}, querySource={}, "
                + "agentId={}, failureType={}]",
            engine.getSessionId(), ctx.currentModel, ctx.params.querySource(),
            ctx.config.agentId(), e.getClass().getName(),
            ErrorUtils.redactedForLogging(e));
        maybeInjectTooLargeApiError(engine, e);
        emit(SDKMessage.error(e));
        QueryHelpers.dispatchStopFailure(engine);
        clearGoalOnUnrecoverableError(engine,
            isPromptTooLong(e) ? "context limit reached" : "API error");
        Terminal terminal = new Terminal.StreamError(e.getMessage(), e);
        recordTraceDone(ctx, new LoopTraceObserver.EventSnapshot.StreamError(), terminal);
        emitResult(engine, terminal, e,
            ctx.state.turnCount(), ctx.lastStopReason, ctx.loopStartTime);
        return new ModelCallOutcome.Terminated();
    }

    private ModelCallOutcome handleStreamError(LoopContext ctx,
                                               LlmRequestTraceCollector traceCollector,
                                               long traceTurn,
                                               long traceStep,
                                               String headerSha256) {
        DefaultQuerySession engine = ctx.engine;
        Exception error = ctx.lastError;
        recordLlmTrace(engine, traceCollector, traceTurn, traceStep, "assistant",
            ctx.currentModel, headerSha256, "failed", error);
        ModelCallOutcome reactive = tryReactiveCompact(ctx, error);
        if (reactive != null) {
            return reactive;
        }
        log.warn("[QUERY] Model stream failed [sessionId={}, model={}, querySource={}, "
                + "agentId={}, failureType={}]",
            engine.getSessionId(), ctx.currentModel, ctx.params.querySource(),
            ctx.config.agentId(), error.getClass().getName(),
            ErrorUtils.redactedForLogging(error));
        maybeInjectTooLargeApiError(engine, error);
        QueryHelpers.dispatchStopFailure(engine);
        clearGoalOnUnrecoverableError(engine,
            isPromptTooLong(error) ? "context limit reached" : "API error");
        Terminal terminal = new Terminal.StreamError(error.getMessage(), error);
        recordTraceDone(ctx, new LoopTraceObserver.EventSnapshot.StreamError(), terminal);
        emitResult(engine, terminal, error,
            ctx.state.turnCount(), ctx.lastStopReason, ctx.loopStartTime);
        return new ModelCallOutcome.Terminated();
    }

    private ModelCallOutcome tryReactiveCompact(LoopContext ctx, Exception error) {
        if (!isPromptTooLong(error)
                || ctx.compactService == null
                || !ctx.compactService.isReactiveCompactEnabled()) {
            return null;
        }
            if (ctx.hasAttemptedReactiveCompact) {
                recordTraceDone(ctx, new LoopTraceObserver.EventSnapshot.ReactiveCompactAttempt(false),
                    new Terminal.StreamError("Automatic compaction failed", error));
                emitAutomaticCompactionFailure(ctx.engine, ctx.state, ctx.lastStopReason,
                    ctx.loopStartTime, error);
                return new ModelCallOutcome.Terminated();
            }
            // 2.1.311 A3n: reactive compaction is eligible only while auto-compact
            // (and its remote gate) is enabled and the query source is not excluded
            // (compact / suppressed side queries / session_memory).
            String querySource = ctx.params.querySource();
            if (!ctx.compactService.isAutoCompactEnabled()
                    || !CompactFeatureGate.remoteAllowed()
                    || CompactFeatureGate.isCompactQuerySource(querySource)
                    || CompactFeatureGate.isSuppressedQuerySource(querySource)) {
                recordTraceDone(ctx, new LoopTraceObserver.EventSnapshot.ReactiveCompactAttempt(false),
                    new Terminal.StreamError("Automatic compaction failed", error));
                emitAutomaticCompactionFailure(ctx.engine, ctx.state, ctx.lastStopReason,
                    ctx.loopStartTime, error);
                return new ModelCallOutcome.Terminated();
            }
            long[] counts = parsePromptTooLongCounts(error.getMessage());
            String thinkingType = ctx.config.isThinkingEnabled()
                ? (ctx.config.thinkingBudgetTokens() == null ? "adaptive" : "enabled")
                : "disabled";
            MessageCompactor.ReactiveCompactContext reactiveContext =
                new MessageCompactor.ReactiveCompactContext(
                    counts != null ? counts[0] : null,
                    counts != null ? counts[1] : null,
                    ctx.systemPrompt,
                    thinkingType);
            AutoCompactStep recovery = runAutoCompactPhase(
                ctx.engine, ctx.params, ctx.state, true, reactiveContext);
        ctx.state = recovery.state();
        if (recovery.compacted()) {
            ctx.apiRetryChainStartMs = null;
            ctx.hasAttemptedReactiveCompact = true;
            ctx.engine.setCompactionOccurred(true);
            ctx.state = ctx.state.withTransition(new Continue.PromptTooLongRecovery());
            recordTraceNext(ctx, new LoopTraceObserver.EventSnapshot.ReactiveCompactAttempt(true));
            return new ModelCallOutcome.ContinueLoop();
        }
        recordTraceDone(ctx, new LoopTraceObserver.EventSnapshot.ReactiveCompactAttempt(false),
            new Terminal.StreamError("Automatic compaction failed", error));
        emitAutomaticCompactionFailure(ctx.engine, ctx.state, ctx.lastStopReason,
            ctx.loopStartTime, error);
        return new ModelCallOutcome.Terminated();
    }

    private void recordTurnCompletion(LoopContext ctx,
                                      Iterator<StreamingClient.StreamingEvent> stream,
                                      StreamResult sr,
                                      long apiStartMs,
                                      LlmRequestTraceCollector traceCollector,
                                      long traceTurn,
                                      long traceStep,
                                      String headerSha256,
                                      TelemetrySpan llmSpan,
                                      boolean fastMode,
                                      String effort) {
        DefaultQuerySession engine = ctx.engine;
        Usage turnUsage = sr.turnUsage();
        queryUsage = queryUsage.add(turnUsage);
        engine.setTotalUsage(engine.getTotalUsage().add(turnUsage));
        engine.getTurnTokenBudget().addOutputTokens(turnUsage.outputTokens());
        long apiCompletedMs = System.currentTimeMillis();
        long finalAttemptStartMs = stream instanceof StreamingClient.TimedStreamingIterator timed
            && timed.lastAttemptStartMs() > 0L
                ? timed.lastAttemptStartMs() : apiStartMs;
        long totalDurationMs = apiCompletedMs - ctx.apiRetryChainStartMs;
        SessionCostState.get().recordApiRequest(
            ctx.currentModel, turnUsage,
            totalDurationMs,
            apiCompletedMs - finalAttemptStartMs);
        ctx.apiRetryChainStartMs = null;
        ctx.sessionMetrics.usage(turnUsage);
        if (!sr.assistantMessages().isEmpty()) ctx.sessionMetrics.assistantMessage();

        AssistantMessage assistantMsg = sr.assistantMessages().isEmpty()
            ? null : sr.assistantMessages().getLast();
        String respondedModel = assistantMsg != null && assistantMsg.message() != null
            && StringUtils.isNotBlank(assistantMsg.message().model())
                ? assistantMsg.message().model()
                : ctx.currentModel;
        QueryOtelInstrumentation.finishLlmRequestSuccess(
            llmSpan, engine, respondedModel, turnUsage, totalDurationMs, sr.ttftMs(),
            sr.requestId(), traceCollector, fastMode, ctx.params.querySource(), effort,
            sr.assistantMessages(), sr.lastStopReason(), !sr.toolUseBlocks().isEmpty());
        recordLlmTrace(engine, traceCollector, traceTurn, traceStep, "assistant",
            respondedModel, headerSha256,
            (sr.abortedDuringStream() || engine.getAbortController().isAborted())
                ? "aborted" : "completed",
            null);
    }

    private PhaseOutcome handleRefusal(LoopContext ctx, StreamResult sr) {
        if (!Strings.CS.equals("refusal", ctx.lastStopReason)) {
            return PhaseOutcome.PROCEED;
        }
        QueryOtelInstrumentation.emitApiRefusal(
            ctx.engine, ctx.currentModel, sr.requestId(),
            ctx.config.fastModeController().isFastRequest(ctx.currentModel),
            ctx.params.querySource(), resolveAppliedEffort(ctx.engine, ctx.currentModel), sr.stopDetails());
        DefaultQuerySession engine = ctx.engine;
        QuerySessionSpec config = ctx.config;
        boolean firstPartyLike =
            ApiProviderScope.usesFirstPartyModelIds(config.llmClient().provider());
        RefusalFallbackTarget.Inputs targetInputs = new RefusalFallbackTarget.Inputs(
            firstPartyLike, SubprocessEnvironment::get, config::isModelAllowed);
        String refusalTarget = !ctx.fallbackActive
            ? RefusalFallbackTarget.resolve(ctx.currentModel, targetInputs) : null;
        if (refusalTarget == null) {
            // Nothing to offer, so nothing to ask about.
            if (config.agentId() == null) {
                announceNoRefusalFallback(engine, ctx.params, ctx.currentModel,
                    sr.stopDetails(), sr.requestId());
            }
            emitRefusalError(engine, ctx.currentModel, sr.stopDetails(), sr.requestId(),
                sr.turnUsage(), RefusalFallbackTarget.exists(ctx.currentModel, targetInputs),
                firstPartyLike);
            return PhaseOutcome.PROCEED;
        }
        if (!RefusalFallbackFeature.enabled(SubprocessEnvironment::get)) {
            // A target existed but CLAUDE_CODE_DISABLE_REFUSAL_FALLBACK is set.
            return PhaseOutcome.PROCEED;
        }
        RefusalFallbackDecision.Choice choice = refusalChoice(
            engine, ctx.currentModel, refusalTarget,
            sr.stopDetails() == null ? null : sr.stopDetails().category(),
            firstPartyLike);
        if (choice == RefusalFallbackDecision.Choice.RETRY_FALLBACK) {
            List<Message> withdrawn = retraction.retractAll(engine, this::emit);
            String refusedModel = ctx.currentModel;
            ctx.currentModel = refusalTarget;
            ctx.fallbackActive = true;
            ctx.state = ctx.state.withTransition(new Continue.RefusalFallback());
            if (config.agentId() == null && !ctx.hasTurnModelOverride) {
                config.activateRefusalFallback(refusalTarget);
            }
            stripSignatureBlocksIfThinking(engine, config);
            if (config.agentId() == null) {
                announceRefusalFallback(engine, ctx.params, refusedModel,
                    refusalTarget, sr.stopDetails(), sr.requestId(), withdrawn);
            }
            recordTraceNext(ctx, new LoopTraceObserver.EventSnapshot.RefusalFallbackRetry());
            return PhaseOutcome.CONTINUE;
        }
        // The user was asked and declined the switch.
        retraction.retractAll(engine, this::emit);
        if (choice == RefusalFallbackDecision.Choice.EDIT_PROMPT) {
            engine.getAbortController().abort(REFUSAL_FALLBACK_EDIT);
        } else if (!engine.getAbortController().isAborted()) {
            emitRefusalError(engine, ctx.currentModel, sr.stopDetails(), sr.requestId(),
                sr.turnUsage(), RefusalFallbackTarget.exists(ctx.currentModel, targetInputs),
                firstPartyLike);
        }
        if (engine.getAbortController().isAborted()) {
            int resultTurns = emitVisibleInterruption(engine, ctx.state.turnCount(), false);
            Terminal terminal = new Terminal.Aborted("aborted_streaming");
            recordTraceDone(ctx, new LoopTraceObserver.EventSnapshot.Aborted(), terminal);
            emitResult(engine, terminal, null,
                resultTurns, ctx.lastStopReason, ctx.loopStartTime);
            return PhaseOutcome.TERMINATED;
        }
        return PhaseOutcome.PROCEED;
    }

    private void flushPendingToolUseSummary(LoopContext ctx) {
        if (ctx.state.pendingToolUseSummary() == null) {
            return;
        }
        ToolUseSummaryMessage pendingSummary = ctx.state.pendingToolUseSummary().join();
        if (pendingSummary != null) {
            emit(new SDKMessage.ToolUseSummary(
                pendingSummary.summary(), pendingSummary.precedingToolUseIds()));
        }
        ctx.state = ctx.state.withPendingToolUseSummary(null);
    }

    private boolean isMaxBudgetExceededAfterTurn(LoopContext ctx, AssistantMessage assistantMsg) {
        if (ctx.config.maxBudgetUsd() <= 0) {
            return false;
        }
        double cost = ctx.engine.getCostCalculator().calculateCost(ctx.engine.getTotalUsage());
        if (cost < ctx.config.maxBudgetUsd()) {
            return false;
        }
        QueryHelpers.synthesizeMissingToolResults(ctx.engine, assistantMsg,
            "Budget exceeded at " + FormatUtils.formatCost(cost), this::emit);
        Terminal terminal = new Terminal.MaxBudget(cost);
        recordTraceDone(ctx, new LoopTraceObserver.EventSnapshot.BudgetExceeded(), terminal);
        emitResult(ctx.engine, terminal, null,
            ctx.state.turnCount(), ctx.lastStopReason, ctx.loopStartTime);
        return true;
    }

    private LoopAction handleToolUse(LoopContext ctx,
                                     List<ContentBlock> toolUseBlocks,
                                     AssistantMessage assistantMsg) {
        DefaultQuerySession engine = ctx.engine;
        int messagesBeforeTools = engine.getMutableMessages().size();
        ToolRunner.RunOutcome outcome = toolRunner.run(
            toolUseBlocks, engine, options.hasJsonSchema(),
            ctx.state.turnCount(), this::emitToolFrame,
            assistantMsg != null ? assistantMsg.uuid() : null,
            engine.interruptibleToolTracker());

        if (engine.getAbortController().isAborted()) {
            int afterToolResultTurns = ctx.state.turnCount() + 1;
            int resultTurns = emitVisibleInterruption(engine, afterToolResultTurns, true);
            if (ctx.maxTurns > 0 && ctx.loopTurns + 1 > ctx.maxTurns) {
                emit(new SDKMessage.Attachment("max_turns_reached",
                    "Reached max turns (" + ctx.maxTurns + ")", null));
            }
            Terminal terminal = new Terminal.Aborted("aborted_tools");
            recordTraceDone(ctx, new LoopTraceObserver.EventSnapshot.Aborted(), terminal);
            emitResult(engine, terminal, null,
                resultTurns, ctx.lastStopReason, ctx.loopStartTime);
            return LoopAction.TERMINATED;
        }

        if (outcome.preventContinuation()) {
            Terminal terminal = new Terminal.HookStopped(outcome.stopReason());
            recordTraceDone(ctx,
                new LoopTraceObserver.EventSnapshot.ToolUse(toolUseBlocks.size(), true, false, 0),
                terminal);
            emitResult(engine, terminal, null,
                ctx.state.turnCount(), ctx.lastStopReason, ctx.loopStartTime);
            return LoopAction.TERMINATED;
        }

        boolean producedStructuredOutput = outcome.structuredOutput() != null;
        if (producedStructuredOutput) {
            ctx.state = ctx.state.withStructuredOutput(outcome.structuredOutput());
        }

        int callsThisQuery = 0;
        // StructuredOutput calls made during this query are capped only
        // while no valid payload has been accepted. The released runtime
        // permits the final allowed attempt itself to succeed.
        if (options.hasJsonSchema()) {
            int currentCalls = MessageConstants.countToolCalls(
                engine.getMutableMessages(), "StructuredOutput", null);
            callsThisQuery = currentCalls - ctx.initialStructuredOutputCalls;
            if (ctx.state.structuredOutput() == null
                    && callsThisQuery >= ctx.maxStructuredOutputRetries) {
                Terminal terminal = new Terminal.MaxStructuredOutputRetries(callsThisQuery);
                recordTraceDone(ctx,
                    new LoopTraceObserver.EventSnapshot.ToolUse(
                        toolUseBlocks.size(), false, producedStructuredOutput, callsThisQuery),
                    terminal);
                emitResult(engine, terminal,
                    new RuntimeException("Failed to provide valid structured output after "
                        + ctx.maxStructuredOutputRetries + " attempts"),
                    ctx.state.turnCount(), ctx.lastStopReason, ctx.loopStartTime);
                return LoopAction.TERMINATED;
            }
        }

        ctx.state = ctx.state.withPendingToolUseSummary(
            maybeStartToolUseSummary(ctx, toolUseBlocks, assistantMsg));

        QueryHelpers.drainQueuedCommands(engine, this::emit);
        collectAttachments(engine, null, ctx.params.querySource());

        int yieldedUserMessages = (int) engine.getMutableMessages().subList(
            messagesBeforeTools, engine.getMutableMessages().size()).stream()
            .filter(UserMessage.class::isInstance)
            .count();
        int nextTurnCount = ctx.state.turnCount() + yieldedUserMessages;
        int nextLoopTurns = ctx.loopTurns + 1;
        LoopTraceObserver.EventSnapshot toolEvent = new LoopTraceObserver.EventSnapshot.ToolUse(
            toolUseBlocks.size(), false, producedStructuredOutput, callsThisQuery);
        if (isMaxTurnsExceeded(ctx, nextLoopTurns)) {
            recordTraceDone(ctx, toolEvent, new Terminal.MaxTurns(nextLoopTurns));
            return LoopAction.TERMINATED;
        }
        ctx.loopTurns = nextLoopTurns;
        ctx.stopHookBlockingCount = 0;
        ctx.state = ctx.state.withTurnCount(nextTurnCount)
            .withMaxOutputTokensRecoveryCount(0)
            .withMaxOutputTokensOverride(null)
            .withTransition(new Continue.ToolUse(toolUseBlocks.size()));
        recordTraceNext(ctx, toolEvent);
        ctx.sessionMetrics.endStep();
        return LoopAction.CONTINUE;
    }

    private CompletableFuture<ToolUseSummaryMessage> maybeStartToolUseSummary(
            LoopContext ctx, List<ContentBlock> toolUseBlocks, AssistantMessage assistantMsg) {
        QuerySessionSpec config = ctx.config;
        DefaultQuerySession engine = ctx.engine;
        if (!QueryHelpers.shouldFireToolUseSummary(config.toolBatchSummarizer(), config.agentId(),
                engine.getAbortController().isAborted(), SubprocessEnvironment::get)) {
            return null;
        }
        List<ToolCallInfo> toolCallInfo = QueryHelpers.buildToolCallInfo(toolUseBlocks, engine);
        List<String> toolUseIds = toolUseBlocks.stream()
            .filter(ToolUseBlock.class::isInstance)
            .map(b -> ((ToolUseBlock) b).id())
            .toList();
        String lastAssistantText = QueryHelpers.extractLastAssistantText(assistantMsg);
        boolean nonInteractive = config.promptRuntimeSupplier() != null
            && config.promptRuntimeSupplier().get().isNonInteractiveSession();
        return config.toolBatchSummarizer()
            .summarizeAsync(toolCallInfo, lastAssistantText, nonInteractive)
            .thenApply(summary -> (StringUtils.isBlank(summary))
                ? null
                : new ToolUseSummaryMessage(UUID.randomUUID().toString(), summary, toolUseIds))
            .exceptionally(_ -> null);
    }

    private LoopAction handleApiErrorMessage(LoopContext ctx,
                                             AssistantMessage apiErrorMessage,
                                             Usage turnUsage) {
        DefaultQuerySession engine = ctx.engine;
        QuerySessionSpec config = ctx.config;
        String slotEnv = SubprocessEnvironment.get("CLAUDE_CODE_MAX_OUTPUT_TOKENS");
        boolean canEscalate = config.featureFlags()
            .isEnabled(FeatureFlag.MAX_OUTPUT_TOKENS_SLOT)
            && ctx.state.maxOutputTokensOverride() == null
            && ctx.params.maxOutputTokensOverride() == null
            && !config.maxTokensExplicit()
            && StringUtils.isBlank(slotEnv);

        if (canEscalate) {
            ctx.state = ctx.state.withMaxOutputTokensOverride(64_000)
                .withPendingToolUseSummary(null)
                .withTransition(new Continue.MaxOutputTokensEscalate());
            recordTraceNext(ctx, new LoopTraceObserver.EventSnapshot.ApiMaxOutputTokens());
            ctx.sessionMetrics.endStep();
            return LoopAction.CONTINUE;
        }

        if (ctx.state.maxOutputTokensRecoveryCount() < MAX_OUTPUT_TOKENS_RECOVERY_LIMIT) {
            int attempt = ctx.state.maxOutputTokensRecoveryCount() + 1;
            UserMessage recoveryMsg = new UserMessage(
                UUID.randomUUID().toString(),
                MessageContent.ofText(
                    "Output token limit hit. Resume directly — no apology, no recap of what you were doing. "
                        + "Pick up mid-thought if that is where the cut happened. Break remaining work into smaller pieces."),
                true, false, null, MessageOrigin.USER, null, Instant.now(), null, null,
                engine.getSessionId(), null);
            engine.getMutableMessages().add(recoveryMsg);
            QueryHelpers.recordTranscript(engine, recoveryMsg);
            ctx.state = ctx.state.withMaxOutputTokensRecoveryCount(attempt)
                .withMaxOutputTokensOverride(null)
                .withPendingToolUseSummary(null)
                .withTransition(new Continue.MaxOutputTokensRecovery(attempt));
            recordTraceNext(ctx, new LoopTraceObserver.EventSnapshot.ApiMaxOutputTokens());
            ctx.sessionMetrics.endStep();
            return LoopAction.CONTINUE;
        }

        // Recovery exhausted — surface the withheld API error once and take
        // the StopFailure path.
        engine.getMutableMessages().add(apiErrorMessage);
        emit(new SDKMessage.Assistant(apiErrorMessage, turnUsage));
        QueryHelpers.recordTranscript(engine, apiErrorMessage);
        QueryHelpers.dispatchStopFailure(engine,
            apiErrorMessage.error() != null
                ? apiErrorMessage.error() : "max_output_tokens");
        clearGoalOnUnrecoverableError(engine, "output token limit reached");
        Terminal terminal = new Terminal.Normal();
        recordTraceDone(ctx, new LoopTraceObserver.EventSnapshot.ApiMaxOutputTokens(), terminal);
        emitResult(engine, terminal, null, ctx.state.turnCount(),
            ctx.lastStopReason, ctx.loopStartTime);
        return LoopAction.TERMINATED;
    }

    private LoopAction handleNaturalTurnEnd(LoopContext ctx) {
        DefaultQuerySession engine = ctx.engine;
        QuerySessionSpec config = ctx.config;

        // Stop hooks run on EVERY natural turn end.
        List<String> stopBlockingErrors = new ArrayList<>();
        String stopHookAdditionalContext = null;
        HookDispatcher stopHooks = engine.getHookDispatcher();
        if (stopHooks != null) {
            emit(new SDKMessage.StreamEvent("stop_hook_run_start", "Stop"));
            HookDispatcher.HookOutcome stopOutcome =
                stopHooks.dispatchStopWithOutcome(SDKMessage.Result.SUCCESS,
                    Boolean.TRUE.equals(ctx.state.stopHookActive()));
            emit(new SDKMessage.StreamEvent("stop_hook_run_done", ""));
            persistHookMessages(engine, stopHooks.consumeHookMessages());
            stopHooks.consumeGoalTransition()
                .ifPresent(transition -> persistGoalTransition(engine, transition));
            if (stopOutcome.preventContinuation()) {
                if (StringUtils.isBlank(config.agentId()) && stopHooks.activeGoal().isPresent()) {
                    emit(new SDKMessage.System(new SystemMessage(
                        UUID.randomUUID().toString(), "informational", "notice",
                        "Goal paused · a hook ended the turn · send a message to continue")));
                }
                Terminal terminal = new Terminal.StopHookPrevented(stopOutcome.stopReason());
                recordTraceDone(ctx, new LoopTraceObserver.EventSnapshot.NaturalEndTurn(true, false), terminal);
                emitResult(engine, terminal,
                    ctx.state.turnCount(), ctx.lastStopReason, ctx.loopStartTime,
                    ctx.state.structuredOutput());
                return LoopAction.TERMINATED;
            }
            if (stopOutcome.hasBlockingErrors()) {
                stopBlockingErrors.addAll(stopOutcome.blockingErrors());
            }
            if (stopOutcome.hasAdditionalContext()) {
                stopHookAdditionalContext = stopOutcome.additionalContext();
            }
        }

        // 2.1.311 single-bounce StructuredOutput completion enforcement ([structured-output-enforce]).
        boolean enforceStructuredOutput = options.hasJsonSchema()
            && !Strings.CS.equals("auxiliary", ctx.params.querySource())
            && !MessageConstants.hasSuccessfulToolCall(engine.getMutableMessages(), "StructuredOutput")
            && !hasStructuredOutputEnforcementSinceLastUserPrompt(engine.getMutableMessages());

        boolean shouldReenter = !stopBlockingErrors.isEmpty()
            || enforceStructuredOutput
            || stopHookAdditionalContext != null;
        if (shouldReenter) {
            return handleStopHookBlocking(
                ctx, stopBlockingErrors, enforceStructuredOutput, stopHookAdditionalContext);
        }

        if (config.agentId() == null) {
            saveCacheSafeForkRequest(ctx);
            if (config.memoryExtractor() != null) {
                config.memoryExtractor().extractAsync(engine.getMutableMessages(), engine);
            }
            if (config.autoDreamEngine() != null) {
                config.autoDreamEngine().maybeRunAutoDream(engine);
            }
        }
        recordTraceDone(ctx, new LoopTraceObserver.EventSnapshot.NaturalEndTurn(false, false),
            new Terminal.Normal());
        return LoopAction.COMPLETE_NORMAL;
    }

    private static final String STRUCTURED_OUTPUT_ENFORCE_SENTINEL = "[structured-output-enforce]";

    private static boolean hasStructuredOutputEnforcementSinceLastUserPrompt(List<Message> messages) {
        for (int i = messages.size() - 1; i >= 0; i--) {
            Message m = messages.get(i);
            if (!(m instanceof UserMessage user)) {
                continue;
            }
            MessageContent content = user.message();
            if (!user.isMeta()) {
                boolean hasToolResult = content != null
                    && content.blocks() != null
                    && content.blocks().stream().anyMatch(ToolResultBlock.class::isInstance);
                if (!hasToolResult) {
                    return false;
                }
                continue;
            }
            if (content != null) {
                if (Strings.CS.contains(content.text(), STRUCTURED_OUTPUT_ENFORCE_SENTINEL)) {
                    return true;
                }
                if (content.blocks() != null) {
                    for (ContentBlock block : content.blocks()) {
                        if (block instanceof TextBlock(var text)
                                && Strings.CS.contains(text, STRUCTURED_OUTPUT_ENFORCE_SENTINEL)) {
                            return true;
                        }
                    }
                }
            }
        }
        return false;
    }

    private void clearGoalOnUnrecoverableError(DefaultQuerySession engine, String reasonLabel) {
        HookDispatcher hooks = engine.getHookDispatcher();
        if (hooks == null || StringUtils.isNotBlank(engine.getConfig().agentId())) {
            return;
        }
        if (hooks.activeGoal().isEmpty()) {
            return;
        }
        String cleared = hooks.clearGoal();
        if (StringUtils.isBlank(cleared)) {
            return;
        }
        GoalStatusAttachment sentinel = GoalStatusAttachment.sentinel(true, cleared);
        AttachmentMessage sentinelMsg = new AttachmentMessage(UUID.randomUUID().toString(), sentinel);
        engine.appendTranscriptMessage(sentinelMsg);
        try {
            emit(new SDKMessage.Attachment("goal_status",
                JsonUtils.getMapper().writeValueAsString(sentinel), null));
        } catch (Exception _) {
            emit(new SDKMessage.Attachment("goal_status", cleared, null));
        }
        String preview = cleared.length() > 80 ? cleared.substring(0, 79) + "…" : cleared;
        emit(new SDKMessage.System(new SystemMessage(
            UUID.randomUUID().toString(), "informational", "warning",
            "Goal cleared after an unrecoverable error (" + reasonLabel + "): \""
                + preview + "\". Run /goal again to continue.")));
    }

    private LoopAction handleStopHookBlocking(LoopContext ctx,
                                              List<String> stopBlockingErrors,
                                              boolean enforceStructuredOutput,
                                              String stopHookAdditionalContext) {
        LoopTraceObserver.EventSnapshot endEvent =
            new LoopTraceObserver.EventSnapshot.NaturalEndTurn(false, true);
        int nextLoopTurns = ctx.loopTurns + 1;
        if (isMaxTurnsExceeded(ctx, nextLoopTurns)) {
            recordTraceDone(ctx, endEvent, new Terminal.MaxTurns(nextLoopTurns));
            return LoopAction.TERMINATED;
        }
        int nextBlockingCount = ctx.stopHookBlockingCount + 1;
        int blockCap = parseStopHookBlockCap();
        if (blockCap > 0 && nextBlockingCount > blockCap) {
            emit(new SDKMessage.System(new SystemMessage(
                UUID.randomUUID().toString(), "informational", "warning",
                "A hook blocked the turn from ending " + nextBlockingCount
                    + " consecutive times — overriding and ending turn. "
                    + "For Stop/SubagentStop hooks, check stop_hook_active in"
                    + " the input and return success while it's true. Set"
                    + " CLAUDE_CODE_STOP_HOOK_BLOCK_CAP to raise this limit.")));
            HookDispatcher hooks = ctx.engine.getHookDispatcher();
            if (hooks != null && StringUtils.isBlank(ctx.config.agentId())
                    && hooks.activeGoal().isPresent()) {
                emit(new SDKMessage.System(new SystemMessage(
                    UUID.randomUUID().toString(), "informational", "notice",
                    "Goal paused · goal checks kept finding it unmet this turn · send a message to continue")));
            }
            Terminal terminal = new Terminal.Normal();
            recordTraceDone(ctx, endEvent, terminal);
            emitResult(ctx.engine, terminal, ctx.state.turnCount(),
                ctx.lastStopReason, ctx.loopStartTime, ctx.state.structuredOutput());
            return LoopAction.TERMINATED;
        }

        if (enforceStructuredOutput) {
            UserMessage enforceMsg = new UserMessage(
                UUID.randomUUID().toString(),
                MessageContent.ofText(STRUCTURED_OUTPUT_ENFORCE_SENTINEL
                    + " You MUST call the StructuredOutput tool to complete this request. Call this tool now."),
                true, false, null, MessageOrigin.USER, null, Instant.now(), null, null,
                ctx.engine.getSessionId(), null);
            ctx.engine.getMutableMessages().add(enforceMsg);
            QueryHelpers.recordTranscript(ctx.engine, enforceMsg);
        }
        for (String err : stopBlockingErrors) {
            QueryHelpers.injectStopHookFeedback(ctx.engine, this::emit, "Stop hook feedback:\n" + err);
        }
        if (stopHookAdditionalContext != null) {
            QueryHelpers.injectHookContext(ctx.engine, stopHookAdditionalContext);
        }
        ctx.loopTurns = nextLoopTurns;
        ctx.stopHookBlockingCount = nextBlockingCount;
        ctx.state = ctx.state.withStopHookActive(true)
            .withMaxOutputTokensRecoveryCount(0)
            .withMaxOutputTokensOverride(null)
            .withTransition(new Continue.StopHookReentry());
        recordTraceNext(ctx, endEvent);
        ctx.sessionMetrics.endStep();
        return LoopAction.CONTINUE;
    }

    private boolean isMaxTurnsExceeded(LoopContext ctx, int nextLoopTurns) {
        if (ctx.maxTurns <= 0 || nextLoopTurns <= ctx.maxTurns) {
            return false;
        }
        emit(new SDKMessage.Attachment("max_turns_reached",
            "Reached max turns (" + ctx.maxTurns + ")", null));
        emitResult(ctx.engine, new Terminal.MaxTurns(nextLoopTurns),
            new RuntimeException("Reached maximum number of turns (" + ctx.maxTurns + ")"),
            nextLoopTurns, ctx.lastStopReason, ctx.loopStartTime);
        return true;
    }

    private void saveCacheSafeForkRequest(LoopContext ctx) {
        DefaultQuerySession engine = ctx.engine;
        QuerySessionSpec config = ctx.config;
        List<Message> forkConversation = applyToolResultBudget(engine, config);
        List<StreamingClient.StreamRequest.ToolDef> forkTools =
            resolveToolDefinitions(engine, ctx.currentModel);
        List<StreamingClient.StreamRequest.RequestMessage> forkMessages =
            QueryHelpers.buildRequestMessages(engine, forkConversation,
                ctx.claudeMdUserContext, ctx.currentModel, List.of(), forkTools);
        engine.setLastCacheSafeForkRequest(new StreamingClient.StreamRequest(
            ctx.currentModel, config.maxTokens(), ctx.systemPrompt, forkMessages, true,
            forkTools, null,
            resolveAppliedEffort(engine, ctx.currentModel),
            config.fallbackModel(), null, ctx.params.taskBudget(), null, null,
            config.isThinkingEnabled(), engine.getSessionId(), null, false,
            "user", null, config.thinkingBudgetTokens(),
            config.fastModeController().isFastRequest(ctx.currentModel),
            config.fastModeController().failureHandler(), config.thinkingDisplay()));
    }

    private static List<StreamingClient.StreamRequest.ToolDef> resolveToolDefinitions(
            DefaultQuerySession engine, String model) {
        ToolExecutionContext toolPromptContext = QueryHelpers.toolPromptContext(engine, model);
        return ToolSearchGate.isEnabled(model)
            ? engine.getConfig().toolExecutor().getToolDefinitions(
                ToolSearchGate.extractDiscoveredToolNames(engine.getMessages()),
                toolPromptContext)
            : engine.getConfig().toolExecutor().getToolDefinitions(toolPromptContext);
    }

    private String resolveAppliedEffort(DefaultQuerySession engine, String model) {
        QuerySessionSpec config = engine.getConfig();
        String effortValue = StringUtils.isNotBlank(options.effortOverride())
            ? options.effortOverride()
            : (engine.getEffortOverride() != null
                ? engine.getEffortOverride() : config.effortValue());
        return EffortHelpers.resolveAppliedEffort(model, effortValue, config.isCustomModel(model));
    }

    private int emitVisibleInterruption(DefaultQuerySession engine, int turnCount, boolean toolUse) {
        if (engine.isSoftInterruptRequested()
                || Strings.CS.equals("interrupt", engine.getAbortController().getReason())
                || Strings.CS.equals(REFUSAL_FALLBACK_EDIT,
                    engine.getAbortController().getReason())) {
            return turnCount;
        }
        QueryHelpers.emitInterruptionMessage(engine, toolUse, this::emit);
        return turnCount + 1;
    }

    private RefusalFallbackDecision.Choice refusalChoice(
            DefaultQuerySession engine, String refusedModel, String fallbackModel,
            String category, boolean firstPartyLike) {
        RefusalFallbackPrompt prompt = engine.getRefusalFallbackPrompt();
        RefusalFallbackDecision.Suppression suppression =
            RefusalFallbackDecision.suppression(
                new RefusalFallbackDecision.Host.Builder()
                    .mainThread(engine.getConfig().agentId() == null)
                    .dialogHostAvailable(prompt != null)
                    .switchModelsOnFlag(engine.getConfig().isSwitchModelsOnFlag())
                    .consumerLacksDialogCapability(
                        prompt != null && !prompt.consumerSupportsDialog())
                    .build());
        if (suppression != null) {
            log.debug("[REFUSAL_FALLBACK] from={} to={} category={} suppression={}",
                refusedModel, fallbackModel, category, suppression);
            return RefusalFallbackDecision.choiceWithoutDialog(suppression);
        }
        RefusalFallbackDecision.Choice choice = RefusalFallbackPrompt.askOrCancel(prompt,
            new RefusalFallbackPrompt.Request(refusedModel, fallbackModel, category,
                RefusalFallbackPromptCopy.guidance(firstPartyLike),
                WireMessages.retractedUuids(retraction.pending())));
        log.debug("[REFUSAL_FALLBACK] from={} to={} category={} choice={}",
            refusedModel, fallbackModel, category, choice);
        return choice;
    }

    private void emitRefusalError(DefaultQuerySession engine, String refusedModel,
                                  StopDetails stopDetails, String requestId, Usage turnUsage,
                                  boolean fallbackTargetExists, boolean firstPartyLike) {
        AssistantMessage row = MessageFactory.createRefusalErrorMessage(
            RefusalErrorMessage.text(stopDetails, requestId, refusedModel, fallbackTargetExists,
                isNonInteractiveSession(engine), firstPartyLike),
            requestId, stopDetails);
        engine.getMutableMessages().add(row);
        emit(new SDKMessage.Assistant(row, turnUsage));
        QueryHelpers.recordTranscript(engine, row);
    }

    private void announceRefusalFallback(DefaultQuerySession engine, QueryParams params,
                                         String refusedModel, String fallbackModel,
                                         StopDetails stopDetails, String requestId,
                                         List<Message> withdrawn) {
        SystemMessage row = RefusalFallbackAnnouncement.row(
            refusedModel, fallbackModel, stopDetails, requestId,
            WireMessages.retractedUuids(withdrawn),
            HumanTurns.lastUnansweredHumanTurnUuid(params.messages()));
        emit(new SDKMessage.System(row));
        QueryHelpers.recordTranscript(engine, row);
    }

    private void announceNoRefusalFallback(DefaultQuerySession engine, QueryParams params,
                                           String refusedModel, StopDetails stopDetails,
                                           String requestId) {
        SystemMessage row = RefusalFallbackAnnouncement.noFallbackRow(
            refusedModel, stopDetails, requestId,
            HumanTurns.lastUnansweredHumanTurnUuid(params.messages()));
        emit(new SDKMessage.System(row));
        QueryHelpers.recordTranscript(engine, row);
    }

    private static boolean isNonInteractiveSession(DefaultQuerySession engine) {
        var supplier = engine.getConfig().promptRuntimeSupplier();
        if (supplier == null) return false;
        try {
            var runtime = supplier.get();
            return runtime != null && runtime.isNonInteractiveSession();
        } catch (Exception _) {
            return false;
        }
    }

    private void persistGoalTransition(DefaultQuerySession engine,
                                       HookDispatcher.GoalTransition transition) {
        GoalStatusAttachment payload = switch (transition.kind()) {
            case PENDING -> GoalStatusAttachment.pending(
                transition.condition(), transition.reason());
            case MET -> GoalStatusAttachment.achieved(
                transition.condition(), transition.reason(), transition.iterations(),
                transition.durationMs(), transition.tokens());
            case FAILED -> GoalStatusAttachment.failed(
                transition.condition(), transition.reason(), transition.iterations(),
                transition.durationMs(), transition.tokens());
        };
        AttachmentMessage message = new AttachmentMessage(
            UUID.randomUUID().toString(), payload);
        engine.appendTranscriptMessage(message);
        try {
            emit(new SDKMessage.Attachment("goal_status",
                JsonUtils.getMapper().writeValueAsString(payload), null));
        } catch (Exception _) {
            emit(new SDKMessage.Attachment("goal_status", transition.condition(), null));
        }
    }

    private void persistHookMessages(DefaultQuerySession engine, List<Message> messages) {
        if (messages == null || messages.isEmpty()) return;
        boolean hasNonBlockingError = false;
        for (Message message : messages) {
            engine.appendTranscriptMessage(message);
            if (!(message instanceof AttachmentMessage attachment)) continue;
            if (attachment.payload() instanceof HookNonBlockingErrorAttachment) {
                hasNonBlockingError = true;
            }
            String attachmentType = attachment.payload() instanceof HookSystemMessageAttachment
                ? "hook_system_message" : "hook_non_blocking_error";
            try {
                emit(new SDKMessage.Attachment(attachmentType,
                    JsonUtils.getMapper().writeValueAsString(attachment.payload()), null));
            } catch (Exception _) {
                emit(new SDKMessage.Attachment(attachmentType, "", null));
            }
        }
        if (hasNonBlockingError) {
            emit(new SDKMessage.Notification(
                "stop-hook-error",
                "Stop hook error occurred · ctrl+o to see",
                "immediate"));
        }
    }

    private AutoCompactStep runAutoCompactPhase(DefaultQuerySession engine, QueryParams params,
        QueryState state, boolean reactive) {
        return runAutoCompactPhase(engine, params, state, reactive,
            MessageCompactor.ReactiveCompactContext.EMPTY);
    }

    private AutoCompactStep runAutoCompactPhase(DefaultQuerySession engine, QueryParams params,
        QueryState state, boolean reactive,
        MessageCompactor.ReactiveCompactContext reactiveContext) {
        AutoCompactTrackingState tracking = state.autoCompactTracking();
        AutoCompactTrackingState effective = !reactive && tracking != null
            ? tracking : AutoCompactTrackingState.initial();
        if (!reactive && !effective.shouldRetry()) {
            return new AutoCompactStep(state, false);
        }

        MessageCompactor compact = engine.getCompactService();
        if (compact == null) {
            return new AutoCompactStep(state, false);
        }
        // Proactive compaction uses the local estimate. Reactive recovery is
        // entered only after the provider rejected the real serialized request,
        // so repeating the estimate here would recreate the dead session.
        if (!reactive && !compact.shouldAutoCompact(
                engine.getMutableMessages(), params.model(), params.querySource())) {
            return new AutoCompactStep(state, false, AutoCompactOutcome.NOT_NEEDED, null);
        }
        if (!reactive) {
            MessageCompactor.PrefixOverflow overflow =
                compact.prefixOverflow(engine.getMutableMessages(), params.model(), 0L);
            if (overflow != null) {
                log.warn("autocompact: fixed prefix ~{} > threshold {} — compaction cannot help",
                    overflow.prefixTokens(), overflow.thresholdTokens());
            }
            if (effective.rapidRefillBreakerTripped()) {
                log.warn("autocompact: rapid-refill breaker tripped — {} consecutive refills "
                        + "within <{} turns each (last was {} turns)",
                    effective.nextConsecutiveRapidRefills(),
                    AutoCompactTrackingState.RAPID_REFILL_TURNS, effective.turnCounter());
                return new AutoCompactStep(state, false,
                    AutoCompactOutcome.RAPID_REFILL_BREAKER, null);
            }
        }
        int rapidRefills = reactive ? 0 : effective.nextConsecutiveRapidRefills();
        Consumer<CompactProgressEvent> notify = engine.getOnCompactProgress();
        HookDispatcher hooks = engine.getHookDispatcher();

        List<String> compactedUuids = engine.getMutableMessages().stream().map(Message::uuid).toList();
        emit(new SDKMessage.CompactBoundary(compactedUuids, engine.getTotalUsage()));
        emit(new SDKMessage.Status("compacting", null, null));

        if (notify != null) notify.accept(new CompactProgressEvent.HooksStart("pre_compact"));
        String hookInstructions = null;
        if (hooks != null) {
            hookInstructions = hooks.dispatchPreCompactWithOutcome("auto", null).additionalContext();
        }
        if (notify != null) notify.accept(new CompactProgressEvent.CompactStart());

        long snipTokensFreed = 0;
        final String effectiveHookInstructions = hookInstructions;
        LlmRequestTraceCollector compactTrace = new LlmRequestTraceCollector();
        long compactTurn = engine.sessionMetricsTracker().currentTurn();
        long compactStep = engine.sessionMetricsTracker().currentStep();
        String compactTrigger = reactive ? "reactive" : "auto";
        long compactStartNanos = System.nanoTime();
        TelemetrySpan compactSpan = QueryOtelInstrumentation.startCompactionSpan(
            engine, compactTrigger, engine.getMutableMessages().size());
        QueryDeps.AutoCompactResult result = null;
        Throwable compactFailure = null;
        try (TelemetrySpan.Scope _ = compactSpan.makeCurrent()) {
            result = LlmRequestTraceCollector.observe(
                compactTrace,
                () -> reactive
                    ? params.deps().reactiveCompact(
                        engine.getMutableMessages(), params.model(), params.querySource(), effective,
                        effectiveHookInstructions, reactiveContext)
                    : params.deps().autocompact(
                        engine.getMutableMessages(), params.model(), params.querySource(), effective,
                        effectiveHookInstructions, snipTokensFreed));
        } catch (Throwable t) {
            compactFailure = t;
            if (compactSpan.isRecording()) {
                compactSpan.recordException(t);
            }
            throw t;
        } finally {
            long compactElapsedMs = Math.max(0L, (System.nanoTime() - compactStartNanos) / 1_000_000L);
            if (result != null) {
                QueryOtelInstrumentation.finishCompaction(
                    compactSpan, engine, compactTrigger, compactElapsedMs,
                    result.compactionResult(), result.compactError());
            } else {
                String errMsg = compactFailure != null
                    ? (StringUtils.isNotBlank(compactFailure.getMessage())
                        ? compactFailure.getMessage()
                        : compactFailure.getClass().getSimpleName())
                    : "compaction aborted";
                QueryOtelInstrumentation.finishCompaction(
                    compactSpan, engine, compactTrigger, compactElapsedMs, null, errMsg);
            }
            compactSpan.end();
        }
        if (result.compactionResult() != null || result.compactError() != null) {
            recordLlmTrace(engine, compactTrace, compactTurn, compactStep, "compaction",
                params.model(), null,
                result.compactionResult() != null ? "completed" : "failed",
                result.compactError() != null ? new RuntimeException(result.compactError()) : null);
        }

        if (result.compactionResult() != null) {
            MessageCompactor.CompactionResult cr = result.compactionResult();
            List<Message> post = cr.buildPostCompactMessages();
            TranscriptSink transcriptSink = engine.getTranscriptSink();
            String currentPrompt = promptText(prompt);
            if (transcriptSink != null) {
                try {
                    transcriptSink.prepareAutoCompactMetadata(engine.getSessionId(), currentPrompt);
                } catch (Throwable failure) {
                    log.warn("[TRANSCRIPT] Auto-compact metadata persistence failed "
                            + "[sessionId={}, failureType={}]",
                        engine.getSessionId(), failure.getClass().getName(),
                        ErrorUtils.redactedForLogging(failure));
                }
            }
            engine.loadCompactedMessages(post);
            state = state.withAutoCompactTracking(
                    reactive ? null : effective.withSuccess(params.deps().uuid(), rapidRefills))
                .withMaxOutputTokensOverride(null)
                .withTransition(new Continue.Compact());

            Usage compactionUsage = cr.compactionUsage() != null
                ? cr.compactionUsage() : Usage.EMPTY;
            if (compactionUsage.inputTokens() > 0
                    || compactionUsage.outputTokens() > 0
                    || compactionUsage.cacheCreationInputTokens() > 0
                    || compactionUsage.cacheReadInputTokens() > 0) {
                engine.setTotalUsage(engine.getTotalUsage().add(compactionUsage));
            }

            // Persist the compacted view to the transcript (boundary + summary + kept segment +
            // attachments + hooks) so a later --resume reloads the summary instead of the full
            // pre-compact history.

            // recorded immediately, so no separate flush-before-boundary is needed

            for (Message m : post) {
                QueryHelpers.recordTranscript(engine, m);
            }

            if (notify != null) notify.accept(new CompactProgressEvent.HooksStart("session_start"));
            if (hooks != null) {
                engine.injectSystemReminder(hooks.dispatchSessionStartWithOutcome("compact").additionalContext());
            }

            if (notify != null) notify.accept(new CompactProgressEvent.HooksStart("post_compact"));
            if (hooks != null) {
                hooks.dispatchPostCompact("auto", cr.summaryText());
            }

            Runnable postCompact = engine.getPostCompactCallback();
            if (postCompact != null) {
                try { postCompact.run(); }
                catch (Exception failure) {
                    log.warn("[COMPACT] Post-compact callback failed "
                            + "[sessionId={}, failureType={}]",
                        engine.getSessionId(), failure.getClass().getName(),
                        ErrorUtils.redactedForLogging(failure));
                }
            }
            if (notify != null) notify.accept(new CompactProgressEvent.CompactEnd());
            emit(new SDKMessage.Status(null, "success", null));
            emit(new SDKMessage.CompactBoundary(
                compactedUuids, engine.getTotalUsage(), cr.boundaryMarker()));
            for (Message summaryMessage : cr.summaryMessages()) {
                if (summaryMessage instanceof UserMessage summaryUser) {
                    emit(new SDKMessage.User(summaryUser, false, null, null, null, true));
                }
            }

            state = state.withTurnCount(state.turnCount() + 1);
            return new AutoCompactStep(state, true, AutoCompactOutcome.COMPACTED, null);
        } else if (result.consecutiveFailures() != null) {
            Usage compactionUsage = result.compactionUsage() != null
                ? result.compactionUsage() : Usage.EMPTY;
            if (compactionUsage.inputTokens() > 0
                    || compactionUsage.outputTokens() > 0
                    || compactionUsage.cacheCreationInputTokens() > 0
                    || compactionUsage.cacheReadInputTokens() > 0) {
                engine.setTotalUsage(engine.getTotalUsage().add(compactionUsage));
            }
            if (!reactive) {
                state = state.withAutoCompactTracking(
                    effective.withFailure(result.consecutiveFailures()));
            }
            if (notify != null) notify.accept(new CompactProgressEvent.CompactEnd());
            emit(new SDKMessage.Status(null, "failed", result.compactError()));
            return new AutoCompactStep(state, false, AutoCompactOutcome.FAILED,
                compactFailureDetail(result.compactError()));
        }
        if (notify != null) notify.accept(new CompactProgressEvent.CompactEnd());
        emit(new SDKMessage.Status(null, null, null));
        return new AutoCompactStep(state, false);
    }

    private StreamResult consumeStream(Iterator<StreamingClient.StreamingEvent> stream,
                                        DefaultQuerySession engine, String lastStopReason,
                                        Exception lastError, int effectiveMaxTokens,
                                        boolean allowFallback, long apiStartMs) {
        String messageId = null;
        String responseModel = null;
        String requestId = null;
        Long ttftMs = null;
        List<ContentBlock> toolUseBlocks = new ArrayList<>();
        List<AssistantMessage> assistantMessages = new ArrayList<>();
        AssistantMessage apiErrorMessage = null;
        Usage turnUsage = Usage.EMPTY;
        boolean streamError = false;
        boolean abortedDuringStream = false;
        StopDetails stopDetails = null;
        Map<Integer, QueryHelpers.BlockBuilder> inProgressBlocks = new HashMap<>();

        try {
            while (stream.hasNext()) {
                if (engine.getAbortController().isAborted()) {
                    abortedDuringStream = true;
                    break;
                }
                StreamingClient.StreamingEvent event = stream.next();
                engine.getConfig().headlessTurnProfiler().checkpoint("first_chunk");
                engine.markQueryStreamEvent();
                if (!firstStreamLatencyLogged) {
                    firstStreamLatencyLogged = true;
                    long requestReadyMs = engine.getQueryTimeToRequestMs();
                    long streamMs = engine.getQueryTtftStreamMs();
                    log.debug("[QUERY_LATENCY] first_sse_ms={} post_request_wait_ms={}",
                        streamMs, Math.max(0L, streamMs - requestReadyMs));
                }
                switch (event) {
                    case StreamingClient.StreamingEvent.MessageStartEvent mse -> {
                        messageId = mse.messageId();
                        responseModel = mse.model();
                        requestId = mse.requestId();
                        turnUsage = turnUsage.updateCumulative(mse.usage());
                    }
                    case StreamingClient.StreamingEvent.ContentBlockStartEvent cbs -> {
                        engine.markQueryOutput();
                        if (Strings.CS.equals("tool_use", cbs.type())
                                && StringUtils.isNotBlank(cbs.name())) {
                            engine.sessionMetricsTracker().firstToken();
                            if (ttftMs == null) {
                                ttftMs = Math.max(0L, System.currentTimeMillis() - apiStartMs);
                            }
                        }
                        inProgressBlocks.put(cbs.index(),
                            new QueryHelpers.BlockBuilder(
                                cbs.type(), cbs.id(), cbs.name(), cbs.block()));
                        if (Strings.CS.equals("tool_use", cbs.type())) {
                            emit(new SDKMessage.StreamEvent("tool_streaming_start",
                                cbs.name() + "|" + cbs.id() + "|"
                                    + (messageId == null ? "" : messageId)));
                        }
                    }
                    case StreamingClient.StreamingEvent.ContentBlockDeltaEvent cbd -> {
                        engine.markQueryOutput();
                        if (cbd.deltaText() == null) break;
                        if (!cbd.deltaText().isEmpty()
                                && (Strings.CS.equals("text_delta", cbd.deltaType())
                                    || Strings.CS.equals("thinking_delta", cbd.deltaType())
                                    || Strings.CS.equals("input_json_delta", cbd.deltaType()))) {
                            engine.sessionMetricsTracker().firstToken();
                            if (ttftMs == null) {
                                ttftMs = Math.max(0L, System.currentTimeMillis() - apiStartMs);
                            }
                        }
                        QueryHelpers.BlockBuilder builder = inProgressBlocks.computeIfAbsent(cbd.index(),
                            _ -> new QueryHelpers.BlockBuilder(QueryHelpers.BlockBuilder.typeForDelta(cbd.deltaType()), null, null));
                        switch (cbd.deltaType()) {
                            case "text_delta" -> {
                                builder.text.append(cbd.deltaText());
                                emit(new SDKMessage.StreamEvent("content_block_delta", cbd.deltaText()));
                            }
                            case "thinking_delta" -> {
                                builder.thinking.append(cbd.deltaText());
                                emit(new SDKMessage.StreamEvent("thinking_delta", cbd.deltaText()));
                            }
                            case "signature_delta" -> builder.signature.append(cbd.deltaText());
                            case "input_json_delta" -> builder.inputJson.append(cbd.deltaText());
                            default -> { }
                        }
                    }
                    case StreamingClient.StreamingEvent.ContentBlockStopEvent cbs -> {
                        QueryHelpers.BlockBuilder builder = inProgressBlocks.remove(cbs.index());
                        if (builder != null) {
                            ContentBlock built = builder.build();
                            if (built != null) {
                                built = backfillObservableToolInput(built);
                                assistantMessages.add(emitAssistantBlock(
                                    engine, messageId, responseModel, requestId, built, turnUsage));
                                if (built instanceof ToolUseBlock tub) {
                                    toolUseBlocks.add(tub);
                                    String fullInput = tub.input() != null ? tub.input().toString() : "{}";
                                    emit(new SDKMessage.StreamEvent("tool_streaming_done",
                                        tub.name() + "|" + tub.id() + "|" + fullInput));
                                }
                            }
                        }
                    }
                    case StreamingClient.StreamingEvent.MessageDeltaEvent mde -> {
                        if (mde.usage() != null) {
                            turnUsage = turnUsage.updateCumulative(mde.usage());
                        }
                        updateLastAssistantEnvelope(engine, assistantMessages, turnUsage,
                            mde.stopReason(), mde.stopSequence(), mde.stopDetails());
                        if (!assistantMessages.isEmpty()) {
                            emit(new SDKMessage.StreamEvent(
                                SDKMessage.ASSISTANT_USAGE_FINALIZED_EVENT,
                                assistantMessages.getLast().uuid()));
                        }
                        if (mde.stopDetails() != null) {
                            stopDetails = mde.stopDetails();
                        }
                        if (mde.stopReason() != null) {
                            lastStopReason = mde.stopReason();
                            if (apiErrorMessage == null
                                    && (Strings.CS.equals("max_tokens", mde.stopReason())
                                        || Strings.CS.equals("model_context_window_exceeded", mde.stopReason()))) {
                                String content = Strings.CS.equals("model_context_window_exceeded", mde.stopReason())
                                    ? "API Error: The model has reached its context window limit."
                                    : "API Error: Claude's response exceeded " + effectiveMaxTokens
                                        + " output token maximum. To configure this behavior, set the "
                                        + "CLAUDE_CODE_MAX_OUTPUT_TOKENS environment variable.";
                                apiErrorMessage = MessageFactory.createAssistantAPIErrorMessage(
                                    content, "max_output_tokens", "max_output_tokens");
                            }
                        }
                    }
                    case StreamingClient.StreamingEvent.MessageStopEvent _ ->
                        emit(new SDKMessage.StreamEvent("message_stop", ""));
                    case StreamingClient.StreamingEvent.FallbackBeganEvent _ ->
                        emit(new SDKMessage.StreamEvent("streaming_fallback_began", ""));
                    case StreamingClient.StreamingEvent.ApiRetryEvent retry -> {
                        inProgressBlocks.clear();
                        emit(new SDKMessage.ApiRetry(retry.attempt(), retry.maxRetries(),
                            retry.retryDelayMs(), retry.status() > 0 ? retry.status() : null,
                            retry.status() == 529 ? "overloaded" : "api_error"));
                    }
                    case StreamingClient.StreamingEvent.SystemApiErrorEvent warning ->
                        apiErrorMessage = MessageFactory.createAssistantAPIErrorMessage(
                            warning.content(), warning.apiError(), warning.error());
                    case StreamingClient.StreamingEvent.ErrorEvent ee -> {
                        if (engine.getAbortController().isAborted()) {
                            // OkHttp cancellation is delivered as an
                            // ErrorEvent even though the semantic cause
                            // is the already-recorded user interrupt.
                            abortedDuringStream = true;
                        } else {
                            lastError = ee.exception();
                            emit(SDKMessage.error(ee.exception()));
                            streamError = true;
                        }
                    }
                }
                emitRawStreamEvent(event, engine);
                if (streamError || abortedDuringStream) break;
            }
        } catch (FallbackTriggeredError fte) {
            String fallback = allowFallback
                ? QueryHelpers.handleFallback(engine, fte, this::emit) : null;
            if (fallback != null) {

                if (retraction.hasAssistantRows()) {
                    retraction.retractAll(engine, this::emit);
                }
                return StreamResult.fallback(toolUseBlocks, List.of(), turnUsage,
                    lastError, lastStopReason, fallback);
            }
            lastError = fte;
            emit(SDKMessage.error(fte));
            streamError = true;
        } catch (AbortException _) {
            abortedDuringStream = true;
        } catch (Exception e) {
            lastError = e;
            emit(SDKMessage.error(e));
            streamError = true;
        }

        if (streamError) {
            inProgressBlocks.clear();
        } else if (!inProgressBlocks.isEmpty()) {
            List<Map.Entry<Integer, QueryHelpers.BlockBuilder>> pending =
                new ArrayList<>(inProgressBlocks.entrySet());
            pending.sort(Map.Entry.comparingByKey());
            for (Map.Entry<Integer, QueryHelpers.BlockBuilder> entry : pending) {
                QueryHelpers.BlockBuilder builder = entry.getValue();
                if (abortedDuringStream && !Strings.CS.equals("text", builder.type)) continue;
                ContentBlock built = builder.build();
                if (built != null) {
                    built = backfillObservableToolInput(built);
                    assistantMessages.add(emitAssistantBlock(
                        engine, messageId, responseModel, requestId, built, turnUsage));
                    if (!abortedDuringStream && built instanceof ToolUseBlock tub) {
                        toolUseBlocks.add(tub);
                    }
                }
            }
            inProgressBlocks.clear();
        }

        if (toolUseBlocks.stream().anyMatch(block ->
                block instanceof ToolUseBlock toolUse
                    && (Strings.CS.equals("EnterPlanMode", toolUse.name())
                        || Strings.CS.equals("ExitPlanMode", toolUse.name())))) {
            Consumer<String> initializer = engine.getConfig().planSlugInitializer();
            if (initializer != null) initializer.accept(engine.getSessionId());
        }
        for (AssistantMessage message : assistantMessages) {
            QueryHelpers.recordTranscript(engine, message);
        }

        return new StreamResult(toolUseBlocks, assistantMessages, apiErrorMessage, turnUsage,
            streamError, abortedDuringStream,
            lastError, lastStopReason, null, stopDetails, requestId, ttftMs);
    }

    private static ContentBlock backfillObservableToolInput(ContentBlock block) {
        if (!(block instanceof ToolUseBlock toolUse)
                || !Strings.CS.equals("SendMessage", toolUse.name())
                || !(toolUse.input() instanceof ObjectNode input)
                || input.has("type") || !input.path("to").isTextual()
                || !input.path("message").isTextual()) {
            return block;
        }
        input.put("type", "message");
        input.put("recipient", input.path("to").asText());
        input.put("content", input.path("message").asText());
        return toolUse;
    }

    private AssistantMessage emitAssistantBlock(DefaultQuerySession engine, String messageId,
                                                String responseModel, String requestId,
                                                ContentBlock block, Usage usage) {
        AssistantMessage message = new AssistantMessage(
            UUID.randomUUID().toString(),
            AssistantContent.apiResponse(
                messageId, List.of(block), usage, responseModel, null, null),
            false, null, Instant.now(),
            engine.getAttributionSkill(), engine.getAttributionPlugin(),
            engine.getAttributionMcpServer(), engine.getAttributionMcpTool(),
            null, null, null, requestId, null, null);
        engine.getMutableMessages().add(message);
        retraction.recordAssistant(message);
        if (MessageConstants.isNotEmptyMessage(message)) {
            emit(new SDKMessage.Assistant(message, usage, responseModel));
        }
        return message;
    }

    private static void updateLastAssistantEnvelope(DefaultQuerySession engine,
                                                    List<AssistantMessage> messages,
                                                    Usage usage,
                                                    String stopReason,
                                                    String stopSequence,
                                                    StopDetails stopDetails) {
        if (messages.isEmpty()) return;
        AssistantMessage previous = messages.getLast();
        AssistantContent content = previous.message();
        AssistantMessage updated = new AssistantMessage(
            previous.uuid(),
            content.withFinalDelta(usage, stopReason, stopSequence, stopDetails),
            previous.isApiErrorMessage(), previous.parentUuidValue(), previous.timestampValue(),
            previous.attributionSkill(), previous.attributionPlugin(),
            previous.attributionMcpServer(), previous.attributionMcpTool(),
            previous.apiError(), previous.error(), previous.isVirtual(),
            previous.requestId(), previous.advisorModel(), previous.isMeta());
        messages.set(messages.size() - 1, updated);
        List<Message> mutable = engine.getMutableMessages();
        for (int i = mutable.size() - 1; i >= 0; i--) {
            if (mutable.get(i) instanceof AssistantMessage assistant
                    && assistant.uuid().equals(previous.uuid())) {
                mutable.set(i, updated);
                break;
            }
        }
    }

    private void emitRawStreamEvent(StreamingClient.StreamingEvent event,
                                    DefaultQuerySession engine) {
        if (event.rawEvent() == null) return;
        Long ttftMs = null;
        if (event instanceof StreamingClient.StreamingEvent.MessageStartEvent) {
            ttftMs = Math.max(0L,
                engine.getQueryTtftStreamMs() - engine.getQueryTimeToRequestMs());
        }
        emit(new SDKMessage.RawStreamEvent(event.rawEvent(), ttftMs));
    }

    private static String promptText(Object value) {
        if (value instanceof String text) return text;
        if (value instanceof MessageContent(String text, List<ContentBlock> blocks)) {
            if (text != null) return text;
            if (blocks == null) return "";
            return blocks.stream()
                .filter(TextBlock.class::isInstance)
                .map(TextBlock.class::cast)
                .map(TextBlock::text)
                .filter(Objects::nonNull)
                .collect(Collectors.joining("\n\n"));
        }
        return value == null ? "" : String.valueOf(value);
    }

    private static List<ContentBlock> contentBlocks(MessageContent content) {
        if (content == null) return List.of();
        if (content.blocks() != null) return content.blocks();
        if (content.text() != null) return List.of(new TextBlock(content.text()));
        return List.of();
    }

    private record PreparedInputImage(ContentBlock block, ImageResizer.PastedDims dimensions) {}

    private static PreparedInputImage prepareInputImage(ImageBlock imageBlock) {
        JsonNode source = imageBlock.source();
        if (source == null || !source.isObject()
                || !Strings.CS.equals("base64", source.path("type").asText())) {
            return new PreparedInputImage(imageBlock, null);
        }

        String data = source.path("data").asText("");
        byte[] decoded;
        try {
            decoded = Base64.getDecoder().decode(data);
        } catch (IllegalArgumentException _) {
            try {
                decoded = Base64.getMimeDecoder().decode(data);
            } catch (IllegalArgumentException _) {
                return degradedInputImage(ImageResizer.IMAGE_PROCESSING_UNAVAILABLE);
            }
        }

        String mediaType = source.path("media_type").asText("image/png");
        String extension = Strings.CS.startsWith(mediaType, "image/")
            ? mediaType.substring("image/".length()) : mediaType;
        try {
            ImageResizer.ResizeResult resized =
                ImageResizer.maybeResizeForInputBlock(decoded, extension);
            JsonNode normalizedSource = ImagePaste.toImageSource(
                new ImagePaste.ImageWithDimensions(
                    Base64.getEncoder().encodeToString(resized.buffer()),
                    resized.mediaType(), null),
                JsonUtils.getMapper());
            return new PreparedInputImage(new ImageBlock(normalizedSource), resized.dimensions());
        } catch (IllegalArgumentException error) {
            return degradedInputImage(error.getMessage());
        }
    }

    private static PreparedInputImage degradedInputImage(String message) {
        return new PreparedInputImage(
            new TextBlock("[Image could not be processed: " + message + "]"), null);
    }

    private Terminal runPreamble(DefaultQuerySession engine, QueryParams params) {
        QuerySessionSpec config = engine.getConfig();
        MessageContent structuredPrompt = prompt instanceof MessageContent content ? content : null;
        String promptText = promptText(prompt);
        ProcessedInput processed = structuredPrompt == null
            ? engine.processUserInput(promptText)
            : ProcessedInput.forQuery(promptText);

        String querySource = options.querySource() != null ? options.querySource() : "user";

        // ---- Pasted-image → model wiring ----

        List<Integer> imagePasteIds = new ArrayList<>();
        List<ContentBlock> imageContentBlocks = new ArrayList<>();
        List<String> imageMetadataTexts = new ArrayList<>();
        List<ContentBlock> structuredBlocks = new ArrayList<>();
        for (ContentBlock block : contentBlocks(structuredPrompt)) {
            if (block instanceof ImageBlock imageBlock) {
                PreparedInputImage prepared = prepareInputImage(imageBlock);
                structuredBlocks.add(prepared.block());
                String metadata = ImageResizer.createImageMetadataText(prepared.dimensions(), null);
                if (metadata != null) imageMetadataTexts.add(metadata);
            } else {
                structuredBlocks.add(block);
            }
        }
        if (options.hasPastedContents()) {
            Map<Integer, PastedContent> pasted = options.pastedContents();

            // map so each image's sourcePath can be resolved from it (below).
            Map<Integer, String> storedImagePaths =
                ImageStore.storeImagesAsync(pasted, engine.getSessionId());
            for (PastedContent pc : pasted.values()) {
                if (!PastedRefParser.isValidImagePaste(pc)) continue;
                imagePasteIds.add(pc.id());
                byte[] originalImage = Base64.getDecoder().decode(pc.content());
                String imageExt = pc.mediaType() != null && Strings.CS.startsWith(pc.mediaType(), "image/")
                    ? pc.mediaType().substring("image/".length()) : "png";
                ImageResizer.ResizeResult resized =
                    ImageResizer.maybeResizeForApiBlock(originalImage, imageExt);
                String resizedBase64 = Base64.getEncoder().encodeToString(resized.buffer());
                JsonNode imageSource = ImagePaste.toImageSource(
                    new ImagePaste.ImageWithDimensions(resizedBase64, resized.mediaType(), null),
                    JsonUtils.getMapper());
                imageContentBlocks.add(new ImageBlock(imageSource));
                String sourcePath = pc.sourcePath() != null
                    ? pc.sourcePath()
                    : storedImagePaths.get(pc.id());
                String meta = buildImageMetadataText(resized.dimensions(), pc.dimensions(), sourcePath);
                if (meta != null) imageMetadataTexts.add(meta);
            }
        }

        boolean isSlash = options.isSlashCommand();
        // Text block value: a slash/prompt/skill re-submission or built-in local slash command
        // preserves the raw command text rather than processedPrompt (which is empty when !shouldQuery).
        String promptBody = isSlash || !processed.shouldQuery()
            ? promptText : processed.processedPrompt();

        MessageContent content;
        if (!imageContentBlocks.isEmpty() || structuredPrompt != null) {
            List<ContentBlock> blocks = new ArrayList<>();
            if (isSlash) {

                blocks.addAll(imageContentBlocks);
                if (structuredPrompt != null) blocks.addAll(structuredBlocks);
                else if (promptBody != null && !promptBody.trim().isEmpty()) blocks.add(new TextBlock(promptBody));
            } else {

                if (structuredPrompt != null) blocks.addAll(structuredBlocks);
                else if (promptBody != null && !promptBody.trim().isEmpty()) blocks.add(new TextBlock(promptBody));
                blocks.addAll(imageContentBlocks);
            }
            content = MessageContent.ofBlocks(blocks);
        } else if (promptBody != null && !promptBody.trim().isEmpty()) {
            content = MessageContent.ofText(promptBody);
        } else {

            content = MessageContent.ofText(MessageConstants.NO_CONTENT_MESSAGE);
        }

        if (Strings.CS.equals("plan", options.permissionMode())
                && config.planSlugInitializer() != null) {
            config.planSlugInitializer().accept(engine.getSessionId());
        }

        if (isSlash) {
            for (MessageContent precedingContent : options.precedingUserMessages()) {
                UserMessage preceding = new UserMessage(
                    UUID.randomUUID().toString(),
                    precedingContent,
                    false, false, null, MessageOrigin.USER, null, Instant.now(),
                    null, null, engine.getSessionId(), null);
                engine.getMutableMessages().add(preceding);
                emit(new SDKMessage.User(preceding, true));
                QueryHelpers.recordTranscript(engine, preceding);
            }
        }

        String userUuid = StringUtils.isNotBlank(options.promptUuid())
            ? options.promptUuid() : UUID.randomUUID().toString();
        Instant userTimestamp = options.promptTimestamp() != null
            ? options.promptTimestamp() : Instant.now();
        boolean visibleLocalJsxResult = isSlash && isLocalCommandOutput(content);
        UserMessage userMsg = new UserMessage(
            userUuid,
            content,
            (isSlash && !visibleLocalJsxResult) || options.isMeta(), false, null,
            Strings.CS.equals("task-notification", options.querySource())
                ? MessageOrigin.TASK_NOTIFICATION
                : Strings.CS.equals("auto-continuation", options.querySource())
                    ? MessageOrigin.AUTO_CONTINUATION : MessageOrigin.USER,
            null, userTimestamp,
            imagePasteIds.isEmpty() ? null : List.copyOf(imagePasteIds),
            isSlash ? null : options.permissionMode(), engine.getSessionId(), null, null,
            null, null, null, options.planContent());
        engine.getMutableMessages().add(userMsg);
        engine.setCurrentTurnMessageId(userMsg.uuid());
        FileHistoryManager fhm = engine.getFileHistoryManager();
        if (fhm != null) fhm.scheduleSnapshot(userMsg.uuid());
        emit(new SDKMessage.User(userMsg, true));
        QueryHelpers.recordTranscript(engine, userMsg);

        // addImageMetadataMessage appends this isMeta row. Keep it pending until
        // the first-turn attachment pass so transcript parentage is identical.
        if (!isSlash && !imageMetadataTexts.isEmpty()) {
            List<ContentBlock> metaBlocks = new ArrayList<>(imageMetadataTexts.size());
            for (String t : imageMetadataTexts) metaBlocks.add(new TextBlock(t));
            pendingImageMetadataMessage = new UserMessage(
                UUID.randomUUID().toString(),
                MessageContent.ofBlocks(metaBlocks),
                true, false, null, MessageOrigin.USER, null, Instant.now(),
                null, null, engine.getSessionId(), null);
        }

        if (isSlash && options.commandPermissions() != null) {
            pendingCommandPermissions = new AttachmentMessage(
                UUID.randomUUID().toString(), options.commandPermissions());
        }

        if (!processed.shouldQuery()) {
            emitPreambleInit(engine, config, querySource);
            String cmdResult = processed.localCommandResult().orElse("");
            SystemMessage localCmdMsg = MessageFactory.createCommandInputMessage(cmdResult);
            emit(new SDKMessage.System(localCmdMsg));
            if (Strings.CS.equals("Conversation cleared.", cmdResult)) {
                engine.getMutableMessages().clear();
            } else {
                // MessageNormalizer converts local_command rows to a user turn so the model can
                // reference previous command output in later turns — keep in history except /clear.
                engine.getMutableMessages().add(localCmdMsg);
                QueryHelpers.recordTranscript(engine, localCmdMsg);
            }
            return new Terminal.Normal();
        }

        HookDispatcher hookDispatcher = engine.getHookDispatcher();
        if (hookDispatcher != null) {
            HookDispatcher.HookOutcome promptOutcome =
                hookDispatcher.dispatchUserPromptSubmitWithOutcome(processed.processedPrompt());
            if (promptOutcome.hasBlockingErrors()) {
                engine.getMutableMessages().remove(userMsg);
                boolean suppressOriginal = promptOutcome.specificOutput("UserPromptSubmit")
                    .map(output -> output.path("suppressOriginalPrompt").asBoolean(false))
                    .orElse(false);
                SystemMessage blockedMsg = new SystemMessage(
                    UUID.randomUUID().toString(), "user_prompt_submit_blocked", "warning",
                    "UserPromptSubmit operation blocked by hook:\n"
                        + promptOutcome.blockingErrors().getFirst()
                        + (suppressOriginal ? ""
                            : "\n\nOriginal prompt: " + processed.processedPrompt()));
                emitPreambleInit(engine, config, querySource);
                emit(new SDKMessage.System(blockedMsg));
                return new Terminal.Normal();
            }
            if (promptOutcome.preventContinuation()) {
                String notice = StringUtils.isNotBlank(promptOutcome.stopReason())
                    ? "Operation stopped by hook: " + promptOutcome.stopReason()
                    : "Operation stopped by hook";
                UserMessage stopMsg = new UserMessage(
                    UUID.randomUUID().toString(), MessageContent.ofText(notice));
                engine.getMutableMessages().add(stopMsg);
                emitPreambleInit(engine, config, querySource);
                emit(new SDKMessage.User(stopMsg));
                QueryHelpers.recordTranscript(engine, stopMsg);
                return new Terminal.Normal();
            }
            if (promptOutcome.hasAdditionalContext()) {
                List<String> contexts = promptOutcome.additionalContexts().stream()
                    .map(QueryHelpers::truncateHookOutput)
                    .filter(StringUtils::isNotBlank)
                    .toList();
                if (!contexts.isEmpty()) {
                    pendingUserPromptHookContext = new HookAdditionalContextAttachment(
                        contexts,
                        "UserPromptSubmit",
                        "hook-" + UUID.randomUUID(),
                        "UserPromptSubmit");
                }
            }
        }

        emitPreambleInit(engine, config, querySource);

        // System prompt assembly: base + auto-memory mechanics (when a custom

        String base = params.systemPrompt() != null ? params.systemPrompt() : "";
        StringBuilder sp = new StringBuilder(base);
        String memOverride = SubprocessEnvironment.get(
            "CLAUDE_COWORK_MEMORY_PATH_OVERRIDE");
        boolean hasCustomPrompt = StringUtils.isNotBlank(params.systemPrompt());
        boolean hasAutoMemPathOverride = StringUtils.isNotBlank(memOverride);
        if (hasCustomPrompt && hasAutoMemPathOverride) {
            String memoryPrompt = QueryHelpers.loadMemoryPrompt(engine);
            if (StringUtils.isNotEmpty(memoryPrompt)) {
                sp.append("\n\n").append(memoryPrompt);
            }
        }
        this.effectiveSystemPrompt = sp.toString();

        return null;
    }

    private static boolean isLocalCommandOutput(MessageContent content) {
        if (content == null) return false;
        if (content.text() != null) {
            return Strings.CS.startsWith(content.text(), "<local-command-stdout>")
                || Strings.CS.startsWith(content.text(), "<local-command-stderr>");
        }
        if (content.blocks() == null || content.blocks().size() != 1
                || !(content.blocks().getFirst() instanceof TextBlock(String text1))) {
            return false;
        }
        return Strings.CS.startsWith(text1, "<local-command-stdout>")
            || Strings.CS.startsWith(text1, "<local-command-stderr>");
    }

    private void appendAdditionalUserMessages(DefaultQuerySession engine, SubmitOptions options) {
        if (options.additionalUserMessages().isEmpty()) return;
        boolean taskNotification = Strings.CS.equals("task-notification", options.querySource());
        for (MessageContent content : options.additionalUserMessages()) {
            UserMessage extra = new UserMessage(
                UUID.randomUUID().toString(),
                content,
                false, false, null,
                taskNotification ? MessageOrigin.TASK_NOTIFICATION : MessageOrigin.USER,
                null, Instant.now(),
                null, options.permissionMode(), engine.getSessionId(), null);
            engine.getMutableMessages().add(extra);
            emit(new SDKMessage.User(extra, true));
            QueryHelpers.recordTranscript(engine, extra);
        }
    }

    private void appendPendingImageMetadata(DefaultQuerySession engine) {
        UserMessage metadata = pendingImageMetadataMessage;
        if (metadata == null) return;
        pendingImageMetadataMessage = null;
        engine.getMutableMessages().add(metadata);
        emit(new SDKMessage.User(metadata));
        QueryHelpers.recordTranscript(engine, metadata);
    }

    private void emitPreambleInit(DefaultQuerySession engine, QuerySessionSpec config,
                                  String querySource) {
        int toolCount = config.tools() != null ? config.tools().size() : 0;
        SystemMessage initMsg = new SystemMessage(
            UUID.randomUUID().toString(), "system_init", "info",
            String.format("Session: %s | Model: %s | Tools: %d | Source: %s",
                engine.getSessionId(), config.model(), toolCount, querySource));
        emit(new SDKMessage.System(initMsg));
        config.headlessTurnProfiler().checkpoint("system_message_yielded");

        Optional<String> orphaned = engine.handleOrphanedPermissions();
        orphaned.ifPresent(text -> {
            SystemMessage permMsg = new SystemMessage(
                UUID.randomUUID().toString(), "orphaned_permissions", "warn", text);
            emit(new SDKMessage.System(permMsg));
        });

        QueryHelpers.loadSkillsAndPlugins(engine);
    }

    private static List<Message> applyToolResultBudget(
            DefaultQuerySession engine, QuerySessionSpec config) {
        List<Message> requestMessages = config.toolExecutor().applyToolResultBudget(
            engine.getMessages(), engine.getSessionId(), config.workingDirectory(), config.agentId());
        List<ToolResultBudget.Replacement> replacements =
            config.toolExecutor().drainToolResultBudgetReplacements(
                engine.getSessionId(), config.workingDirectory(), config.agentId());
        if (!replacements.isEmpty()) {
            TranscriptSink sink = engine.getTranscriptSink();
            if (sink != null) {
                try {
                    sink.recordContentReplacements(engine.getSessionId(), replacements);
                } catch (Throwable failure) {
                    log.warn("[TRANSCRIPT] Content-replacement persistence failed "
                            + "[sessionId={}, replacements={}, failureType={}]",
                        engine.getSessionId(), replacements.size(), failure.getClass().getName(),
                        ErrorUtils.redactedForLogging(failure));
                    // Transcript persistence is best-effort and must not alter
                    // the request that has already been assembled.
                }
            }
        }
        return requestMessages;
    }

    private static int parseMaxStructuredOutputRetries() {        String raw = SubprocessEnvironment.get(
            "MAX_STRUCTURED_OUTPUT_RETRIES");
        if (StringUtils.isBlank(raw)) return 5;
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException _) {
            return 5;
        }
    }

    private static int parseStopHookBlockCap() {
        String raw = SubprocessEnvironment.get("CLAUDE_CODE_STOP_HOOK_BLOCK_CAP");
        if (StringUtils.isBlank(raw)) return 8;
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException _) {
            return 8;
        }
    }

    private static String buildImageMetadataText(
            ImageResizer.PastedDims rd, PastedContent.ImageDimensions od, String sourcePath) {
        if (rd != null) {
            return createImageMetadataText(
                rd.originalWidth(), rd.originalHeight(), rd.displayWidth(), rd.displayHeight(), sourcePath);
        }
        if (od != null) {
            return createImageMetadataText(
                od.originalWidth(), od.originalHeight(), od.displayWidth(), od.displayHeight(), sourcePath);
        }
        return sourcePath != null ? "[Image source: " + sourcePath + "]" : null;
    }

    private static String createImageMetadataText(
            Integer origW, Integer origH, Integer dispW, Integer dispH, String sourcePath) {
        return ImageResizer.createImageMetadataText(
            new ImageResizer.PastedDims(origW, origH, dispW, dispH), sourcePath);
    }

    private void maybeInjectTooLargeApiError(DefaultQuerySession engine, Throwable e) {
        ApiErrorMessages.TooLargeKind kind = ApiErrorMessages.classify(e.getMessage());
        if (kind == null) return;
        boolean nonInteractive = false;
        try {
            var supplier = engine.getConfig().promptRuntimeSupplier();
            nonInteractive = supplier != null && supplier.get().isNonInteractiveSession();
        } catch (RuntimeException _) {
        }
        String text = ApiErrorMessages.tooLargeMessage(kind, nonInteractive);
        AssistantMessage msg = MessageFactory.createAssistantAPIErrorMessage(text);
        engine.getMutableMessages().add(msg);
        emit(new SDKMessage.Assistant(msg, Usage.EMPTY));
        QueryHelpers.recordTranscript(engine, msg);
    }

    private static boolean isPromptTooLong(Throwable error) {
        return error != null
            && ApiErrorMessages.classify(error.getMessage())
                == ApiErrorMessages.TooLargeKind.PROMPT_TOO_LONG;
    }

    private static final Pattern PROMPT_TOO_LONG_COUNTS = Pattern.compile(
        "(\\d+)\\s*tokens?\\s*>\\s*(\\d+)", Pattern.CASE_INSENSITIVE);

    private static long[] parsePromptTooLongCounts(String message) {
        if (message == null) return null;
        Matcher matcher = PROMPT_TOO_LONG_COUNTS.matcher(message);
        if (!matcher.find()) return null;
        try {
            long actual = Long.parseLong(matcher.group(1));
            long limit = Long.parseLong(matcher.group(2));
            long gap = actual - limit;
            return new long[] {gap > 0 ? gap : 0L, actual};
        } catch (NumberFormatException _) {
            return null;
        }
    }

    private static String compactFailureDetail(String compactError) {
        if (StringUtils.isBlank(compactError)) return null;
        return switch (compactError) {
            case "too_few_groups", "aborted", "exhausted", "media_unstrippable", "error" -> null;
            default -> compactError;
        };
    }

    private static String blockingLimitErrorContent(AutoCompactStep step) {
        String detail = step.compactFailureDetail();
        if (detail == null) return "Prompt is too long";
        String clipped = detail.length() <= 300 ? detail : detail.substring(0, 300) + "…";
        return "Prompt is too long · automatic compaction failed: " + clipped;
    }

    /** 2.1.311 Cl / m1s: skip the local preempt so the provider can reject the real request. */
    private boolean canBypassBlockingPreempt(LoopContext ctx) {
        if (!CompactFeatureGate.plainHeron()) return false;
        if (!ApiProviderScope.usesFirstPartyModelIds(ctx.config.llmClient().provider())) return false;
        if (SubprocessEnvironment.get("ANTHROPIC_UNIX_SOCKET") != null) return false;
        long window = ctx.compactService.getModelContextWindow(ctx.currentModel);
        if (window >= 1_000_000L) return false;
        String maxContext = SubprocessEnvironment.get("CLAUDE_CODE_MAX_CONTEXT_TOKENS");
        if (StringUtils.isNotBlank(maxContext)) {
            try {
                if (Long.parseLong(maxContext.trim()) > 0) return false;
            } catch (NumberFormatException _) {
                // Non-numeric override is ignored, matching the original env parse.
            }
        }
        if (ctx.compactService.hasModelDefaultWindow(ctx.currentModel)) return false;
        return !isRecognizedModel(ctx.currentModel);
    }

    private static boolean isRecognizedModel(String model) {
        if (StringUtils.isBlank(model)) return false;
        String normalized = model.toLowerCase(Locale.ROOT);
        return Strings.CS.contains(normalized, "claude") || Strings.CS.contains(normalized, "gpt-");
    }

    /** 2.1.311 El: auto-compact decided nothing was needed at the blocking limit. */
    private boolean isCompactNotNeededAtBlockingLimit(LoopContext ctx, AutoCompactStep step) {
        if (step.outcome() != AutoCompactOutcome.NOT_NEEDED) return false;
        if (step.compactFailureDetail() != null) return false;
        AutoCompactTrackingState tracking = ctx.state.autoCompactTracking();
        if (tracking != null && tracking.consecutiveFailures() != 0) return false;
        if (ctx.compactService.hasModelDefaultWindow(ctx.currentModel)) return false;
        if (ctx.compactService.getModelContextWindow(ctx.currentModel)
                < ModelContextWindows.DEFAULT_CONTEXT_WINDOW) return false;
        if (!CompactFeatureGate.gentleAnchor()) return false;
        log.debug("compact_not_needed_at_blocking_limit");
        return true;
    }

    private String cacheTrajectoryHeader(
            String systemPrompt, List<StreamingClient.StreamRequest.ToolDef> toolDefs) {
        if (Objects.equals(systemPrompt, lastHeaderSystem)
                && Objects.equals(toolDefs, lastHeaderTools)
                && lastHeaderSha256 != null) {
            return lastHeaderSha256;
        }
        try {
            List<TrajectoryHeaderCache.ToolSpec> specs = new ArrayList<>();
            if (toolDefs != null) {
                for (StreamingClient.StreamRequest.ToolDef td : toolDefs) {
                    JsonNode schemaNode = td.inputSchema() instanceof JsonNode jn
                        ? jn
                        : (td.inputSchema() != null
                            ? JsonUtils.getMapper().valueToTree(td.inputSchema())
                            : null);
                    specs.add(new TrajectoryHeaderCache.ToolSpec(
                        td.name(), td.description(), schemaNode));
                }
            }
            String sha = trajectoryHeaderCache.store(systemPrompt, specs);
            lastHeaderSystem = systemPrompt;
            lastHeaderTools = toolDefs;
            lastHeaderSha256 = sha;
            return sha;
        } catch (RuntimeException _) {
            return null;
        }
    }

    private static void recordLlmTrace(
            DefaultQuerySession engine,
            LlmRequestTraceCollector collector,
            long turn,
            long step,
            String purpose,
            String respondedModel,
            String headerSha256,
            String status,
            Throwable failure) {
        TranscriptSink sink = engine.getTranscriptSink();
        if (sink == null || collector == null) {
            return;
        }
        try {
            String errMsg = failure != null ? failure.getMessage() : null;
            String errCode = failure != null ? failure.getClass().getSimpleName() : null;
            sink.recordLlmRequestTrace(
                engine.getSessionId(),
                collector.toRecord(
                    engine.getSessionId(),
                    turn,
                    step,
                    purpose,
                    System.currentTimeMillis(),
                    respondedModel,
                    headerSha256,
                    status,
                    errMsg,
                    errCode));
        } catch (RuntimeException _) {
            // Telemetry persistence is best-effort and never fails a query turn.
        }
    }

    private void emitAutomaticCompactionFailure(DefaultQuerySession engine, QueryState state,
                                                String lastStopReason, long loopStartTime,
                                                Exception cause) {
        Exception surfaced = new IllegalStateException(
            "Automatic compaction failed", cause);
        log.warn("[QUERY] Automatic compaction failed [sessionId={}, model={}, agentId={}, "
                + "failureType={}]",
            engine.getSessionId(), engine.getConfig().model(), engine.getConfig().agentId(),
            surfaced.getClass().getName(), ErrorUtils.redactedForLogging(surfaced));
        QueryHelpers.dispatchStopFailure(engine, "automatic_compaction_failed");
        clearGoalOnUnrecoverableError(engine, "context limit reached");
        emitResult(engine, new Terminal.StreamError(
            surfaced.getMessage(), surfaced), surfaced,
            state.turnCount(), lastStopReason, loopStartTime);
    }

    private LoopTraceObserver.ConfigSnapshot snapshotConfig(LoopContext ctx) {
        boolean allowEscalation = ctx.config.featureFlags().isEnabled(FeatureFlag.MAX_OUTPUT_TOKENS_SLOT)
            && ctx.params.maxOutputTokensOverride() == null
            && !ctx.config.maxTokensExplicit()
            && StringUtils.isBlank(SubprocessEnvironment.get("CLAUDE_CODE_MAX_OUTPUT_TOKENS"));
        return new LoopTraceObserver.ConfigSnapshot(
            ctx.maxTurns,
            parseStopHookBlockCap(),
            MAX_OUTPUT_TOKENS_RECOVERY_LIMIT,
            allowEscalation,
            options.hasJsonSchema(),
            ctx.maxStructuredOutputRetries);
    }

    private LoopTraceObserver.StateSnapshot snapshotState(LoopContext ctx) {
        if (!traceObserver.isEnabled()) {
            return null;
        }
        boolean hasSO = ctx.state.structuredOutput() != null
            || (options.hasJsonSchema()
                && MessageConstants.hasSuccessfulToolCall(ctx.engine.getMutableMessages(), "StructuredOutput"));
        int soCalls = options.hasJsonSchema()
            ? MessageConstants.countToolCalls(ctx.engine.getMutableMessages(), "StructuredOutput", null)
                - ctx.initialStructuredOutputCalls
            : 0;
        return new LoopTraceObserver.StateSnapshot(
            ctx.loopTurns,
            ctx.state.maxOutputTokensRecoveryCount(),
            ctx.state.maxOutputTokensOverride() != null,
            Boolean.TRUE.equals(ctx.state.stopHookActive()),
            ctx.stopHookBlockingCount,
            hasSO,
            soCalls,
            ctx.hasAttemptedReactiveCompact,
            ctx.fallbackActive,
            ctx.state.transition());
    }

    private void recordTraceNext(LoopContext ctx, LoopTraceObserver.EventSnapshot event) {
        if (!traceObserver.isEnabled() || ctx.iterationBeforeState == null) {
            return;
        }
        traceObserver.onTransition(
            snapshotConfig(ctx),
            ctx.iterationBeforeState,
            event,
            new LoopTraceObserver.OutcomeSnapshot.Next(snapshotState(ctx), ctx.state.transition()));
    }

    private void recordTraceDone(LoopContext ctx,
                                 LoopTraceObserver.EventSnapshot event,
                                 Terminal terminal) {
        if (!traceObserver.isEnabled() || ctx.iterationBeforeState == null) {
            return;
        }
        traceObserver.onTransition(
            snapshotConfig(ctx),
            ctx.iterationBeforeState,
            event,
            new LoopTraceObserver.OutcomeSnapshot.Done(terminal));
    }
}
