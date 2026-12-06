package com.claudecode.ui.lanterna.input;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.claudecode.core.message.PastedContent;
import com.claudecode.core.paste.ImagePaste;
import com.googlecode.lanterna.CursorStyle;
import com.googlecode.lanterna.input.KeyStroke;
import com.googlecode.lanterna.input.PasteKeyStroke;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Bracketed paste into the main prompt, pinned against 2.1.311 {@code onTextPaste}:
 * normalize {@code \r\n|\r} to {@code \n} and tabs to four spaces, fold into a
 * {@code [Pasted text #N +X lines]} chip when the text exceeds 800 characters or
 * its newline count exceeds {@code clamp(rows - 10, 0, 2)}, and otherwise insert
 * the text verbatim. Runs the real {@link PromptPasteHandler} wiring with an
 * inline executor and a fake clipboard.
 */
class InputPanelBracketedPasteTest {

    private static final ImagePaste.ImageWithDimensions IMAGE =
        new ImagePaste.ImageWithDimensions("aW1n", "image/png",
            new PastedContent.ImageDimensions(4, 4, 4, 4));

    @Test
    void longPasteFoldsIntoOneChipCarryingTheExactText() {
        Fixture fixture = new Fixture();
        String payload = "x".repeat(801);

        fixture.paste(payload);

        assertEquals("[Pasted text #1]", fixture.panel.getText());
        assertEquals(payload, fixture.onlyContent().content());
        assertEquals(List.of(), fixture.actions.submissions);
    }

    @Test
    void multiLinePasteFoldsWithItsNewlineCount() {
        Fixture fixture = new Fixture();
        String payload = "one\ntwo\nthree\nfour";

        fixture.paste(payload);

        assertEquals("[Pasted text #1 +3 lines]", fixture.panel.getText());
        assertEquals(payload, fixture.onlyContent().content());
    }

    @Test
    void shortMultiLinePasteKeepsItsNewlinesInTheDraft() {
        // Headless rows = 24, so the cap is clamp(24 - 10, 0, 2) = 2 newlines.
        // 2.1.311 inserts such a paste verbatim; it must not collapse to spaces.
        Fixture fixture = new Fixture();

        fixture.paste("alpha\nbeta\ngamma");

        assertEquals("alpha\nbeta\ngamma", fixture.panel.getText());
        assertTrue(fixture.panel.getPastedContents().isEmpty());
        assertEquals(List.of(), fixture.actions.submissions);
    }

    @Test
    void shortPasteKeepsItsTrailingNewlineAndWhitespace() {
        Fixture fixture = new Fixture();

        fixture.paste("line  \n");

        assertEquals("line  \n", fixture.panel.getText());
    }

    @Test
    void pasteNormalizesCarriageReturnsAndTabsBeforeClassification() {
        Fixture fixture = new Fixture();

        fixture.paste("a\r\n\tb");

        assertEquals("a\n    b", fixture.panel.getText());
    }

    @Test
    void crLineEndingsCountTowardTheNewlineFold() {
        // tmux-style \r-only line endings count as newlines after normalization.
        Fixture fixture = new Fixture();

        fixture.paste("a\rb\rc\rd");

        assertEquals("[Pasted text #1 +3 lines]", fixture.panel.getText());
        assertEquals("a\nb\nc\nd", fixture.onlyContent().content());
    }

    @Test
    void pasteInsertsAtTheCaretWithoutDisturbingTheDraft() {
        Fixture fixture = new Fixture();
        fixture.panel.setText("before after");
        fixture.panel.setCaretOffsetForTest("before ".length());

        fixture.paste("x".repeat(900));

        assertEquals("before [Pasted text #1]after", fixture.panel.getText());
    }

    @Test
    void consecutivePastesGetIncreasingIdsAndKeepTheirOwnContent() {
        Fixture fixture = new Fixture();
        String first = "a".repeat(801);
        String second = "b".repeat(802);

        fixture.paste(first);
        fixture.paste(second);

        assertEquals("[Pasted text #1][Pasted text #2]", fixture.panel.getText());
        assertEquals(first, fixture.panel.getPastedContents().get(1).content());
        assertEquals(second, fixture.panel.getPastedContents().get(2).content());
    }

    @Test
    void emptyPasteProbesTheClipboardForAnImage() {
        // macOS Cmd+V of an image delivers an empty bracketed paste.
        Fixture fixture = new Fixture();
        fixture.clipboard.image = IMAGE;

        fixture.paste("");

        assertEquals("[Image #1]", fixture.panel.getText());
        PastedContent content = fixture.onlyContent();
        assertTrue(content.isImage());
        assertEquals("aW1n", content.content());
    }

    @Test
    void emptyPasteWithoutAClipboardImageLeavesTheDraftUnchanged() {
        Fixture fixture = new Fixture();
        fixture.panel.setText("draft");

        fixture.paste("");

        assertEquals("draft", fixture.panel.getText());
        assertTrue(fixture.panel.getPastedContents().isEmpty());
    }

    @Test
    void pastedImagePathBecomesAnImageChip() {
        Fixture fixture = new Fixture();
        fixture.clipboard.imageAtPath = IMAGE;

        fixture.paste("/tmp/shot.png");

        assertEquals("[Image #1]", fixture.panel.getText());
        assertTrue(fixture.onlyContent().isImage());
    }

    @Test
    void ctrlVPrefersTheClipboardImageOverItsText() {
        Fixture fixture = new Fixture();
        fixture.clipboard.image = IMAGE;
        fixture.clipboard.text = "ignored text";

        fixture.handler().handleClipboardPaste();

        assertEquals("[Image #1]", fixture.panel.getText());
    }

    @Test
    void ctrlVFallsBackToClipboardTextThroughTheSameClassification() {
        Fixture fixture = new Fixture();
        fixture.clipboard.text = "x".repeat(801);

        fixture.handler().handleClipboardPaste();

        assertEquals("[Pasted text #1]", fixture.panel.getText());
        assertEquals("x".repeat(801), fixture.onlyContent().content());
    }

    @Test
    void imageChipArmsALazySpaceForTheNextPrintableKey() {
        Fixture fixture = new Fixture();
        fixture.clipboard.image = IMAGE;

        fixture.paste("");
        fixture.panel.handleKeyForTest(new KeyStroke('x', false, false));

        assertEquals("[Image #1] x", fixture.panel.getText());
    }

    @Test
    void pasteCompletionClearsThePendingIndicator() {
        Fixture fixture = new Fixture();

        fixture.paste("short");

        assertFalse(fixture.panel.isPastingForTest());
    }

    private static final class Fixture {
        final FakeClipboard clipboard = new FakeClipboard();
        final RecordingActions actions = new RecordingActions();
        final InputPanel panel = new InputPanel(Runnable::run, clipboard);

        Fixture() {
            panel.setActions(actions);
            panel.setGuiInvoker(Runnable::run);
        }

        void paste(String text) {
            panel.handleKeyForTest(new PasteKeyStroke(text));
        }

        PromptPasteHandler handler() {
            return panel.pasteHandlerForTest();
        }

        PastedContent onlyContent() {
            Map<Integer, PastedContent> contents = panel.getPastedContents();
            assertEquals(1, contents.size(), () -> "contents=" + contents);
            return contents.values().iterator().next();
        }
    }

    private static final class FakeClipboard implements PromptPasteHandler.Clipboard {
        ImagePaste.ImageWithDimensions image;
        String text;
        ImagePaste.ImageWithDimensions imageAtPath;

        @Override public ImagePaste.ImageWithDimensions image() { return image; }
        @Override public String text() { return text; }
        @Override public ImagePaste.ImageWithDimensions imageAtPath(String pasted) {
            return imageAtPath;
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
