package com.claudecode.ui.lanterna.input;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.claudecode.core.message.PastedContent;
import com.googlecode.lanterna.CursorStyle;
import com.googlecode.lanterna.input.KeyStroke;
import com.googlecode.lanterna.input.KeyType;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.apache.commons.lang3.Strings;
import org.junit.jupiter.api.Test;

/**
 * Unbracketed-paste flood coverage: a paste that arrives WITHOUT the
 * {@code \e[200~…\e[201~} wrapper (tmux {@code paste-buffer}, which rewrites
 * {@code \n} to {@code \r}; CRLF clipboards) decodes every newline as a plain
 * ENTER. Human keystrokes arrive one PTY drain at a time, so an ENTER sharing
 * one GUI input batch with pasted text is a paste newline — it must split the
 * line instead of submitting, and the batch end folds the accumulated text
 * into a chip, matching the bracketed-paste end state.
 */
class InputPanelPasteFloodTest {

    @Test
    void crFloodSplitsLinesInsteadOfSubmitting_andFoldsIntoChipAtBatchEnd() {
        RecordingActions actions = new RecordingActions();
        InputPanel panel = new InputPanel();
        panel.setActions(actions);
        List<String> lines = List.of(
            "teamai import --from-repo https://gitlab.example.com/infra/deepgate",
            "✔ Import remote repository [9s]",
            "  › Repository: https://gitlab.example.com/infra/deepgate",
            "ℹ Importing remote repo: infra/deepgate (provider: git)",
            "ℹ Shallow clone to cache: /Users/dev/.teamai/cache/repos/git/infra/deepgate",
            "ℹ Clone/Fetch complete: SHA=94697e38, branch=master",
            "ℹ Scanning repository...",
            "⚠ AI codebase scan failed (non-blocking): AI call failed:");

        panel.beginGuiInputBatch();
        for (int i = 0; i < lines.size(); i++) {
            type(panel, lines.get(i));
            if (i < lines.size() - 1) panel.handleKeyForTest(new KeyStroke(KeyType.ENTER));
        }
        panel.endGuiInputBatch();

        assertEquals(List.of(), actions.submissions,
            "an unbracketed CR paste flood must not submit any line");
        assertTrue(Strings.CS.startsWith(panel.getText(), "[Pasted text #"),
            "the flood folds into a chip at batch end, like bracketed paste — was: " + panel.getText());
        PastedContent folded = panel.getPastedContents().values().iterator().next();
        String expected = String.join("\n", lines);
        assertEquals(expected, folded.content(),
            "the chip carries the full pasted text with newlines preserved");
    }

    @Test
    void smallFloodBelowTheChipThresholdStaysAMultilineDraft() {
        RecordingActions actions = new RecordingActions();
        InputPanel panel = new InputPanel();
        panel.setActions(actions);

        panel.beginGuiInputBatch();
        type(panel, "alpha");
        panel.handleKeyForTest(new KeyStroke(KeyType.ENTER));
        type(panel, "beta");
        panel.handleKeyForTest(new KeyStroke(KeyType.ENTER));
        type(panel, "gamma");
        panel.endGuiInputBatch();

        assertEquals(List.of(), actions.submissions);
        assertEquals("alpha\nbeta\ngamma", panel.getText(),
            "flood ENTERs split lines; a small paste stays an editable draft");
        assertTrue(panel.getPastedContents().isEmpty(), "below the threshold no chip is created");
    }

    @Test
    void enterSharingOneDrainWithTypedTextStillSubmits() {

        RecordingActions actions = new RecordingActions();
        InputPanel panel = new InputPanel();
        panel.setActions(actions);

        panel.beginGuiInputBatch();
        type(panel, "hi");
        panel.handleKeyForTest(new KeyStroke(KeyType.ENTER));
        panel.endGuiInputBatch();

        assertEquals(List.of("hi"), actions.submissions,
            "a short write sharing the drain with its ENTER still submits");
        assertEquals("", panel.getText());
    }

    @Test
    void enterAsTheFirstKeyOfABatchKeepsItsNormalMeaning() {
        // No text preceded it in this drain, so the ENTER is a real submit —
        // the flood guard only downgrades ENTERs that follow pasted text.
        RecordingActions actions = new RecordingActions();
        InputPanel panel = new InputPanel();
        panel.setActions(actions);
        panel.setText("typed earlier");

        panel.beginGuiInputBatch();
        panel.handleKeyForTest(new KeyStroke(KeyType.ENTER));
        panel.endGuiInputBatch();

        assertEquals(List.of("typed earlier"), actions.submissions);
    }

    @Test
    void batchedTextRunsMaterializeSwallowedEntersAsNewlines() {

        RecordingActions actions = new RecordingActions();
        InputPanel panel = new InputPanel();
        panel.setActions(actions);

        panel.beginGuiInputBatch();
        panel.handleGuiTextBatchForTest("alpha bravo charlie");
        panel.handleKeyForTest(new KeyStroke(KeyType.ENTER));
        panel.handleGuiTextBatchForTest("delta echo foxtrot");
        panel.handleKeyForTest(new KeyStroke(KeyType.ENTER));
        panel.handleGuiTextBatchForTest("golf hotel india");
        panel.endGuiInputBatch();

        assertEquals(List.of(), actions.submissions);
        assertEquals("alpha bravo charlie\ndelta echo foxtrot\ngolf hotel india",
            panel.getText(),
            "each ENTER between batched text runs becomes a newline");
    }

    @Test
    void typedTextPastTheChipThresholdIsNeverFolded() {

        RecordingActions actions = new RecordingActions();
        InputPanel panel = new InputPanel();
        panel.setActions(actions);

        for (int i = 0; i < 850; i++) {
            panel.beginGuiInputBatch();
            panel.handleKeyForTest(new KeyStroke('a', false, false));
            panel.endGuiInputBatch();
        }

        assertEquals("a".repeat(850), panel.getText(),
            "typing past the paste threshold stays plain text");
        assertTrue(panel.getPastedContents().isEmpty(), "typing never creates a chip");
        assertEquals(List.of(), actions.submissions);
    }

    @Test
    void floodSpanningSeveralDrainsFoldsOneChipPerDrain() {

        RecordingActions actions = new RecordingActions();
        InputPanel panel = new InputPanel();
        panel.setActions(actions);

        for (int drain = 0; drain < 2; drain++) {
            panel.beginGuiInputBatch();
            for (int line = 0; line < 8; line++) {
                type(panel, "drain" + drain + " line" + line);
                if (line < 7) panel.handleKeyForTest(new KeyStroke(KeyType.ENTER));
            }
            panel.endGuiInputBatch();
        }

        assertEquals(List.of(), actions.submissions);
        assertEquals(2, panel.getPastedContents().size(),
            "each drain's flood folds into its own chip — was: " + panel.getText());
        assertEquals("[Pasted text #1 +7 lines][Pasted text #2 +7 lines]", panel.getText(),
            "chips accumulate in order after the text they replaced");
    }

    @Test
    void floodReplacesOnlyItsOwnText() {
        // A flood must not swallow a draft typed before it arrived.
        RecordingActions actions = new RecordingActions();
        InputPanel panel = new InputPanel();
        panel.setActions(actions);

        panel.beginGuiInputBatch();
        type(panel, "already typed");
        panel.endGuiInputBatch();

        panel.beginGuiInputBatch();
        for (int line = 0; line < 8; line++) {
            type(panel, "flood line " + line);
            if (line < 7) panel.handleKeyForTest(new KeyStroke(KeyType.ENTER));
        }
        panel.endGuiInputBatch();

        assertEquals("already typed[Pasted text #1 +7 lines]", panel.getText(),
            "the fold consumes the flood only — was: " + panel.getText());
    }

    @Test
    void floodEndingWithAnEnterFoldsInsteadOfSubmitting() {
        // tmux paste-buffer and CRLF clipboards end the flood with a newline,
        // which arrives as a swallowed ENTER. Official folds the whole chunk
        // with its terminator, so the fold must win over the submit.
        RecordingActions actions = new RecordingActions();
        InputPanel panel = new InputPanel();
        panel.setActions(actions);

        panel.beginGuiInputBatch();
        for (int line = 0; line < 8; line++) {
            type(panel, "flood line " + line);
            panel.handleKeyForTest(new KeyStroke(KeyType.ENTER));
        }
        panel.endGuiInputBatch();

        assertEquals(List.of(), actions.submissions, "a flood is never submitted");
        assertEquals("[Pasted text #1 +8 lines]", panel.getText(),
            "the swallowed trailing ENTER folds into the chip — was: " + panel.getText());
    }

    private static void type(InputPanel panel, String text) {
        for (char ch : text.toCharArray()) {
            panel.handleKeyForTest(new KeyStroke(ch, false, false));
        }
    }

    private static final class RecordingActions implements InputActions {
        final List<String> submissions = new ArrayList<>();

        @Override public void submit(String text) { submissions.add(text); }
        @Override public void cancel() {}
        @Override public void exitOnEmptyEof() {}
        @Override public boolean backgroundForegroundTasks() { return false; }
        @Override public void showMessageSelector() {}
        @Override public void toggleFastMode() {}
        @Override public void openAgents() {}
        @Override public void toggleTranscript() {}
        @Override public void transcriptShowAll() {}
        @Override public void redrawScreen() {}
        @Override public void externalEditor() {}
        @Override public void stash() {}
        @Override public void undo() {}
        @Override public void permissionModeChanged(String uiMode) {}
        @Override public void toggleMessageActions() {}
        @Override public void messageActionsPrev() {}
        @Override public void messageActionsNext() {}
        @Override public void messageActionsCopy() {}
        @Override public void messageActionsEdit() {}
        @Override public void queryChanged(String text, int cursor) {}
        @Override public void pastedContentsChanged(Map<Integer, PastedContent> contents) {}
        @Override public void cursorStyleChanged(CursorStyle style) {}
        @Override public void focusChanged(boolean focused) {}
    }
}
