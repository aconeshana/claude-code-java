package com.claudecode.ui.lanterna.theme;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import com.googlecode.lanterna.TerminalSize;
import com.googlecode.lanterna.TextColor;
import com.googlecode.lanterna.gui2.*;
import com.googlecode.lanterna.screen.TerminalScreen;
import com.googlecode.lanterna.terminal.virtual.DefaultVirtualTerminal;
import com.claudecode.ui.lanterna.components.HighlightedTextBox;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Renders a real {@link HighlightedTextBox} under {@link ClaudeTheme} to prove the
 * typed text colour reaches the terminal buffer as the terminal-default
 * foreground.
 */
class ClaudeTextBoxRenderColorTest {

    @AfterEach
    void resetScheme() {
        LanternaTheme.setScheme(LanternaTheme.Scheme.DARK);
    }

    @Test
    void typedTextBoxTextRendersWithTerminalDefaultForeground() throws Exception {
        DefaultVirtualTerminal terminal = new DefaultVirtualTerminal(
            new TerminalSize(60, 10));
        TerminalScreen screen = new TerminalScreen(terminal);
        screen.startScreen();

        MultiWindowTextGUI gui = new MultiWindowTextGUI(
            new SameTextGUIThread.Factory(), screen);
        gui.setTheme(ClaudeTheme.build());

        BasicWindow window = new BasicWindow();
        window.setHints(Set.of(Window.Hint.FULL_SCREEN));
        HighlightedTextBox box = new HighlightedTextBox(
            new TerminalSize(40, 1),
            TextBox.Style.SINGLE_LINE,
            () -> List.of());
        box.setText("hello");
        window.setComponent(box);
        gui.addWindow(window);

        gui.getGUIThread().processEventsAndUpdate();

        TextColor typedFg = null;
        outer:
        for (int r = 0; r < 10; r++) {
            for (int col = 0; col < 60; col++) {
                var ch = terminal.getCharacter(col, r);
                if (ch.getCharacter() == 'h') { typedFg = ch.getForegroundColor(); break outer; }
            }
        }
        assertTrue(typedFg != null, "typed text must occupy a character cell");
        assertEquals(TextColor.ANSI.DEFAULT, typedFg);
    }
}