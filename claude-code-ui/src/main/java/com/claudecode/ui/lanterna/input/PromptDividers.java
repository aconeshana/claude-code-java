package com.claudecode.ui.lanterna.input;

import com.claudecode.ui.lanterna.theme.LanternaTheme;
import com.googlecode.lanterna.TextColor;
import com.googlecode.lanterna.gui2.Direction;
import com.googlecode.lanterna.gui2.Label;
import com.googlecode.lanterna.gui2.LinearLayout;
import com.googlecode.lanterna.gui2.Panel;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;

/**
 * The horizontal rules framing the prompt: a top divider that can carry a
 * badge, and a plain bottom divider.
 */
final class PromptDividers {

    private final Panel topRow = new Panel(new LinearLayout(Direction.HORIZONTAL).setSpacing(0));
    private final Label topLeft = new Label("");
    private final Label topBadge = new Label("");
    private final Label topTrail = new Label("");
    private final Label bottom = new Label("");

    private int width = 80;
    private boolean bashMode;

    private TextColor sessionColor;

    private String sessionName;

    private String historyLabel;

    PromptDividers() {
        topLeft.setForegroundColor(LanternaTheme.divider());
        bottom.setForegroundColor(LanternaTheme.divider());
        topRow.addComponent(topLeft);
        topRow.addComponent(topBadge);
        topRow.addComponent(topTrail);
    }

    Panel top() { return topRow; }

    Label bottom() { return bottom; }

    int width() { return width; }

    void setWidth(int width) {
        this.width = width;
        bottom.setText("─".repeat(Math.max(1, width)));
        render();
    }

    void setBashMode(boolean bashMode) {
        if (this.bashMode == bashMode) return;
        this.bashMode = bashMode;
        render();
    }

    /**
 * Applies a {@code /color} name; null, {@code default} or an unknown name restores the default.
 */
    void setSessionColor(String colorName) {
        sessionColor = colorName == null || Strings.CS.equals("default", colorName)
            ? null : LanternaTheme.agentColor(colorName);
        render();
    }

    void setSessionName(String name) {
        sessionName = StringUtils.isNotBlank(name) ? name : null;
        render();
    }

    void setHistoryLabel(String label) {
        historyLabel = label;
        render();
    }

    private void render() {
        if (sessionName == null) {
            renderPlain();
        } else {
            renderBanner();
        }
    }

    private void renderPlain() {
        TextColor borderColor = bashMode
            ? LanternaTheme.bashBorder()
            : sessionColor != null ? sessionColor : LanternaTheme.promptBorder();
        if (StringUtils.isNotBlank(historyLabel)) {
            String badge = " " + historyLabel + " ";
            int left = Math.clamp(width - badge.length(), 0, 2);
            int trailing = Math.max(0, width - left - badge.length());
            topLeft.setText("─".repeat(left));
            topBadge.setText(badge);
            topBadge.setForegroundColor(LanternaTheme.welcomeDim());
            topBadge.setBackgroundColor(TextColor.ANSI.DEFAULT);
            topTrail.setText("─".repeat(trailing));
            topTrail.setForegroundColor(borderColor);
            topTrail.setBackgroundColor(TextColor.ANSI.DEFAULT);
        } else {
            topLeft.setText("─".repeat(Math.max(1, width)));
            topBadge.setText("");
            topBadge.setForegroundColor(TextColor.ANSI.DEFAULT);
            topBadge.setBackgroundColor(TextColor.ANSI.DEFAULT);
            topTrail.setText("");
            topTrail.setForegroundColor(TextColor.ANSI.DEFAULT);
            topTrail.setBackgroundColor(TextColor.ANSI.DEFAULT);
        }
        topLeft.setForegroundColor(borderColor);
        // The bottom rule follows the same color, otherwise /color pink would
        // flip only the top border and leave the bottom one gray.
        bottom.setForegroundColor(borderColor);
        bottom.setBackgroundColor(TextColor.ANSI.DEFAULT);
    }

    private void renderBanner() {
        TextColor bannerColor = sessionColor != null ? sessionColor : LanternaTheme.agentCyan();
        // badge = " NAME " (space-padded); trail = "──" without background
        String badgeText = " " + sessionName + " ";
        String trail = "──";
        int dashes = Math.max(0, width - badgeText.length() - trail.length());
        topLeft.setText(dashes > 0 ? "─".repeat(dashes) : "");
        topLeft.setForegroundColor(bannerColor);
        topLeft.setBackgroundColor(TextColor.ANSI.DEFAULT);
        topBadge.setText(badgeText);
        topBadge.setForegroundColor(LanternaTheme.inverseText());
        topBadge.setBackgroundColor(bannerColor);
        topTrail.setText(trail);
        topTrail.setForegroundColor(bannerColor);
        topTrail.setBackgroundColor(TextColor.ANSI.DEFAULT);
        bottom.setForegroundColor(bannerColor);
        bottom.setBackgroundColor(TextColor.ANSI.DEFAULT);
    }
}
