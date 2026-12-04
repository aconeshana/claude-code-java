package com.claudecode.ui.lanterna.dialog.question;

import com.claudecode.core.constants.Figures;
import com.claudecode.core.text.FormatUtils;
import com.claudecode.tools.questions.QuestionPresenter;
import com.claudecode.ui.lanterna.components.TableBorders;
import com.claudecode.ui.lanterna.overlay.InlineOverlay;
import com.claudecode.ui.lanterna.theme.LanternaTheme;
import com.googlecode.lanterna.SGR;
import com.googlecode.lanterna.TerminalTextUtils;
import com.googlecode.lanterna.TextColor;
import com.googlecode.lanterna.gui2.TextGUIGraphics;
import java.util.ArrayList;
import java.util.List;
import org.apache.commons.lang3.StringUtils;

/**
 * The plain list card of the {@code AskUserQuestion} dialog — the {@code else} branch of the
 * bundle's {@code Nys} selector, taken whenever the question is multi-select or no option carries
 * a preview.
 */
public final class ListQuestionView {

    private static final int MAX_VISIBLE_ITEMS = 5;

    private static final int RESERVED_ROWS = 8;

    private static final String CHORD_SEPARATOR = " · ";

    private static final int DESCRIPTION_MARGIN = 4;

    private ListQuestionView() {}

    /**
     * What the card needs to lay itself out: the question, its position in the tab strip, and the
     * live terminal size ({@code rows} sizes the option window exactly as {@code NZr} does).
     */
    public record Context(QuestionPresenter.Question question, int questionIndex,
                          int questionCount, int columns, int rows) {}

    /** Focus index of the Submit/Next row, which only multi-select questions render. */
    public static int submitFocus(QuestionPresenter.Question question) {
        return question.options().size() + 1;
    }

    /** {@code AjE} — the windowed item set: every preset option plus the Other input row. */
    public static int itemCount(QuestionPresenter.Question question) {
        return question.options().size() + 1;
    }

    /**
     * {@code NZr}: how many items of {@code AjE} are on screen at once. Single-select passes
     * {@code compact-vertical} outright; {@code cxl} picks {@code compact} only when no option
     * carries a description, which halves the per-option row budget.
     */
    public static int visibleItemCount(QuestionPresenter.Question question, int rows) {
        boolean anyDescription = question.options().stream()
            .anyMatch(option -> StringUtils.isNotEmpty(option.description()));
        int perItem = !question.multiSelect() || anyDescription ? 2 : 1;
        return Math.clamp(Math.floorDiv(rows - RESERVED_ROWS, perItem), 1, MAX_VISIBLE_ITEMS);
    }

    /**
     * {@code YjT}'s window arithmetic: clamp the remembered start into range, then scroll by the
     * minimum needed to bring {@code focus} back inside. Recomputing it on every paint is what
     * keeps the window honest across a terminal resize.
     */
    public static int windowStart(int desired, int itemCount, int visible, int focus) {
        int start = Math.clamp(desired, 0, Math.max(0, itemCount - visible));
        if (focus < start) return focus;
        if (focus >= start + visible) return Math.max(0, focus - visible + 1);
        return start;
    }

    /**
     * How many rows the card wants at {@code context.columns()} wide: header, question, the visible
     * slice of the item window with its wrapped descriptions, the Submit row when multi-select, and
     * the {@code OjE} footer.
     */
    public static int preferredRows(Context context, QuestionState state) {
        return totalRows(context, state, descriptionLines(context.question(), context.columns()));
    }

    /** Paints the card into {@code g}. */
    public static void draw(TextGUIGraphics g, Context context, QuestionState state) {
        g.setBackgroundColor(TextColor.ANSI.DEFAULT);
        g.fill(' ');
        int width = g.getSize().getColumns();
        int height = g.getSize().getRows();

        List<List<String>> optionDesc = descriptionLines(context.question(), width);
        int y = -tailOffset(context, state, optionDesc, height);

        y = drawHeader(g, context, width, y);
        y = drawItems(g, context, state, optionDesc, width, height, y);
        y = drawSubmitRow(g, context, state, y);
        drawFooter(g, context, state, width, y);
    }

    // ── geometry ────────────────────────────────────────────────────────────

    private static int firstVisibleItem(Context context, QuestionState state) {
        return windowStart(state.windowStart(), itemCount(context.question()),
            visibleItemCount(context.question(), context.rows()), state.focus());
    }

    private static int totalRows(Context context, QuestionState state,
                                 List<List<String>> optionDesc) {
        QuestionPresenter.Question question = context.question();
        int optionCount = question.options().size();
        int from = firstVisibleItem(context, state);
        int to = Math.min(itemCount(question),
            from + visibleItemCount(question, context.rows()));
        int rows = 2;   // header + question
        for (int index = from; index < to; index++) {
            rows += 1 + (index < optionCount ? optionDesc.get(index).size() : 0);
        }
        // Submit row (multi-select only) + rule + chat row + blank + hint
        return rows + (question.multiSelect() ? 1 : 0) + 4;
    }

    private static int tailOffset(Context context, QuestionState state,
                                  List<List<String>> optionDesc, int height) {
        return Math.max(0, totalRows(context, state, optionDesc) - height);
    }

    // ── rows ────────────────────────────────────────────────────────────────

    private static int drawHeader(TextGUIGraphics g, Context context, int width, int y) {
        String nav = context.questionCount() > 1
            ? "  (" + (context.questionIndex() + 1) + "/" + context.questionCount()
                + " — ←/→ to switch)"
            : "";
        g.setForegroundColor(LanternaTheme.planTeal());
        putRow(g, 1, y, "[" + context.question().header() + "]" + nav);
        g.setForegroundColor(LanternaTheme.inputText());
        putRow(g, 1, y + 1, InlineOverlay.clip(context.question().question(), width - 2));
        return y + 2;
    }

    private static int drawItems(TextGUIGraphics g, Context context, QuestionState state,
                                 List<List<String>> optionDesc, int width, int height, int y) {
        QuestionPresenter.Question question = context.question();
        int optionCount = question.options().size();
        int items = itemCount(question);
        int from = firstVisibleItem(context, state);
        int to = Math.min(items, from + visibleItemCount(question, context.rows()));
        for (int index = from; index < to; index++) {
            Gutter gutter = gutter(state, from, to, items, index);
            y = index < optionCount
                ? drawOptionRow(g, question, state, optionDesc.get(index), gutter, index, width, y)
                : drawOtherRow(g, question, state, gutter, width, height, y);
        }
        return y;
    }

    private static int drawOptionRow(TextGUIGraphics g, QuestionPresenter.Question question,
                                     QuestionState state, List<String> description, Gutter gutter,
                                     int index, int width, int y) {
        QuestionPresenter.Option option = question.options().get(index);
        boolean focused = gutter.focused();
        boolean chosen = state.isSelected(index);
        String indexLabel = optionIndex(index, itemCount(question));
        int x = 1;

        g.setForegroundColor(gutter.color());
        putRow(g, x, y, gutter.glyph());
        x += gutter.glyph().length();

        g.setForegroundColor(LanternaTheme.welcomeDim());
        putRow(g, x, y, indexLabel);
        x += indexLabel.length();

        if (question.multiSelect()) {
            String marker = multiSelectMarker(chosen) + " ";
            g.setForegroundColor(chosen ? LanternaTheme.toolSuccess() : LanternaTheme.inputText());
            putRow(g, x, y, marker);
            x += marker.length();
        }

        g.setForegroundColor(chosen
            ? LanternaTheme.toolSuccess()
            : focused ? LanternaTheme.suggestion() : LanternaTheme.inputText());
        putRow(g, x, y, InlineOverlay.clip(option.label(), Math.max(0, width - x - 1)));
        if (!question.multiSelect() && chosen && x + option.label().length() + 2 < width) {
            g.setForegroundColor(LanternaTheme.toolSuccess());
            putRow(g, x + option.label().length(), y, " ✓");
        }
        y++;
        g.setForegroundColor(LanternaTheme.welcomeDim());
        for (String descLine : description) {
            putRow(g, 1, y, InlineOverlay.clip("  " + descLine, width - 2));
            y++;
        }
        return y;
    }

    private static int drawOtherRow(TextGUIGraphics g, QuestionPresenter.Question question,
                                    QuestionState state, Gutter gutter,
                                    int width, int height, int y) {
        int optionCount = question.options().size();
        boolean focused = gutter.focused();
        // 197 updateInputValue parity: in multi-select the Other checkbox mirrors its text live —
        // typing checks it, clearing unchecks it.
        boolean chosen = question.multiSelect() ? !state.textEmpty() : state.otherSelected();
        String index = optionIndex(optionCount, itemCount(question));
        int x = 1;

        g.setForegroundColor(gutter.color());
        putRow(g, x, y, gutter.glyph());
        x += gutter.glyph().length();
        g.setForegroundColor(LanternaTheme.welcomeDim());
        putRow(g, x, y, index);
        x += index.length();
        if (question.multiSelect()) {
            String marker = multiSelectMarker(chosen) + " ";
            g.setForegroundColor(chosen ? LanternaTheme.toolSuccess() : LanternaTheme.inputText());
            putRow(g, x, y, marker);
            x += marker.length();
        }

        int viewWidth = Math.max(1, width - x - 1);
        TextWindow window = TextWindow.of(state.text(), state.cursor(), viewWidth);
        String visible = window.visible();
        boolean rowVisible = y >= 0 && y < height;
        if (visible.isEmpty()) {
            String placeholder = question.multiSelect() ? "Type something" : "Type something.";
            g.setForegroundColor(LanternaTheme.welcomeDim());
            putRow(g, x, y, InlineOverlay.clip(placeholder, viewWidth));
            if (focused && rowVisible) {
                drawCursor(g, x, y, placeholder.substring(0, 1));
            }
        } else {
            g.setForegroundColor(LanternaTheme.inputText());
            putRow(g, x, y, InlineOverlay.clip(visible, viewWidth));
            if (focused && rowVisible) {
                int offset = Math.min(window.cursorColumn(), visible.length());
                int cursorCell =
                    x + TerminalTextUtils.getColumnWidth(visible.substring(0, offset));
                drawCursor(g, cursorCell, y,
                    offset < visible.length() ? String.valueOf(visible.charAt(offset)) : " ");
            }
        }
        return y + 1;
    }

    private static void drawCursor(TextGUIGraphics g, int x, int y, String glyph) {
        g.enableModifiers(SGR.REVERSE);
        g.putString(x, y, glyph);
        g.disableModifiers(SGR.REVERSE);
    }

    private static int drawSubmitRow(TextGUIGraphics g, Context context, QuestionState state,
                                     int y) {
        if (!context.question().multiSelect()) return y;
        boolean focused = !state.chatFocused()
            && state.focus() == submitFocus(context.question());
        String label =
            context.questionIndex() == context.questionCount() - 1 ? "Submit" : "Next";
        g.setForegroundColor(focused ? LanternaTheme.suggestion() : LanternaTheme.inputText());
        g.enableModifiers(SGR.BOLD);
        putRow(g, 1, y, (focused ? Figures.POINTER + "    " : "     ") + label);
        g.disableModifiers(SGR.BOLD);
        return y + 1;
    }

    private static void drawFooter(TextGUIGraphics g, Context context, QuestionState state,
                                   int width, int y) {
        boolean chatFocused = state.chatFocused();
        g.setForegroundColor(LanternaTheme.ghostText());
        putRow(g, 1, y, String.valueOf(TableBorders.HORIZONTAL).repeat(Math.max(0, width - 2)));
        y++;

        g.setForegroundColor(chatFocused ? LanternaTheme.suggestion() : LanternaTheme.inputText());
        String chatRow = (chatFocused ? Figures.POINTER + " " : "  ")
            + chatRowNumber(context.question()) + ". " + DesignQuestionView.CHAT_LABEL;
        putRow(g, 1, y, InlineOverlay.clip(chatRow, width - 2));
        y += 2;   // {@code marginTop:1} before the hint

        g.setForegroundColor(LanternaTheme.ghostText());
        putRow(g, 1, y, InlineOverlay.clip(hint(context), width - 2));
    }

    /** {@code Smn} — the chat row's visible index, one past the Other option's. */
    public static int chatRowNumber(QuestionPresenter.Question question) {
        return question.options().size() + 2;
    }

    /**
     * {@code OjE}'s chord list. A single question advertises the arrows; two or more replace them
     * with the bundle's literal {@code Tab/Arrow keys to navigate}, since Tab then also switches
     * questions.
     */
    static String hint(Context context) {
        String navigate = context.questionCount() == 1
            ? Figures.UP_ARROW + "/" + Figures.DOWN_ARROW + " to navigate"
            : "Tab/Arrow keys to navigate";
        return String.join(CHORD_SEPARATOR,
            "Enter to select", navigate, "Esc to cancel");
    }

    // ── helpers ─────────────────────────────────────────────────────────────

    private record Gutter(String glyph, TextColor color, boolean focused) {}

    private static Gutter gutter(QuestionState state, int from, int to, int itemCount, int index) {
        if (!state.chatFocused() && state.focus() == index) {
            return new Gutter(Figures.POINTER + " ", LanternaTheme.suggestion(), true);
        }
        if (index == to - 1 && to < itemCount) {
            return new Gutter(Figures.DOWN_ARROW + " ", LanternaTheme.welcomeDim(), false);
        }
        if (index == from && from > 0) {
            return new Gutter(Figures.UP_ARROW + " ", LanternaTheme.welcomeDim(), false);
        }
        return new Gutter("  ", LanternaTheme.inputText(), false);
    }

    private static void putRow(TextGUIGraphics g, int x, int y, String s) {
        if (y >= 0 && y < g.getSize().getRows()) g.putString(x, y, s);
    }

    private static List<List<String>> descriptionLines(
            QuestionPresenter.Question question, int columns) {
        List<List<String>> lines = new ArrayList<>(question.options().size());
        for (QuestionPresenter.Option option : question.options()) {
            lines.add(descriptionLines(option.description(), columns - DESCRIPTION_MARGIN));
        }
        return lines;
    }

    /**
     * Word-wraps an option description to {@code width} columns exactly the way released 2.1.236
     * does: its Ink {@code <Text>} description block uses the default {@code wrap="wrap"}, which the
     * bundle resolves to {@code Bun.wrapAnsi(text, width, {trim:false, hard:true})}. That single
     * column-aware pass — not a char-count soft wrap plus a hard-wrap fallback — is what
     * {@link FormatUtils#wrapAnsi} reproduces, so a CJK run fills the line before breaking and no
     * trailing word is clipped.
     */
    static List<String> descriptionLines(String description, int width) {
        return FormatUtils.wrapAnsi(description, Math.max(1, width));
    }

    static String multiSelectMarker(boolean selected) {
        return selected ? "[✓]" : "[ ]";
    }

    static String optionIndex(int zeroBasedIndex, int optionCount) {
        int digits = Integer.toString(Math.max(1, optionCount)).length();
        String n = Integer.toString(zeroBasedIndex + 1);
        return " ".repeat(Math.max(0, digits - n.length())) + n + ". ";
    }
}
