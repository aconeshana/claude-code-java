package com.claudecode.ui.lanterna.dialog.question;

import com.claudecode.core.constants.Figures;
import com.claudecode.core.text.DisplaySanitizer;
import com.claudecode.core.text.FormatUtils;
import com.claudecode.ui.lanterna.theme.LanternaTheme;
import com.claudecode.ui.lanterna.transcript.MessagePanel.Segment;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * The tab strip shared by all three {@code AskUserQuestion} screens:
 * {@code ← [☐ Approach] [☒ Storage] [✔ Submit] →}.
 */
final class QuestionTabStrip {

    private static final String SUBMIT_LABEL = " " + Figures.TICK + " Submit ";

    private static final String LEFT_ARROW = Figures.ARROW_LEFT + " ";
    private static final String RIGHT_ARROW = " " + Figures.ARROW_RIGHT;

    private static final int CHIP_OVERHEAD = 4;

    private QuestionTabStrip() {}

    /**
     * Lays out the strip for one frame.
     *
     * @param questions     the sanitized questions, in tab order
     * @param currentIndex  the focused tab; {@code questions.size()} is the Submit tab
     * @param answeredKeys  the keys of questions that already carry an answer, shown as {@code ☒}
     * @param hideSubmitTab {@code true} for a lone single-select question, which auto-submits
     * @param columns       the terminal width the strip must fit into
     */
    static List<Segment> render(List<DisplayQuestion> questions, int currentIndex,
                                Set<String> answeredKeys, boolean hideSubmitTab, int columns) {
        List<String> labels = fitLabels(questions, currentIndex, hideSubmitTab, columns);
        boolean hideArrows = questions.size() == 1 && hideSubmitTab;
        int submitIndex = questions.size();

        List<Segment> strip = new ArrayList<>();
        if (!hideArrows) strip.add(arrow(LEFT_ARROW, currentIndex == 0));
        for (int index = 0; index < questions.size(); index++) {
            DisplayQuestion question = questions.get(index);
            String checkbox = answeredKeys.contains(question.key())
                ? Figures.CHECKBOX_ON : Figures.CHECKBOX_OFF;
            strip.add(chip(checkbox + " " + labelOf(labels, questions, index),
                index == currentIndex));
        }
        if (!hideSubmitTab) {
            strip.add(chip(Figures.TICK + " Submit", currentIndex == submitIndex));
        }
        if (!hideArrows) strip.add(arrow(RIGHT_ARROW, currentIndex == submitIndex));
        return List.copyOf(strip);
    }

    private static List<String> fitLabels(List<DisplayQuestion> questions, int currentIndex,
                                          boolean hideSubmitTab, int columns) {
        int reserved = FormatUtils.displayWidth(LEFT_ARROW)
            + FormatUtils.displayWidth(RIGHT_ARROW)
            + (hideSubmitTab ? 0 : FormatUtils.displayWidth(SUBMIT_LABEL));
        int budget = columns - reserved;

        List<String> headers = new ArrayList<>(questions.size());
        for (int index = 0; index < questions.size(); index++) {
            headers.add(headerOf(questions.get(index), index));
        }
        if (budget <= 0) {
            List<String> only = new ArrayList<>(headers.size());
            for (int index = 0; index < headers.size(); index++) {
                only.add(index == currentIndex
                    ? DisplaySanitizer.truncateToWidth(headers.get(index), 3) : "");
            }
            return only;
        }

        int total = 0;
        for (String header : headers) total += CHIP_OVERHEAD + FormatUtils.displayWidth(header);
        if (total <= budget) return headers;

        String current = currentIndex >= 0 && currentIndex < headers.size()
            ? headers.get(currentIndex) : "";
        double currentChip =
            Math.min(CHIP_OVERHEAD + FormatUtils.displayWidth(current), budget / 2.0);
        int others = Math.max(6,
            (int) Math.floor((budget - currentChip) / Math.max(questions.size() - 1, 1)));

        List<String> squeezed = new ArrayList<>(headers.size());
        for (int index = 0; index < headers.size(); index++) {
            int width = index == currentIndex
                ? (int) Math.floor(currentChip - CHIP_OVERHEAD) : others - CHIP_OVERHEAD;
            squeezed.add(DisplaySanitizer.truncateToWidth(headers.get(index), width));
        }
        return squeezed;
    }

    private static String headerOf(DisplayQuestion question, int index) {
        if (question == null || question.displayHeader().isEmpty()) return "Q" + (index + 1);
        return question.displayHeader();
    }

    private static String labelOf(List<String> labels, List<DisplayQuestion> questions, int index) {
        String fitted = labels.get(index);
        return fitted.isEmpty() ? headerOf(questions.get(index), index) : fitted;
    }

    private static Segment chip(String content, boolean current) {
        return current
            ? new Segment(" " + content + " ", LanternaTheme.inverseText(),
                LanternaTheme.permission())
            : new Segment(" " + content + " ", LanternaTheme.inputText());
    }

    private static Segment arrow(String glyph, boolean dim) {
        return new Segment(glyph,
            dim ? LanternaTheme.welcomeDim() : LanternaTheme.inputText());
    }
}
