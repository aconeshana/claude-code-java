package com.claudecode.runtime.query;

import com.claudecode.core.engine.AbortController;
import com.claudecode.core.engine.FileChangeListener;
import com.claudecode.core.engine.HookDispatcher;
import com.claudecode.core.engine.PermissionAskCallback;
import com.claudecode.core.engine.PermissionUpdate;
import com.claudecode.core.engine.PermissionUpdateJsonCodec;
import com.claudecode.core.engine.PostToolUseOutputResult;
import com.claudecode.core.engine.SessionCostState;
import com.claudecode.core.engine.ToolContextModifier;
import com.claudecode.core.engine.ToolExecutionContext;
import com.claudecode.core.engine.ToolExecutor;
import com.claudecode.core.engine.ToolResult;
import com.claudecode.core.engine.ToolResultContentForm;
import com.claudecode.core.error.ErrorUtils;
import com.claudecode.core.message.AssistantMessage;
import com.claudecode.core.message.AttachmentMessage;
import com.claudecode.core.message.ContentBlock;
import com.claudecode.core.message.HookErrorDuringExecutionAttachment;
import com.claudecode.core.message.Message;
import com.claudecode.core.message.MessageConstants;
import com.claudecode.core.message.MessageContent;
import com.claudecode.core.message.MessageFactory;
import com.claudecode.core.message.MessageOrigin;
import com.claudecode.core.message.ProgressMessage;
import com.claudecode.core.message.SDKMessage;
import com.claudecode.core.message.SystemMessage;
import com.claudecode.core.message.TextBlock;
import com.claudecode.core.message.ToolResultBlock;
import com.claudecode.core.message.ToolUseBlock;
import com.claudecode.core.message.UserMessage;
import com.claudecode.core.model.PermissionModeKind;
import com.claudecode.core.queue.InterruptBehavior;
import com.claudecode.core.serialization.JsonUtils;
import com.claudecode.core.telemetry.OtelNames;
import com.claudecode.core.telemetry.TelemetryBridge;
import com.claudecode.core.telemetry.TelemetrySpan;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * One tool-use turn's single-tool execution step, shared by every {@link ToolRunner} implementation
 * so serial and concurrent execution cannot drift in permission/hook/context/result-message
 * behavior.
 */
final class ToolExecution {

    private static final Logger log = LoggerFactory.getLogger(ToolExecution.class);

    private ToolExecution() {}

    /**
     * Outcome of running one tool via {@link #step}.
     *
     * @param error              whether the tool call errored (is_error result or exception)
     * @param lastError          the exception thrown, if any (soft is_error results have none)
     * @param preventContinuation a hook demanded the whole query stop
     * @param stopReason         hook-supplied reason when {@code preventContinuation}
     * @param structuredOutput   the StructuredOutput payload, or {@code null}
     */
    public record StepResult(
        boolean error,
        Exception lastError,
        boolean preventContinuation,
        String stopReason,
        JsonNode structuredOutput) {}

    /**
     * Built result of one tool, without the history append / stream emit — the
     * caller decides ordering (serial = immediate, concurrent = after join).
     *
     * @param tub          the tool-use block this result answers
     * @param resultMsg    the tool_result user message (already assembled)
     * @param structuredOutput the StructuredOutput payload, or {@code null}
     * @param error        whether the tool call errored
     * @param lastError    the exception thrown, if any
     */
    public record ToolStep(
        ToolUseBlock tub,
        UserMessage resultMsg,
        JsonNode structuredOutput,
        boolean error,
        Exception lastError,
        boolean preventContinuation,
        String stopReason,
        List<Message> newMessages,
        Runnable afterResultEmitted) {}

    /**
     * Serial entry point: runs one tool, appends its result to history, emits it,
     * and returns the folded outcome. Order is the caller's iteration order.
     */
    public static StepResult step(
        ToolUseBlock tub,
        DefaultQuerySession engine,
        Consumer<SDKMessage> emit,
        String sourceAssistantUuid
    ) {
        ToolStep ts = execute(tub, engine, null, emit, sourceAssistantUuid);
        engine.getMutableMessages().add(ts.resultMsg());
        emit.accept(new SDKMessage.User(ts.resultMsg()));
        runAfterResultEmitted(ts.afterResultEmitted());
        QueryHelpers.recordTranscript(engine, ts.resultMsg());
        // Inject any extra conversation messages the tool run produced

        if (ts.newMessages() != null) {
            for (Message m : ts.newMessages()) {
                engine.getMutableMessages().add(m);
                SDKMessage wrapped = toSdkMessage(m);
                if (wrapped != null) emit.accept(wrapped);
                QueryHelpers.recordTranscript(engine, m);
            }
        }
        return new StepResult(ts.error(), ts.lastError(),
            ts.preventContinuation(), ts.stopReason(), ts.structuredOutput());
    }

    /**
     * Core tool execution shared by every runner. Builds the tool_result
     * {@link UserMessage} (and captures the structured-output payload) but does
     * NOT append it to history or emit it — the caller is responsible for
     * ordering. {@code siblingAbort} (may be {@code null}) is the per-batch
     * abort signal used for sibling-cancel on a Bash error in concurrent runs;
     * when non-null it is honored alongside the engine-level abort.
     */
    public static ToolStep execute(
        ToolUseBlock tub,
        DefaultQuerySession engine,
        AbortController siblingAbort,
        Consumer<SDKMessage> emit,
        String sourceAssistantUuid
    ) {
        engine.sessionMetricsTracker().toolCall(tub.id());
        try {
            return executeTracked(tub, engine, siblingAbort, emit, sourceAssistantUuid);
        } finally {
            engine.sessionMetricsTracker().toolResult(tub.id());
        }
    }

    private static ToolStep executeTracked(
        ToolUseBlock tub,
        DefaultQuerySession engine,
        AbortController siblingAbort,
        Consumer<SDKMessage> emit,
        String sourceAssistantUuid
    ) {
        JsonNode input = tub.input();
        AbortController abortCtrl = (siblingAbort != null) ? siblingAbort : engine.getAbortController();

        if (abortCtrl.isAborted()) {

            // sibling error (hasErrored) wins over a plain engine abort, so the
            // tool that triggered the cascade — and any sibling — report the
            // sibling-error text rather than the user-reject text.
            String cancelText = (abortCtrl == siblingAbort
                    && siblingAbort.isAborted()
                    && MessageConstants.SIBLING_ERROR_REASON.equals(siblingAbort.getReason()))
                ? MessageConstants.siblingErrorMessage(tub.name())
                : MessageConstants.abortMessage(engine.getAbortController().getReason());
            UserMessage cancelMsg = new UserMessage(
                UUID.randomUUID().toString(),
                MessageContent.ofToolResult(tub.id(),
                    List.of(new TextBlock(cancelText)), true),
                false, false, null, MessageOrigin.USER, null, Instant.now(), null, null, null,
                sourceAssistantUuid);
            return new ToolStep(tub, cancelMsg, null, false, null, false, null, null, null);
        }

        // ---- Unwrap progressive ToolInvoke(tool_name, arguments) for hook/LSP/MCP attribution
        // while keeping tub.id() on the wire ToolResultBlock.
        boolean isToolInvokeWrapper = Strings.CS.equals("ToolInvoke", tub.name())
            && input != null
            && StringUtils.isNotBlank(input.path("tool_name").asText(null))
            && !Strings.CS.equals("ToolInvoke", input.path("tool_name").asText(null).strip());
        String effectiveToolName = isToolInvokeWrapper
            ? input.path("tool_name").asText().strip()
            : tub.name();
        JsonNode effectiveInput = isToolInvokeWrapper
            ? (input.has("arguments") && input.get("arguments").isObject()
                ? input.get("arguments")
                : JsonUtils.getMapper().createObjectNode())
            : input;

        // ---- Tool Pre/Post hook dispatch.
        boolean preventContinuation = false;
        String stopReason = null;
        List<Message> hookContextMessages = new ArrayList<>();
        JsonNode preSpecificOutput = null;
        HookDispatcher hooks = engine.getHookDispatcher();
        if (hooks != null) {
            HookDispatcher.HookOutcome pre = hooks.dispatchPreToolUseWithOutcome(
                effectiveToolName, effectiveInput, tub.id());
            if (pre.preventContinuation()) {
                preventContinuation = true;
                stopReason = pre.stopReason();
            }
            appendHookContexts(hookContextMessages, pre);
            if (!pre.proceed()) {

                // result and never executes the tool. Synthesize a denial result.
                String deny = String.join("\n", pre.blockingErrors());
                if (StringUtils.isBlank(deny) && pre.hasAdditionalContext()) {
                    deny = pre.additionalContext();
                }
                if (StringUtils.isBlank(deny)) {
                    deny = "blocked by PreToolUse hook";
                }
                UserMessage deniedMsg = new UserMessage(
                    UUID.randomUUID().toString(),
                    MessageContent.ofToolResult(tub.id(),
                        List.of(new TextBlock(deny)), true),
                    false, false, "Error: " + deny, MessageOrigin.USER, null, Instant.now(), null, null, null,
                    sourceAssistantUuid);
                engine.addPermissionDenial(new SDKMessage.PermissionDenial(
                    Strings.CS.equals("Agent", effectiveToolName) ? "Task" : effectiveToolName,
                    tub.id(), permissionDenialInput(effectiveInput)));
                return new ToolStep(tub, deniedMsg, null, true, null, preventContinuation, stopReason, null, null);
            }
            JsonNode updatedInput = pre.specificOutput("PreToolUse")
                .map(output -> output.get("updatedInput"))
                .orElse(null);
            if (updatedInput != null && updatedInput.isObject()) {
                effectiveInput = updatedInput.deepCopy();
                if (isToolInvokeWrapper) {
                    ObjectNode wrapped = input.isObject()
                        ? ((ObjectNode) input.deepCopy())
                        : JsonUtils.getMapper().createObjectNode();
                    wrapped.put("tool_name", effectiveToolName);
                    wrapped.set("arguments", effectiveInput);
                    input = wrapped;
                } else {
                    input = effectiveInput;
                }
            }
            preSpecificOutput = pre.specificOutput("PreToolUse").orElse(null);
        }

        // Per-call execution context, honoring the engine's configured
        // workingDirectory (NOT the process cwd) — ToolRunnerWorkingDirectoryTest.
        ToolExecutionContext.ProgressSink stampedSink = buildProgressSink(
            engine.getConfig().progressSink(), emit, tub.id());
        PermissionModeKind currentPermissionMode = null;
        var permissionModeSupplier = engine.getConfig().permissionModeSupplier();
        if (permissionModeSupplier != null) {
            try {
                currentPermissionMode = permissionModeSupplier.get();
            } catch (RuntimeException _) {
                // The live permission subsystem may be tearing down. Preserve
                // the legacy null snapshot instead of failing the tool call.
            }
        }
        PermissionAskCallback permissionAskCallback = permissionHookCallback(
            engine.getPermissionAskCallback(), hooks, preSpecificOutput,
            effectiveToolName, effectiveInput, tub.id(), engine.getAbortController());
        ToolExecutionContext.ToolDurationTiming toolDurationTiming =
            new ToolExecutionContext.ToolDurationTiming(
                SessionCostState.get()::recordToolDuration);
        ToolExecutionContext ctx = ToolExecutionContext
            .builder(abortCtrl, engine.getSessionId())
            .workingDirectory(engine.getConfig().workingDirectory())
            .progressSink(stampedSink)
            .permissionAskCallback(permissionAskCallback)
            .fileStateCache(engine.getFileStateCache())
            .fileHistoryManager(engine.getFileHistoryManager())
            .currentUserMessageId(sourceAssistantUuid)
            .messageQueueManager(engine.getMessageQueue())
            .agentId(engine.getConfig().agentId())
            .agentDepth(engine.getConfig().agentDepth())
            .subagentMaxDepthSnapshot(engine.getConfig().subagentMaxDepthSnapshot())
            .nestedMemoryAttachmentTriggers(engine.getNestedMemoryAttachmentTriggers())
            .loadedNestedMemoryPaths(engine.getLoadedNestedMemoryPaths())
            .teamMemoryEnabled(engine.getConfig().teamMemoryEnabledSupplier().get())
            .currentModel(engine.getConfig().model())
            .sandboxConfig(engine.getConfig().sandboxConfigSupplier().get())
            .readDenyIgnorePatterns(engine.getConfig().readDenyIgnorePatternsSupplier().get())
            .toolUseId(tub.id())
            .toolDurationTiming(toolDurationTiming)
            .turnTokenBudget(engine.getTurnTokenBudget())
            .workingDirectoryController(engine.workingDirectoryController())
            .enabledTools(engine.getConfig().liveToolNames())
            .permissionDenialSink(engine.permissionDenialRecorder())
            .currentPermissionMode(currentPermissionMode)
            .conversationMessages(engine.getMessages())
            .renderedSystemPrompt(engine.fetchSystemPromptParts())
            .thinkingEnabled(engine.getConfig().isThinkingEnabled())
            .thinkingBudgetTokens(engine.getConfig().thinkingBudgetTokens())
            .thinkingDisplay(engine.getConfig().thinkingDisplay())
            .build();

        ToolExecutor executor = engine.getConfig().toolExecutor();
        ToolExecutor.McpAttribution mcpAttribution = executor.mcpAttribution(effectiveToolName);
        if (mcpAttribution != null) {

            engine.activateMcpAttribution(
                mcpAttribution.serverName(), mcpAttribution.toolName());
        }
        long toolSpanStartNanos = System.nanoTime();
        TelemetrySpan toolSpan = QueryOtelInstrumentation.startToolSpan(
            engine, effectiveToolName, tub.id(), effectiveInput, mcpAttribution);
        ToolResult result;
        String toolSpanResultText = null;
        long toolStartMs = System.currentTimeMillis();
        try (TelemetrySpan.Scope _ = toolSpan.makeCurrent()) {
            PermissionAskCallback trackedAskCallback = wrapPermissionAskTelemetry(
                permissionAskCallback, engine, effectiveToolName, tub.id(), effectiveInput,
                mcpAttribution, currentPermissionMode);
            ToolExecutionContext trackedCtx = trackedAskCallback == permissionAskCallback
                ? ctx
                : rebuildContextWithAskCallback(ctx, trackedAskCallback);
            long callStartNanos = System.nanoTime();
            try {
                result = executor.execute(tub.name(), input, trackedCtx);
                long execElapsedMs = resolveExecutionDurationMs(toolDurationTiming, callStartNanos);
                String errText = result.isError()
                    ? MessageConstants.extractTextContent(result.content(), "\n").trim() : null;
                String resultText = MessageConstants.extractTextContent(result.content(), "\n");
                toolSpanResultText = resultText;
                QueryOtelInstrumentation.emitToolResult(
                    engine, effectiveToolName, tub.id(), effectiveInput, mcpAttribution,
                    !result.isError(), execElapsedMs,
                    result.isError() ? "tool_error" : null, errText, resultText);
            } catch (Throwable failure) {
                long execElapsedMs = resolveExecutionDurationMs(toolDurationTiming, callStartNanos);
                QueryOtelInstrumentation.emitToolResult(
                    engine, effectiveToolName, tub.id(), effectiveInput, mcpAttribution,
                    false, execElapsedMs, failure.getClass().getSimpleName(),
                    ErrorUtils.message(failure), null);
                throw failure;
            }
        } catch (Throwable failure) {
            if (ErrorUtils.isFatalJvmError(failure)) {
                throw (Error) failure;
            }
            Exception recordedFailure = ErrorUtils.asException(failure);
            log.warn("[TOOL] Tool execution failed [sessionId={}, tool={}, toolUseId={}, "
                    + "agentId={}, aborted={}, failureType={}]",
                engine.getSessionId(), effectiveToolName, tub.id(), engine.getConfig().agentId(),
                engine.getAbortController().isAborted(), failure.getClass().getName(),
                ErrorUtils.redactedForLogging(failure));
            // Tool errors never terminate the query.
            String errorText = "Tool execution failed: " + ErrorUtils.message(failure);
            HookDispatcher.HookOutcome failureOutcome = dispatchPostToolUseFailure(
                hooks, effectiveToolName, tub.id(), effectiveInput, errorText,
                engine.getAbortController().isAborted());
            if (failureOutcome.preventContinuation()) {
                preventContinuation = true;
                stopReason = failureOutcome.stopReason();
            }
            appendHookContexts(hookContextMessages, failureOutcome);
            UserMessage errMsg = new UserMessage(
                UUID.randomUUID().toString(),
                MessageContent.ofToolResult(tub.id(),
                    List.of(new TextBlock(errorText)), true),
                false, false, null, MessageOrigin.USER, null, Instant.now(), null, null, null,
                sourceAssistantUuid);
            return new ToolStep(tub, errMsg, null, true, recordedFailure, preventContinuation,
                stopReason, List.copyOf(hookContextMessages), null);
        } finally {
            QueryOtelInstrumentation.finishToolSpan(
                toolSpan, Math.max(0L, (System.nanoTime() - toolSpanStartNanos) / 1_000_000L),
                toolSpanResultText);
            if (!toolDurationTiming.handled()) {
                toolDurationTiming.recordElapsed(
                    Math.max(0L, System.currentTimeMillis() - toolStartMs));
            }
        }

        ToolContextModifier modifier = result.contextModifier();
        if (modifier != null && !modifier.isEmpty()) {
            engine.applyContextModifier(modifier);
        }

        if (siblingAbort != null && siblingAbort.isAborted()
                && !steerSparesThisTool(engine, tub) && !result.isError()) {
            String cancelText = engine.getAbortController().isAborted()
                ? MessageConstants.CANCEL_MESSAGE
                : MessageConstants.siblingErrorMessage(tub.name());
            UserMessage cancelMsg = new UserMessage(
                UUID.randomUUID().toString(),
                MessageContent.ofToolResult(tub.id(),
                    List.of(new TextBlock(cancelText)), true),
                false, false, null, MessageOrigin.USER, null, Instant.now(), null, null, null,
                sourceAssistantUuid);
            return new ToolStep(tub, cancelMsg, null, false, null, preventContinuation, stopReason, null, null);
        }

        JsonNode hookUpdatedOutput = null;
        if (hooks != null) {
            HookDispatcher.HookOutcome post;
            if (result.isError()) {
                String errorText = MessageConstants.extractTextContent(result.content(), "\n").trim();
                post = dispatchPostToolUseFailure(hooks, effectiveToolName, tub.id(), effectiveInput,
                    errorText, engine.getAbortController().isAborted());
            } else {
                JsonNode toolOutput = result.toolUseResult() instanceof JsonNode n ? n : null;
                post = hooks.dispatchPostToolUseWithOutcome(
                    effectiveToolName, effectiveInput, toolOutput, tub.id());
            }
            if (post.preventContinuation()) {
                preventContinuation = true;
                stopReason = post.stopReason();
            }
            appendHookContexts(hookContextMessages, post);
            if (!result.isError()) {
                JsonNode specific = post.specificOutput("PostToolUse").orElse(null);
                if (specific != null) {
                    JsonNode updated = specific.get("updatedToolOutput");
                    if (updated == null || updated.isNull()) {
                        updated = specific.get("updatedMCPToolOutput");
                    }
                    if (updated != null && !updated.isNull()) {
                        hookUpdatedOutput = updated.deepCopy();
                    }
                }
            }
        }

        if (hookUpdatedOutput != null) {
            PostToolUseOutputResult replacement = executor.processPostToolUseOutput(
                effectiveToolName, effectiveInput, hookUpdatedOutput, result, ctx);
            switch (replacement) {
                case PostToolUseOutputResult.Applied applied -> result = applied.result();
                case PostToolUseOutputResult.Rejected rejected -> hookContextMessages.add(
                    new AttachmentMessage(UUID.randomUUID().toString(),
                        new HookErrorDuringExecutionAttachment(
                            rejected.reason(), "PostToolUse:" + effectiveToolName,
                            tub.id(), "PostToolUse")));
            }
        }

        // LSP passive-diagnostics hook: notify after a successful Write/Edit.
        if (!result.isError()
                && (Strings.CS.equals("Write", effectiveToolName)
                    || Strings.CS.equals("Edit", effectiveToolName))
                && effectiveInput != null) {
            FileChangeListener listener = engine.getFileChangeListener();
            if (listener != null) {
                JsonNode fp = effectiveInput.get("file_path");
                if (fp != null && fp.isTextual()) {
                    listener.onFileChanged(Path.of(fp.asText()), effectiveToolName);
                }
            }
        }

        UserMessage resultMsg;
        if (result.acceptFeedback() != null || !result.userFeedbackBlocks().isEmpty()) {
            ToolResultBlock trb = new ToolResultBlock(
                tub.id(), result.content(), result.isError(), result.includeIsErrorField(),
                preservesToolResultBlocks(result));
            List<ContentBlock> resultBlocks = new ArrayList<>();
            resultBlocks.add(trb);
            if (result.acceptFeedback() != null) {
                resultBlocks.add(new TextBlock(result.acceptFeedback()));
            }
            resultBlocks.addAll(result.userFeedbackBlocks());
            resultMsg = new UserMessage(
                UUID.randomUUID().toString(),
                MessageContent.ofBlocks(List.copyOf(resultBlocks)),
                false, false,
                result.toolUseResult(),
                MessageOrigin.USER, null, Instant.now(), null, null, null,
                sourceAssistantUuid, null, result.mcpMeta());
        } else {
            resultMsg = new UserMessage(
                UUID.randomUUID().toString(),
                MessageContent.ofBlocks(List.of(new ToolResultBlock(
                    tub.id(), result.content(), result.isError(), result.includeIsErrorField(),
                    preservesToolResultBlocks(result)))),
                false, false,
                result.toolUseResult(),
                MessageOrigin.USER, null, Instant.now(), null, null, null,
                sourceAssistantUuid, null, result.mcpMeta());
        }

        // Thread the structured_output payload: captured generically from any tool

        // special-casing a tool name. The legacy hard-coded "StructuredOutput"
        // tool-name fallback is kept for backward compatibility.
        JsonNode structuredOutput = result.structuredOutput();
        if (structuredOutput == null
                && Strings.CS.equals("StructuredOutput", tub.name())
                && result.toolUseResult() instanceof JsonNode node) {
            structuredOutput = node;
        }

        List<Message> newMessages = mergeMessages(result.newMessages(), hookContextMessages);
        return new ToolStep(tub, resultMsg, structuredOutput, result.isError(), null,
            preventContinuation, stopReason, newMessages, result.afterResultEmitted());
    }

    /**
     * Wraps the engine's progress sink for one tool call, adding the tool-use identity
     * the tool itself does not know and fanning each update out to two consumers.
     *
     * @param parentSink the engine's configured sink; {@code NOOP} when unset
     * @param emit       the message-stream consumer, or {@code null} when unset
     * @param toolUseId  the id of the tool call these updates belong to
     */
    private static ToolExecutionContext.ProgressSink buildProgressSink(
            ToolExecutionContext.ProgressSink parentSink,
            Consumer<SDKMessage> emit,
            String toolUseId) {
        if (parentSink == ToolExecutionContext.ProgressSink.NOOP && emit == null) {
            return ToolExecutionContext.ProgressSink.NOOP;
        }
        return update -> {
            ToolExecutionContext.ProgressUpdate stamped = update.withIdentity(toolUseId, null);
            if (parentSink != ToolExecutionContext.ProgressSink.NOOP) {
                parentSink.accept(stamped);
            }
            if (stamped.dataType() != null && !stamped.uiAffordanceOnly() && emit != null) {
                emit.accept(new SDKMessage.Progress(
                    MessageFactory.createProgressMessage(
                        stamped.toolUseId(), stamped.parentToolUseId(),
                        toProgressData(stamped))));
            }
        };
    }

    private static ProgressMessage.ProgressData toProgressData(
            ToolExecutionContext.ProgressUpdate stamped) {
        return new ProgressMessage.ProgressData(
            stamped.dataType(),
            stamped.output(),
            stamped.fullOutput(),
            stamped.elapsedSeconds(),
            stamped.totalLines(),
            stamped.totalBytes(),
            stamped.timeoutMs(),
            null,
            !stamped.complete(),
            stamped.agentMessage(),
            stamped.prompt(),
            stamped.agentId(),
            stamped.progressValue(),
            stamped.total(),
            stamped.progressMessage(),
            stamped.query(),
            stamped.resultCount(),
            stamped.resolvedModel());
    }

    private static boolean steerSparesThisTool(DefaultQuerySession engine, ToolUseBlock tub) {
        if (!Strings.CS.equals("interrupt", engine.getAbortController().getReason())) {
            return false;
        }
        try {
            return engine.getConfig().toolExecutor().interruptBehavior(tub.name())
                == InterruptBehavior.BLOCK;
        } catch (RuntimeException _) {
            return false;
        }
    }

    private static HookDispatcher.HookOutcome dispatchPostToolUseFailure(
            HookDispatcher hooks, String toolName, String toolUseId, JsonNode input,
            String error, boolean isInterrupt) {
        if (hooks == null) return HookDispatcher.HookOutcome.PROCEED;
        return hooks.dispatchPostToolUseFailureWithOutcome(
            toolName, input, toolUseId, error, isInterrupt);
    }

    private static void appendHookContexts(List<Message> target,
                                           HookDispatcher.HookOutcome outcome) {
        for (String context : outcome.additionalContexts()) {
            if (StringUtils.isNotBlank(context)) {
                target.add(MessageFactory.createUserMessage(
                    MessageConstants.wrapInSystemReminder(context), true));
            }
        }
    }

    private static List<Message> mergeMessages(List<Message> toolMessages,
                                               List<Message> hookMessages) {
        if ((toolMessages == null || toolMessages.isEmpty()) && hookMessages.isEmpty()) {
            return null;
        }
        var merged = new ArrayList<Message>();
        if (toolMessages != null) merged.addAll(toolMessages);
        merged.addAll(hookMessages);
        return List.copyOf(merged);
    }

    private static PermissionAskCallback permissionHookCallback(
            PermissionAskCallback delegate, HookDispatcher hooks, JsonNode preSpecific,
            String toolName, JsonNode input, String toolUseId,
            AbortController abortController) {
        if (hooks == null && delegate == null) return null;
        return context -> {
            String preDecision = preSpecific == null
                ? "" : preSpecific.path("permissionDecision").asText("");
            if (Strings.CS.equals("allow", preDecision)) {
                return PermissionAskCallback.Result.allowWithInput(input);
            }
            HookDispatcher.HookOutcome request = hooks == null
                ? HookDispatcher.HookOutcome.PROCEED
                : hooks.dispatchPermissionRequestWithOutcome(toolName, input, toolUseId);
            JsonNode decision = request.specificOutput("PermissionRequest")
                .map(output -> output.get("decision")).orElse(null);
            if (decision != null && decision.isObject()) {
                String behavior = decision.path("behavior").asText();
                if (Strings.CS.equals("allow", behavior)) {
                    JsonNode updated = decision.get("updatedInput");
                    List<PermissionUpdate> updates = PermissionUpdateJsonCodec.fromJson(
                        decision.get("updatedPermissions"));
                    return PermissionAskCallback.Result.allowWithInputAndPermissions(
                        updated != null && updated.isObject() ? updated : null, updates);
                }
                if (Strings.CS.equals("deny", behavior)) {
                    String message = decision.path("message").asText("Permission denied by hook");
                    if (decision.path("interrupt").asBoolean(false) && abortController != null) {
                        abortController.abort(message);
                    }
                    return PermissionAskCallback.Result.denyWithDirectMessage(message);
                }
            }
            if (hooks != null && delegate != null) {
                hooks.dispatchNotification(
                    "Claude needs your permission to use " + toolName,
                    "Permission required", "permission_prompt");
            }
            PermissionAskCallback.Result answer = delegate != null
                ? delegate.ask(context) : PermissionAskCallback.Result.deny();
            if (!answer.allowed() && hooks != null) {
                String reason = answer.feedback() != null ? answer.feedback() : "User denied permission";
                HookDispatcher.HookOutcome denied = hooks.dispatchPermissionDeniedWithOutcome(
                    toolName, input, toolUseId, reason);
                boolean retry = denied.specificOutput("PermissionDenied")
                    .map(output -> output.path("retry").asBoolean(false)).orElse(false);
                if (retry && delegate != null) {
                    return delegate.ask(context);
                }
            }
            return answer;
        };
    }

    private static long resolveExecutionDurationMs(
            ToolExecutionContext.ToolDurationTiming timing, long callStartNanos) {
        if (timing != null) {
            if (timing.reported()) {
                return Math.max(0L, timing.recordedElapsedMs());
            }
            if (timing.handled()) {
                return 0L;
            }
        }
        return Math.max(0L, (System.nanoTime() - callStartNanos) / 1_000_000L);
    }

    private static PermissionAskCallback wrapPermissionAskTelemetry(
            PermissionAskCallback delegate,
            DefaultQuerySession engine,
            String toolName,
            String toolUseId,
            JsonNode input,
            ToolExecutor.McpAttribution mcpAttribution,
            PermissionModeKind permissionMode) {
        if (delegate == null || !TelemetryBridge.isEnabled()) {
            return delegate;
        }
        return askCtx -> {
            long blockedStartNanos = System.nanoTime();
            TelemetrySpan blockedSpan = TelemetryBridge.startSpan(
                OtelNames.SPAN_TOOL_BLOCKED_ON_USER, "tool.blocked_on_user",
                Map.of(), QueryOtelInstrumentation.agentContext(engine, null));
            try (TelemetrySpan.Scope _ = blockedSpan.makeCurrent()) {
                PermissionAskCallback.Result answer = delegate.ask(askCtx);
                String decision = answer != null && answer.allowed() ? "accept" : "reject";
                String source = answer != null && answer.allowed()
                    ? (!answer.updatedPermissions().isEmpty() ? "user_permanent" : "user_temporary")
                    : "user_reject";
                if (blockedSpan.isRecording()) {
                    blockedSpan.setAttribute(
                        "duration_ms", Math.max(0L, (System.nanoTime() - blockedStartNanos) / 1_000_000L));
                    blockedSpan.setAttribute("decision", decision);
                    blockedSpan.setAttribute("source", source);
                }
                QueryOtelInstrumentation.emitToolDecision(
                    engine, toolName, toolUseId, input, mcpAttribution, decision, source, permissionMode);
                return answer;
            } finally {
                blockedSpan.end();
            }
        };
    }

    private static ToolExecutionContext rebuildContextWithAskCallback(
            ToolExecutionContext ctx, PermissionAskCallback callback) {
        return ToolExecutionContext.builder(ctx.abortController(), ctx.sessionId())
            .workingDirectory(ctx.workingDirectory())
            .progressSink(ctx.progressSink())
            .permissionAskCallback(callback)
            .fileStateCache(ctx.fileStateCache())
            .fileHistoryManager(ctx.fileHistoryManager())
            .currentUserMessageId(ctx.currentUserMessageId())
            .messageQueueManager(ctx.messageQueueManager())
            .agentId(ctx.agentId())
            .agentDepth(ctx.agentDepth())
            .subagentMaxDepthSnapshot(ctx.subagentMaxDepthSnapshot())
            .nestedMemoryAttachmentTriggers(ctx.nestedMemoryAttachmentTriggers())
            .loadedNestedMemoryPaths(ctx.loadedNestedMemoryPaths())
            .teamMemoryEnabled(ctx.teamMemoryEnabled())
            .currentModel(ctx.currentModel())
            .sandboxConfig(ctx.sandboxConfig())
            .readDenyIgnorePatterns(ctx.readDenyIgnorePatterns())
            .toolUseId(ctx.toolUseId())
            .toolDurationTiming(ctx.toolDurationTiming())
            .turnTokenBudget(ctx.turnTokenBudget())
            .workingDirectoryController(ctx.workingDirectoryController())
            .enabledTools(ctx.enabledTools())
            .permissionDenialSink(ctx.permissionDenialSink())
            .currentPermissionMode(ctx.currentPermissionMode())
            .conversationMessages(ctx.conversationMessages())
            .renderedSystemPrompt(ctx.renderedSystemPrompt())
            .thinkingEnabled(ctx.thinkingEnabled())
            .thinkingBudgetTokens(ctx.thinkingBudgetTokens())
            .thinkingDisplay(ctx.thinkingDisplay())
            .build();
    }

    private static boolean preservesToolResultBlocks(ToolResult result) {
        return result.contentForm() == ToolResultContentForm.BLOCKS;
    }

    private static void runAfterResultEmitted(Runnable callback) {
        if (callback == null) return;
        try {
            callback.run();
        } catch (RuntimeException _) {
            // SDK emission is authoritative; an internal lifecycle observer must
            // never turn a completed tool call into a model-visible failure.
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> permissionDenialInput(JsonNode input) {
        if (input == null || !input.isObject()) return Map.of();
        try {
            return JsonUtils.getMapper().convertValue(input, Map.class);
        } catch (IllegalArgumentException _) {
            return Map.of();
        }
    }

    /**
     * Wraps an injected conversation {@link Message} ({@code newMessages}) into the
     * corresponding {@link SDKMessage} for streaming.  Returns {@code null} for
     * message kinds that have no direct SDKMessage equivalent (they are still
     * appended to history, just not re-streamed).
     */
    static SDKMessage toSdkMessage(Message m) {
        if (m instanceof UserMessage u) {
            boolean synthetic = u.isMeta()
                || Boolean.TRUE.equals(u.isVisibleInTranscriptOnly());
            return new SDKMessage.User(u, false, null, null, null, synthetic);
        }
        if (m instanceof AssistantMessage a) return new SDKMessage.Assistant(a, null);
        if (m instanceof SystemMessage s) return new SDKMessage.System(s);
        return null;
    }
}
