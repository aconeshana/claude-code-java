package com.claudecode.ui.lanterna.input;

import com.claudecode.core.constants.Figures;
import com.claudecode.core.engine.SessionIdentity;
import com.claudecode.core.message.PastedContent;
import com.claudecode.core.queue.QueuedCommand;
import com.claudecode.keybindings.KeybindingHints;
import com.claudecode.keybindings.UserKeybindingsStore;
import com.claudecode.runtime.sessionhost.SessionCollaborationController;
import com.claudecode.runtime.turn.QueuedInputDraft;
import com.claudecode.tools.tasks.TaskRegistry;
import com.claudecode.tools.workflows.WorkflowRunStore;
import com.claudecode.ui.lanterna.components.HighlightedTextBox;
import com.claudecode.ui.lanterna.components.HighlightedTextBox.Highlight;
import com.claudecode.ui.lanterna.suggest.InlineCommandCompletion;
import com.claudecode.ui.lanterna.suggest.SuggestionPanel;
import com.claudecode.ui.lanterna.theme.LanternaTheme;
import com.googlecode.lanterna.CursorStyle;
import com.googlecode.lanterna.SGR;
import com.googlecode.lanterna.TerminalPosition;
import com.googlecode.lanterna.TerminalSize;
import com.googlecode.lanterna.TextColor;
import com.googlecode.lanterna.gui2.Component;
import com.googlecode.lanterna.gui2.Container;
import com.googlecode.lanterna.gui2.Direction;
import com.googlecode.lanterna.gui2.Interactable;
import com.googlecode.lanterna.gui2.Label;
import com.googlecode.lanterna.gui2.LinearLayout;
import com.googlecode.lanterna.gui2.Panel;
import com.googlecode.lanterna.gui2.TextBox;
import com.googlecode.lanterna.input.KeyStroke;
import com.googlecode.lanterna.input.KeyType;
import com.googlecode.lanterna.input.MouseAction;
import com.googlecode.lanterna.input.MouseActionType;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import com.claudecode.ui.lanterna.slash.SlashHost;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;

/**
 * Input area for the Lanterna prompt component stack: the composition root that mounts the
 * prompt widgets (queued preview, dividers, {@code ❯} pointer + {@link PromptTextBox},
 * suggestions, status line, hint row, footer) and refreshes them from {@link PromptState}.
 */
public class InputPanel extends Panel implements SlashHost.PermissionModeSink {

    private static final int PROMPT_INPUT_COLUMN_OVERHEAD = 3;

    public enum Mode { NORMAL, BASH }

    private final PromptState state = new PromptState();
    private String permMode;

    private BooleanSupplier bypassPermissionsModeAvailable = () -> true;

    // Vim mode state

    private final PromptVimAdapter vim = new PromptVimAdapter(new VimHost());

    // Child components
    private final Label  promptLabel;
    private final PromptTextBox textBox;
    private final Panel promptRow;

    private int currentTextRows = 1;

    private int inputContentColumns = 80 - PROMPT_INPUT_COLUMN_OVERHEAD;

    private PromptTextLayout textLayout = PromptTextLayout.create("", inputContentColumns);

    private List<HighlightedTextBox.Highlight> currentHighlights = List.of();
    private HighlightedTextBox.Highlight historySearchHighlight;

    private volatile String argumentHint;

    private final PromptHintBar hintBar;

    private final Panel hintRow;

    private final PromptFooter footer;

    private final PromptDividers dividers = new PromptDividers();

    private final PromptChipEditor chips;

    private final PromptSuggestionBridge suggestions = new PromptSuggestionBridge(new SuggestionHost());

    private final Panel queuedPreviewPanel;

    private List<String> queuedPreviewLines = List.of();

    private InputActions actions;

    private UserKeybindingsStore keybindingsStore;

    // Images are inserted as [Image #N] chips in the textBox; orphaned chips
    // (deleted by the user) are pruned on every text change.
    private final PromptPastedContentController pastedContent =
        new PromptPastedContentController();
    {
        chips = new PromptChipEditor(new ChipHost(), pastedContent);
    }

    private final class VimHost implements PromptVimAdapter.Host {
        @Override public String text() { return textBox.getText(); }
        @Override public int caret() { return caretCol(); }
        @Override public void setTextRaw(String text) { textBox.setText(text); }
        @Override public void moveCaretTo(int offset) { InputPanel.this.moveCaretTo(offset); }
        @Override public TextBox.Result forwardToEditor(KeyStroke key) { return textBox.handleKeyStroke(key); }
        @Override public TextBox.Result historyUp() { return textBox.rl_historyUp(); }
        @Override public TextBox.Result historyDown() { return textBox.rl_historyDown(); }
        @Override public boolean chipBackspace() {
            if (!chips.backspace()) return false;
            chips.pruneOrphanedImages();
            return true;
        }
        @Override public boolean chipDelete() {
            if (!chips.delete()) return false;
            chips.pruneOrphanedImages();
            return true;
        }
        @Override public void textEdited() { updateMode(); fireQueryChange(); }
        @Override public void submit(String text) {
            resetMode();
            if (!StringUtils.isBlank(text) && actions != null) {
                actions.submit(state.prependModePrefix(text));
            }
        }
        @Override public void cancel() { if (actions != null) actions.cancel(); }
        @Override public void cursorStyleChanged(CursorStyle style) {
            if (actions != null) actions.cursorStyleChanged(style);
        }
    }

    private final class SuggestionHost implements PromptSuggestionBridge.Host {
        @Override public String text() { return textBox.getText(); }
        @Override public int caret() { return caretCol(); }
        @Override public void apply(PromptSuggestionBridge.Edit edit) {
            textBox.setText(edit.text());
            TextBoxOffsetAdapter.setOffset(textBox, edit.caret());
            updateMode();
            fireQueryChange();
        }
    }

    private final class PasteHost implements PromptPasteHandler.Host {
        @Override public int terminalRows() { return InputPanel.this.terminalRows(); }
        @Override public Consumer<Runnable> guiInvoker() { return guiInvoker; }
        @Override public String sessionId() { return sessionIdentity.get(); }
        @Override public void insertChip(String chip, boolean armLazySpace) {
            chips.insertAtCursor(chip, armLazySpace);
            firePastedContentsChange();
        }
        @Override public void refreshHint() { updateHint(); }
        @Override public void submitDeferred() {
            textBox.submit();
        }
    }

    private final class ChipHost implements PromptChipEditor.Host {
        @Override public String text() { return textBox.getText(); }
        @Override public int caret() { return caretCol(); }
        @Override public void setTextRaw(String text) { textBox.setText(text); }
        @Override public void moveCaretTo(int offset) { InputPanel.this.moveCaretTo(offset); }
        @Override public void textEdited() { updateMode(); fireQueryChange(); }
        @Override public void recordUndoSnapshot() { state.draftUndo().record(captureDraftSnapshot()); }
        @Override public void pastedContentsChanged() { firePastedContentsChange(); }
    }

    private SessionIdentity sessionIdentity = SessionIdentity.newRandom();

    private Consumer<Runnable> guiInvoker;

    private boolean queryChangeScheduled;

    private long queryChangeGeneration;

    // ── History navigation state ───────────────────────────────────────────── ── History
    // navigation (Up/Down/Ctrl+R) — extracted to InputHistoryController ──.
    private final InputHistoryController historyController =
        new InputHistoryController(new InputEditingSurface() {
            @Override public String currentText() { return textBox.getText(); }
            @Override public Mode currentModeOverride() { return state.modeOverride(); }
            @Override public Map<Integer, PastedContent> snapshotPasted() {
                return pastedContent.snapshot();
            }
            @Override public int currentCursorOffset() { return caretCol(); }
            @Override public void applyEntry(PromptHistory.Entry entry, boolean cursorToStart) {
                applyHistoryEntry(entry, cursorToStart);
            }
            @Override public void restoreDraft(String text, Mode mode,
                                               Map<Integer, PastedContent> pasted,
                                               boolean cursorToStart) {
                state.setModeOverride(mode);
                textBox.setText(text);
                TextBoxOffsetAdapter.setOffset(textBox, cursorToStart ? 0 : text.length());
                restorePastedContents(pasted);
            }
            @Override public void applySearchEntry(PromptHistory.Entry entry, int cursorOffset) {
                applyHistoryEntry(entry, false);
                moveCaretTo(Math.min(cursorOffset, textBox.getText().length()));
            }
            @Override public void restoreSearchDraft(String text, Mode mode,
                                                     Map<Integer, PastedContent> pasted,
                                                     int cursorOffset) {
                state.setModeOverride(mode);
                textBox.setText(text);
                restorePastedContents(pasted);
                moveCaretTo(Math.min(cursorOffset, text.length()));
                updateMode();
                fireQueryChange();
            }
            @Override public void setText(String text) { textBox.setText(text); }
            @Override public void setTextCaretEnd(String text) {
                textBox.setText(text);
                moveCaretToTextEnd();
            }
            @Override public void refreshModeAndQuery() { updateMode(); fireQueryChange(); }
            @Override public void showHint(String text, TextColor color, long timeoutMs) {
                showTemporaryHint(text, color, timeoutMs);
            }
            @Override public void setHistoryLabel(String label) {
                dividers.setHistoryLabel(label);
            }
            @Override public String historySearchShortcut() {
                return KeybindingHints.shortcut(keybindingsStore,
                    "history:search", "Global", "ctrl+r");
            }
            @Override public void setHistorySearchStatus(String query, boolean failedMatch) {
                hintBar.setHistorySearchStatus(query, failedMatch);
            }
            @Override public void setHistorySearchHighlight(int start, int length) {
                historySearchHighlight = length <= 0 ? null
                    : new HighlightedTextBox.Highlight(start, start + length,
                        LanternaTheme.toolWarning(), false, 20);
                refreshInputHighlights();
                textBox.invalidate();
            }
            @Override public void invokeLater(Runnable task) {
                if (guiInvoker != null) guiInvoker.accept(task);
                else task.run();
            }
        });

    private void moveCaretToTextEnd() {
        int row = Math.max(0, textBox.getLineCount() - 1);
        textBox.setCaretPosition(row, textBox.getLine(row).length());
    }

    private DraftUndoBuffer.Snapshot captureDraftSnapshot() {
        return state.draftSnapshot(caretCol(), pastedContent.snapshot());
    }

    private static final ScheduledExecutorService ESC_SCHEDULER =
        Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "esc-timeout");
            t.setDaemon(true);
            return t;
        });

    private final PromptPasteHandler paste;

    private boolean suppressed = false;

    /**
     * Hide / restore the entire prompt bar. Caller must call {@code invalidate()}
     *  via the parent so SmartLayout re-runs.
     */
    public void setSuppressed(boolean suppressed) {
        this.suppressed = suppressed;
        invalidate();
    }

    @Override
    public synchronized TerminalSize calculatePreferredSize() {
        if (suppressed) return new TerminalSize(0, 0);
        return super.calculatePreferredSize();
    }

    // ── Construction ────────────────────────────────────────────────────────

    public InputPanel() {
        this("default");
    }

    public InputPanel(String initialPermissionMode) {
        this(initialPermissionMode, null, PromptPasteHandler.Clipboard.SYSTEM);
    }

    /** Test seam: runs paste classification on {@code pasteExecutor} against {@code clipboard}. */
    InputPanel(Executor pasteExecutor, PromptPasteHandler.Clipboard clipboard) {
        this("default", pasteExecutor, clipboard);
    }

    private InputPanel(String initialPermissionMode, Executor pasteExecutor,
                       PromptPasteHandler.Clipboard clipboard) {
        this.paste = pasteExecutor == null
            ? new PromptPasteHandler(new PasteHost(), pastedContent)
            : new PromptPasteHandler(new PasteHost(), pastedContent, pasteExecutor, clipboard);
        this.permMode = StringUtils.isBlank(initialPermissionMode)
            ? "default" : initialPermissionMode;
        setLayoutManager(new LinearLayout(Direction.VERTICAL));

        queuedPreviewPanel = new Panel(new LinearLayout(Direction.VERTICAL).setSpacing(0));

        promptLabel = new Label("❯ ");
        promptLabel.setForegroundColor(LanternaTheme.toolSuccess());

        // Inline highlights painted over the input text.

        Supplier<List<Highlight>> highlightSupplier = () -> currentHighlights;
        hintBar = new PromptHintBar(ESC_SCHEDULER, this::updateHint);
        footer = new PromptFooter(new FooterHost());
        textBox = new PromptTextBox(new TerminalSize(80, 1), highlightSupplier,
            new PromptHost(), state, ESC_SCHEDULER,
            new PromptTextBox.Collaborators(
                pastedContent, chips, paste, vim, suggestions, historyController, footer));

        textBox.setTextChangeListener((newText, byUser) -> {
            state.setText(newText);
            refreshInputHighlights();

            if (byUser && historyController.hasHistoryCursor()) {
                historyController.onUserEdit();
            }
            // Align with 2.1.311 (`UE` -> `$n(kx)`): any user text edit clears
            // footer selection so focus and Enter return immediately to the prompt.
            if (byUser) {
                footer.clearSelection();
            }
            refreshTextLayout();
        });

        promptRow = new Panel(new LinearLayout(Direction.HORIZONTAL));
        promptRow.addComponent(promptLabel);

        promptRow.addComponent(textBox,
            LinearLayout.createLayoutData(LinearLayout.Alignment.FILL, LinearLayout.GrowPolicy.CAN_GROW));

        // Inline ghost text — dim argument hint shown at the caret for commands that
        // have a progressive argument contract.

        // tracks the latest selected suggestion + current input.
        textBox.setGhostTextSupplier(this::inlineGhostText);
        textBox.setVisualLayoutSupplier(
            () -> textLayout, this::caretCol);

        hintRow = new Panel(new LinearLayout(Direction.HORIZONTAL));
        // ≡ is the leftmost footer control, so it is also the first keyboard
        // stop (↓/→ walk the footer left→right).
        hintRow.addComponent(footer.projectsButtonComponent());
        hintRow.addComponent(hintBar.mainLabel());
        hintRow.addComponent(hintBar.suffixLabel());
        // PromptInputFooterLeftSide's [modePart][tasksPart][...parts] order.
        // Both task labels are empty (zero-width) when no background tasks exist.
        hintRow.addComponent(footer.tasksPillsPanel());
        hintRow.addComponent(footer.tasksHintLabel());
        hintRow.addComponent(vim.label());
        // Collaboration is the hint row's final, permanent entry — always
        // rendered, joined by a literal " · " to whatever precedes it.
        hintRow.addComponent(footer.collaborationSeparatorLabel());
        hintRow.addComponent(footer.collaborationLabel());

        updateHint();

        addComponent(queuedPreviewPanel,
            LinearLayout.createLayoutData(LinearLayout.Alignment.FILL));
        addComponent(dividers.top());

        addComponent(promptRow, LinearLayout.createLayoutData(LinearLayout.Alignment.FILL));
        addComponent(dividers.bottom());
        addComponent(suggestions.component());   // ← below divider, above hint

        addComponent(hintBar.statusLine(),
            LinearLayout.createLayoutData(LinearLayout.Alignment.FILL));
        addComponent(hintRow);
        // The subagent coordinator panel (when bound) mounts itself after
        // hintRow via setCoordinatorNavigation() — it is now the terminal
        // visual row, below Collaboration rather than above it.
    }

    private final class FooterHost implements PromptFooter.Host {
        @Override public InputActions actions() { return actions; }
        @Override public void refreshHint() { updateHint(); }
        @Override public void clearStatusLine() { clearTransientStatusLine(); }
        @Override public void setTransientStatusLine(String text, int padding) {
            InputPanel.this.setTransientStatusLine(text, padding);
        }
        @Override public void showTemporaryHint(String text, TextColor color, long timeoutMs) {
            InputPanel.this.showTemporaryHint(text, color, timeoutMs);
        }
        @Override public int footerWidth() { return dividers.width(); }
        @Override public void runOnGui(Runnable task) {
            Consumer<Runnable> invoker = guiInvoker;
            if (invoker == null || isOnGuiThread()) task.run();
            else invoker.accept(task);
        }
    }

    private final class PromptHost implements PromptTextBox.Host {
        @Override public int caretCol() { return InputPanel.this.caretCol(); }
        @Override public PromptTextLayout textLayout() { return textLayout; }
        @Override public int terminalRows() { return InputPanel.this.terminalRows(); }
        @Override public void setText(String text) { InputPanel.this.setText(text); }
        @Override public void fireQueryChange() { InputPanel.this.fireQueryChange(); }
        @Override public void deliverQueryChangeImmediately() {
            InputPanel.this.deliverQueryChangeImmediately();
        }
        @Override public void pastedContentsChanged() { firePastedContentsChange(); }
        @Override public void updateMode() { InputPanel.this.updateMode(); }
        @Override public void resetMode() { InputPanel.this.resetMode(); }
        @Override public void resetHistory() { InputPanel.this.resetHistory(); }
        @Override public void refreshHint() { updateHint(); }
        @Override public void showTemporaryHint(String text, TextColor color, long timeoutMs) {
            InputPanel.this.showTemporaryHint(text, color, timeoutMs);
        }
        @Override public void cancelTemporaryHint() { hintBar.cancelTemporary(); }
        @Override public void cyclePermissionMode() { InputPanel.this.cyclePermissionMode(); }
        @Override public boolean popEditableQueuedCommands() {
            return InputPanel.this.popEditableQueuedCommands();
        }
    }

    // ── Layout ──────────────────────────────────────────────────────────────

    private void refreshInputHighlights() {
        List<HighlightedTextBox.Highlight> next = new ArrayList<>();
        List<BtwTriggers.Trigger> btwTriggers = BtwTriggers.find(state.text());
        if (!btwTriggers.isEmpty()) {
            next.add(new HighlightedTextBox.Highlight(
                btwTriggers.getFirst().start(), btwTriggers.getFirst().end(),
                BtwTriggers.highlightColor(), false, 15));
        }
        if (historySearchHighlight != null
                && historySearchHighlight.start() >= 0
                && historySearchHighlight.end() <= state.text().length()) {
            next.add(historySearchHighlight);
        }
        currentHighlights = List.copyOf(next);
    }

    private void refreshTextLayout() {
        PromptTextLayout next = PromptTextLayout.create(state.text(), inputContentColumns);
        int rows = next.lineCount();
        textLayout = next;
        if (rows != currentTextRows) {
            currentTextRows = rows;
            // explicitPreferredSize is always non-null because TextBox's constructor
            // installs it. Preserve the growable preferred width and update only height.
            TerminalSize preferred = textBox.getPreferredSize();
            int columns = preferred != null ? preferred.getColumns() : 80;
            textBox.setPreferredSize(new TerminalSize(columns, rows));
            textBox.invalidate();
            // Lanterna invalidation does not bubble. Only walk ancestors when geometry
            // changes; doing it for ordinary characters would restore the former
            // child-to-parent lock-order risk on every keystroke.
            for (Container parent = textBox.getParent();
                 parent != null; parent = parent.getParent()) {
                parent.invalidate();
            }
        }
    }

    public void setWidth(int width) {
        dividers.setWidth(width);
    }

    /**
     * Refresh divider text every time SmartLayout hands us a new size —
     * the initial {@link #setWidth} in LanternaReplScreen fires once at
     * startup, but the actual columns InputPanel receives can change on
     * subsequent layouts (Shift+Enter growing textBox rows shrinks
     * messagePanel; window resize; Welcome dialog dismiss). Without this
     * override the bottom divider stays stuck at the startup width and
     * ends up shorter than the panel.
     */
    @Override
    public synchronized InputPanel setSize(TerminalSize size) {
        super.setSize(size);
        if (size != null) {
            int contentColumns = Math.max(1,
                size.getColumns() - PROMPT_INPUT_COLUMN_OVERHEAD);
            if (contentColumns != inputContentColumns) {
                inputContentColumns = contentColumns;
                refreshTextLayout();
            }
            if (size.getColumns() != dividers.width()) setWidth(size.getColumns());
        }
        return this;
    }

    /** Set (or clear) the session name shown in the top divider. */
    public void setAgentName(String name) {
        dividers.setSessionName(name);
    }

    // ── Public API ──────────────────────────────────────────────────────────

    /**
     * Renders {@code text} (possibly ANSI-colored, multi-line) as the custom status line above the hint
     * row, with {@code padding} horizontal inset.
     */
    public void setStatusLine(String text, int padding) {
        hintBar.setStatusLine(text, padding);
    }

    /** Clears the custom status line (collapses to zero height). */
    public void clearStatusLine() {
        hintBar.clearStatusLine();
    }

    /** Shows progress/navigation text without replacing the persistent HUD. */
    public void setTransientStatusLine(String text, int padding) {
        hintBar.setTransientStatusLine(text, padding);
    }

    /** Clears transient progress/navigation text and restores the persistent HUD. */
    public void clearTransientStatusLine() {
        hintBar.clearTransientStatusLine();
    }

    /** Wire the single outward action/notification port (replaces ~19 {@code setOnXxx} setters). */
    public void setActions(InputActions actions) {
        this.actions = actions;
        textBox.setActions(actions);
    }

    /** Installs the opt-in keybinding resolver. Null when customization is disabled. */
    public void setKeybindingsStore(UserKeybindingsStore store) {
        this.keybindingsStore = store;
        textBox.setKeybindingsStore(store);
    }

    /**
     * Routes keyboard focus back to the text box. Used after a transient
     * overlay (e.g. the inline permission prompt) closes — we want the next
     * keystroke to go into the prompt, not the now-empty overlay region.
     */
    public void takeFocus() {
        if (textBox != null) textBox.takeFocus();
    }

    public void setHasMessages(BooleanSupplier supplier) { state.setHasMessages(supplier); }

    public void setIsLoading(boolean loading) {
        if (state.setLoading(loading)) {
            updatePromptColor();
            updateHint();
            invalidate();
        }
    }

    /**
 * Re-fire the current text+cursor through {@code actions.queryChanged} (called from background threads via invokeLater).
 */
    public void triggerQueryChange() { fireQueryChange(); }

    /** Wire the Lanterna GUI thread invoker so chip insertion off-thread is safe. */
    public void setGuiInvoker(Consumer<Runnable> invoker) {
        this.guiInvoker = invoker;
    }

    /** Starts one terminal-read input batch; called only by the GUI host. */
    public void beginGuiInputBatch() {
        textBox.beginGuiInputBatch();
    }

    /** Accepts a decoded printable run when the prompt is the active input owner. */
    public boolean handleGuiTextBatch(Interactable focused, String text) {
        if (!textBox.isInGuiInputBatch() || focused != textBox || textBox.getInputFilter() != null) {
            return false;
        }
        return textBox.bufferPlainText(text);
    }

    boolean handleGuiTextBatchForTest(String text) {
        return textBox.isInGuiInputBatch() && textBox.bufferPlainText(text);
    }

    /** Accepts a decoded Backspace run when the prompt is the active input owner. */
    public boolean handleGuiBackspaceBatch(Interactable focused, int count) {
        if (!textBox.isInGuiInputBatch() || focused != textBox || textBox.getInputFilter() != null) {
            return false;
        }
        return textBox.bufferGuiBackspaces(count);
    }

    boolean handleGuiBackspaceBatchForTest(int count) {
        return textBox.isInGuiInputBatch() && textBox.bufferGuiBackspaces(count);
    }

    /** Publishes the final prompt state after Lanterna drains the PTY queue. */
    public void endGuiInputBatch() {
        textBox.endGuiInputBatch();
    }

    /**
     * Wires the shared {@link SessionIdentity} used for
     * {@code ImageStore.cacheImagePath} — pass the SAME instance the
     * QuerySession/HookEngine hold so a single {@code switchToSession} call
     * is visible here too.
     */
    public void wireSessionIdentity(SessionIdentity sessionIdentity) {
        this.sessionIdentity = sessionIdentity;
    }

    /** Apply a user-selected prompt-bar color from {@code /color}. */
    public void setSessionColor(String colorName) {
        // The session color paints the input's TOP/BOTTOM BORDER, not the
        // prompt pointer: updatePromptColor keeps ❯ in its mode-only color.
        dividers.setSessionColor(colorName);
        updatePromptColor();
        invalidate();
    }

    /** Returns a copy of the current pasted contents. */
    public Map<Integer, PastedContent> getPastedContents() {
        return pastedContent.snapshot();
    }

    /**
     * Public hook so external owners (LanternaReplScreen) can refresh the
     * hint row after mutating pasted contents off-thread.
     */
    public void refreshHint() {
        updateHint();
    }

    private void firePastedContentsChange() {
        if (actions != null) {
            actions.pastedContentsChanged(getPastedContents());
        }
    }

    /**
 * Package-private for {@code InputPanel*} tests (was exposed via {@code caretOffsetForTest()}).
 */
    int caretCol() {
        try {
            if (currentTextRows == 1 && textBox != null) {

                return Math.max(0, Math.min(
                    textBox.getCaretPosition().getColumn(), state.text().length()));
            }
            return TextBoxOffsetAdapter.offset(textBox);
        } catch (Exception _) {
            return 0;
        }
    }

    private void moveCaretTo(int col) {

        TextBoxOffsetAdapter.setOffset(textBox, col);
    }

    public void setVimEnabled(boolean enabled) {
        vim.setEnabled(enabled);
    }

    public void setQueuedHint(boolean queued) {
        if (queued) {
            hintBar.showQueuedHint();
        } else {
            updateHint();
        }
    }

    /**
     * Render a live prompt-area queue projection. Unlike the former transcript
     * append path, these rows disappear when commands are popped or drained.
     */
    public void setQueuedCommands(List<QueuedCommand> commands) {
        List<String> immutableLines = QueuedPromptPreviewFormatter.format(commands);
        if (queuedPreviewLines.equals(immutableLines)) {
            setQueuedHint(!immutableLines.isEmpty());
            return;
        }
        queuedPreviewLines = immutableLines;
        queuedPreviewPanel.removeAllComponents();
        for (String line : queuedPreviewLines) {
            Label label = new Label(line);
            label.setForegroundColor(LanternaTheme.queuedText());
            label.addStyle(SGR.ITALIC);
            queuedPreviewPanel.addComponent(label,
                LinearLayout.createLayoutData(LinearLayout.Alignment.FILL));
        }
        setQueuedHint(!queuedPreviewLines.isEmpty());
        queuedPreviewPanel.invalidate();
    }

    private boolean popEditableQueuedCommands() {
        if (actions == null) return false;
        QueuedInputDraft restored = actions.popEditableQueuedCommands(getText(), caretCol());
        if (restored == null) return false;

        state.suppressUndoRecording();
        state.resetMode();
        if (restored.bashMode()) state.setModeOverride(Mode.BASH);
        textBox.setText(restored.text());
        moveCaretTo(Math.min(restored.cursorOffset(), restored.text().length()));
        restored.pastedContents().values().forEach(pastedContent::put);
        hideSuggestions();
        historyController.reset();
        updateMode();
        firePastedContentsChange();
        fireQueryChange();
        setQueuedHint(false);
        if (vim.isEnabled()) vim.syncBuffer();
        invalidate();
        return true;
    }

    /**
     * Show suggestion items below the input divider.
     *
     * @param items    list of (primary, description) pairs
     * @param termW    terminal width for column sizing
     */
    public void showSuggestions(List<SuggestionPanel.Suggestion> items, int termW) {
        suggestions.show(items, termW);
    }

    /** Show path completions for the current bash token. */
    public void showBashPathSuggestions(List<SuggestionPanel.Suggestion> items, int termW) {
        suggestions.showBashPaths(items, termW);
    }

    /**
     * Show suggestion items with a pre-computed name-column width — see
     * {@link SuggestionPanel#setSuggestions(List, int, int)}.
     */
    public void showSuggestions(List<SuggestionPanel.Suggestion> items, int termW, int commandColumnWidth) {
        suggestions.show(items, termW, commandColumnWidth);
    }

    /** Hide the suggestion dropdown. */
    public void hideSuggestions() {
        suggestions.hide();
    }

    /** Replace the dropdown with a dim one-row notice such as {@code No commands match "/zzz"}. */
    public void showSuggestionsEmptyMessage(String message, int termW) {
        suggestions.showEmptyMessage(message, termW);
    }

    /**
     * Publish the mid-input command completion (null clears it). It is painted after the caret
     * only while the caret sits at the end of the text, and Tab accepts it from anywhere inside
     * the token.
     */
    public void setInlineCommandGhost(InlineCommandCompletion.Ghost ghost) {
        suggestions.setGhost(ghost);
        textBox.invalidate();
    }

    /** Current displayed input mode; bash text itself intentionally omits the leading {@code !}. */
    public boolean isBashMode() {
        return state.isBashMode();
    }

    /** Show an argument hint as dim text directly after the input caret. */
    public void setArgumentHint(String hint) {
        argumentHint = StringUtils.isBlank(hint) ? null : hint;
        textBox.invalidate();
    }

    private String inlineGhostText() {
        InlineCommandCompletion.Ghost ghost = suggestions.ghost();
        if (ghost != null) {
            int length = textBox.getText().length();
            return caretCol() == length && ghost.insertPosition() == length ? ghost.suffix() : null;
        }
        String hint = argumentHint;
        if (StringUtils.isEmpty(hint)) return null;
        return Strings.CS.endsWith(state.text(), " ") ? hint : " " + hint;
    }

    String inlineGhostTextForTest() {
        return inlineGhostText();
    }

    public void cyclePermissionMode() {

        // can stay strict — see PermissionMode.fromString / PermissionGate.parseMode.
        permMode = PermissionModeCycle.next(
            permMode, bypassPermissionsModeAvailable.getAsBoolean());
        updateHint();
        if (actions != null) actions.permissionModeChanged(permMode);
    }

    /** Installs the live session policy used by the Shift+Tab mode cycle. */
    public void setBypassPermissionsModeAvailable(BooleanSupplier available) {
        bypassPermissionsModeAvailable = available != null ? available : () -> true;
        if (!bypassPermissionsModeAvailable.getAsBoolean()
                &&Strings.CS.equals( "bypassPermissions", permMode)) {
            permMode = "default";
            updateHint();
        }
    }

    /** Returns the current permission mode (e.g. "bypass", "auto", "plan"). */
    @Override public String getPermissionMode() { return this.permMode; }

    public String getVimMode() {
        return vim.modeName();
    }

    /** Programmatically set the permission mode and refresh the hint row. */
    @Override public void setPermissionMode(String mode) {
        this.permMode = mode;
        updateHint();
    }

    public String getText() { return state.text(); }

    private int terminalRows() {
        var gui = getTextGUI();
        if (gui == null || gui.getScreen() == null) {
            return PromptPasteTextPolicy.DEFAULT_TERMINAL_ROWS;
        }
        int rows = gui.getScreen().getTerminalSize().getRows();
        return rows > 0 ? rows : PromptPasteTextPolicy.DEFAULT_TERMINAL_ROWS;
    }

    /** Set the input text programmatically (e.g., from external editor). */
    public void setText(String text) {
        PromptChipEditor.Truncation truncated = chips.truncateForInput(text);
        textBox.setText(truncated.text());
        moveCaretToTextEnd();
        updateMode();
        fireQueryChange();
    }

    /** Restores image pasted contents from a UserMessage (after rewind). */
    public void restoreImageChips(Map<Integer, PastedContent> images) {
        if (images == null || images.isEmpty()) return;
        restorePastedContents(images);
    }

    /** Replaces all image paste state, including clearing it when the replacement is empty. */
    public void replaceImageChips(Map<Integer, PastedContent> images) {
        restorePastedContents(images != null ? images : Map.of());
    }

    /** Called by LanternaReplScreen after auto-restore (Esc interrupt) or MessageSelector. */
    public void setRestoredText(String text) {
        if (text == null) return;
        state.setModeOverride(InputModes.overrideFromPrefix(text));
        PromptChipEditor.Truncation truncated = chips.truncateForInput(InputModes.stripPrefix(text));
        textBox.setText(truncated.text());
        if (truncated.applied()) {
            // END only reaches the end of the FIRST line; a truncated value is
            // routinely multi-line, so use the real final line/column.
            moveCaretToTextEnd();
        } else {
            textBox.handleKeyStroke(new KeyStroke(
                KeyType.END, false, false));
        }
        updateMode();
        fireQueryChange();
    }

    /** Wire a PromptHistory so Up/Down arrows navigate history. */
    public void setPromptHistory(PromptHistoryView history) {
        historyController.setPromptHistory(history);
    }

    /** Set session ID and project for history filtering. */
    public void setHistoryContext(String sessionId, String project) {
        historyController.setContext(sessionId, project);
    }

    /** Viewed teammate/local-agent prompts replace disk history while that transcript is active. */
    public void setLiveHistorySupplier(
            Supplier<List<PromptHistory.Entry>> liveHistorySupplier) {
        historyController.setLiveHistorySupplier(liveHistorySupplier);
    }

    /**
     * Whether the slash/@ suggestion dropdown should be suppressed right now — true while the user is
     * navigating history or reverse-i-searching.
     */
    public boolean isSuppressingSuggestions() {
        return historyController.isNavigating();
    }

    /** Reset history navigation state after a submit. */
    public void resetHistory() {
        historyController.reset();
        textBox.resetDoubleEscapeGate();
        state.setModeOverride(null);

        hintBar.cancelTemporary();
        updateHint();
    }

    // History navigation (Up=Ctrl+P / Down=Ctrl+N) + reverse-i-search moved to
    // InputHistoryController.

    private void applyHistoryEntry(PromptHistory.Entry entry, boolean cursorToStart) {
        String display = entry.display();
        // Strip mode prefix BEFORE checking for newlines — the prefix is
        // single-char and matters for state.modeOverride(), but the mode char '!'
        // is never a newline itself.
        Mode entryMode = InputModes.overrideFromPrefix(display);
        String body = InputModes.stripPrefix(display);
        state.setModeOverride(entryMode);
        // drop a truncation chip registered before it (and it also advances the id
        // sequence past the entry's own chips so the new id can't collide).

        // directly editable instead of being collapsed into a pasted-text chip.
        restorePastedContents(entry.pastedContents());
        PromptChipEditor.Truncation truncated = chips.truncateForInput(body);
        textBox.setText(truncated.text());
        if (truncated.applied()) {
            moveCaretToTextEnd();
        } else {
            TextBoxOffsetAdapter.setOffset(textBox,
                cursorToStart ? 0 : truncated.text().length());
        }
        updateMode();
        fireQueryChange();
    }

    /** Apply an entry selected by the Ctrl+R history picker, with the caret at the end. */
    public void applyHistoryPickerEntry(PromptHistory.Entry entry) {
        applyHistoryEntry(entry, false);
    }

    private void restorePastedContents(Map<Integer, PastedContent> restored) {
        pastedContent.restore(restored);
        firePastedContentsChange();
    }

    private void fireQueryChange() {

        // PromptInput useEffect([input, setPastedContents]).
        if (!pastedContent.isEmpty()) chips.pruneOrphanedImages();
        if (actions == null) return;

        Consumer<Runnable> invoker = guiInvoker;
        if (invoker == null || (!textBox.isInGuiInputBatch() && isOnGuiThread())) {
            deliverQueryChange();
            return;
        }
        if (queryChangeScheduled) return;
        queryChangeScheduled = true;
        long generation = ++queryChangeGeneration;
        invoker.accept(() -> {
            if (!queryChangeScheduled || generation != queryChangeGeneration) return;
            queryChangeScheduled = false;
            deliverQueryChange();
        });
    }

    private void deliverQueryChangeImmediately() {
        queryChangeScheduled = false;
        queryChangeGeneration++;
        if (!pastedContent.isEmpty()) chips.pruneOrphanedImages();
        deliverQueryChange();
    }

    private boolean isOnGuiThread() {
        return getTextGUI() != null
            && getTextGUI().getGUIThread().getThread() == Thread.currentThread();
    }

    private void deliverQueryChange() {
        InputActions currentActions = actions;
        if (currentActions != null) currentActions.queryChanged(state.text(), caretCol());
    }

    /** Notify InputPanel when transcript mode is active (gates Ctrl+E routing). */
    public void setTranscriptMode(boolean active) {
        state.setTranscriptMode(active);
    }

    /** Set message actions active state (intercepts keys for navigation). */
    public void setMessageActionsActive(boolean active) {
        state.setMessageActionsActive(active);
        updateHint();
    }

    /** Update the action list shown in the pinned footer while browsing messages. */
    public void setMessageActionsHint(String hint) {
        state.setMessageActionsHint(hint);
        if (state.isMessageActionsActive()) updateHint();
    }

    // ── Mode ─────────────────────────────────────────────────────────────────

    private void updateMode() {
        String text = vim.isEnabled() ? vim.buffer() : state.text();
        if (state.recomputeMode(text)) {
            updatePromptColor();
            updateHint();
        }
    }

    private void resetMode() {
        state.resetMode();
        updatePromptColor();
        updateHint();
    }

    private void updatePromptColor() {
        dividers.setBashMode(state.isBashMode());
        TextColor color;
        if (state.isLoading()) {
            color = LanternaTheme.welcomeDim();  // dimColor=true wins
        } else if (state.isBashMode()) {
            color = LanternaTheme.bashBorder();
        } else {
            color = null;  // Use the terminal's default foreground.
        }
        promptLabel.setForegroundColor(color);
        // Update prompt symbol: bash uses "! ", others use "❯ "
        promptLabel.setText(state.isBashMode() ? "! " : Figures.POINTER + " ");
    }

    /**
     * Public shim over {@link #showTemporaryHint} for callers outside
     * InputPanel (REPL Ctrl+C handler etc.). Uses {@code welcomeDim} styling
     * to match the existing "Esc again to clear" / reverse-i-search hint look.
     */
    public void showTransientHint(String text, long timeoutMs) {
        showTemporaryHint(text, LanternaTheme.welcomeDim(), timeoutMs);
    }

    private void showTemporaryHint(String text, TextColor color, long timeoutMs) {
        hintBar.showTemporary(text, color, timeoutMs);
    }

    /** Whether the subagent coordinator panel currently owns keyboard focus. */
    boolean isCoordinatorPanelSelected() {
        return footer.isCoordinatorPanelSelected();
    }

    /** Mirrors the project drawer's open state on the ≡ button. */
    public void setProjectsButtonActive(boolean active) {
        footer.setProjectsButtonActive(active);
    }

    public boolean handleTasksPillMouse(MouseAction mouse) {
        Panel pills = footer.tasksPillsPanel();
        return footer.handleTasksPillMouse(mouse, pills.getGlobalPosition(), pills.getSize());
    }

    /** Click handling for the footer ≡ button. Java-side extension, no 197 counterpart. */
    public boolean handleProjectsButtonMouse(MouseAction mouse) {
        Label button = footer.projectsButtonComponent();
        return footer.handleProjectsButtonMouse(mouse, button.getGlobalPosition(), button.getSize());
    }

    boolean handleProjectsButtonMouseForTest(MouseAction mouse, TerminalPosition origin,
                                             TerminalSize size) {
        return footer.handleProjectsButtonMouse(mouse, origin, size);
    }

    /** Click/hover handling for the {@code main}/subagent coordinator panel rows. */
    public boolean handleCoordinatorPanelMouse(MouseAction mouse) {
        Component component = footer.coordinatorComponent();
        if (component == null) return false;
        return footer.handleCoordinatorPanelMouse(
            mouse, component.getGlobalPosition(), component.getSize());
    }

    boolean handleCoordinatorPanelMouseForTest(MouseAction mouse, TerminalPosition origin,
                                               TerminalSize size) {
        return footer.handleCoordinatorPanelMouse(mouse, origin, size);
    }

    ScheduledFuture<?> footerRefreshFutureForTest() { return footer.refreshFutureForTest(); }
    boolean isProjectsButtonSelectedForTest() { return footer.isProjectsButtonSelected(); }
    boolean isProjectsButtonActiveForTest() { return footer.isProjectsButtonActive(); }

    /**
     * Handles the established prompt wrapper's bare-click cursor positioning.
     * Coordinates are absolute terminal cells and the hit target begins at the
     * text box, deliberately excluding the prompt glyph and layout gap.
     */
    /**
     * Clears any footer selection and restores prompt focus on a left mouse
     * press anywhere on the prompt input row (including the {@code > } prefix),
     * without consuming the event so drag-selection and bare-click caret
     * placement continue uninterrupted.
     */
    public void handlePromptMouseDown(MouseAction mouse) {
        if (mouse == null || mouse.getActionType() != MouseActionType.CLICK_DOWN
                || mouse.getButton() != 1) {
            return;
        }
        TerminalPosition pos = mouse.getPosition();
        if (pos == null) return;
        handlePromptMouseDownForTest(pos.getColumn(), pos.getRow(),
            promptRow.getGlobalPosition(), promptRow.getSize());
    }

    boolean handlePromptMouseDownForTest(int screenColumn, int screenRow,
                                         TerminalPosition origin, TerminalSize size) {
        if (origin == null || size == null
                || screenColumn < origin.getColumn()
                || screenColumn >= origin.getColumn() + size.getColumns()
                || screenRow < origin.getRow()
                || screenRow >= origin.getRow() + size.getRows()) {
            return false;
        }
        if (historyController.isSearching()) return false;
        clearFooterSelection();
        textBox.takeFocus();
        return true;
    }

    public boolean handlePromptBareClick(int screenColumn, int screenRow) {
        return handlePromptBareClickForTest(screenColumn, screenRow,
            textBox.getGlobalPosition(), textBox.getSize());
    }

    boolean handlePromptBareClickForTest(int screenColumn, int screenRow,
                                         TerminalPosition origin, TerminalSize size) {
        if (origin == null || size == null
                || screenColumn < origin.getColumn()
                || screenColumn >= origin.getColumn() + size.getColumns()
                || screenRow < origin.getRow()
                || screenRow >= origin.getRow() + size.getRows()) {
            return false;
        }

        if (historyController.isSearching()) return true;

        clearFooterSelection();
        textBox.takeFocus();
        if (state.text().isEmpty()) return true;

        int localColumn = screenColumn - origin.getColumn();
        int localRow = screenRow - origin.getRow();
        int offset = textLayout.offsetAt(new PromptTextLayout.Position(localRow, localColumn));
        TextBoxOffsetAdapter.setOffset(textBox, offset);
        textBox.invalidate();
        fireQueryChange();
        return true;
    }

    private void clearFooterSelection() {
        footer.clearSelection();
    }

    boolean handleTasksPillMouseForTest(MouseAction mouse, TerminalPosition origin,
                                        TerminalSize size) {
        return footer.handleTasksPillMouse(mouse, origin, size);
    }

    /**
     * The footer pill must also refresh with no user input (a background task
     * finishing while the user idles has to clear the pill), so a 1 s tick
     * re-reads the registry — same cadence precedent as
     * {@code BackgroundTasksDialog}'s refresh timer. Scoped to the attached
     * lifetime so test-constructed panels never leak scheduled tasks. Runs on
     * {@code ESC_SCHEDULER}, which already mutates hint labels from its thread
     * (hint-restore timers); see {@link PromptFooter#startRefresh} for the
     * locking contract.
     */
    @Override
    public synchronized void onAdded(Container container) {
        super.onAdded(container);
        startTaskPillRefresh();
    }

    /** Starts the live task-footer refresh after the REPL scene is attached. */
    public void startTaskPillRefresh() {
        footer.startRefresh(ESC_SCHEDULER);
    }

    @Override
    public synchronized void onRemoved(Container container) {
        footer.stopRefresh();
        super.onRemoved(container);
    }

    // Test hooks — no GUI thread needed.
    public TextBox.Result handleKeyForTest(KeyStroke key) { return textBox.handleKeyStroke(key); }
    void setCaretOffsetForTest(int offset) { TextBoxOffsetAdapter.setOffset(textBox, offset); }
    String queuedPreviewTextForTest() { return String.join("\n", queuedPreviewLines); }
    boolean isTasksPillSelected() { return footer.isTasksPillSelected(); }
    boolean isWorkflowFooterSelectedForTest() { return footer.isWorkflowSelected(); }
    int workflowFooterIndexForTest() { return footer.workflowIndex(); }
    String selectedWorkflowTaskIdForTest() { return footer.selectedWorkflowTaskId(); }
    boolean isCollaborationPillSelected() { return footer.isCollaborationPillSelected(); }
    int hintRowVisualIndexForTest() { return getChildrenList().indexOf(hintRow); }
    int lastVisualIndexForTest() { return getChildrenList().size() - 1; }
    int coordinatorIndexForTest() { return footer.coordinatorIndex(); }
    String collaborationPillTextForTest() { return footer.collaborationPillText(); }
    String tasksPillTextForTest() { return footer.tasksPillText(); }
    boolean isTasksPillHoveredForTest() { return footer.isTasksPillHovered(); }
    String tasksHintTextForTest() { return footer.tasksHintText(); }
    String hintTextForTest() { return hintBar.mainText(); }
    String leaderHintTextForTest() { return hintBar.combinedText(); }
    void setLeftArrowOpensAgentsForTest(BooleanSupplier enabled) {
        state.setLeftArrowOpensAgents(enabled);
        updateHint();
    }
    boolean isHistorySearchingForTest() { return historyController.isSearching(); }
    String historySearchDraftForTest() { return historyController.searchDraftForTest(); }
    public boolean isPastingForTest() { return paste.isPending(); }
    PromptPasteHandler pasteHandlerForTest() { return paste; }
    void completePasteForTest(String insertedText) {
        paste.complete(insertedText == null ? null : () -> chips.insertAtCursor(insertedText));
    }
    int textRowsForTest() { return currentTextRows; }
    PromptTextLayout.Position visualCaretPositionForTest() {
        return textLayout.positionAt(caretCol());
    }
    Mode modeForTest() { return state.mode(); }
    boolean plainCharacterFastPathForTest(KeyStroke key) {
        return textBox.canUsePlainCharacterFastPath(key);
    }
    public void setTaskRegistry(TaskRegistry registry) {
        footer.setTaskRegistry(registry);
    }

    public void setTeammateTreeExpanded(boolean expanded) {
        footer.setTeammateTreeExpanded(expanded);
        updateHint();
        invalidate();
    }

    public void setWorkflowRunStore(WorkflowRunStore workflowRuns) {
        footer.setWorkflowRunStore(workflowRuns);
    }

    /**
     * Binds the subagent coordinator panel — its navigation state machine plus
     * the view it renders into — and mounts the view as the terminal visual
     * row, below the hint row (which now carries Collaboration inline).
     */
    public void setCoordinatorNavigation(CoordinatorNavigationController navigation,
                                         CoordinatorPanelView panel,
                                         Function<String, String> agentNameResolver) {
        Component previous = footer.coordinatorComponent();
        if (previous != null) removeComponent(previous);
        footer.bindCoordinator(navigation, panel, agentNameResolver);
        Component component = footer.coordinatorComponent();
        if (component != null) {
            addComponent(component, LinearLayout.createLayoutData(LinearLayout.Alignment.FILL));
        }
    }

    /** Repaints the coordinator rows from live navigation + workflow state. */
    void refreshCoordinatorPanel() {
        footer.refreshCoordinatorPanel();
    }

    /** Recomputes the tasks pill + its trailing hint from the live registry. */
    void refreshTasksPill() {
        footer.refreshTasksPill();
    }

    /**
     * Binds the footer to the shared collaboration state. Session Link can
     * change that state from a virtual thread, so the listener projects the
     * new value through the configured GUI invoker before touching Lanterna.
     * Test-constructed panels have no invoker and refresh synchronously.
     */
    public void setCollaborationController(SessionCollaborationController controller) {
        footer.setCollaborationController(controller);
    }

    /** Releases the controller listener when the REPL is shutting down. */
    public void closeCollaborationBinding() {
        footer.closeCollaborationBinding();
    }

    /** Package-private for {@code InputPanelKeyRoutingTest}. */
    void beginPaste() {
        paste.begin();
    }

    private void updateHint() {
        hintBar.render(new PromptHintBar.Context(
            paste.isPending(),
            state.isMessageActionsActive(),
            state.messageActionsHint(),
            permMode,
            state.isLoading(),
            state.leftArrowOpensAgents()), footer);
        footer.refreshTasksPill();
        vim.refreshLabel();
    }
}
