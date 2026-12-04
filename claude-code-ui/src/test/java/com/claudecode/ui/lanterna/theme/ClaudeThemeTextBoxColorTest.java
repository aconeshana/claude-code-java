package com.claudecode.ui.lanterna.theme;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import com.googlecode.lanterna.TerminalSize;
import com.googlecode.lanterna.TextColor;
import com.googlecode.lanterna.graphics.SimpleTheme;
import com.googlecode.lanterna.gui2.BasicWindow;
import com.googlecode.lanterna.gui2.Label;
import com.googlecode.lanterna.gui2.Panel;
import com.googlecode.lanterna.gui2.TextBox;
import com.claudecode.ui.lanterna.components.HighlightedTextBox;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** Locks the input-field text color behavior of {@link ClaudeTheme}. */
class ClaudeThemeTextBoxColorTest {

    @AfterEach
    void resetScheme() {
        LanternaTheme.setScheme(LanternaTheme.Scheme.DARK);
    }

    @Test
    void textBoxForeground_isTerminalDefault() {
        SimpleTheme theme = ClaudeTheme.build();
        var definition = theme.getDefinition(TextBox.class);

        assertEquals(TextColor.ANSI.DEFAULT, definition.getNormal().getForeground());
        assertEquals(TextColor.ANSI.DEFAULT, definition.getActive().getForeground());
    }

    @Test
    void highlightedTextBoxForeground_isTerminalDefault() {

        SimpleTheme theme = ClaudeTheme.build();
        var definition = theme.getDefinition(HighlightedTextBox.class);

        assertEquals(TextColor.ANSI.DEFAULT, definition.getNormal().getForeground());
        assertEquals(TextColor.ANSI.DEFAULT, definition.getActive().getForeground());
    }

    @Test
    void textBoxForeground_differsFromFixedWhiteInputText() {
        SimpleTheme theme = ClaudeTheme.build();
        var definition = theme.getDefinition(TextBox.class);

        TextColor fixedWhite = LanternaTheme.inputText();
        assertNotEquals(fixedWhite, definition.getNormal().getForeground());
        assertNotEquals(fixedWhite, definition.getActive().getForeground());
    }

    @Test
    void highlightedTextBoxSubclass_inheritsTerminalDefaultOverride() {

        SimpleTheme theme = ClaudeTheme.build();

        var subclass = new HighlightedTextBox(
                new TerminalSize(40, 1),
                TextBox.Style.MULTI_LINE,
                () -> List.of()) {
            // no additions — mirrors PromptTextBox merely being a HighlightedTextBox subclass
        };

        var definition = theme.getDefinition(subclass.getClass());
        assertEquals(TextColor.ANSI.DEFAULT, definition.getNormal().getForeground());
        assertEquals(TextColor.ANSI.DEFAULT, definition.getActive().getForeground());
    }

    @Test
    void otherComponents_keepThemeInputTextForeground() {
        SimpleTheme theme = ClaudeTheme.build();
        TextColor fg = LanternaTheme.inputText();

        // The input-text fix is scoped to TextBox only; labels/panels/windows still
        // use the theme's regular foreground (matching official theme.text).
        assertEquals(fg, theme.getDefinition(Label.class).getNormal().getForeground());
        assertEquals(fg, theme.getDefinition(Panel.class).getNormal().getForeground());
        assertEquals(fg, theme.getDefinition(BasicWindow.class).getNormal().getForeground());
    }
}