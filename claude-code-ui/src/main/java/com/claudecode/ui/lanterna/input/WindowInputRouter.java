package com.claudecode.ui.lanterna.input;

import com.googlecode.lanterna.TerminalPosition;
import com.googlecode.lanterna.TerminalSize;
import com.googlecode.lanterna.gui2.Window;
import com.googlecode.lanterna.gui2.WindowListener;
import com.googlecode.lanterna.input.KeyStroke;
import com.claudecode.keybindings.KeybindingResolver;
import com.claudecode.keybindings.KeystrokeParser;
import com.claudecode.keybindings.UserKeybindingsStore;
import com.claudecode.ui.lanterna.mouse.SelectionController;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import com.claudecode.ui.lanterna.overlay.OverlayHost;
import com.claudecode.ui.lanterna.transcript.MessagePanel;
import com.claudecode.ui.lanterna.transcript.Selection;

/**
 * Window-level input router — scroll / mouse / selection / Ctrl+C keys handled <em>before</em> the
 * focused {@link InputPanel} sees them, so they work in every input mode (normal, vim,
 * message-actions).
 */
public final class WindowInputRouter implements WindowListener {

    private static final Logger log = LoggerFactory.getLogger(WindowInputRouter.class);

    private final OverlayHost overlayHost;
    private final MessagePanel messagePanel;
    private final Selection selection;
    private final SelectionController selectionController;

    private final Runnable onCtrlC;

    private final UserKeybindingsStore keybindingsStore;
    private final Runnable onResize;

    private final MouseScrollHandler.WheelAccelState wheelAccel =
        MouseScrollHandler.newState();

    public WindowInputRouter(OverlayHost overlayHost, MessagePanel messagePanel,
                      Selection selection, SelectionController selectionController,
                      Runnable onCtrlC, UserKeybindingsStore keybindingsStore,
                      Runnable onResize) {
        this.overlayHost = overlayHost;
        this.messagePanel = messagePanel;
        this.selection = selection;
        this.selectionController = selectionController;
        this.onCtrlC = onCtrlC;
        this.keybindingsStore = keybindingsStore;
        this.onResize = onResize != null ? onResize : () -> { };
    }

    @Override public void onResized(Window w, TerminalSize o, TerminalSize n) { onResize.run(); }
    @Override public void onMoved(Window w, TerminalPosition o, TerminalPosition n) {}
    @Override public void onUnhandledInput(Window w, KeyStroke key, AtomicBoolean handled) {}

    @Override
    public void onInput(Window w, KeyStroke key, AtomicBoolean deliver) {

        if (overlayHost.route(key, deliver)) return;

        if (keybindingsStore != null && keybindingsStore.isEnabled()) {
            KeystrokeParser.Keystroke ks = LanternaKeyAdapter.toKeystroke(key);
            if (ks != null) {
                KeybindingResolver.ResolveResult r =
                    keybindingsStore.currentResolver().resolve(List.of("Scroll"), ks);
                if (r instanceof KeybindingResolver.ResolveResult.Match(String action)) {
                    // A Scroll-context match owns the key whether or not this
                    // build knows the action name, so it is consumed here and
                    // never reaches the hardcoded switch below.
                    dispatchScroll(action);
                    deliver.set(false);
                    return;
                }
                if (r instanceof KeybindingResolver.ResolveResult.Unbound) {
                    deliver.set(false); // user explicitly disabled this binding
                    return;
                }
                // None → fall through to the existing switch.
            }
        }
        switch (key.getKeyType()) {
            case PAGE_UP    -> { messagePanel.pageUp();       deliver.set(false); }
            case PAGE_DOWN  -> { messagePanel.pageDown();     deliver.set(false); }
            case HOME       -> {
                if (key.isShiftDown() && selection.hasSelection()) {
                    selection.moveFocus(Selection.FocusDir.LINE_START,
                        selectionController::screenRowText, selectionController.screenWidth());
                    messagePanel.invalidate();
                    selectionController.autoCopyIfEnabled();
                    deliver.set(false);
                } else if (key.isCtrlDown()) {
                    messagePanel.scrollToTop();
                    deliver.set(false);
                }
            }
            case END        -> {
                if (key.isShiftDown() && selection.hasSelection()) {
                    selection.moveFocus(Selection.FocusDir.LINE_END,
                        selectionController::screenRowText, selectionController.screenWidth());
                    messagePanel.invalidate();
                    selectionController.autoCopyIfEnabled();
                    deliver.set(false);
                } else if (key.isCtrlDown()) {
                    messagePanel.scrollToBottom();
                    deliver.set(false);
                }
            }
            case MOUSE_EVENT -> {

                int delta = MouseScrollHandler.getScrollDelta(key, wheelAccel);
                if (delta != 0) {
                    messagePanel.scrollUp(delta);
                }
                deliver.set(false);
            }
            case ESCAPE     -> {

                if (selection.hasSelection()) {
                    selection.clearSelection();
                    messagePanel.invalidate();
                    deliver.set(false);
                }
            }
            case CHARACTER -> {
                Character ch = key.getCharacter();
                if (ch != null && (ch == 'C' || ch == 'c')
                        && key.isCtrlDown() && key.isShiftDown()
                        && selection.hasSelection()) {
                    selectionController.copyToClipboard();
                    deliver.set(false);
                }

                else if (ch != null && (ch == 'c' || ch == '\003')
                        && key.isCtrlDown() && !key.isShiftDown()
                        && !key.isAltDown()) {
                    onCtrlC.run();
                    deliver.set(false);
                }
            }
            case ARROW_LEFT, ARROW_RIGHT, ARROW_UP, ARROW_DOWN -> {
                // Shift+Arrow extends the selection focus by one cell/row when a
                // selection is already active — otherwise arrows fall through to
                // InputPanel (history nav, cursor move, vim hjkl, etc).
                if (key.isShiftDown() && selection.hasSelection()) {
                    Selection.FocusDir dir = arrowFocusDir(key);
                    if (dir != null) {
                        selection.moveFocus(dir, selectionController::screenRowText,
                            selectionController.screenWidth());
                        messagePanel.invalidate();
                        selectionController.autoCopyIfEnabled();
                        deliver.set(false);
                    }
                }
            }
            default         -> {}
        }
    }

    private static Selection.FocusDir arrowFocusDir(KeyStroke key) {
        boolean wordJump = key.isAltDown();
        return switch (key.getKeyType()) {
            case ARROW_LEFT  -> wordJump ? Selection.FocusDir.WORD_LEFT : Selection.FocusDir.LEFT;
            case ARROW_RIGHT -> wordJump ? Selection.FocusDir.WORD_RIGHT : Selection.FocusDir.RIGHT;
            case ARROW_UP    -> Selection.FocusDir.UP;
            case ARROW_DOWN  -> Selection.FocusDir.DOWN;
            default          -> null;
        };
    }

    private void dispatchScroll(String action) {
        switch (action) {
            case "scroll:pageUp"   -> messagePanel.pageUp();
            case "scroll:pageDown" -> messagePanel.pageDown();
            case "scroll:lineUp"   -> messagePanel.scrollUp(1);
            case "scroll:lineDown" -> messagePanel.scrollDown(1);
            case "scroll:top"      -> messagePanel.scrollToTop();
            case "scroll:bottom"   -> messagePanel.scrollToBottom();
            case "selection:copy"  -> {
                if (selection.hasSelection()) selectionController.copyToClipboard();
            }
            default -> log.debug("[keybindings] unsupported scroll action: {}", action);
        }
    }
}
