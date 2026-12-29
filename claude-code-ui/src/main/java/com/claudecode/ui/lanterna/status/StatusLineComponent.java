package com.claudecode.ui.lanterna.status;

import com.claudecode.ui.lanterna.components.AnsiToSegments;

import com.googlecode.lanterna.TerminalSize;
import com.googlecode.lanterna.TextCharacter;
import com.googlecode.lanterna.TextColor;
import com.googlecode.lanterna.gui2.AbstractComponent;
import com.googlecode.lanterna.gui2.ComponentRenderer;
import com.googlecode.lanterna.gui2.TextGUIGraphics;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import org.apache.commons.lang3.StringUtils;
import com.claudecode.ui.lanterna.theme.LanternaTheme;
import com.claudecode.ui.lanterna.transcript.MessagePanel;

public final class StatusLineComponent extends AbstractComponent<StatusLineComponent> {

    private static final Pattern CONTROLS = Pattern.compile("\\p{Cc}");
    private List<List<TextCharacter>> lines = List.of();
    private int padding = 0;

    /**
     * Sets the rendered text from raw command stdout (may contain ANSI codes
     * and multiple lines) and the horizontal padding. Must run on the GUI thread.
     */
    public void setStatusText(String ansiText, int padding) {
        this.padding = Math.max(0, padding);
        this.lines = (StringUtils.isEmpty(ansiText))
            ? List.of()
            : AnsiToSegments.ansiToLines(ansiText, LanternaTheme.welcomeDim()).stream()
                .map(StatusLineComponent::cells).toList();
        invalidate();
    }

    // Decode once per update. Measurement and painting must agree on wide glyphs.
    private static List<TextCharacter> cells(List<MessagePanel.Segment> segments) {
        List<TextCharacter> cells = new ArrayList<>();
        for (MessagePanel.Segment segment : segments) {
            TextColor fg = segment.color() != null ? segment.color() : LanternaTheme.welcomeDim();
            TextColor bg = segment.bgColor() != null ? segment.bgColor() : TextColor.ANSI.DEFAULT;
            String text = CONTROLS.matcher(segment.text()).replaceAll("");
            for (TextCharacter cell : TextCharacter.fromString(text, fg, bg)) {
                cells.add(segment.modifiers().isEmpty() ? cell : cell.withModifiers(segment.modifiers()));
            }
        }
        return cells;
    }

    /** Clears the status line (collapses to zero height). */
    public void clear() {
        this.lines = List.of();
        invalidate();
    }

    boolean hasText() { return !lines.isEmpty(); }

    @Override
    protected ComponentRenderer<StatusLineComponent> createDefaultRenderer() {
        return new Renderer();
    }

    private final class Renderer implements ComponentRenderer<StatusLineComponent> {

        @Override
        public TerminalSize getPreferredSize(StatusLineComponent c) {
            if (lines.isEmpty()) return new TerminalSize(0, 0);
            int cols = 0;
            for (List<TextCharacter> line : lines) {
                int w = padding;
                for (TextCharacter cell : line) w += cell.isDoubleWidth() ? 2 : 1;
                cols = Math.max(cols, w + padding);
            }
            // Width is stretched to the footer via Alignment.FILL; preferred
            // height is what matters (one row per output line).
            return new TerminalSize(Math.max(1, cols), lines.size());
        }

        @Override
        public void drawComponent(TextGUIGraphics g, StatusLineComponent c) {
            if (lines.isEmpty()) return;
            g.fill(' ');
            int maxCols = g.getSize().getColumns();
            int limit = Math.max(0, maxCols - padding);  // right inset

            for (int row = 0; row < lines.size() && row < g.getSize().getRows(); row++) {
                int col = padding;
                for (TextCharacter cell : lines.get(row)) {
                    int width = cell.isDoubleWidth() ? 2 : 1;
                    if (col + width > limit) break;
                    g.setCharacter(col, row, cell);
                    col += width;
                }
            }
        }
    }
}
