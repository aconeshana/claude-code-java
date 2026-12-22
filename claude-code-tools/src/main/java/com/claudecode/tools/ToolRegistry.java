package com.claudecode.tools;

import com.claudecode.core.config.ClaudePaths;
import com.claudecode.core.config.EnvUtils;
import com.claudecode.core.coordinator.CoordinatorMode;
import com.claudecode.core.engine.PermissionAskCallback;
import com.claudecode.core.engine.PermissionAskContext;
import com.claudecode.core.engine.PermissionUpdate;
import com.claudecode.core.engine.PostToolUseOutputResult;
import com.claudecode.core.engine.RawBlocksOutput;
import com.claudecode.core.engine.SessionCapabilityFilter;
import com.claudecode.core.engine.StreamingClient;
import com.claudecode.core.engine.StructuredToolOutput;
import com.claudecode.core.engine.ToolContextModifier;
import com.claudecode.core.engine.ToolExecutionContext;
import com.claudecode.core.engine.ToolExecutor;
import com.claudecode.core.engine.ToolResult;
import com.claudecode.core.engine.ToolResultBudget;
import com.claudecode.core.engine.ToolResultContentForm;
import com.claudecode.core.engine.ToolSchemaGate;
import com.claudecode.core.engine.ToolSearchGate;
import com.claudecode.core.error.ErrorUtils;
import com.claudecode.core.message.AssistantMessage;
import com.claudecode.core.message.AttachmentMessage;
import com.claudecode.core.message.ContentBlock;
import com.claudecode.core.message.Message;
import com.claudecode.core.message.MessageConstants;
import com.claudecode.core.message.QueuedCommandAttachment;
import com.claudecode.core.message.SDKMessage;
import com.claudecode.core.message.TextBlock;
import com.claudecode.core.message.ToolUseBlock;
import com.claudecode.core.message.UserMessage;
import com.claudecode.core.process.SubprocessEnvironment;
import com.claudecode.core.queue.InterruptBehavior;
import com.claudecode.core.serialization.JsonUtils;
import com.claudecode.core.telemetry.OtelNames;
import com.claudecode.core.telemetry.TelemetryAgentContext;
import com.claudecode.core.telemetry.TelemetryBridge;
import com.claudecode.core.telemetry.TelemetrySpan;
import com.claudecode.core.telemetry.ToolTelemetryHelper;
import com.claudecode.core.validation.JsonSchemaValidator;
import com.claudecode.permissions.AutoModeClassifier;
import com.claudecode.permissions.CommandSuggestion;
import com.claudecode.permissions.DecisionReason;
import com.claudecode.permissions.DestructiveCommandWarning;
import com.claudecode.permissions.PermissionBehavior;
import com.claudecode.permissions.PermissionDecision;
import com.claudecode.permissions.PermissionDecisionResult;
import com.claudecode.permissions.PermissionEngine;
import com.claudecode.permissions.PermissionGate;
import com.claudecode.permissions.PermissionMode;
import com.claudecode.permissions.PermissionRule;
import com.claudecode.permissions.PowerShellDestructiveCommandWarning;
import com.claudecode.permissions.RuleSource;
import com.claudecode.session.SessionManager;
import com.claudecode.session.SessionStorage;
import com.claudecode.tools.agent.AgentTool;
import com.claudecode.tools.bash.BashTool;
import com.claudecode.tools.mcp.MCPTool;
import com.claudecode.tools.output.ToolResultStorage;
import com.claudecode.tools.tasks.teammate.AgentTeamsEnabled;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Registry for managing tool instances.
 * Implements ToolExecutor to bridge with QuerySession.
 */
public class ToolRegistry implements ToolExecutor {

    private static final Logger log = LoggerFactory.getLogger(ToolRegistry.class);

    private static void logRegistryEvent(String event, String toolName, Object detail) {
        log.debug("[REGISTRY] event={} tool={} detail={}", event, toolName, detail);
    }

    private final Map<String, Tool<?, ?>> tools = new ConcurrentHashMap<>();
    private final Map<String, String> aliases = new ConcurrentHashMap<>();
    private volatile List<String> modelVisibleToolOrder = List.of();

    private volatile boolean eagerInputStreaming = ToolSchemaGate.eagerInputStreamingEnabled();
    private record ToolResultBudgetKey(String sessionId, String workingDirectory, String agentId) {}
    private final Map<ToolResultBudgetKey, ToolResultBudget.State> toolResultBudgetStates =
        new ConcurrentHashMap<>();
    private volatile PermissionGate permissionGate;
    private final Map<String, PermissionGate> sessionPermissionGates = new ConcurrentHashMap<>();
    private volatile Supplier<List<Message>> messagesSupplier;
    private volatile AutoModeClassifier autoModeClassifier;
    private volatile SessionCapabilityFilter capabilityFilter;
    private record FrozenToolDefsKey(String sessionId, String model, String agentId,
                                     boolean eagerInputStreaming) {}
    private final Map<FrozenToolDefsKey, List<StreamingClient.StreamRequest.ToolDef>> frozenToolDefsCache =
        new ConcurrentHashMap<>();

    private volatile boolean destructiveCommandWarningEnabled = false;

    public void setCapabilityFilter(SessionCapabilityFilter capabilityFilter) {
        this.capabilityFilter = capabilityFilter;
        this.frozenToolDefsCache.clear();
    }

    /** Clears frozen Turn-1 wire tool definitions for {@code sessionId} (e.g. on {@code /clear}). */
    public void clearFrozenSession(String sessionId) {
        if (StringUtils.isBlank(sessionId)) {
            frozenToolDefsCache.clear();
            return;
        }
        frozenToolDefsCache.keySet().removeIf(k -> Strings.CS.equals(sessionId, k.sessionId()));
    }

    public SessionCapabilityFilter getCapabilityFilter() {
        return capabilityFilter;
    }

    /**
     * True when unified progressive capability discovery/invocation (Path B:
     * {@code ToolSearch} + {@code ToolInvoke} + {@code <system-reminder>}) is active.
     */
    public boolean isProgressiveGatewayMode() {
        SessionCapabilityFilter filter = this.capabilityFilter;
        return filter != null
            && filter.isProgressiveModeEnabled()
            && tools.containsKey(ToolInvokeTool.NAME);
    }

    /**
     * Installs (or removes) a permission gate. When set, every {@link #execute}
     * call consults the gate before invoking the tool. DENY short-circuits to
     * an error result; ASK blocks on the interactive permission callback
     * ({@code context.permissionAskCallback}) and, once the user allows, may
     * re-invoke the tool with a rewritten input (see {@link
     * com.claudecode.core.engine.PermissionAskCallback.Result#updatedInput}
     * — used by {@code requiresUserInteraction} tools such as AskUserQuestion
     * to fold collected answers into the input). When no callback is available
     * (headless), ASK auto-rejects.
     */
    public void setPermissionGate(PermissionGate gate) {
        this.permissionGate = gate;
        tools.values().stream()
            .filter(AgentTool.class::isInstance)
            .map(AgentTool.class::cast)
            .forEach(agent -> agent.setPermissionContextSupplier(
                gate == null ? null : gate::currentContext));
    }

    public Optional<ToolUseTag> resolveToolUseTag(
            String toolName, String inputJson, ToolUseRenderContext context) {
        Tool<?, ?> tool = resolveTool(toolName);
        if (tool == null || StringUtils.isBlank(inputJson)) return Optional.empty();
        try {
            JsonNode input = JsonUtils.getMapper().readTree(inputJson);
            if (input == null || !input.isObject()
                    || ToolInputValidation.validateInput(tool, input) != null) {
                return Optional.empty();
            }
            return tool.renderToolUseTag(
                input, context != null ? context : ToolUseRenderContext.empty());
        } catch (RuntimeException | IOException error) {
            log.debug("Unable to render tool-use tag for {}", toolName, error);
            return Optional.empty();
        }
    }

    /**
     * Installs the live conversation-history supplier (typically {@code
     * engine::getMessages}), used only to build the schema-not-sent hint appended
     * to a deferred tool's structural validation failure (see {@link #execute}).
     * Optional — null (unwired) just means that hint never appends, no other
     * behavior changes.
     */
    public void setMessagesSupplier(Supplier<List<Message>> supplier) {
        this.messagesSupplier = supplier;
    }

    public void setAutoModeClassifier(AutoModeClassifier classifier) {
        this.autoModeClassifier = classifier;
    }

    public PermissionGate getPermissionGate() {
        return permissionGate;
    }

    /**
     * Installs a per-session {@link PermissionGate} override for {@code sessionId}.
     * Used by the headless gateway when multiple WebUI sessions share one
     * {@link ToolRegistry} so each session's mode (e.g. {@code bypassPermissions})
     * and rules govern its own tool calls instead of the process-wide gate.
     */
    public void setSessionPermissionGate(String sessionId, PermissionGate gate) {
        if (StringUtils.isBlank(sessionId)) return;
        if (gate == null) {
            sessionPermissionGates.remove(sessionId);
        } else {
            sessionPermissionGates.put(sessionId, gate);
        }
    }

    /** Removes any per-session {@link PermissionGate} registered for {@code sessionId}. */
    public void clearSessionPermissionGate(String sessionId) {
        if (StringUtils.isBlank(sessionId)) return;
        sessionPermissionGates.remove(sessionId);
    }

    /** Resolves the effective permission gate for {@code sessionId} (session override first). */
    public PermissionGate getPermissionGate(String sessionId) {
        if (StringUtils.isNotBlank(sessionId)) {
            PermissionGate scoped = sessionPermissionGates.get(sessionId);
            if (scoped != null) return scoped;
        }
        return permissionGate;
    }

    private PermissionGate resolvePermissionGate(ToolExecutionContext context) {
        return getPermissionGate(context != null ? context.sessionId() : null);
    }

    /** Enables/disables the destructive-command warning surfaced in the permission dialog. */
    public void setDestructiveCommandWarningEnabled(boolean enabled) {
        this.destructiveCommandWarningEnabled = enabled;
    }

    /**
     * Re-derives {@link #eagerInputStreaming} against the main model's resolved
     * baseUrl (a model.json catalogue lookup), so third-party models registered
     * without a global {@code ANTHROPIC_BASE_URL} still get the correct verdict.
     */
    public void configureEagerInputStreaming(String modelBaseUrl) {
        this.eagerInputStreaming = ToolSchemaGate.eagerInputStreamingEnabled(modelBaseUrl);
    }

    /** Registers a tool. Replaces any existing tool with the same name. */
    public void register(Tool<?, ?> tool) {
        Objects.requireNonNull(tool, "tool must not be null");
        Tool<?, ?> previous = tools.get(tool.name());
        if (previous != null) {
            aliases.entrySet().removeIf(entry -> entry.getValue().equals(previous.name()));
        }
        tools.put(tool.name(), tool);
        if (tool instanceof AgentTool agent) {
            PermissionGate gate = permissionGate;
            agent.setPermissionContextSupplier(gate == null ? null : gate::currentContext);
        }
        for (String alias : tool.aliases()) {
            if (StringUtils.isBlank(alias) || alias.equals(tool.name())) continue;
            if (tools.containsKey(alias)) {
                throw new IllegalArgumentException("Tool alias conflicts with canonical tool name: " + alias);
            }
            aliases.put(alias, tool.name());
        }
    }

    /**
     * Removes tool(s) whose name matches {@code predicate}. Used when an MCP
     * server disconnects / clear-auth so its tools stop appearing in the
     * model's tool catalog.
     *
     * @return number of tools removed
     */
    public int unregisterMatching(Predicate<String> predicate) {
        int removed = 0;
        for (String name : new ArrayList<>(tools.keySet())) {
            if (predicate.test(name)) {
                tools.remove(name);
                aliases.entrySet().removeIf(entry -> entry.getValue().equals(name));
                removed++;
            }
        }
        return removed;
    }

    /** Gets a tool by name. */
    public Optional<Tool<?, ?>> get(String name) {
        return Optional.ofNullable(resolveTool(name));
    }

    /** Returns all registered tools. */
    public Collection<Tool<?, ?>> getAll() {
        return Collections.unmodifiableCollection(tools.values());
    }

    /** Preserves an explicit custom-agent tool order at the model boundary. */
    public void setModelVisibleToolOrder(List<String> names) {
        modelVisibleToolOrder = names == null ? List.of() : List.copyOf(names);
    }

    /** Returns tools matching the given predicate. */
    public List<Tool<?, ?>> filter(Predicate<Tool<?, ?>> predicate) {
        return tools.values().stream()
                .filter(predicate)
                .toList();
    }

    /** Returns the number of registered tools. */
    public int size() {
        return tools.size();
    }

    @Override
    public boolean isConcurrencySafe(String toolName, JsonNode input) {
        if (Strings.CS.equals(ToolInvokeTool.NAME, toolName) && input != null) {
            String target = input.path("tool_name").asText(null);
            if (StringUtils.isNotBlank(target) && !Strings.CS.equals(ToolInvokeTool.NAME, target)) {
                JsonNode args = input.get("arguments");
                return isConcurrencySafe(target.strip(),
                    args != null && args.isObject() ? args : JsonUtils.getMapper().createObjectNode());
            }
            return false;
        }
        Tool<?, ?> tool = resolveTool(toolName);
        if (tool == null) return false;
        try {
            return isConcurrencySafeRaw(tool, input);
        } catch (Exception _) {
            return false;
        }
    }

    @Override
    public InterruptBehavior interruptBehavior(String toolName) {
        Tool<?, ?> tool = resolveTool(toolName);
        if (tool == null) return InterruptBehavior.BLOCK;
        try {
            return tool.interruptBehavior();
        } catch (Exception _) {
            return InterruptBehavior.BLOCK;
        }
    }

    @Override
    public PostToolUseOutputResult processPostToolUseOutput(
            String toolName, JsonNode originalInput, JsonNode updatedOutput,
            ToolResult originalResult, ToolExecutionContext context) {
        Tool<?, ?> tool = resolveTool(toolName);
        if (tool == null) {
            return new PostToolUseOutputResult.Rejected("No such tool available: " + toolName);
        }
        try {
            JsonNode schema = tool.outputSchema();
            if (schema != null) {
                var validation = JsonSchemaValidator.shared()
                    .validateAgainstJsonSchema(updatedOutput, schema);
                if (validation.isFailure()) {
                    return new PostToolUseOutputResult.Rejected(
                        String.join("; ", validation.errors()));
                }
            }
            ToolResult mapped = tool.mapUpdatedOutput(updatedOutput, originalInput, context);
            if (mapped == null) {
                return new PostToolUseOutputResult.Rejected(
                    "Tool mapper returned no result for hook replacement");
            }
            ToolResult merged = new ToolResult(mapped.content(), mapped.isError(),
                originalResult.acceptFeedback(), updatedOutput,
                mapped.structuredOutput() != null ? mapped.structuredOutput()
                    : originalResult.structuredOutput(),
                originalResult.newMessages(), originalResult.contextModifier(),
                mapped.includeIsErrorField(), originalResult.afterResultEmitted(),
                originalResult.mcpMeta(), mapped.contentForm(),
                originalResult.userFeedbackBlocks());
            return new PostToolUseOutputResult.Applied(
                ToolResultStorage.process(merged, tool, context));
        } catch (Exception error) {
            String message = error.getMessage() == null
                ? error.getClass().getSimpleName() : error.getMessage();
            return new PostToolUseOutputResult.Rejected(message);
        }
    }

    @Override
    public List<Message> applyToolResultBudget(List<Message> messages, String sessionId,
                                               String workingDirectory, String agentId) {
        if (!aggregateBudgetEnabled() || messages == null || sessionId == null || StringUtils.isBlank(sessionId)) {
            return messages;
        }
        ToolResultBudgetKey key = new ToolResultBudgetKey(sessionId,
            workingDirectory == null ? System.getProperty("user.dir", ".") : workingDirectory,
            agentId == null ? "" : agentId);
        ToolResultBudget.State state = toolResultBudgetStates.computeIfAbsent(key,
            _ -> restoreToolResultBudgetState(messages, key));
        int limit = aggregateBudgetLimit();
        return ToolResultBudget.apply(messages, state, limit,
            toolName -> {
                Tool<?, ?> tool = resolveTool(toolName);
                return tool != null && tool.maxResultSizeChars() == Integer.MAX_VALUE;
            },
            (_, toolUseId, content) -> ToolResultStorage.persistForBudget(
                toolUseId, content, key.workingDirectory(), key.sessionId()));
    }

    @Override
    public void restoreToolResultBudget(List<Message> messages,
                                        List<ToolResultBudget.Replacement> replacements,
                                        String sessionId,
                                        String workingDirectory,
                                        String agentId) {
        if (StringUtils.isBlank(sessionId)) return;
        ToolResultBudgetKey key = new ToolResultBudgetKey(sessionId,
            workingDirectory == null ? System.getProperty("user.dir", ".") : workingDirectory,
            agentId == null ? "" : agentId);
        toolResultBudgetStates.put(key, ToolResultBudget.restore(messages, replacements));
    }

    @Override
    public List<ToolResultBudget.Replacement> drainToolResultBudgetReplacements(
            String sessionId, String workingDirectory, String agentId) {
        if (StringUtils.isBlank(sessionId)) return List.of();
        ToolResultBudgetKey key = new ToolResultBudgetKey(sessionId,
            workingDirectory == null ? System.getProperty("user.dir", ".") : workingDirectory,
            agentId == null ? "" : agentId);
        ToolResultBudget.State state = toolResultBudgetStates.get(key);
        return state == null ? List.of() : state.drainNewReplacements();
    }

    private static ToolResultBudget.State restoreToolResultBudgetState(
            List<Message> messages, ToolResultBudgetKey key) {
        try {
            SessionManager manager = new SessionManager(key.workingDirectory());
            Path transcript = StringUtils.isBlank(key.agentId())
                ? manager.getSessionFile(key.sessionId())
                : manager.getAgentTranscriptPath(key.sessionId(), key.agentId());
            List<ToolResultBudget.Replacement> records = new SessionStorage()
                .readContentReplacements(transcript);
            return ToolResultBudget.restore(messages, records);
        } catch (Throwable _) {
            // A missing/unreadable transcript is a cold start; the in-memory
            // budget remains fail-open and will persist new decisions normally.
            return ToolResultBudget.newState();
        }
    }

    private static boolean aggregateBudgetEnabled() {
        try {
            var env = SubprocessEnvironment.snapshot();
            if (Strings.CS.equals("test", env.get("NODE_ENV"))
                    || EnvUtils.isEnvTruthy(env.get("CLAUDE_CODE_USE_BEDROCK"))
                    || EnvUtils.isEnvTruthy(env.get("CLAUDE_CODE_USE_VERTEX"))
                    || EnvUtils.isEnvTruthy(env.get("CLAUDE_CODE_USE_FOUNDRY"))
                    || env.containsKey("CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC")
                    || env.containsKey("DISABLE_TELEMETRY")) return false;
            JsonNode global = Files.isRegularFile(ClaudePaths.GLOBAL_JSON)
                ? JsonUtils.readJson(ClaudePaths.GLOBAL_JSON) : null;
            return global != null && global.path("cachedGrowthBookFeatures")
                .path("tengu_hawthorn_steeple").asBoolean(false);
        } catch (Exception _) {
            return false;
        }
    }

    private static int aggregateBudgetLimit() {

        // Keep the GrowthBook override semantics identical while retaining
        // the current external feature gate.
        int fallback = 200_000;
        try {
            JsonNode global = Files.isRegularFile(ClaudePaths.GLOBAL_JSON)
                ? JsonUtils.readJson(ClaudePaths.GLOBAL_JSON) : null;
            JsonNode override = global == null ? null : global.path("cachedGrowthBookFeatures")
                .path("tengu_hawthorn_window");
            return override != null && override.isNumber() && override.canConvertToInt()
                && override.asInt() > 0 ? override.asInt() : fallback;
        } catch (Exception _) {
            return fallback;
        }
    }

    @Override
    public McpAttribution mcpAttribution(String toolName) {
        Tool<?, ?> tool = resolveTool(toolName);
        if (tool instanceof MCPTool mcpTool) {
            var info = mcpTool.getToolInfo();
            return new McpAttribution(info.serverId(), info.name());
        }
        return ToolExecutor.super.mcpAttribution(toolName);
    }

    /**
     * Implements ToolExecutor to bridge with QuerySession.
     * Looks up the tool by name, converts JsonNode input, and executes.
     */
    @Override
    public ToolResult execute(String toolName, JsonNode input, ToolExecutionContext context) {
        if (Strings.CS.equals(ToolInvokeTool.NAME, toolName)) {
            if (input == null || !input.isObject()) {
                return ToolResult.error(
                    "<tool_use_error>InputValidationError: ToolInvoke input must be a JSON object</tool_use_error>");
            }
            String delegatedName = ToolInvokeTool.extractTargetToolName(input);
            if (StringUtils.isBlank(delegatedName)) {
                return ToolResult.error(
                    "<tool_use_error>InputValidationError: 'tool_name' is required</tool_use_error>");
            }
            if (Strings.CS.equals(ToolInvokeTool.NAME, delegatedName)) {
                return ToolResult.error(
                    "<tool_use_error>Error: Cannot recursively invoke ToolInvoke</tool_use_error>");
            }
            JsonNode delegatedArgs = ToolInvokeTool.extractTargetArguments(input);
            if (!delegatedArgs.isObject()) {
                return ToolResult.error(
                    "<tool_use_error>InputValidationError: 'arguments' must be a JSON object</tool_use_error>");
            }
            toolName = delegatedName;
            input = delegatedArgs;
        }
        logRegistryEvent("execute.start", toolName, "-");
        if (context != null && context.toolDurationTiming() != null) {
            context.toolDurationTiming().claimBoundary();
        }
        Tool<?, ?> tool = resolveTool(toolName);
        if (tool == null) {
            logRegistryEvent("execute.unknown_tool", toolName, "-");
            return ToolResult.error(
                "<tool_use_error>Error: No such tool available: " + toolName + "</tool_use_error>");
        }
        if (!isToolAllowedInSession(tool, context)) {
            logRegistryEvent("execute.disabled_in_session", tool.name(), "-");
            return ToolResult.error(
                "<tool_use_error>Error: Tool '" + tool.name()
                    + "' is currently disabled in this session.</tool_use_error>");
        }
        if (!isCoordinatorToolAllowed(tool.name(), context)) {
            logRegistryEvent("execute.coordinator_refused", tool.name(), "-");
            return ToolResult.error("<tool_use_error>" + tool.name()
                + " is not available to you as the coordinator — run it from a worker "
                + "via the Agent tool instead.</tool_use_error>");
        }
        JsonNode originalInput = input;
        input = ToolInputCoercion.coerce(tool.name(), input);
        JsonNode validationInput = input;
        if (Strings.CS.equals("SendMessage", tool.name()) && input != null && input.isObject()) {

            // assistant block. Those routing aliases are observational only;
            // Zod validates the original public input before backfill.
            ObjectNode publicInput = input.deepCopy();
            publicInput.remove(List.of("type", "recipient", "content"));
            validationInput = publicInput;
        }
        String validationError = ToolInputValidation.validateInput(tool, validationInput);
        if (validationError != null) {
            logRegistryEvent("validation.structural_failed", toolName, validationError);
            String steer = ToolInputCoercion.validationErrorSteer(tool.name(), originalInput);
            if (steer != null) validationError += "\n" + steer;
            String hint = buildSchemaNotSentHint(tool, context);
            return ToolResult.error(
                "<tool_use_error>InputValidationError: " + validationError + hint + "</tool_use_error>");
        }
        ValidationResult semanticValidation = validateRaw(tool, input, context);
        if (semanticValidation instanceof ValidationResult.Invalid(String message)) {

            // structural gate above, but this is a business-logic refusal (e.g.
            // ExitWorktreeTool's dirty-worktree safety gate), not a malformed-input one.
            logRegistryEvent("validation.semantic_failed", toolName, message);
            return ToolResult.error("<tool_use_error>" + message + "</tool_use_error>")
                .withToolUseResult("Error: " + message);
        }
        PermissionGate gate = resolvePermissionGate(context);
        if (gate != null) {
            // Consult the tool's own checkPermissions and merge it into the rules/mode decision.
            var permCtx = gate.currentContext();
            PermissionDecision toolDecision = tool.checkPermissions(input, permCtx);
            PermissionDecision.Ask toolAsk = toolDecision instanceof PermissionDecision.Ask ask
                ? ask : null;
            JsonNode permissionInput = toolAsk != null && toolAsk.updatedInput() != null
                ? toolAsk.updatedInput() : input;
            String canonicalName = tool.name();
            PermissionDecisionResult result = gate.checkDetailed(
                canonicalName, permissionInput, toolDecision);
            logRegistryEvent("permission.decision", toolName, result.decision());
            // Interactive tools (requiresUserInteraction) must always consult the human even when
            // the mode would otherwise auto-allow (BYPASS/AUTO/ DONT_ASK) — their answer is
            // collected during the prompt, so an automatic Allow would skip collection.
            if (tool.requiresUserInteraction() && result.decision() instanceof PermissionDecision.Allow) {
                result = new PermissionDecisionResult(PermissionDecision.ask(), result.reason());
            }
            if (result.decision() instanceof PermissionDecision.Deny(var message, _)) {

                String denial = StringUtils.isNotBlank(message)
                    ? message
                    : result.reason() instanceof DecisionReason.Mode(PermissionMode mode1)
                        && mode1 == PermissionMode.DONT_ASK
                        ? MessageConstants.dontAskRejectMessage(canonicalName)
                        : "Permission to use " + canonicalName + " has been denied.";
                emitToolDecisionTelemetry(
                    tool, canonicalName, permissionInput, context, "reject",
                    decisionSource(result.reason()), permCtx.mode());
                recordPermissionDenial(context, canonicalName, permissionInput);
                return ToolResult.error(denial).withToolUseResult("Error: " + denial);
            }
            if (result.decision() instanceof PermissionDecision.Ask) {
                AutoModeClassifier classifier = this.autoModeClassifier;
                if ((permCtx.mode() == PermissionMode.AUTO
                        || gate.isPlanAutoModeActive())
                        && classifier != null
                        && !tool.requiresUserInteraction()) {
                    String action = compactToolUse(canonicalName, tool, permissionInput);
                    if (action.isEmpty()) {

                        // means the tool has no classifier-relevant security action.
                        emitToolDecisionTelemetry(
                            tool, canonicalName, permissionInput, context, "accept",
                            "classifier", permCtx.mode());
                        return executeRegisteredTool(toolName, tool, permissionInput, context, null);
                    }
                    AutoModeClassifier.Decision classifierDecision;
                    try {
                        classifierDecision = classifier.classify(new AutoModeClassifier.Request(
                            context != null ? context.currentModel() : null,
                            context != null ? context.sessionId() : null,
                            context != null ? context.workingDirectory() : null,
                            canonicalName,
                            context != null ? context.toolUseId() : null,
                            permissionInput,
                            compactTranscript(context != null ? context.toolUseId() : null, action)));
                    } catch (RuntimeException _) {
                        classifierDecision = AutoModeClassifier.Decision.unavailable(
                            "Classifier unavailable - blocking for safety");
                    }
                    if (!classifierDecision.shouldBlock()) {
                        emitToolDecisionTelemetry(
                            tool, canonicalName, permissionInput, context, "accept",
                            "classifier", permCtx.mode());
                        return executeRegisteredTool(toolName, tool, permissionInput, context, null);
                    }
                    String denial = classifierDecision.unavailable()
                        ? MessageConstants.buildClassifierUnavailableMessage(
                            canonicalName,
                            context != null && context.currentModel() != null
                                ? context.currentModel() : "The classifier model")
                        : MessageConstants.buildYoloRejectionMessage(classifierDecision.reason());
                    emitToolDecisionTelemetry(
                        tool, canonicalName, permissionInput, context, "reject",
                        "classifier", permCtx.mode());
                    recordPermissionDenial(context, canonicalName, permissionInput);
                    return ToolResult.error(denial).withToolUseResult("Error: " + denial);
                }
                PermissionAskCallback askCb =
                    context != null ? context.permissionAskCallback() : null;
                if (askCb == null) {
                    // No interactive prompt available — headless (SDK / CI /
                    // REPL-less) ask→deny.

                    String denial = MessageConstants.autoRejectMessage(canonicalName);
                    emitToolDecisionTelemetry(
                        tool, canonicalName, permissionInput, context, "reject",
                        "config", permCtx.mode());
                    recordPermissionDenial(context, canonicalName, permissionInput);
                    return ToolResult.error(denial).withToolUseResult("Error: " + denial);
                }
                PermissionAskContext askCtx = buildAskContext(
                    canonicalName, permissionInput, result,
                    destructiveCommandWarningEnabled, toolAsk,
                    context.toolUseId());
                PermissionAskCallback.Result askResult = askCb.ask(askCtx);
                if (!askResult.allowed()) {
                    String fb = askResult.feedback();
                    if (askResult.directDenial()
                            && context.abortController() != null
                            && context.abortController().isAborted()) {

                        return ToolResult.error(MessageConstants.REJECT_MESSAGE)
                            .withToolUseResult("User rejected tool use");
                    }
                    boolean isSubagent = context.agentId() != null;
                    if (fb == null) {
                        // No-feedback reject = pure cancel.
                        if (isSubagent) {
                            return ToolResult.error(MessageConstants.SUBAGENT_REJECT_MESSAGE)
                                .withToolUseResult("User rejected tool use");
                        }
                        if (context.abortController() != null) {
                            context.abortController().abort("user_reject_permission");
                        }
                        return ToolResult.error(MessageConstants.REJECT_MESSAGE)
                            .withToolUseResult("User rejected tool use");
                    }
                    if (askResult.directDenial()) {
                        // SDK permission hosts return the final model-facing
                        // message directly; do not add the terminal UI reject
                        // prefix used for a local "No + feedback" response.
                        return ToolResult.error(fb).withToolUseResult("Error: " + fb);
                    }
                    // No+feedback = ask-back with feedback.
                    String rejection = (isSubagent
                            ? MessageConstants.SUBAGENT_REJECT_MESSAGE_WITH_REASON_PREFIX
                            : MessageConstants.REJECT_MESSAGE_WITH_REASON_PREFIX) + fb;
                    return ToolResult.error(rejection)
                        .withToolUseResult("Error: " + rejection)
                        .withUserFeedbackBlocks(askResult.feedbackContentBlocks());
                }
                if (!askResult.updatedPermissions().isEmpty()) {
                    gate.applyUpdates(askResult.updatedPermissions());
                }

                JsonNode execInput = askResult.updatedInput() != null
                    ? askResult.updatedInput() : permissionInput;
                // Record optional acceptFeedback (Yes+Tab amend) so the engine can append it
                // as an extra text content block alongside the tool_result.
                String acceptFeedback = askResult.feedback();
                return executeRegisteredTool(toolName, tool, execInput, context, acceptFeedback);
            }
            if (result.decision() instanceof PermissionDecision.Allow) {
                emitToolDecisionTelemetry(
                    tool, canonicalName, permissionInput, context, "accept",
                    decisionSource(result.reason()), permCtx.mode());
            }
        }
        return executeRegisteredTool(toolName, tool, input, context, null);
    }

    private static String decisionSource(DecisionReason reason) {
        if (reason == null) {
            return "config";
        }
        return switch (reason) {
            case DecisionReason.Hook _ -> "hook";
            case DecisionReason.Classifier _ -> "classifier";
            case DecisionReason.SandboxOverride _ -> "sandbox";
            default -> "config";
        };
    }

    private static void emitToolDecisionTelemetry(
            Tool<?, ?> tool,
            String canonicalName,
            JsonNode input,
            ToolExecutionContext context,
            String decision,
            String source,
            PermissionMode mode) {
        if (!TelemetryBridge.isEnabled()) {
            return;
        }
        String mcpServer = null;
        String mcpTool = null;
        if (tool instanceof MCPTool mcp) {
            var info = mcp.getToolInfo();
            mcpServer = info.serverId();
            mcpTool = info.name();
        }
        Map<String, Object> attrs = new LinkedHashMap<>();
        attrs.put("tool_name", canonicalName);
        attrs.put("decision", decision);
        attrs.put("source", source);
        if (context != null && StringUtils.isNotBlank(context.toolUseId())) {
            attrs.put("tool_use_id", context.toolUseId());
        }
        if (mode != null) {
            attrs.put("permission_mode", mode.external());
        }
        Map<String, Object> toolParams = ToolTelemetryHelper.buildToolParameters(
            canonicalName, input, mcpServer, mcpTool,
            TelemetryBridge.contentPolicy().logToolDetails());
        if (!toolParams.isEmpty()) {
            attrs.put("tool_parameters", JsonUtils.toJson(toolParams));
        }
        TelemetryAgentContext agentCtx = context != null
            ? TelemetryAgentContext.forSessionAgent(context.sessionId(), context.agentId())
            : TelemetryAgentContext.MAIN;
        TelemetryBridge.emitEvent(OtelNames.EVENT_TOOL_DECISION, attrs, agentCtx);
        if (ToolTelemetryHelper.isCodeEditTool(canonicalName)) {
            String lang = ToolTelemetryHelper.detectLanguage(
                ToolTelemetryHelper.extractFilePath(input));
            TelemetryBridge.recordCodeEditDecision(canonicalName, decision, source, lang);
        }
    }

    private List<String> compactTranscript(String currentToolUseId, String action) {
        List<String> compact = new ArrayList<>();
        Supplier<List<Message>> supplier = this.messagesSupplier;
        List<Message> messages = List.of();
        if (supplier != null) {
            try {
                List<Message> supplied = supplier.get();
                if (supplied != null) messages = supplied;
            } catch (RuntimeException _) {
                // The pending action remains classifiable even if history is unavailable.
            }
        }
        for (Message message : messages) {
            if (message instanceof UserMessage user && user.message() != null) {
                if (user.message().text() != null) {
                    compact.add("User: " + user.message().text() + "\n");
                } else if (user.message().blocks() != null) {
                    for (var block : user.message().blocks()) {
                        if (block instanceof TextBlock(String text1)) {
                            compact.add("User: " + text1 + "\n");
                        }
                    }
                }
            } else if (message instanceof AssistantMessage assistant
                    && assistant.message() != null
                    && assistant.message().content() != null) {
                for (var block : assistant.message().content()) {
                    if (!(block instanceof ToolUseBlock toolUse)) continue;
                    if (currentToolUseId != null && currentToolUseId.equals(toolUse.id())) continue;
                    Tool<?, ?> historyTool = resolveTool(toolUse.name());
                    if (historyTool == null) continue;
                    String line = compactToolUse(toolUse.name(), historyTool, toolUse.input());
                    if (!line.isEmpty()) compact.add(line);
                }
            } else if (message instanceof AttachmentMessage attachment
                    && attachment.payload() instanceof QueuedCommandAttachment queued) {
                compact.add("User: " + queued.text() + "\n");
            }
        }
        compact.add(action);
        return List.copyOf(compact);
    }

    private static String compactToolUse(String visibleName, Tool<?, ?> tool, JsonNode input) {
        Object projected;
        try {
            projected = tool.toAutoClassifierInput(input);
            if (projected == null) projected = input;
        } catch (RuntimeException _) {
            projected = input;
        }
        if (projected instanceof String text) {
            return text.isEmpty() ? "" : visibleName + " " + text + "\n";
        }
        return visibleName + " " + JsonUtils.toJson(projected) + "\n";
    }

    private Tool<?, ?> resolveTool(String requestedName) {
        Tool<?, ?> canonical = tools.get(requestedName);
        if (canonical != null) return canonical;
        String canonicalName = aliases.get(requestedName);
        return canonicalName == null ? null : tools.get(canonicalName);
    }

    @SuppressWarnings("unchecked")
    private static void recordPermissionDenial(ToolExecutionContext context,
                                               String toolName,
                                               JsonNode input) {
        if (context == null || context.permissionDenialSink() == null) return;
        Map<String, Object> toolInput = input != null && input.isObject()
            ? JsonUtils.getMapper().convertValue(input, Map.class)
            : Map.of();
        String sdkToolName = Strings.CS.equals("Agent", toolName) ? "Task" : toolName;
        context.permissionDenialSink().accept(new SDKMessage.PermissionDenial(
            sdkToolName, context.toolUseId(), toolInput));
    }

    private ToolResult executeRegisteredTool(String toolName, Tool<?, ?> tool, JsonNode input,
                                                ToolExecutionContext context, String acceptFeedback) {
        ToolExecutionContext.ToolDurationTiming timing =
            context != null ? context.toolDurationTiming() : null;
        long startNanos = timing != null ? timing.startNanos() : System.nanoTime();
        TelemetrySpan execSpan = startToolExecutionSpan(context);
        ToolResult finalResult = null;
        Throwable caughtFailure = null;
        try (TelemetrySpan.Scope _ = execSpan.makeCurrent()) {
            logRegistryEvent("execute.invoke", toolName, "-");
            ToolCallResult<?> invocation = executeRaw(tool, input, context);
            Object result = invocation.rawResult();
            logRegistryEvent("execute.success", toolName, "-");
            ToolResult mapped = invocation.mappedResult();
            ToolResult success = applySkillModifier(mapped != null
                ? mapped : toSuccessResult(result, tool, input), context);
            success = ToolResultStorage.process(success, tool, context);
            finalResult = acceptFeedback != null ? success.withAcceptFeedback(acceptFeedback) : success;
            return finalResult;
        } catch (Throwable failure) {
            caughtFailure = failure;
            logRegistryEvent("execute.failure", toolName, failure.toString());
            if (ErrorUtils.isFatalJvmError(failure)) {
                throw (Error) failure;
            }
            finalResult = ToolResult.error(ToolErrors.formatError(failure));
            return finalResult;
        } finally {
            long execElapsedMs;
            if (timing != null) {
                timing.recordSince(startNanos);
                execElapsedMs = Math.max(0L, timing.recordedElapsedMs());
            } else {
                execElapsedMs = Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
            }
            finishToolExecutionSpan(execSpan, execElapsedMs, finalResult, caughtFailure);
        }
    }

    private static TelemetrySpan startToolExecutionSpan(ToolExecutionContext context) {
        if (!TelemetryBridge.isTracingEnabled()) {
            return TelemetrySpan.NOOP;
        }
        Map<String, Object> attrs = new LinkedHashMap<>();
        String toolUseId = context != null ? context.toolUseId() : null;
        if (StringUtils.isNotBlank(toolUseId)) {
            attrs.put("tool_use_id", toolUseId);
            attrs.put(OtelNames.ATTR_GEN_AI_TOOL_CALL_ID, toolUseId);
        }
        TelemetryAgentContext agentCtx = context != null
            ? TelemetryAgentContext.forSessionAgent(context.sessionId(), context.agentId())
            : TelemetryAgentContext.MAIN;
        return TelemetryBridge.startSpan(
            OtelNames.SPAN_TOOL_EXECUTION, "tool.execution", attrs, agentCtx);
    }

    private static void finishToolExecutionSpan(
            TelemetrySpan execSpan, long durationMs, ToolResult result, Throwable caught) {
        if (execSpan == null) {
            return;
        }
        try {
            if (execSpan.isRecording()) {
                boolean success = caught == null && result != null && !result.isError();
                execSpan.setAttribute("duration_ms", Math.max(0L, durationMs));
                execSpan.setAttribute("success", success);
                if (!success) {
                    execSpan.setAttribute("error.type", "tool_error");
                    String errText = caught != null
                        ? ErrorUtils.message(caught)
                        : (result != null
                            ? MessageConstants.extractTextContent(result.content(), "\n").trim()
                            : null);
                    if (StringUtils.isNotBlank(errText)) {
                        execSpan.setAttribute("error", errText);
                    }
                    if (caught != null) {
                        execSpan.setAttribute("error_class", caught.getClass().getSimpleName());
                        execSpan.recordException(caught);
                    }
                    execSpan.setStatusError(errText);
                }
            }
        } finally {
            execSpan.end();
        }
    }

    private ToolResult applySkillModifier(ToolResult result, ToolExecutionContext context) {
        ToolContextModifier mod = result.contextModifier();
        PermissionGate gate = resolvePermissionGate(context);
        if (mod != null && mod.allowedTools() != null && !mod.allowedTools().isEmpty()
                && gate != null) {
            List<PermissionRule> rules = mod.allowedTools().stream()
                .map(t -> PermissionRule.of(t, PermissionBehavior.ALLOW, RuleSource.SKILL))
                .toList();
            gate.addRules(rules);
        }
        return result;
    }

    private String buildSchemaNotSentHint(Tool<?, ?> tool, ToolExecutionContext context) {
        if (!toolSearchEnabled(context)) return "";
        if (!tools.containsKey(ToolSearchTool.NAME)) return "";
        if (!ToolSearchTool.isDeferredTool(tool)) return "";
        Supplier<List<Message>> supplier = this.messagesSupplier;
        if (supplier == null) return "";
        List<Message> messages;
        try {
            messages = supplier.get();
        } catch (Exception _) {
            return "";
        }
        if (messages == null || ToolSearchGate.extractDiscoveredToolNames(messages).contains(tool.name())) {
            return "";
        }
        return "\n\nThis tool's schema was not sent to the API — it was not in the discovered-tool "
            + "set derived from message history. Without the schema in your prompt, typed parameters "
            + "(arrays, numbers, booleans) get emitted as strings and the client-side parser rejects "
            + "them. Load the tool first: call " + ToolSearchTool.NAME + " with query \"select:"
            + tool.name() + "\", then retry this call.";
    }

    private boolean toolSearchEnabled(ToolExecutionContext context) {
        if (isProgressiveGatewayMode()) {
            return true;
        }
        return context != null
            ? ToolSearchGate.isEnabled(context.currentModel())
            : ToolSearchGate.isEnabled();
    }

    private boolean isModelVisible(Tool<?, ?> tool, ToolExecutionContext context) {
        String currentModel = context != null ? context.currentModel() : null;
        if (!tool.isEnabled(currentModel)) return false;
        if (!isCoordinatorToolAllowed(tool.name(), context)) return false;
        return !ToolSearchTool.NAME.equals(tool.name()) || toolSearchEnabled(context);
    }

    /** 311 coordinator tool allowlist ({@code o7n}); only applied on the coordinator main thread. */
    private static final Set<String> COORDINATOR_TOOLS = Set.of(
        "Agent", "TaskStop", "SendMessage", "StructuredOutput", "Skill",
        "ReadNotifications", "ListAgents", "Workflow");
    private static final Set<String> COORDINATOR_SIMPLE_TOOLS = Set.of(
        "Agent", "TaskStop", "SendMessage", "Workflow");
    private static final Set<String> COORDINATOR_BRIEF_TOOLS = Set.of(
        "SendUserMessage", "SendUserFile");
    private static final Set<String> WORKER_CONTEXT_EXCLUDED = Set.of(
        "SendMessage", "StructuredOutput", "Workflow");

    static boolean isCoordinatorToolAllowed(String name, ToolExecutionContext context) {
        if (name == null || context == null) return true;
        if (!CoordinatorMode.isMainThreadCoordinator(context.agentId())) {
            return true;
        }
        return isCoordinatorToolName(name);
    }

    private static boolean isCoordinatorToolName(String name) {
        if (CoordinatorMode.isSimpleMode()) return COORDINATOR_SIMPLE_TOOLS.contains(name);
        if (COORDINATOR_TOOLS.contains(name)) return true;
        if (Strings.CS.endsWith(name, "subscribe_pr_activity")
                || Strings.CS.endsWith(name, "unsubscribe_pr_activity")) {
            return true;
        }
        if (EnvUtils.isEnvTruthy(SubprocessEnvironment.get("CLAUDE_CODE_BRIEF"))
                && COORDINATOR_BRIEF_TOOLS.contains(name)) {
            return true;
        }
        String extra = SubprocessEnvironment.get("CLAUDE_CODE_COORDINATOR_EXTRA_TOOLS");
        if (StringUtils.isNotBlank(extra)) {
            for (String candidate : extra.split(",")) {
                if (Strings.CS.equals(candidate.trim(), name)) return true;
            }
        }
        return false;
    }

    @Override
    public List<String> workerToolContextLines(boolean includeAgent) {
        return workerToolContextLines(includeAgent, null);
    }

    @Override
    public List<String> workerToolContextLines(boolean includeAgent, String model) {
        return tools.values().stream()
            .filter(t -> t.isEnabled(model))
            .filter(t -> !t.isMcp())
            .map(Tool::name)
            .filter(name -> !WORKER_CONTEXT_EXCLUDED.contains(name))
            .filter(name -> includeAgent || !Strings.CS.equals("Agent", name))
            .sorted()
            .map(name -> {
                Tool<?, ?> tool = tools.get(name);
                String hint = tool != null ? tool.searchHint() : "";
                return StringUtils.isBlank(hint) ? name : name + ": " + hint;
            })
            .toList();
    }

    @Override
    public List<String> getEnabledToolNames(String model) {
        Map<String, Integer> order = modelVisibleOrderIndex();
        boolean toolSearchAvailable = isProgressiveGatewayMode()
            || (StringUtils.isNotBlank(model)
                ? ToolSearchGate.isEnabled(model)
                : ToolSearchGate.isEnabled());
        return tools.values().stream()
            .filter(tool -> tool.isEnabled(model))
            .filter(tool -> !ToolSearchTool.NAME.equals(tool.name()) || toolSearchAvailable)
            .sorted(Comparator.comparingInt((Tool<?, ?> tool) ->
                    order.getOrDefault(tool.name(), Integer.MAX_VALUE))
                .thenComparing(Tool::name))
            .map(Tool::name)
            .toList();
    }

    private static ToolResult toSuccessResult(Object execResult, Tool<?, ?> tool,
                                                JsonNode input) {
        if (execResult instanceof ToolResult tr) {

            return tr;
        }
        if (execResult instanceof StructuredToolOutput(String text1, Object toolUseResult)) {
            ToolResult result = ToolResult.success(text1).withToolUseResult(toolUseResult);

            return Strings.CS.equals("Workflow", tool.name())
                ? result.withExplicitIsErrorField() : result;
        }
        if (execResult instanceof RawBlocksOutput(
            List<ContentBlock> blocks
        )) {
            return new ToolResult(blocks, false)
                .withContentForm(ToolResultContentForm.BLOCKS);
        }
        String text = execResult != null ? execResult.toString() : "";
        if (Strings.CS.equals("EnterWorktree", tool.name())
                && Strings.CS.startsWith(text, "Error: ")) {
            String modelText = text.substring("Error: ".length());
            return ToolResult.error(modelText).withToolUseResult(text);
        }
        if (Strings.CS.equals("Bash", tool.name())
                && (input == null || !input.path("run_in_background").asBoolean(false))) {
            String command = input != null ? input.path("command").asText("") : "";
            boolean noOutputExpected = BashTool.isSilentBashCommand(command);
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("stdout", text);
            data.put("stderr", "");
            data.put("interrupted", false);
            data.put("isImage", false);
            data.put("noOutputExpected", noOutputExpected);
            String modelText = text.isEmpty()
                ? "(Bash completed with no output)" : text;
            return ToolResult.success(modelText)
                .withToolUseResult(data)
                .withExplicitIsErrorField();
        }
        return ToolResult.success(text);
    }

    PermissionAskContext buildAskContext(String toolName, JsonNode input,
                                            PermissionDecisionResult result,
                                            boolean destructiveCommandWarningEnabled) {
        return buildAskContext(toolName, input, result,
            destructiveCommandWarningEnabled, null, null);
    }

    PermissionAskContext buildAskContext(String toolName, JsonNode input,
                                            PermissionDecisionResult result,
                                            boolean destructiveCommandWarningEnabled,
                                            PermissionDecision.Ask toolAsk,
                                            String toolUseId) {
        PermissionDecision.Ask effectiveAsk = toolAsk != null
            ? toolAsk
            : result.decision() instanceof PermissionDecision.Ask ask ? ask : null;
        String reasonType;
        String reasonDetail;
        // Exhaustive over the DecisionReason union; only Rule/Mode are produced
        // by this port's permission flow today, so the remaining variants fall

        switch (result.reason()) {
            case DecisionReason.Rule r -> {
                reasonType = "rule";
                reasonDetail = PermissionEngine.permissionRuleToString(r.rule());
            }
            case DecisionReason.Mode m -> {
                reasonType = "mode";
                reasonDetail = m.mode().name();
            }
            default -> {
                reasonType = null;
                reasonDetail = null;
            }
        }

        String suggestionRuleContent = null;
        String suggestionLabel = null;
        String destructiveWarning = null;
        List<PermissionUpdate> suggestions = effectiveAsk == null
            ? List.of() : effectiveAsk.suggestions();
        if (input != null) {
            JsonNode cmdNode = input.get("command");
            if (cmdNode != null && cmdNode.isTextual()) {
                String command = cmdNode.asText();

                if (Strings.CS.equals("Bash", toolName) && suggestions.isEmpty()) {
                    String cwd = System.getProperty("user.dir", ".");
                    Optional<CommandSuggestion> sug = CommandSuggestion.forBash(command, cwd);
                    if (sug.isPresent()) {
                        suggestionRuleContent = sug.get().ruleContent();
                        suggestionLabel = sug.get().label();
                        suggestions = List.of(new PermissionUpdate.AddRules(
                            List.of(new PermissionUpdate.RuleValue(
                                toolName, suggestionRuleContent)),
                            PermissionUpdate.Behavior.ALLOW,
                            PermissionUpdate.Destination.LOCAL_SETTINGS));
                    }
                }
                // Destructive-command warning: Bash uses DestructiveCommandWarning,

                if (destructiveCommandWarningEnabled) {
                    Optional<String> warn = switch (toolName) {
                        case "Bash"       -> DestructiveCommandWarning.check(command);
                        case "PowerShell" -> PowerShellDestructiveCommandWarning.check(command);
                        default           -> Optional.empty();
                    };
                    if (warn.isPresent()) {
                        destructiveWarning = warn.get();
                    }
                }
            }
        }

        if (effectiveAsk != null && effectiveAsk.suggestionRuleContent() != null) {
            suggestionRuleContent = effectiveAsk.suggestionRuleContent();
            suggestionLabel = effectiveAsk.suggestionLabel();
            if (suggestions.isEmpty()) {
                suggestions = List.of(new PermissionUpdate.AddRules(
                    List.of(new PermissionUpdate.RuleValue(
                        toolName, suggestionRuleContent)),
                    PermissionUpdate.Behavior.ALLOW,
                    PermissionUpdate.Destination.LOCAL_SETTINGS));
            }
        }
        Tool<?, ?> approvalTool = tools.get(toolName);
        String toolDescription = approvalTool == null ? "" : approvalTool.description();
        return PermissionAskContext.builder(toolName, input)
            .toolUseId(toolUseId)
            .decisionReason(reasonType, reasonDetail)
            .suggestion(suggestionRuleContent, suggestionLabel)
            .destructiveWarning(destructiveWarning)
            .blockedPath(effectiveAsk == null ? null : effectiveAsk.blockedPath())
            .customMessage(effectiveAsk == null ? null : effectiveAsk.message())
            .suggestions(suggestions)
            .toolDescription(toolDescription)
            .build();
    }

    @Override
    public List<StreamingClient.StreamRequest.ToolDef> getToolDefinitions() {
        return getToolDefinitions((ToolExecutionContext) null);
    }

    @Override
    public List<StreamingClient.StreamRequest.ToolDef> getToolDefinitions(
            ToolExecutionContext context) {
        if (isProgressiveGatewayMode() && context != null) {
            return getProgressiveFrozenToolDefinitions(context);
        }
        Map<String, Integer> order = modelVisibleOrderIndex();
        return tools.values().stream()
            .filter(tool -> isModelVisible(tool, context))
            .sorted(Comparator.comparingInt((Tool<?, ?> tool) ->
                    order.getOrDefault(tool.name(), Integer.MAX_VALUE))
                .thenComparing(Tool::name))
            .map(t -> new StreamingClient.StreamRequest.ToolDef(
                t.name(), t.prompt(context), modelVisibleSchema(t), null, null, null, null,
                false, t.strict(), eagerInputStreaming))
            .toList();
    }

    @Override
    public List<StreamingClient.StreamRequest.ToolDef> getToolDefinitions(Set<String> discoveredToolNames) {
        return getToolDefinitions(discoveredToolNames, null);
    }

    @Override
    public List<StreamingClient.StreamRequest.ToolDef> getToolDefinitions(
            Set<String> discoveredToolNames, ToolExecutionContext context) {
        if (isProgressiveGatewayMode()) {
            return getProgressiveFrozenToolDefinitions(context);
        }
        if (!toolSearchEnabled(context)) {
            return getToolDefinitions(context);
        }
        Set<String> discovered = discoveredToolNames != null ? discoveredToolNames : Set.of();
        Map<String, Integer> order = modelVisibleOrderIndex();
        return tools.values().stream()
            .filter(tool -> isModelVisible(tool, context))
            .filter(t -> !ToolSearchTool.isDeferredTool(t) || discovered.contains(t.name()))
            .sorted(Comparator.comparingInt((Tool<?, ?> tool) ->
                    order.getOrDefault(tool.name(), Integer.MAX_VALUE))
                .thenComparing(Tool::name))
            .map(t -> new StreamingClient.StreamRequest.ToolDef(
                t.name(), t.prompt(context), modelVisibleSchema(t), null, null, null, null,
                ToolSearchTool.isDeferredTool(t), t.strict(), eagerInputStreaming))
            .toList();
    }

    private List<StreamingClient.StreamRequest.ToolDef> getProgressiveFrozenToolDefinitions(
            ToolExecutionContext context) {
        String sessionId = context != null && context.sessionId() != null ? context.sessionId() : "";
        String modelKey = context != null && context.currentModel() != null ? context.currentModel() : "";
        String agentKey = context != null && context.agentId() != null ? context.agentId() : "";
        if (!sessionId.isEmpty()) {
            FrozenToolDefsKey cacheKey = new FrozenToolDefsKey(
                sessionId, modelKey, agentKey, eagerInputStreaming);
            return frozenToolDefsCache.computeIfAbsent(
                cacheKey, _ -> buildProgressiveFrozenToolDefinitions(sessionId, context));
        }
        return buildProgressiveFrozenToolDefinitions(sessionId, context);
    }

    private List<StreamingClient.StreamRequest.ToolDef> buildProgressiveFrozenToolDefinitions(
            String sessionId, ToolExecutionContext context) {
        Set<String> frozenNames = getFrozenInitialEagerToolNames(sessionId);
        // 311 coordinator main thread advertises its allowlist eagerly: SendMessage/TaskStop
        // are deferred for ordinary sessions but never deferred in the coordinator pool.
        boolean coordinatorMain = context != null
            && CoordinatorMode.isMainThreadCoordinator(context.agentId());
        Map<String, Integer> order = modelVisibleOrderIndex();
        return tools.values().stream()
            .filter(t -> coordinatorMain
                ? isCoordinatorToolAllowed(t.name(), context)
                : frozenNames.contains(t.name()))
            .filter(t -> isCoordinatorToolAllowed(t.name(), context))
            .sorted(Comparator.comparingInt((Tool<?, ?> tool) ->
                    order.getOrDefault(tool.name(), Integer.MAX_VALUE))
                .thenComparing(Tool::name))
            .map(t -> new StreamingClient.StreamRequest.ToolDef(
                t.name(), t.prompt(context), modelVisibleSchema(t), null, null, null, null,
                false, t.strict(), eagerInputStreaming))
            .toList();
    }

    /**
     * Returns (and latches on first sight of {@code sessionId}) the exact Turn-1 eager built-in
     * tool names included in wire {@code tools[]} for {@code sessionId}.
     */
    public Set<String> getFrozenInitialEagerToolNames(String sessionId) {
        return getFrozenInitialEagerToolNames(sessionId, null);
    }

    /** Model-aware form of {@link #getFrozenInitialEagerToolNames(String)}. */
    public Set<String> getFrozenInitialEagerToolNames(String sessionId, String currentModel) {
        SessionCapabilityFilter filter = this.capabilityFilter;
        if (filter == null || !filter.isProgressiveModeEnabled()) {
            return tools.values().stream()
                .filter(t -> t.isEnabled(currentModel))
                .filter(t -> !ToolSearchTool.isDeferredTool(t))
                .map(Tool::name)
                .collect(Collectors.toCollection(LinkedHashSet::new));
        }
        String key = sessionId != null ? sessionId : "";
        return filter.frozenInitialEagerTools(key, () -> computeInitialEagerToolNames(key, filter));
    }

    private Set<String> computeInitialEagerToolNames(
            String sessionId, SessionCapabilityFilter filter) {
        LinkedHashSet<String> names = new LinkedHashSet<>();
        tools.values().stream()
            .filter(Tool::isEnabled)
            .filter(t -> !t.isMcp())
            .filter(t -> !t.shouldDefer())
            .filter(t -> SessionCapabilityFilter.KERNEL_TOOLS.contains(t.name())
                || filter.isBuiltInToolEnabled(sessionId, t.name()))
            .sorted(Comparator.comparing(Tool::name))
            .forEach(t -> names.add(t.name()));
        return Set.copyOf(names);
    }

    /**
     * Live sorted list of all currently enabled tool names in {@code sessionId} (both eager and
     * deferred/MCP). Diffed across turns by {@code DeferredToolsDeltaAttachmentProvider} against
     * the Turn-1 eager baseline so additions and removals are announced via {@code <system-reminder>}
     * without touching wire {@code tools[]}.
     */
    public List<String> getLiveSessionToolNames(String sessionId) {
        return getLiveSessionToolNames(sessionId, null);
    }

    /** Model-aware form of {@link #getLiveSessionToolNames(String)}. */
    public List<String> getLiveSessionToolNames(String sessionId, String currentModel) {
        SessionCapabilityFilter filter = this.capabilityFilter;
        if (filter == null) {
            return tools.values().stream()
                .filter(t -> t.isEnabled(currentModel))
                .map(Tool::name)
                .sorted()
                .toList();
        }
        String sid = sessionId != null ? sessionId : "";
        return tools.values().stream()
            .filter(t -> t.isEnabled(currentModel))
            .filter(t -> isToolAllowedByFilter(t, sid, filter))
            .map(Tool::name)
            .sorted()
            .toList();
    }

    /** Returns all tools currently allowed in {@code context}'s session. */
    public List<Tool<?, ?>> getSessionAllowedTools(ToolExecutionContext context) {
        String currentModel = context != null ? context.currentModel() : null;
        return tools.values().stream()
            .filter(t -> t.isEnabled(currentModel))
            .filter(t -> isToolAllowedInSession(t, context))
            .sorted(Comparator.comparing(Tool::name))
            .toList();
    }

    /**
     * Returns all currently enabled deferred tools in {@code context}'s session — MCP tools plus
     * any default-disabled built-in tools that were dynamically enabled mid-session.
     */
    public List<Tool<?, ?>> getActiveDeferredTools(ToolExecutionContext context) {
        String sessionId = context != null && context.sessionId() != null ? context.sessionId() : "";
        String currentModel = context != null ? context.currentModel() : null;
        Set<String> frozenEager = isProgressiveGatewayMode()
            ? getFrozenInitialEagerToolNames(sessionId)
            : Set.of();
        return tools.values().stream()
            .filter(t -> t.isEnabled(currentModel))
            .filter(t -> isToolAllowedInSession(t, context))
            .filter(t -> {
                if (SessionCapabilityFilter.KERNEL_TOOLS.contains(t.name())) return false;
                if (isProgressiveGatewayMode()) {
                    return !frozenEager.contains(t.name());
                }
                return ToolSearchTool.isDeferredTool(t);
            })
            .sorted(Comparator.comparing(Tool::name))
            .toList();
    }

    public boolean isToolAllowedInSession(Tool<?, ?> tool, ToolExecutionContext context) {
        if (tool == null) return false;
        SessionCapabilityFilter filter = this.capabilityFilter;
        if (filter == null) return true;
        String sessionId = context != null && context.sessionId() != null ? context.sessionId() : "";
        return isToolAllowedByFilter(tool, sessionId, filter);
    }

    private static boolean isToolAllowedByFilter(
            Tool<?, ?> tool, String sessionId, SessionCapabilityFilter filter) {
        String name = tool.name();
        if (SessionCapabilityFilter.KERNEL_TOOLS.contains(name)) {
            return true;
        }
        if (tool.isMcp() || Strings.CS.startsWith(name, "mcp__")) {
            String server = extractMcpServerName(tool);
            if (server != null && !filter.isMcpServerEnabled(sessionId, server)) {
                return false;
            }
            return filter.isMcpToolEnabled(sessionId, name);
        }
        return filter.isBuiltInToolEnabled(sessionId, name);
    }

    private static String extractMcpServerName(Tool<?, ?> tool) {
        if (tool instanceof MCPTool mcpTool && mcpTool.getToolInfo() != null) {
            return mcpTool.getToolInfo().serverId();
        }
        String name = tool.name();
        if (name != null && Strings.CS.startsWith(name, "mcp__")) {
            String rest = name.substring("mcp__".length());
            int sep = rest.indexOf("__");
            if (sep > 0) return rest.substring(0, sep);
        }
        return null;
    }

    private Map<String, Integer> modelVisibleOrderIndex() {
        Map<String, Integer> order = new HashMap<>();
        for (int index = 0; index < modelVisibleToolOrder.size(); index++) {
            order.putIfAbsent(modelVisibleToolOrder.get(index), index);
        }
        return order;
    }

    /**
     * Full enabled inventory for {@code analyzeContextUsage}. Unlike the model
     * request view, deferred definitions remain present and are tagged so the
     * analyzer can count the eager and deferred groups independently.
     */
    public List<StreamingClient.StreamRequest.ToolDef> getContextAnalysisToolDefinitions() {
        return toolDefinitionsForContext(null, null);
    }

    /** Model-aware form of {@link #getContextAnalysisToolDefinitions()}. */
    public List<StreamingClient.StreamRequest.ToolDef> getContextAnalysisToolDefinitions(String model) {
        return toolDefinitionsForContext(model, null);
    }

    /** Model- and session-aware form of {@link #getContextAnalysisToolDefinitions()}. */
    public List<StreamingClient.StreamRequest.ToolDef> getContextAnalysisToolDefinitions(
            String model, String sessionId) {
        return toolDefinitionsForContext(model, sessionId);
    }

    private List<StreamingClient.StreamRequest.ToolDef> toolDefinitionsForContext(
            String model, String sessionId) {
        if (isProgressiveGatewayMode()) {
            String sid = sessionId != null ? sessionId : "";
            Set<String> frozenEager = getFrozenInitialEagerToolNames(sid);
            SessionCapabilityFilter filter = this.capabilityFilter;
            return tools.values().stream()
                .filter(t -> t.isEnabled(model))
                .filter(t -> frozenEager.contains(t.name())
                    || (filter != null && isToolAllowedByFilter(t, sid, filter)))
                .sorted(Comparator.comparing(Tool::name))
                .map(t -> new StreamingClient.StreamRequest.ToolDef(
                    t.name(), t.prompt(null), modelVisibleSchema(t), null, null, null, null,
                    !frozenEager.contains(t.name()), t.strict(),
                    eagerInputStreaming))
                .toList();
        }
        boolean toolSearchActive = StringUtils.isNotBlank(model)
            ? ToolSearchGate.isEnabled(model) : ToolSearchGate.isEnabled();
        return tools.values().stream()
            .filter(t -> t.isEnabled(model))
            .sorted(Comparator.comparing(Tool::name))
            .map(t -> new StreamingClient.StreamRequest.ToolDef(
                t.name(), t.prompt(null), modelVisibleSchema(t), null, null, null, null,
                toolSearchActive && ToolSearchTool.isDeferredTool(t), t.strict(),
                eagerInputStreaming))
            .toList();
    }

    private static JsonNode modelVisibleSchema(Tool<?, ?> tool) {
        JsonNode schema = tool.inputSchema();
        if (AgentTeamsEnabled.isEnabled() || schema == null || !schema.isObject()) return schema;
        List<String> fields = switch (tool.name()) {
            case "Agent" -> List.of("name", "team_name", "mode", "cwd");
            case "ExitPlanMode" -> List.of("launchSwarm", "teammateCount");
            default -> List.of();
        };
        if (fields.isEmpty()) return schema;
        JsonNode copy = schema.deepCopy();
        JsonNode properties = copy.get("properties");
        if (properties != null && properties.isObject()) {
            for (String field : fields) ((ObjectNode) properties).remove(field);
        }
        return copy;
    }

    @Override
    public Map<String, String> getToolNameAliases() {
        return Map.copyOf(aliases);
    }

    @Override
    public List<String> getDeferredToolNames() {
        return getDeferredToolNames(null);
    }

    @Override
    public List<String> getDeferredToolNames(String model) {
        return tools.values().stream()
            .filter(t -> t.isEnabled(model))
            .filter(ToolSearchTool::isDeferredTool)
            .sorted(Comparator.comparing(Tool::name))
            .map(Tool::name)
            .toList();
    }

    @SuppressWarnings("unchecked")
    private <I, O> ToolCallResult<O> executeRaw(
            Tool<I, O> tool, JsonNode input, ToolExecutionContext context) {
        // Tools that accept JsonNode directly
        return tool.callWithResult((I) input, context);
    }

    @SuppressWarnings("unchecked")
    private <I, O> ValidationResult validateRaw(Tool<I, O> tool, JsonNode input, ToolExecutionContext context) {
        return tool.validateInput((I) input, context);
    }

    @SuppressWarnings("unchecked")
    private <I, O> boolean isConcurrencySafeRaw(Tool<I, O> tool, JsonNode input) {
        return tool.isConcurrencySafe((I) input);
    }
}
