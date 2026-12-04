package com.claudecode.ui.lanterna.transcript;

import com.claudecode.core.constants.Figures;
import com.claudecode.core.message.AssistantContent;
import com.claudecode.core.message.ContentBlock;
import com.claudecode.core.message.MessageConstants;
import com.claudecode.core.message.ProgressMessage;
import com.claudecode.core.message.RedactedThinkingBlock;
import com.claudecode.core.message.SDKMessage;
import com.claudecode.core.message.TextBlock;
import com.claudecode.core.message.ThinkingBlock;
import com.claudecode.core.message.ToolResultBlock;
import com.claudecode.core.message.ToolUseBlock;
import com.claudecode.keybindings.KeybindingHints;
import com.claudecode.keybindings.UserKeybindingsStore;
import com.claudecode.tools.ToolUseTag;
import com.claudecode.tools.tasks.PendingBackgroundWork;
import com.claudecode.ui.MarkdownRenderer;
import com.claudecode.ui.lanterna.theme.LanternaTheme;
import com.claudecode.ui.render.RenderingContext;
import com.claudecode.ui.render.ToolUseIndicatorRenderer;
import com.fasterxml.jackson.databind.JsonNode;
import com.googlecode.lanterna.SGR;
import com.googlecode.lanterna.TextColor;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Routes each {@link SDKMessage} to the renderer that owns it and keeps the per-turn
 * state those renderers share: the in-flight tool ledger, the streaming text window,
 * the tool-card lifecycle ({@code tool_streaming_start → permission → tool_result_*}),
 * retraction anchors for {@link SDKMessage.Tombstone} rollback and the logical-message
 * registry {@link MessagePanel} uses for message actions.
 */
public class LanternaMessageDispatcher {

    private static final Logger log = LoggerFactory.getLogger(LanternaMessageDispatcher.class);
    private final ToolPresentationSnapshotStore presentationSnapshots;

    public LanternaMessageDispatcher() {
        this(new ToolPresentationSnapshotStore());
    }

    public LanternaMessageDispatcher(ToolPresentationSnapshotStore presentationSnapshots) {
        this.presentationSnapshots = presentationSnapshots == null
            ? new ToolPresentationSnapshotStore() : presentationSnapshots;
        this.results = new ToolResultRenderer(new ResultHost(), tools, this.presentationSnapshots);
    }

    /** Row gutter shared with tests; owned by {@link ToolResultLines}. */
    static final String BLACK_CIRCLE = ToolResultLines.BLACK_CIRCLE;

    private static final MarkdownRenderer MARKDOWN_RENDERER = MarkdownRenderer.shared();

    private boolean verbose = false;

    public void setVerbose(boolean v) { this.verbose = v; }

    private boolean transcriptMode = false;

    public void setTranscriptMode(boolean t) { this.transcriptMode = t; }

    private Function<String, Boolean> transparentWrapperLookup = _ -> false;

    public void setTransparentWrapperLookup(Function<String, Boolean> lookup) {
        if (lookup != null) this.transparentWrapperLookup = lookup;
    }

    private boolean toolEmittedThisTurn = false;

    private boolean toolResultRenderedThisTurn = false;

    private boolean textRenderedThisTurn = false;

    /** Background affordance wording, re-exported for the REPL status line. */
    public static final String BACKGROUND_HINT_TEXT = AgentProgressPresenter.BACKGROUND_HINT_TEXT;
    public static final int BACKGROUND_HINT_PADDING = AgentProgressPresenter.BACKGROUND_HINT_PADDING;

    private final PendingToolLedger tools = new PendingToolLedger();

    private final ToolResultRenderer results;

    private final ToolHeaderRenderer headers = new ToolHeaderRenderer(new HeaderHost(), tools);

    private final UserMessageRenderer users = new UserMessageRenderer(new UserHost());

    private final SystemMessageRenderer system = new SystemMessageRenderer(new SystemHost());

    private final ThinkingRenderer thinking = new ThinkingRenderer(new ThinkingHost());

    private final AgentProgressPresenter agents = new AgentProgressPresenter(new AgentHost(), tools);

    private final StreamingTextRenderer stream = new StreamingTextRenderer();

    /** Register a consumer notified when the visible-streaming-text window opens/closes. */
    public void onStreamTextVisibility(Consumer<Boolean> listener) {
        stream.onVisibility(listener);
    }

    List<Integer> streamingBoundaryParseInputLengthsForTest() {
        return stream.boundaryParseInputLengthsForTest();
    }

    private final class AgentHost implements AgentProgressPresenter.Host {
        @Override public boolean verbose() { return verbose; }
        @Override public boolean transcriptMode() { return transcriptMode; }
        @Override public String expandHint() { return LanternaMessageDispatcher.this.expandHint(); }
        @Override public String expandShortcut() { return LanternaMessageDispatcher.this.expandShortcut(); }
        @Override public ToolResultRenderer.Placement beginToolResult(ToolResultBlock result, MessagePanel panel) {
            return LanternaMessageDispatcher.this.beginToolResult(result, panel);
        }
        @Override public List<MessagePanel.Segment> dimAgentHeader(String inputJson) {
            return headers.dimToolSegs("Agent", "", "", inputJson);
        }
    }

    /**
     * Renders the background affordance inside its owning tool card.
     *
     * @return {@code false} when this tool use has no card of its own (a plain Bash call, or an
     *     Agent folded into a group), so the caller can fall back to the status line instead of
     *     silently dropping the affordance.
     */
    public boolean showAgentBackgroundHint(String toolUseId, MessagePanel panel) {
        return agents.showBackgroundHint(toolUseId, panel);
    }

    /** Removes one completed/backgrounded Agent's transient progress projection. */
    public void clearAgentProgress(String toolUseId, MessagePanel panel) {
        agents.clear(toolUseId, panel);
    }

    private final class ThinkingHost implements ThinkingRenderer.Host {
        @Override public boolean verbose() { return verbose; }
        @Override public boolean transcriptMode() { return transcriptMode; }
    }

    /** Transcript replay: hide every completed thinking block except {@code blockId}. */
    void showOnlyTranscriptThinkingBlock(String blockId) {
        thinking.showOnlyBlock(blockId);
    }

    /** Test seam for the completed-thinking layout. */
    void renderThinking(ThinkingBlock block, MessagePanel panel, RenderingContext ctx) {
        thinking.render(block, panel, ctx);
    }

    private final class SystemHost implements SystemMessageRenderer.Host {
        @Override public boolean verbose() { return verbose; }
        @Override public boolean transcriptMode() { return transcriptMode; }
        @Override public String expandHint() { return LanternaMessageDispatcher.this.expandHint(); }
        @Override public void renderLocalCommand(String content, MessagePanel panel) {
            users.renderTextBlock(content, panel);
        }
    }

    public void setTurnSummaryContext(Supplier<PendingBackgroundWork> pendingSupplier,
                                      Supplier<String> summarySupplier) {
        system.setTurnSummaryContext(pendingSupplier, summarySupplier);
    }

    /** Test seam for terminal hyperlink capability; production keeps the environment probe. */
    void setHyperlinkSupport(BooleanSupplier support) {
        system.setHyperlinkSupport(support);
    }

    /** Turn-summary line that also reports what the turn is still waiting on. */
    public void renderTurnSummary(MessagePanel panel, long elapsedMs,
                                  Integer pendingAgentCount, Integer pendingWorkflowCount,
                                  String backgroundTaskSummary) {
        system.renderTurnSummary(panel, elapsedMs, pendingAgentCount, pendingWorkflowCount,
            backgroundTaskSummary);
    }

    public void renderTurnSummary(MessagePanel panel, long elapsedMs,
                                  Integer pendingAgentCount, Integer pendingWorkflowCount,
                                  String backgroundTaskSummary,
                                  Long budgetTokens, Long budgetLimit,
                                  Integer budgetNudges, Integer briefHiddenCount) {
        system.renderTurnSummary(panel, elapsedMs, pendingAgentCount, pendingWorkflowCount,
            backgroundTaskSummary, budgetTokens, budgetLimit, budgetNudges, briefHiddenCount);
    }

    void renderTurnSummaryWithVisibility(MessagePanel panel, long elapsedMs,
                                         Integer pendingAgentCount, Integer pendingWorkflowCount,
                                         String backgroundTaskSummary,
                                         Long budgetTokens, Long budgetLimit,
                                         Integer budgetNudges, Integer briefHiddenCount,
                                         boolean showDuration) {
        system.renderTurnSummaryWithVisibility(panel, elapsedMs, pendingAgentCount,
            pendingWorkflowCount, backgroundTaskSummary, budgetTokens, budgetLimit,
            budgetNudges, briefHiddenCount, showDuration);
    }

    private final class UserHost implements UserMessageRenderer.Host {
        @Override public boolean transcriptMode() { return transcriptMode; }
        @Override public String expandShortcut() { return LanternaMessageDispatcher.this.expandShortcut(); }
        @Override public void renderToolResult(ToolResultBlock result, Object toolUseResult, MessagePanel panel) {
            LanternaMessageDispatcher.this.renderToolResult(result, toolUseResult, panel);
        }
    }

    /**
     * Called by {@code LanternaReplScreen.executeQuery} after painting the
     * {@code ⎿ [Image #N]} lines synchronously, so they show up together with
     * the {@code ❯ text} echo instead of lagging behind the ImageResizer step.
     */
    public void markImagesRenderedInline(Collection<Integer> pasteIds) {
        users.markImagesRenderedInline(pasteIds);
    }

    /**
     * Drops the next user-authored {@link SDKMessage.User} echo (text + images, no tool
     * result) because {@code executeQuery} already painted it synchronously.
     */
    public void suppressNextUserEcho() {
        users.suppressNextEcho();
    }

    /**
     * Whether a user text renders in its own layout ({@code /command} echo, {@code !} input,
     * command output, interruption) rather than as a plain {@code ❯} prompt echo.
     */
    public static boolean userTextHasOwnLayout(String text) {
        return UserMessageRenderer.hasOwnLayout(text);
    }

    /** The {@code ⎿ Interrupted · What should Claude do instead?} row of a user interruption. */
    public static void renderInterruptedByUser(MessagePanel panel) {
        ToolResultLines.renderInterruptedToolResult(panel);
    }

    /** The {@code ⎿ [Image #N]} chip below a prompt echo, hyperlinked to the cached file. */
    public void renderUserImageMessage(Integer imageId, MessagePanel panel) {
        users.renderImage(imageId, panel);
    }

    private void renderToolResult(ToolResultBlock result, Object toolUseResult, MessagePanel panel) {
        if (result.toolUseId() != null && toolUseResult != null) {
            tools.recordResult(result.toolUseId(), toolUseResult);
        }
        int target = ownCardResultTarget(result.toolUseId(), panel);
        int before = panel.snapshotLineCount();
        if (!results.renderRegistered(toolUseResult, result, panel)
                && !renderGroupedAgentResult(toolUseResult, result, panel)
                && !agents.renderStructuredResult(toolUseResult, result, panel)
                && !results.renderStructuredNotebookEdit(toolUseResult, result, panel)
                && !results.renderStructuredFileChange(toolUseResult, result, panel)) {
            results.renderGeneric(result, panel);
        }
        fileResultRowsUnderOwnCard(target, before, panel);
    }

    private int ownCardResultTarget(String toolUseId, MessagePanel panel) {
        if (toolUseId == null) return -1;
        PendingToolLedger.PendingTool owner = tools.findByToolUseId(toolUseId);
        if (owner == null || owner.transparent() || owner.lineIdx() < 0) return -1;
        if (agents.isGrouped(toolUseId) || agents.hasProgressBlock(toolUseId)) return -1;
        int next = tools.nextCardStart(owner.lineIdx());
        if (next <= owner.lineIdx() || next > panel.snapshotLineCount()) return -1;
        // The blank separator row directly above a card belongs to that card, not to the
        // result body being filed above it.
        while (next > owner.lineIdx() + 1 && panel.isBlankSourceLine(next - 1)) next--;
        return next;
    }

    private void fileResultRowsUnderOwnCard(int target, int before, MessagePanel panel) {
        if (target < 0 || target > before) return;
        int appended = panel.snapshotLineCount() - before;
        if (appended <= 0) return;
        int moved = panel.moveLines(before, appended, target);
        if (moved <= 0) return;
        shiftAnchorsFrom(target, moved);
        rowShiftListener.onRowsShifted(target, moved);
    }

    /**
     * Records a tool invocation without painting a card. {@link MessageCollapser} folds read,
     * search, shell and MCP calls into a single group row and strips their {@code tool_use} blocks
     * from the assistant envelope, so this renderer never sees them — but the ledger still needs the
     * name and input to attribute a result that escapes the group, e.g. because intervening text
     * sealed it before the result arrived. Such a result gets a card painted on arrival
     * ({@link #paintDeferredFoldedCard}) rather than an unattributed body at the bottom.
     */
    void recordFoldedInvocation(String toolUseId, String toolName, String inputJson) {
        if (StringUtils.isBlank(toolUseId)) return;
        PendingToolLedger.ToolInvocation invocation =
            new PendingToolLedger.ToolInvocation(toolName, inputJson);
        tools.recordInvocation(toolUseId, invocation);
        foldedInvocations.put(toolUseId, invocation);
    }

    private PendingToolLedger.PendingTool paintDeferredFoldedCard(String toolUseId,
                                                                 MessagePanel panel) {
        PendingToolLedger.ToolInvocation invocation = foldedInvocations.remove(toolUseId);
        if (invocation == null || panel == null) return null;
        String toolName = invocation.toolName();
        String argsJson = invocation.inputJson() == null ? "" : invocation.inputJson();
        if (ToolVisualContractRegistry.hidesUse(toolName)
                || ToolVisualContractRegistry.useView(toolName, argsJson, verbose).hidden()) {
            return null;
        }
        if (stream.isOpen() || toolEmittedThisTurn || textRenderedThisTurn || !tools.isEmpty()) {
            panel.appendLine("", TextColor.ANSI.DEFAULT);
        }
        int lineIdx = panel.snapshotLineCount();
        panel.appendMixed(headers.dimToolSegs(toolName,
            headers.toolArgsPart(toolName, argsJson),
            headers.toolTagPart(toolName, argsJson, toolUseId), argsJson));
        toolEmittedThisTurn = true;
        return new PendingToolLedger.PendingTool(lineIdx, false, argsJson, toolName, -1,
            tools.nextLogicalId(), toolUseId, null);
    }

    /**
     * Re-anchors every row index this renderer owns after rows were inserted or removed at
     * {@code start}. The collapsed Read/Search group is repainted in place by
     * {@link MessageCollapser}, and its finalized form is one row shorter than its in-flight
     * form, so a card painted while the group was still growing sits one row above its
     * recorded anchor once the group settles. Without this, the header repaint on completion
     * and the result placement of that card both target a stale row.
     */
    void shiftAnchorsFrom(int start, int delta) {
        if (delta == 0 || start < 0) return;
        tools.shiftLines(start, delta);
        agents.shiftBlocks(start, delta);
        retractionAnchors.replaceAll((_, anchor) -> anchor >= start ? anchor + delta : anchor);
    }

    private boolean renderGroupedAgentResult(Object payload, ToolResultBlock result,
                                             MessagePanel panel) {
        if (!agents.renderGroupedResult(payload, result, panel)) return false;
        toolResultRenderedThisTurn = true;
        return true;
    }

    private final class HeaderHost implements ToolHeaderRenderer.Host {
        @Override public boolean verbose() { return verbose; }
        @Override public List<ProgressMessage> progressFor(String toolUseId) {
            return Objects.requireNonNullElseGet(tools.progress(toolUseId),
                () -> agents.transcriptProgress(toolUseId));
        }
    }

    private final class ResultHost implements ToolResultRenderer.Host {
        @Override public boolean verbose() { return verbose; }
        @Override public boolean transcriptMode() { return transcriptMode; }
        @Override public String expandHint() { return LanternaMessageDispatcher.this.expandHint(); }
        @Override public String expandShortcut() { return LanternaMessageDispatcher.this.expandShortcut(); }
        @Override public ToolResultRenderer.Placement beginToolResult(ToolResultBlock result, MessagePanel panel) {
            return LanternaMessageDispatcher.this.beginToolResult(result, panel);
        }
        @Override public boolean renderVerboseAgentTranscript(String toolUseId, JsonNode result, MessagePanel panel) {
            return agents.renderVerboseTranscript(toolUseId, result, panel);
        }
        @Override public String persistedPlan() { return LanternaMessageDispatcher.this.persistedPlan(); }
    }

    private Supplier<String> persistedPlanSupplier = () -> null;

    private Set<String> transcriptResolvedToolUseIds = Set.of();

    void setTranscriptRenderModel(TranscriptRenderModel model) {
        transcriptResolvedToolUseIds = model == null ? Set.of() : model.resolvedToolUseIds();
        agents.setTranscriptProgress(model == null ? null : model.agentProgressByToolUseId());
    }

    private final Map<String, Integer> retractionAnchors =
        new LinkedHashMap<>(16, 0.75f, false) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, Integer> eldest) {
                return size() > MAX_RETRACTION_ANCHORS;
            }
        };

    private static final int MAX_RETRACTION_ANCHORS = 256;

    private final Map<String, PendingToolLedger.ToolInvocation> foldedInvocations =
        new LinkedHashMap<>();

    /**
     * Notified when this dispatcher inserts rows in the middle of the panel, so an upstream
     * stage holding its own source-line anchors (the collapsed Read/Search group card) can
     * follow along.
     */
    @FunctionalInterface
    interface RowShiftListener {
        void onRowsShifted(int start, int delta);
    }

    private RowShiftListener rowShiftListener = (_, _) -> { };

    void setRowShiftListener(RowShiftListener listener) {
        if (listener != null) this.rowShiftListener = listener;
    }

    private UserKeybindingsStore keybindingsStore;

    public void setKeybindingsStore(UserKeybindingsStore store) {
        this.keybindingsStore = store;
    }

    private String expandHint() {
        return KeybindingHints.expand(keybindingsStore);
    }

    private String expandShortcut() {
        return KeybindingHints.shortcut(keybindingsStore,
            "app:toggleTranscript", "Global", "ctrl+o");
    }

    /**
     * Optional tag resolver — given (toolName, inputJson) returns an extra tag to append to the tool
     * header line.
     */
    public record ToolTagRequest(
        String toolName,
        String inputJson,
        String toolUseId,
        Object toolUseResult,
        List<ProgressMessage> progressMessages
    ) {}

    @FunctionalInterface
    public interface ToolTagLookup {
        Optional<ToolUseTag> resolve(ToolTagRequest request);
    }

    public void setToolTagLookup(ToolTagLookup lookup) {
        headers.setTagLookup(lookup);
    }

    private BiFunction<String, String, Optional<String>> inlineHeaderLookup = (_, _) -> Optional.empty();

    public void setInlineHeaderLookup(BiFunction<String, String, Optional<String>> lookup) {
        if (lookup != null) this.inlineHeaderLookup = lookup;
    }

    /** Remembers the plan associated with an ExitPlanMode permission prompt. */
    public void rememberPlanForRejection(String toolUseId, String plan) {
        presentationSnapshots.publishPlan(presentationSnapshots.ticket(toolUseId), plan);
    }

    /** Supplies the current session's persisted plan for transcript replay. */
    public void setPersistedPlanSupplier(Supplier<String> supplier) {
        persistedPlanSupplier = supplier == null ? () -> null : supplier;
    }

    /** Reset between user turns. Called by LanternaReplScreen on submit. */
    public void resetTurn() {
        toolEmittedThisTurn = false;
        toolResultRenderedThisTurn = false;
        textRenderedThisTurn = false;
        stream.close();
        tools.clear();
        presentationSnapshots.resetTurn();
        agents.resetTurn();
        retractionAnchors.clear();
        foldedInvocations.clear();
        users.resetTurn();
    }

    /** Returns true when no tool calls are in-flight — safe to trigger replay from MessageHistory. */
    public boolean isIdle() {
        return tools.isEmpty() && !stream.isOpen();
    }

    /**
     * Render retained tool start/result events into detached verbose rows. This reuses the
     * normal tool renderer so an expanded Read/Search group cannot drift from standalone tools.
     */
    List<MessagePanel.StyledLine> renderExpandedToolEvents(List<SDKMessage.StreamEvent> events) {
        LanternaMessageDispatcher renderer = new LanternaMessageDispatcher();
        renderer.setVerbose(true);
        renderer.setTransparentWrapperLookup(transparentWrapperLookup);
        renderer.setToolTagLookup(headers.tagLookup());
        renderer.setInlineHeaderLookup(inlineHeaderLookup);
        MessagePanel panel = new MessagePanel();
        for (SDKMessage.StreamEvent event : events) {
            if (Strings.CS.equals("tool_call_start", event.eventType())
                    && event.data() instanceof String data) {
                String toolName = Strings.CS.contains(data, "|")
                    ? data.substring(0, data.indexOf('|')) : data;
                renderer.dispatch(new SDKMessage.StreamEvent("tool_streaming_start", toolName), panel);
                renderer.dispatch(new SDKMessage.StreamEvent("tool_streaming_done", data), panel);
            }
            renderer.dispatch(event, panel);
        }
        return panel.snapshotStyledLines();
    }

    public void dispatch(SDKMessage message, MessagePanel panel) {
        dispatch(message, panel, RenderingContext.NORMAL);
    }

    /**
     * Whether {@link #dispatch(SDKMessage, MessagePanel, RenderingContext)} paints no transcript row
     * at all for this message, so dispatching it is a pure no-op.
     */
    public static boolean rendersNothing(SDKMessage message) {
        return switch (message) {
            // Status bar owns the token/cost summary.
            case SDKMessage.Result _ -> true;
            // Rendered via the tool_result_success StreamEvent instead.
            case SDKMessage.ToolUseSummary _ -> true;
            // Status bar shows the model.
            case SDKMessage.StreamRequestStart _ -> true;
            default -> false;
        };
    }

    /**
     * Dispatch with explicit {@link RenderingContext} — used when rendering
     * queued-preview messages that need dim/subtle styling.
     *
     * @param message the message to render
     * @param panel   the target panel
     * @param ctx     the rendering context; {@link RenderingContext#NORMAL} for the
     *                regular non-queued path
     */
    public void dispatch(SDKMessage message, MessagePanel panel, RenderingContext ctx) {
        // The deliberately-blank arms live in rendersNothing(), which MessageCollapser also reads.
        if (rendersNothing(message)) return;
        switch (message) {
            case SDKMessage.Assistant assistant   -> renderAssistant(assistant, panel, ctx);
            case SDKMessage.StreamEvent event     -> renderStreamEvent(event, panel);
            case SDKMessage.System notice         -> {
                int start = panel.snapshotLineCount();
                system.renderSystem(notice, panel);
                registerSystemLogicalMessage(notice, start, panel);
            }
            case SDKMessage.Error error           -> system.renderError(error, panel);
            case SDKMessage.Progress progress     -> renderProgress(progress, panel);
            case SDKMessage.ApiRetry retry        -> system.renderRetry(retry, panel);
            case SDKMessage.CompactBoundary _ -> system.renderCompactBoundary(panel);
            case SDKMessage.Attachment attachment -> {
                int start = panel.snapshotLineCount();
                system.renderAttachment(attachment, panel);
                registerAttachmentLogicalMessage(attachment, start, panel);
            }
            case SDKMessage.User user             -> users.render(user, panel);
            case SDKMessage.Tombstone tombstone   -> retract(tombstone.replacedUuid(), panel);
            default                              -> { /* sentinel/attachment — skip */ }
        }
    }

    private void renderAssistant(SDKMessage.Assistant msg, MessagePanel panel, RenderingContext ctx) {
        if (msg.message() == null || msg.message().message() == null) return;
        AssistantContent content = msg.message().message();
        if (content.content() == null) return;

        if (log.isDebugEnabled()) {
            log.debug("[DISPATCHER] renderAssistant: streaming={} snapshot={} lines={}",
                stream.isOpen(), stream.startSnapshot(), panel.snapshotLineCount());
        }

        int blockIndex = 0;
        int retractionAnchor = -1;
        for (ContentBlock block : content.content()) {
            int currentBlockIndex = blockIndex++;
            String logicalMessageId = msg.message().uuid() + ":" + currentBlockIndex;
            int logicalStart = block instanceof TextBlock && stream.isOpen()
                    && stream.startSnapshot() >= 0
                ? stream.startSnapshot() : panel.snapshotLineCount();
            // Text is anchored immediately. A tool-use anchor is resolved after
            // the switch because replay/fallback rendering may create its row.
            int blockAnchor = block instanceof ToolUseBlock ? -1 : logicalStart;
            if (blockAnchor >= 0 && (retractionAnchor < 0 || blockAnchor < retractionAnchor)) {
                retractionAnchor = blockAnchor;
            }
            switch (block) {
                case TextBlock text -> {
                    String textContent = text.text();

                    if (textContent == null || MessageConstants.isEmptyMessageText(textContent)) {
                        break;
                    }
                    textRenderedThisTurn = true;
                    // Check for rate limit error messages.
                    if (SystemMessageRenderer.isRateLimitError(textContent)) {
                        panel.appendMixed(List.of(
                            new MessagePanel.Segment("  ⚠ Rate limit: ", LanternaTheme.toolError()),
                            new MessagePanel.Segment(textContent, LanternaTheme.welcomeDim())
                        ));
                        break;
                    }

                    if (system.renderSpecialAssistantText(textContent, panel)) break;
                    if (!stream.matchesProjection(textContent)) {
                        stream.rollbackToStart(panel);
                        panel.appendMarkdown(textContent, MARKDOWN_RENDERER, true);
                    }

                    stream.close();
                }
                case ToolUseBlock toolUse -> {
                    String inputJson = toolUse.input() == null ? "{}" : toolUse.input().toString();
                    if (toolUse.id() != null) {
                        tools.recordInvocation(toolUse.id(), new PendingToolLedger.ToolInvocation(
                            toolUse.name(), inputJson));
                    }
                    // In queued-preview context, show the static dot indicator.
                    if (ctx.isInQueuedPreview()) {
                        ToolUseIndicatorRenderer.pick(ctx).render(panel, ctx);
                    } else {

                        if (tools.findExact(toolUse.id()) == null) {
                            renderStreamEvent(new SDKMessage.StreamEvent(
                                "tool_streaming_start",
                                toolUse.name() + "|" + StringUtils.defaultString(toolUse.id())
                                    + "|" + StringUtils.defaultString(msg.message().uuid())), panel);
                        }
                        renderStreamEvent(new SDKMessage.StreamEvent(
                            "tool_streaming_done",
                            toolUse.name() + "|" + StringUtils.defaultString(toolUse.id())
                                + "|" + inputJson), panel);
                        if (transcriptMode && Strings.CS.equals("Agent", toolUse.name())
                                && !transcriptResolvedToolUseIds.contains(toolUse.id())) {
                            agents.renderVerboseTranscript(toolUse.id(), null, panel);
                        }
                    }
                }
                case ThinkingBlock reasoning -> {
                    if (ctx.isInQueuedPreview() || thinking.shouldRenderCompleted(logicalMessageId)) {
                        thinking.render(reasoning, panel, ctx);
                    }
                }
                case RedactedThinkingBlock _ -> {

                    if (verbose || transcriptMode) {
                        panel.appendMixed(List.of(new MessagePanel.Segment(
                            Figures.TEARDROP_ASTERISK + " Thinking…",
                            LanternaTheme.welcomeDim(), null, null, Set.of(SGR.ITALIC))));
                    }
                }
                default -> {}
            }
            if (block instanceof ToolUseBlock toolUse) {
                blockAnchor = toolUseAnchor(toolUse);
                if (blockAnchor >= 0
                        && (retractionAnchor < 0 || blockAnchor < retractionAnchor)) {
                    retractionAnchor = blockAnchor;
                }
            }
            if (block instanceof TextBlock(String text1)) {
                int logicalEnd = panel.snapshotLineCount() - 1;
                if (logicalEnd >= logicalStart && text1 != null
                        && !MessageConstants.isEmptyMessageText(text1)) {
                    panel.registerLogicalMessage(
                        logicalMessageId,
                        msg.message().uuid(),
                        MessagePanel.LogicalMessageKind.ASSISTANT,
                        logicalStart,
                        logicalEnd,
                        text1,
                        null,
                        null,
                        null,
                        false);
                }
            }
        }
        if (retractionAnchor >= 0 && retractionAnchor < panel.snapshotLineCount()) {
            retractionAnchors.put(msg.message().uuid(), retractionAnchor);
        }
    }

    private int toolUseAnchor(ToolUseBlock toolUse) {
        PendingToolLedger.PendingTool pending = tools.findExact(toolUse.id());
        return pending == null ? -1 : pending.lineIdx();
    }

    private void retract(String replacedUuid, MessagePanel panel) {
        if (StringUtils.isBlank(replacedUuid)) return;
        Integer anchor = retractionAnchors.remove(replacedUuid);
        if (anchor == null) {
            panel.truncateFromSourceUuid(replacedUuid);
            return;
        }
        panel.truncateLinesTo(anchor);
        resetTurn();
    }

    private void renderStreamEvent(SDKMessage.StreamEvent event, MessagePanel panel) {
        if (!(event.data() instanceof String evData)) return;

        switch (event.eventType()) {
            case "content_block_delta" -> {
                if (evData.isEmpty()) return;

                if (!stream.isOpen() && StringUtils.isBlank(evData)) return;
                if (!stream.isOpen()) {
                    if (toolResultRenderedThisTurn) {
                        panel.appendLine("", TextColor.ANSI.DEFAULT);
                        toolResultRenderedThisTurn = false;
                    }
                    stream.open(panel);
                }

                stream.setTextVisible(tools.isEmpty());
                stream.appendDelta(evData, panel);
            }
            case "content_block_stop" -> { /* final Assistant event commits the projection */ }
            case "tool_streaming_start" -> {

                stream.setTextVisible(false);
                String[] startParts = evData.split("\\|", 3);
                String toolName = startParts[0];
                String toolUseId = startParts.length > 1 ? startParts[1] : null;
                String groupMessageId = startParts.length > 2 ? startParts[2] : null;
                toolResultRenderedThisTurn = false;
                if (ToolVisualContractRegistry.hidesUse(toolName)) {
                    tools.addLast(new PendingToolLedger.PendingTool(-1, false, "", toolName, -1,
                        tools.nextLogicalId(), toolUseId, groupMessageId));
                    break;
                }
                if (Boolean.TRUE.equals(transparentWrapperLookup.apply(toolName))) {
                    // Transparent wrapper: suppress header. Push a sentinel so downstream
                    // tool_call_start / tool_result_* events know to skip this slot.
                    tools.addLast(new PendingToolLedger.PendingTool(-1, true, "", toolName, -1,
                        tools.nextLogicalId(), toolUseId, groupMessageId));
                    break;
                }
                if (stream.isOpen() || toolEmittedThisTurn || textRenderedThisTurn || !tools.isEmpty()) {
                    panel.appendLine("", TextColor.ANSI.DEFAULT);
                }
                List<MessagePanel.Segment> dimSegs = headers.dimToolSegs(toolName);
                int lineIdx = panel.snapshotLineCount();
                panel.appendMixed(dimSegs);
                tools.addLast(new PendingToolLedger.PendingTool(lineIdx, false, "", toolName, -1,
                    tools.nextLogicalId(), toolUseId, groupMessageId));
                toolEmittedThisTurn = true;
            }
            case "tool_streaming_done" -> {
                // Stage 1b: full input now known — update arg summary in the dim line.
                String[] parts = evData.split("\\|", 3);
                String toolName = parts[0];
                String eventToolUseId = parts.length >= 2 ? parts[1] : null;
                // Skip transparent wrapper slots.
                PendingToolLedger.PendingTool pending = tools.findExact(eventToolUseId);
                if (pending != null && pending.transparent()) {
                    break;
                }
                String argsJson = parts.length >= 3 ? parts[2] : "";
                String argsPart = headers.toolArgsPart(toolName, argsJson);
                String tag = headers.toolTagPart(toolName, argsJson, eventToolUseId);
                if (pending != null) {
                    ToolVisualContractRegistry.UseView useView =
                        ToolVisualContractRegistry.useView(toolName, argsJson, verbose);
                    int lineIdx = pending.lineIdx();
                    if (lineIdx < 0 && !useView.hidden()) {
                        if (stream.isOpen() || toolEmittedThisTurn || textRenderedThisTurn
                                || tools.size() > 1) {
                            panel.appendLine("", TextColor.ANSI.DEFAULT);
                        }
                        lineIdx = panel.snapshotLineCount();
                        panel.appendMixed(headers.dimToolSegs(toolName, argsPart, tag, argsJson));
                        toolEmittedThisTurn = true;
                    }
                    // Store input JSON for renderToolUseTag/result time and any newly revealed line.
                    PendingToolLedger.PendingTool updated = pending.withInputJson(argsJson).withLineIdx(lineIdx);
                    tools.replace(pending, updated);
                    if (lineIdx >= 0) {
                        panel.updateLine(lineIdx, headers.dimToolSegs(toolName, argsPart, tag, argsJson));
                    }
                }
                if (eventToolUseId != null) {
                    tools.recordInvocation(eventToolUseId, new PendingToolLedger.ToolInvocation(toolName, argsJson));
                }
                if (Strings.CS.equals("Agent", toolName)) {
                    agents.maybeCreateGroup(panel);
                }
            }
            case "tool_call_start" -> {
                // Stage 2 (IN-PROGRESS): tool about to execute — start blinking.

                // Use peekFirst because tools execute serially in FIFO order —
                // the first streamed tool is the first to execute.
                String[] parts = evData.split("\\|", 3);
                String toolName = parts[0];
                String eventToolUseId = parts.length >= 2 ? parts[1] : null;
                // Skip transparent wrapper slots.
                PendingToolLedger.PendingTool first = tools.find(eventToolUseId);
                if (first != null && first.transparent()) {
                    break;
                }
                String callArgsJson = parts.length >= 3 ? parts[2] : "";
                if ((first != null && first.lineIdx() < 0)
                        || (first == null && ToolVisualContractRegistry
                            .useView(toolName, callArgsJson, verbose).hidden())) {
                    if (first == null) {
                        tools.addLast(new PendingToolLedger.PendingTool(-1, false, callArgsJson, toolName, -1,
                            tools.nextLogicalId(), eventToolUseId, null));
                    }
                    break;
                }
                if (agents.isGrouped(eventToolUseId)) {
                    agents.repaintGroup(eventToolUseId, panel);
                    break;
                }
                String argsPart = parts.length >= 3 ? headers.toolArgsPart(toolName, parts[2]) : "";
                String tag = headers.toolTagPart(toolName, callArgsJson, eventToolUseId);
                List<MessagePanel.Segment> dimSegs =
                    headers.dimToolSegs(toolName, argsPart, tag, callArgsJson);
                if (first != null) {
                    panel.startBlinkLine(first.lineIdx(), dimSegs);
                } else {
                    // Fallback (no streaming phase): render dim + start blinking
                    int lineIdx = panel.snapshotLineCount();
                    panel.appendMixed(dimSegs);
                    tools.addLast(new PendingToolLedger.PendingTool(lineIdx, false, callArgsJson, toolName, -1,
                        tools.nextLogicalId(), null, null));
                    panel.startBlinkLine(lineIdx, dimSegs);
                }
                PendingToolLedger.PendingTool active = tools.peekFirst();
                if (eventToolUseId != null) active = tools.find(eventToolUseId);
                if (Strings.CS.equals("Agent", toolName) && active != null) {
                    agents.beginProgress(active.toolUseId(), panel);
                }

                // x:renderToolUseMessage + AssistantToolUseMessage inline body.
                inlineHeaderLookup.apply(toolName, callArgsJson).ifPresent(line ->
                    panel.appendMixed(List.of(
                        new MessagePanel.Segment("  ⎿  ", LanternaTheme.welcomeDim()),
                        new MessagePanel.Segment(line, LanternaTheme.welcomeDim())
                    )));
            }
            case "tool_result_success", "tool_result_error" -> {
                // Stage 3 (DONE): stop blinking, update to green/red IN-PLACE, show result.

                boolean isError = Strings.CS.equals("tool_result_error", event.eventType());
                int sep = evData.indexOf('|');
                String toolName = sep > 0 ? evData.substring(0, sep) : evData;
                String resultText = sep > 0 ? evData.substring(sep + 1) : "";

                PendingToolLedger.PendingTool pending = tools.pollFirst();
                if (pending != null && pending.transparent()) {
                    // Transparent wrapper: discard sentinel, do not render.
                    break;
                }
                tools.recordResolved(pending);
                if (pending != null && pending.toolUseId() != null) {
                    if (agents.resolveGroupedMember(pending.toolUseId(), isError, panel)) {
                        toolResultRenderedThisTurn = true;
                        // Result committed as rows — recompute the streaming baseline
                        // after it, never roll back over it.
                        stream.closeIfOpen();
                        break;
                    }
                    agents.remove(pending.toolUseId(), panel);
                }
                ToolVisualContractRegistry.ResultMode resultMode =
                    ToolVisualContractRegistry.resultMode(toolName);

                if (!isError && resultMode != ToolVisualContractRegistry.ResultMode.DEFAULT
                        && resultMode != ToolVisualContractRegistry.ResultMode.READ) {
                    headers.complete(pending, LanternaTheme.toolSuccess(), panel);
                    toolResultRenderedThisTurn = true;
                    stream.closeIfOpen();
                    break;
                }
                // Hoist the nullable fields once; below we only touch these scalars,
                // so a replay-path null pending needs no repeated `pending != null`.
                String inputJson = pending != null ? pending.inputJson() : null;
                Integer pendingIdx = pending != null ? pending.lineIdx() : null;
                String logicalMessageId = pending != null ? pending.logicalMessageId()
                    : tools.nextLogicalId();
                TextColor dotColor = isError ? LanternaTheme.toolError() : LanternaTheme.toolSuccess();
                String tag = headers.toolTagPart(toolName, inputJson != null ? inputJson : "",
                    pending != null ? pending.toolUseId() : null);

                // renderToolUseMessage visible after the tool resolves.
                String argsPart = headers.toolArgsPart(toolName, inputJson);
                List<MessagePanel.Segment> doneSegs = headers.buildDoneSegs(
                    toolName, dotColor, tag, argsPart, inputJson);
                if (pendingIdx != null) {
                    panel.stopBlinkLine(pendingIdx, doneSegs);
                } else {
                    // Replay/fallback: no blink state — render directly.
                    // match the blank-line separator that tool_streaming_start normally adds.
                    if (stream.isOpen()) {
                        panel.appendLine("", TextColor.ANSI.DEFAULT);
                    }
                    panel.appendMixed(doneSegs);
                }
                if (!StringUtils.isBlank(resultText)) {
                    results.renderStreamedText(resultText, isError, panel);
                }
                ToolHeaderRenderer.PrimaryInput primary = ToolHeaderRenderer.extractPrimaryInput(toolName, inputJson);
                if (primary != null) {
                    int startLine = pendingIdx >= 0
                        ? pendingIdx : Math.max(0, panel.snapshotLineCount() - 1);
                    panel.registerLogicalMessage(
                        logicalMessageId,
                        MessagePanel.LogicalMessageKind.TOOL,
                        startLine,
                        panel.snapshotLineCount() - 1,
                        StringUtils.isBlank(resultText) ? primary.value() : resultText,
                        null,
                        primary.label(),
                        primary.value(),
                        false);
                }
                toolResultRenderedThisTurn = true;
                // Result committed — drop any live-stream baseline above it so a later
                // unstable text rollback cannot erase the tool's just-rendered rows.
                stream.closeIfOpen();
            }
            case "hook_call_start" -> {
                // evData = "toolName|PreToolUse" or "toolName|PostToolUse"
                String hookEvent = Strings.CS.contains(evData, "|") ? evData.substring(evData.indexOf('|') + 1) : "hook";
                panel.appendMixed(List.of(
                    new MessagePanel.Segment(ToolResultLines.INDENT_PREFIX, LanternaTheme.welcomeDim()),
                    new MessagePanel.Segment("Running " + hookEvent + " hook…", LanternaTheme.welcomeDim())
                ));
            }
            case "hook_call_done" -> {
                // Hook progress line stays as dim historical record
            }
            case "permission_waiting" -> { // evData = toolName
                PendingToolLedger.PendingTool pending = tools.peekFirst();
                if (pending == null || pending.transparent() || pending.lineIdx() < 0) break;
                List<MessagePanel.Segment> waiting = List.of(
                    new MessagePanel.Segment(ToolResultLines.INDENT_PREFIX, LanternaTheme.welcomeDim()),
                    new MessagePanel.Segment("Waiting…", LanternaTheme.welcomeDim()));
                if (pending.statusLineIdx() >= 0) {
                    panel.updateLine(pending.statusLineIdx(), waiting);
                } else {
                    int statusLineIdx = panel.snapshotLineCount();
                    panel.appendMixed(waiting);
                    tools.removeFirst();
                    tools.addFirst(pending.withStatusLineIdx(statusLineIdx));
                }
            }
            case "permission_resolved", "permission_denied" -> {
                // State transitions — no additional line needed; tool_result_* will follow
            }
        }
    }

    private static void registerSystemLogicalMessage(
            SDKMessage.System msg, int startLine, MessagePanel panel) {
        if (msg == null || msg.message() == null) return;
        String subtype = msg.message().subtype();
        if (Strings.CS.equalsAny(subtype,
                "api_metrics", "stop_hook_summary", "turn_duration", "memory_saved",
                "agents_killed", "away_summary", "thinking")) {
            return;
        }
        int endLine = panel.snapshotLineCount() - 1;
        if (endLine < startLine) return;
        panel.registerLogicalMessage(
            msg.message().uuid(),
            MessagePanel.LogicalMessageKind.SYSTEM,
            startLine,
            endLine,
            msg.message().content(),
            null,
            null,
            null,
            false);
    }

    private static void registerAttachmentLogicalMessage(
            SDKMessage.Attachment attachment, int startLine, MessagePanel panel) {
        if (attachment == null || !Strings.CS.equalsAny(attachment.attachmentType(),
                "queued_command", "diagnostics", "hook_blocking_error",
                "hook_error_during_execution")) {
            return;
        }
        int endLine = panel.snapshotLineCount() - 1;
        if (endLine < startLine) return;
        panel.registerLogicalMessage(
            "attachment:" + attachment.attachmentType() + ":" + startLine,
            MessagePanel.LogicalMessageKind.ATTACHMENT,
            startLine,
            endLine,
            attachment.content(),
            null,
            null,
            null,
            false);
    }

    private void renderProgress(SDKMessage.Progress msg, MessagePanel panel) {
        if (msg.message() == null) return;
        String progressToolUseId = msg.message().toolUseId();
        if (progressToolUseId != null) {
            tools.recordProgress(progressToolUseId, msg.message());
            PendingToolLedger.PendingTool pending = tools.find(progressToolUseId);
            if (pending != null && !pending.transparent() && pending.lineIdx() >= 0) {
                String argsPart = headers.toolArgsPart(pending.toolName(), pending.inputJson());
                String tag = headers.toolTagPart(
                    pending.toolName(), pending.inputJson(), progressToolUseId);
                panel.updateLine(pending.lineIdx(), headers.dimToolSegs(
                    pending.toolName(), argsPart, tag, pending.inputJson()));
            }
        }
        ProgressMessage.ProgressData data = msg.message().data();
        PendingToolLedger.ToolInvocation invocation = msg.message().toolUseId() == null ? null
            : tools.invocation(msg.message().toolUseId());
        if (data != null && Strings.CS.equals("waiting_for_task", data.type())
                && invocation != null
                && ToolVisualContractRegistry.resultMode(invocation.toolName())
                    == ToolVisualContractRegistry.ResultMode.TASK_OUTPUT) {
            ToolProgressRenderer.waitingForTask(msg.message().content(), panel);
            return;
        }
        if (data != null && Strings.CS.equals("agent_progress", data.type())) {
            agents.renderProgress(msg.message().toolUseId(), data, panel);
            return;
        }
        if (data != null && Strings.CS.equals("mcp_progress", data.type())) {
            ToolProgressRenderer.mcp(data, panel);
            return;
        }
        if (data != null && Strings.CS.equalsAny(data.type(),
                "query_update", "search_results_received")) {
            ToolProgressRenderer.webSearch(data, panel);
            return;
        }
        if (data != null && data.type() != null) {
            ToolProgressRenderer.shellSummary(data, panel);
        } else if (msg.message().content() != null) {
            panel.appendLine("⟳ " + msg.message().content(), LanternaTheme.agentCyan());
        }
    }

    private ToolResultRenderer.Placement beginToolResult(ToolResultBlock result, MessagePanel panel) {
        toolResultRenderedThisTurn = true;

        stream.closeIfOpen();
        PendingToolLedger.PendingTool pending = tools.remove(result.toolUseId());
        if (pending == null) pending = paintDeferredFoldedCard(result.toolUseId(), panel);
        int replaceLine = -1;
        if (pending != null && !pending.transparent()) {
            replaceLine = pending.statusLineIdx();
            tools.recordResolved(pending);
            headers.complete(pending,
                result.isError() ? LanternaTheme.toolError() : LanternaTheme.toolSuccess(), panel);
        }
        return new ToolResultRenderer.Placement(pending, replaceLine);
    }

    private String persistedPlan() {
        try {
            return persistedPlanSupplier.get();
        } catch (RuntimeException _) {
            return null;
        }
    }

}
