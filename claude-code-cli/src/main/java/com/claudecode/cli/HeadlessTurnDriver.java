package com.claudecode.cli;

import com.claudecode.commands.CommandContext;
import com.claudecode.commands.CommandOutputChannel;
import com.claudecode.commands.CommandRegistry;
import com.claudecode.commands.CommandResult;
import com.claudecode.commands.parsing.ParsedSlashCommand;
import com.claudecode.commands.parsing.SlashCommandParser;
import com.claudecode.commands.prompt.PromptInvocation;
import com.claudecode.commands.prompt.PromptInvocationLifecycle;
import com.claudecode.core.engine.HookDispatcher;
import com.claudecode.core.engine.SessionCostState;
import com.claudecode.core.engine.SubmitOptions;
import com.claudecode.core.engine.TranscriptSink;
import com.claudecode.core.message.AssistantMessage;
import com.claudecode.core.message.AttachmentRenderer;
import com.claudecode.core.message.GoalStatusAttachment;
import com.claudecode.core.message.Message;
import com.claudecode.core.message.MessageConstants;
import com.claudecode.core.message.MessageContent;
import com.claudecode.core.message.MessageFactory;
import com.claudecode.core.message.SDKMessage;
import com.claudecode.core.message.SystemMessage;
import com.claudecode.core.message.TextBlock;
import com.claudecode.core.queue.MessageQueueManager;
import com.claudecode.core.queue.QueuedCommand;
import com.claudecode.core.serialization.JsonUtils;
import com.claudecode.core.text.FormatUtils;
import com.claudecode.permissions.PermissionGate;
import com.claudecode.permissions.PermissionRule;
import com.claudecode.permissions.RuleSource;
import com.claudecode.runtime.query.QuerySession;
import com.claudecode.runtime.sessionhost.RemoteSubmissionPrompt;
import com.claudecode.runtime.sessionhost.SessionHostSubmission;
import com.claudecode.runtime.turn.SessionEventHub;
import com.claudecode.runtime.turn.TurnOutcome;
import com.claudecode.runtime.turn.UserInput;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;

/** Bridges gateway submissions onto one headless {@code QuerySession}. */
final class HeadlessTurnDriver {

    private static final long ERROR_FLUSH_TIMEOUT_MS = 2_000L;
    private static final int FALLBACK_SUMMARY_MAX_CHARS = 80;

    private final QuerySession engine;
    private final SessionEventHub events;
    private final RemoteSubmissionPrompt.FilePersister persister;
    private final Supplier<String> permissionModeSupplier;
    private final TranscriptSink transcriptSink;
    private final String sessionId;
    private final SessionCostState costState;
    private final CommandRegistry commandRegistry;
    private final CommandContext commandContext;
    private final HeadlessSessionTitleCoordinator titleCoordinator;
    private final Consumer<String> onSummaryChanged;
    private final PermissionGate permissionGate;
    private final AtomicBoolean fallbackSummaryApplied;
    private final Object wakeLock = new Object();
    private boolean turnInFlight;
    private MessageQueueManager wakeQueue;

    HeadlessTurnDriver(QuerySession engine, SessionEventHub events,
            RemoteSubmissionPrompt.FilePersister persister) {
        this(engine, events, persister, () -> "default", null, null, null, null, null);
    }

    HeadlessTurnDriver(QuerySession engine, SessionEventHub events,
            RemoteSubmissionPrompt.FilePersister persister,
            Supplier<String> permissionModeSupplier) {
        this(engine, events, persister, permissionModeSupplier, null, null, null, null, null);
    }

    HeadlessTurnDriver(QuerySession engine, SessionEventHub events,
            RemoteSubmissionPrompt.FilePersister persister,
            Supplier<String> permissionModeSupplier,
            TranscriptSink transcriptSink,
            String sessionId) {
        this(engine, events, persister, permissionModeSupplier, transcriptSink, sessionId,
            null, null, null);
    }

    HeadlessTurnDriver(QuerySession engine, SessionEventHub events,
            RemoteSubmissionPrompt.FilePersister persister,
            Supplier<String> permissionModeSupplier,
            TranscriptSink transcriptSink,
            String sessionId,
            SessionCostState costState,
            CommandRegistry commandRegistry,
            CommandContext commandContext) {
        this(engine, events, persister, permissionModeSupplier, transcriptSink, sessionId,
            costState, commandRegistry, commandContext, null, null);
    }

    HeadlessTurnDriver(QuerySession engine, SessionEventHub events,
            RemoteSubmissionPrompt.FilePersister persister,
            Supplier<String> permissionModeSupplier,
            TranscriptSink transcriptSink,
            String sessionId,
            SessionCostState costState,
            CommandRegistry commandRegistry,
            CommandContext commandContext,
            HeadlessSessionTitleCoordinator titleCoordinator,
            Consumer<String> onSummaryChanged) {
        this(engine, events, persister, permissionModeSupplier, transcriptSink, sessionId,
            costState, commandRegistry, commandContext, titleCoordinator, onSummaryChanged, null);
    }

    HeadlessTurnDriver(QuerySession engine, SessionEventHub events,
            RemoteSubmissionPrompt.FilePersister persister,
            Supplier<String> permissionModeSupplier,
            TranscriptSink transcriptSink,
            String sessionId,
            SessionCostState costState,
            CommandRegistry commandRegistry,
            CommandContext commandContext,
            HeadlessSessionTitleCoordinator titleCoordinator,
            Consumer<String> onSummaryChanged,
            PermissionGate permissionGate) {
        this.engine = engine;
        this.events = events;
        this.persister = persister;
        this.permissionModeSupplier = permissionModeSupplier != null
            ? permissionModeSupplier : () -> "default";
        this.transcriptSink = transcriptSink;
        this.sessionId = sessionId;
        this.costState = costState;
        this.commandRegistry = commandRegistry;
        this.commandContext = commandContext;
        this.titleCoordinator = titleCoordinator;
        this.onSummaryChanged = onSummaryChanged;
        this.permissionGate = permissionGate;
        this.fallbackSummaryApplied = new AtomicBoolean(hasPriorConversation(engine));
    }

    private static boolean hasPriorConversation(QuerySession engine) {
        if (engine == null) return false;
        try {
            var conversation = engine.conversation();
            if (conversation == null || conversation.getMessages() == null) return false;
            return conversation.getMessages().stream()
                .anyMatch(message -> !(message instanceof SystemMessage));
        } catch (UnsupportedOperationException _) {
            return false;
        }
    }

    /**
     * Wakes this idle session with a turn when a background task's
     * {@code <task-notification>} lands in {@code queue} (the TUI's idle queue
     * wakeup). A notification arriving mid-turn waits for that turn to end.
     */
    void bindNotificationWakeup(MessageQueueManager queue) {
        synchronized (wakeLock) {
            wakeQueue = queue;
        }
        queue.addListener(this::wakeForQueuedNotification);
        wakeForQueuedNotification();
    }

    private void wakeForQueuedNotification() {
        synchronized (wakeLock) {
            if (wakeQueue == null || turnInFlight) return;
            // Claimed before the dequeue: the dequeue itself notifies listeners.
            turnInFlight = true;
            QueuedCommand command = wakeQueue.dequeue(cmd -> cmd.agentId() == null
                && Strings.CS.equals("task-notification", cmd.mode()));
            if (command == null) {
                turnInFlight = false;
                return;
            }
            if (transcriptSink != null && StringUtils.isNotBlank(sessionId)) {
                transcriptSink.recordPromptStart(sessionId, "sdk");
            }
            start(new SessionHostSubmission(
                AttachmentRenderer.wrapQueuedCommandText(
                    command.text(), command.mode(), command.originKind()),
                null, null, null), true);
        }
    }

    /** Runs one turn; the returned stage completes when the turn ends. */
    CompletionStage<Void> submit(SessionHostSubmission submission) {
        synchronized (wakeLock) {
            turnInFlight = true;
        }
        return start(submission, false);
    }

    private CompletionStage<Void> start(SessionHostSubmission submission, boolean notification) {
        RemoteSubmissionPrompt assembled =
            RemoteSubmissionPrompt.assemble(submission, persister);
        String prompt = assembled.prompt();
        CompletableFuture<Void> done = new CompletableFuture<>();
        done.whenComplete((_, _) -> {
            synchronized (wakeLock) {
                turnInFlight = false;
            }
            wakeForQueuedNotification();
        });
        long startedNanos = System.nanoTime();
        String mode = StringUtils.defaultIfBlank(permissionModeSupplier.get(), "default");
        // Synchronous on the caller thread: the gateway's turn-scoped
        // subscription must observe onTurnStart before any message.
        events.onTurnStart(UserInput.of(prompt, prompt,
            assembled.pasted().isEmpty() ? null : assembled.pasted(), mode)
            .withInputOrigin(notification ? "task-notification" : "web"));
        triggerSessionTitling(prompt);
        Thread.ofVirtual().name("headless-turn", 0).start(() ->
            SessionCostState.runWith(costState, () -> runTurn(
                prompt, assembled, startedNanos, done, notification)));
        return done;
    }

    private void triggerSessionTitling(String prompt) {
        if (StringUtils.isBlank(prompt)) return;
        String stripped = prompt.stripLeading();
        if (Strings.CS.startsWith(stripped, "/") || Strings.CS.startsWith(stripped, "<")) return;
        if (onSummaryChanged != null && fallbackSummaryApplied.compareAndSet(false, true)) {
            String fallback = collapseToFallbackSummary(stripped);
            if (StringUtils.isNotBlank(fallback)) {
                onSummaryChanged.accept(fallback);
                emitTitleUpdated(fallback);
            }
        }
        if (titleCoordinator != null) {
            titleCoordinator.maybeGenerate(prompt).thenAccept(title -> {
                if (StringUtils.isBlank(title)) return;
                if (onSummaryChanged != null) {
                    onSummaryChanged.accept(title);
                }
                emitTitleUpdated(title);
            });
        }
    }

    private void emitTitleUpdated(String title) {
        events.onMessage(new SDKMessage.System(
            new SystemMessage(UUID.randomUUID().toString(), "ai_title", "info", title)));
    }

    private static String collapseToFallbackSummary(String prompt) {
        String singleLine = StringUtils.normalizeSpace(prompt);
        if (singleLine.length() <= FALLBACK_SUMMARY_MAX_CHARS) return singleLine;
        return singleLine.substring(0, FALLBACK_SUMMARY_MAX_CHARS - 1) + "\u2026";
    }

    private void runTurn(
            String prompt,
            RemoteSubmissionPrompt assembled,
            long startedNanos,
            CompletableFuture<Void> done,
            boolean notification) {
        boolean userCancel;
        boolean recordedApiError = false;
        ActiveInvocation active = new ActiveInvocation(permissionGate);
        try {
            Object effectivePrompt = prompt;
            SubmitOptions submitOptions = notification
                ? SubmitOptions.of("task-notification")
                    .withPromptIdentity(UUID.randomUUID().toString(), Instant.now())
                : SubmitOptions.withPastedContents("user", assembled.pasted());

            Optional<ParsedSlashCommand> parsedSlash = commandRegistry != null && commandContext != null
                ? SlashCommandParser.parse(prompt)
                : Optional.empty();
            if (parsedSlash.isPresent()
                    && SlashCommandParser.looksLikeCommand(parsedSlash.get().commandName())
                    && commandRegistry.find(parsedSlash.get().commandName()).isPresent()) {
                String cmdName = parsedSlash.get().commandName();
                CommandResult cmdResult = commandRegistry.dispatch(prompt.strip(), commandContext);
                if (!cmdResult.shouldQuery()) {
                    if (!cmdResult.silent() && StringUtils.isNotEmpty(cmdResult.output())) {
                        String displayOutput = Strings.CI.equals("compact", cmdName)
                            ? StringUtils.remove(cmdResult.output(), " (ctrl+o to see full summary)")
                            : cmdResult.output();
                        SystemMessage notice = MessageFactory.createCommandInputMessage(
                            displayOutput);
                        events.onMessage(new SDKMessage.System(notice));
                        boolean isClear = Strings.CI.equalsAny(cmdName, "clear", "reset", "new");
                        // CompactCommand records compact_boundary + <local-command-stdout> on success;
                        // only persist local_command here when compact failed or for other commands.
                        boolean alreadyPersistedByCompact = Strings.CI.equals("compact", cmdName)
                            && cmdResult.outputChannel() != CommandOutputChannel.STDERR;
                        if (cmdResult.persist() && !isClear && !alreadyPersistedByCompact
                                && transcriptSink != null && StringUtils.isNotBlank(sessionId)) {
                            transcriptSink.record(sessionId, notice);
                        }
                    }
                    if (transcriptSink != null && StringUtils.isNotBlank(sessionId)) {
                        transcriptSink.awaitPendingWrites(sessionId, ERROR_FLUSH_TIMEOUT_MS);
                    }
                    events.onTurnComplete(turnOutcome(
                        TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos)));
                    done.complete(null);
                    return;
                }
                PromptInvocation invocation = cmdResult.promptInvocation() != null
                    ? cmdResult.promptInvocation()
                    : PromptInvocation.text(cmdResult.output());
                HookDispatcher promptHooks = commandContext.session().hookDispatcher();
                var skillAttribution = commandContext.application().tooling() != null
                    ? commandContext.application().tooling().skillAttribution() : null;
                active.setHooks(promptHooks);
                HookDispatcher.HookOutcome expansionOutcome = PromptInvocationLifecycle.install(
                    invocation, prompt.strip(), cmdName, promptHooks, skillAttribution);
                if (!expansionOutcome.proceed() || expansionOutcome.preventContinuation()) {
                    String reason = expansionOutcome.hasBlockingErrors()
                        ? expansionOutcome.blockingErrors().getFirst()
                        : expansionOutcome.stopReason();
                    String noticeText = StringUtils.isNotBlank(reason)
                        ? "Prompt expansion blocked by hook: " + reason
                        : "Prompt expansion blocked by hook";
                    active.clear();
                    events.onMessage(new SDKMessage.System(
                        MessageFactory.createCommandInputMessage(noticeText)));
                    events.onTurnComplete(turnOutcome(
                        TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos)));
                    done.complete(null);
                    return;
                }
                if (permissionGate != null && !invocation.allowedTools().isEmpty()) {
                    List<PermissionRule> rules = CliPermissionRuleParser.parse(
                        invocation.allowedTools(), RuleSource.COMMAND);
                    if (!rules.isEmpty()) {
                        active.setRules(rules);
                        permissionGate.addRules(rules);
                    }
                }
                List<MessageContent> preceding = new ArrayList<>(invocation.precedingUserMessages());
                if (expansionOutcome.hasAdditionalContext()) {
                    expansionOutcome.additionalContexts().stream()
                        .filter(StringUtils::isNotBlank)
                        .map(MessageConstants::wrapInSystemReminder)
                        .map(MessageContent::ofText)
                        .forEach(preceding::add);
                }
                submitOptions = submitOptions
                    .asSlashCommand()
                    .withPromptOverrides(invocation.model(), invocation.effort())
                    .withPrecedingUserMessages(preceding);
                if (!invocation.suppressCommandPermissions()) {
                    submitOptions = submitOptions.withCommandPermissions(
                        invocation.allowedTools(), invocation.model());
                }
                if (invocation.suppressInitialAttachments()) {
                    submitOptions = submitOptions.withoutInitialAttachments();
                }
                effectivePrompt = invocation.scalarTextContent()
                        && invocation.content().size() == 1
                        && invocation.content().getFirst() instanceof TextBlock(String text1)
                    ? text1
                    : MessageContent.ofBlocks(invocation.content());
            }

            Iterator<SDKMessage> messages = engine.submission()
                .submitMessage(effectivePrompt, submitOptions);
            while (messages.hasNext()) {
                SDKMessage message = messages.next();
                if (message instanceof SDKMessage.Assistant assistant
                        && assistant.message() != null
                        && assistant.message().isApiErrorMessage()) {
                    recordedApiError = true;
                }
                if (message instanceof SDKMessage.Error(Exception error)) {
                    userCancel = engine.execution().getAbortController() != null
                        && engine.execution().getAbortController().isAborted();
                    if (!userCancel && !recordedApiError) {
                        persistTurnError(error);
                    } else if (transcriptSink != null && StringUtils.isNotBlank(sessionId)) {
                        transcriptSink.awaitPendingWrites(sessionId, ERROR_FLUSH_TIMEOUT_MS);
                    }
                    active.clear();
                    events.onError(error, userCancel);
                    done.complete(null);
                    return;
                }
                events.onMessage(message);
                maybeEmitGoalStatusNotice(message);
            }
            if (transcriptSink != null && StringUtils.isNotBlank(sessionId)) {
                transcriptSink.awaitPendingWrites(sessionId, ERROR_FLUSH_TIMEOUT_MS);
            }
            boolean aborted = isEngineAborted();
            active.clear();
            if (aborted) {
                events.onError(null, true);
            } else {
                events.onTurnComplete(turnOutcome(
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos)));
            }
            done.complete(null);
        } catch (RuntimeException failure) {
            if (!recordedApiError) {
                persistTurnError(failure);
            }
            active.clear();
            events.onError(failure, false);
            done.complete(null);
        } finally {
            active.clear();
        }
    }

    private static final class ActiveInvocation {
        private final PermissionGate gate;
        private HookDispatcher hooks;
        private List<PermissionRule> rules = List.of();

        private ActiveInvocation(PermissionGate gate) {
            this.gate = gate;
        }

        private void setHooks(HookDispatcher hooks) {
            this.hooks = hooks;
        }

        private void setRules(List<PermissionRule> rules) {
            this.rules = rules;
        }

        private void clear() {
            if (gate != null && !rules.isEmpty()) {
                List<PermissionRule> toRemove = rules;
                rules = List.of();
                gate.removeRules(toRemove::contains);
            }
            if (hooks != null) {
                HookDispatcher toClear = hooks;
                hooks = null;
                PromptInvocationLifecycle.clear(toClear);
            }
        }
    }

    private void maybeEmitGoalStatusNotice(SDKMessage message) {
        if (!(message instanceof SDKMessage.Attachment att)
                || !Strings.CS.equals("goal_status", att.attachmentType())
                || StringUtils.isBlank(att.content())) {
            return;
        }
        try {
            GoalStatusAttachment status = JsonUtils.getMapper()
                .readValue(att.content(), GoalStatusAttachment.class);
            if (status.hasSentinelMarker() || (!status.met() && !status.hasFailedMarker())) {
                return;
            }
            long duration = status.durationMs() != null ? status.durationMs() : 0L;
            int turns = status.iterations() != null ? status.iterations() : 0;
            long tokens = status.tokens() != null ? status.tokens() : 0L;
            String stats = " (" + FormatUtils.formatDuration(duration, true, true)
                + " · " + turns + " " + (turns == 1 ? "turn" : "turns")
                + " · " + FormatUtils.formatTokens(tokens) + " tokens)";
            String prefix = status.hasFailedMarker() ? "Goal could not be achieved" : "Goal achieved";
            String detail = StringUtils.isNotBlank(status.reason()) ? ": " + status.reason().trim() : "";
            events.onMessage(new SDKMessage.System(new SystemMessage(
                UUID.randomUUID().toString(),
                "informational",
                status.hasFailedMarker() ? "warning" : "info",
                prefix + stats + detail)));
        } catch (Exception _) {
            // Best-effort projection of goal_status onto WebUI system stream.
        }
    }

    private void persistTurnError(Throwable error) {
        if (transcriptSink == null || StringUtils.isBlank(sessionId) || error == null) {
            return;
        }
        String detail = describeError(error);
        AssistantMessage apiError = MessageFactory.createAssistantAPIErrorMessage(
            "API Error: " + detail, null, "api_error");
        transcriptSink.record(sessionId, apiError);
        transcriptSink.awaitPendingWrites(sessionId, ERROR_FLUSH_TIMEOUT_MS);
    }

    private static String describeError(Throwable error) {
        String message = error.getMessage();
        if (StringUtils.isNotBlank(message)) {
            return message.trim();
        }
        Throwable cause = error.getCause();
        if (cause != null && StringUtils.isNotBlank(cause.getMessage())) {
            return cause.getMessage().trim();
        }
        return error.getClass().getSimpleName();
    }

    private boolean isEngineAborted() {
        try {
            var execution = engine.execution();
            return execution != null
                && execution.getAbortController() != null
                && execution.getAbortController().isAborted();
        } catch (UnsupportedOperationException _) {
            return false;
        }
    }

    private static TurnOutcome turnOutcome(long elapsedMs) {
        return new TurnOutcome(false, false, false, false, false, elapsedMs, null, null, null, null);
    }

    /** Message-level prior conversation for a resumed session; may be empty. */
    record PriorConversation(List<Message> messages) {
        PriorConversation {
            messages = List.copyOf(messages);
        }
    }
}
