package com.claudecode.cli;

import com.claudecode.commands.CommandContext;
import com.claudecode.commands.CommandRegistry;
import com.claudecode.commands.CommandResult;
import com.claudecode.commands.parsing.ParsedSlashCommand;
import com.claudecode.commands.parsing.SlashCommandParser;
import com.claudecode.commands.prompt.PromptInvocation;
import com.claudecode.core.engine.SessionCostState;
import com.claudecode.core.engine.SubmitOptions;
import com.claudecode.core.engine.TranscriptSink;
import com.claudecode.core.message.AssistantMessage;
import com.claudecode.core.message.Message;
import com.claudecode.core.message.MessageContent;
import com.claudecode.core.message.MessageFactory;
import com.claudecode.core.message.SDKMessage;
import com.claudecode.core.message.SystemMessage;
import com.claudecode.core.message.TextBlock;
import com.claudecode.runtime.query.QuerySession;
import com.claudecode.runtime.sessionhost.RemoteSubmissionPrompt;
import com.claudecode.runtime.sessionhost.SessionHostSubmission;
import com.claudecode.runtime.turn.SessionEventHub;
import com.claudecode.runtime.turn.TurnOutcome;
import com.claudecode.runtime.turn.UserInput;
import java.util.Iterator;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;

/** Bridges gateway submissions onto one headless {@code QuerySession}. */
final class HeadlessTurnDriver {

    private static final long ERROR_FLUSH_TIMEOUT_MS = 2_000L;

    private final QuerySession engine;
    private final SessionEventHub events;
    private final RemoteSubmissionPrompt.FilePersister persister;
    private final Supplier<String> permissionModeSupplier;
    private final TranscriptSink transcriptSink;
    private final String sessionId;
    private final SessionCostState costState;
    private final CommandRegistry commandRegistry;
    private final CommandContext commandContext;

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
    }

    /** Runs one turn; the returned stage completes when the turn ends. */
    CompletionStage<Void> submit(SessionHostSubmission submission) {
        RemoteSubmissionPrompt assembled =
            RemoteSubmissionPrompt.assemble(submission, persister);
        String prompt = assembled.prompt();
        CompletableFuture<Void> done = new CompletableFuture<>();
        long startedNanos = System.nanoTime();
        String mode = StringUtils.defaultIfBlank(permissionModeSupplier.get(), "default");
        // Synchronous on the caller thread: the gateway's turn-scoped
        // subscription must observe onTurnStart before any message.
        events.onTurnStart(UserInput.of(prompt, prompt,
            assembled.pasted().isEmpty() ? null : assembled.pasted(), mode)
            .withInputOrigin("web"));
        Thread.ofVirtual().name("headless-turn", 0).start(() ->
            SessionCostState.runWith(costState, () -> runTurn(
                prompt, assembled, startedNanos, done)));
        return done;
    }

    private void runTurn(
            String prompt,
            RemoteSubmissionPrompt assembled,
            long startedNanos,
            CompletableFuture<Void> done) {
        boolean userCancel;
        boolean recordedApiError = false;
        try {
            Object effectivePrompt = prompt;
            SubmitOptions submitOptions = SubmitOptions.withPastedContents(
                "user", assembled.pasted());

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
                        SystemMessage notice = MessageFactory.createCommandInputMessage(
                            cmdResult.output());
                        events.onMessage(new SDKMessage.System(notice));
                        boolean isClear = Strings.CI.equalsAny(cmdName, "clear", "reset", "new");
                        if (cmdResult.persist() && !isClear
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
                submitOptions = submitOptions
                    .asSlashCommand()
                    .withPromptOverrides(invocation.model(), invocation.effort())
                    .withPrecedingUserMessages(invocation.precedingUserMessages());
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
                    events.onError(error, userCancel);
                    done.complete(null);
                    return;
                }
                events.onMessage(message);
            }
            if (transcriptSink != null && StringUtils.isNotBlank(sessionId)) {
                transcriptSink.awaitPendingWrites(sessionId, ERROR_FLUSH_TIMEOUT_MS);
            }
            boolean aborted = isEngineAborted();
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
            events.onError(failure, false);
            done.complete(null);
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
