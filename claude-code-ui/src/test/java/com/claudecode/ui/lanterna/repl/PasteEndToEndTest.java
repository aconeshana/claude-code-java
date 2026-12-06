package com.claudecode.ui.lanterna.repl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.claudecode.core.message.PastedContent;
import com.claudecode.ui.lanterna.input.InputPanel;
import com.googlecode.lanterna.input.KeyStroke;
import com.googlecode.lanterna.input.PasteKeyStroke;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.locks.LockSupport;
import org.apache.commons.lang3.Strings;
import org.junit.jupiter.api.Test;

/**
 * End-to-end bracketed paste: bytes enter {@link EscapeSequenceInputStream},
 * flow through {@link FastTerminalInputDecoder}, are handed to
 * {@link InputPanel#handleKeyForTest}, and the final chip + content are
 * asserted. Covers the split-across-reads scenario that caused the original
 * prompt.txt truncation bug.
 */
class PasteEndToEndTest {

    /**
     * A large paste arriving in two byte chunks (simulating a split TCP/PTY
     * read) must produce exactly one chip whose stored content equals the
     * original payload verbatim.
     */
    @Test
    void largePasteSplitAcrossReadsProducesOneChipWithExactContent() throws Exception {
        String payload = "prompt line ".repeat(70); // 840 chars → folds into chip
        byte[] raw = bracketedPaste(payload);
        int split = raw.length / 2;

        PipedInputStream source = new PipedInputStream(16384);
        PipedOutputStream writer = new PipedOutputStream(source);
        EscapeSequenceInputStream framed =
            new EscapeSequenceInputStream(source, Duration.ofSeconds(2));
        FastTerminalInputDecoder decoder =
            new FastTerminalInputDecoder(framed, StandardCharsets.UTF_8);

        try {
            // first half arrives — decoder must not emit yet
            writer.write(raw, 0, split);
            writer.flush();
            assertNull(decoder.pollInput(), "partial paste must not leak any keystrokes");

            // second half arrives — decoder emits the complete PasteKeyStroke
            writer.write(raw, split, raw.length - split);
            writer.flush();

            KeyStroke key = awaitKey(decoder, Duration.ofMillis(500));
            PasteKeyStroke paste = assertInstanceOf(PasteKeyStroke.class, key,
                "bracketed paste must decode as PasteKeyStroke, not " + key);
            assertEquals(payload, paste.getPastedText(), "decoded paste text must equal payload");
            assertNull(decoder.pollInput(), "no extra keystrokes must follow");

            // feed the PasteKeyStroke into InputPanel (synchronous executor + no GUI)
            InputPanel panel = new InputPanel("default");
            panel.setGuiInvoker(Runnable::run);
            panel.handleKeyForTest(paste);
            awaitPasteComplete(panel, Duration.ofMillis(500));

            // large paste folds into a chip
            String text = panel.getText();
            assertTrue(Strings.CS.startsWith(text, "[Pasted text #1"),
                () -> "expected chip but got: " + text);

            Map<Integer, PastedContent> contents = panel.getPastedContents();
            assertEquals(1, contents.size(), () -> "expected 1 pasted content, got " + contents);
            assertEquals(payload, contents.get(1).content(),
                "stored content must equal original payload");
        } finally {
            framed.close();
            writer.close();
        }
    }

    /**
     * A short multi-line paste (≤ 2 newlines on a 24-row terminal) split
     * across two byte chunks must arrive verbatim in the draft, with newlines
     * intact (regression guard for the replace('\\n',' ') bug).
     */
    @Test
    void shortMultiLinePasteSplitAcrossReadsArrivesVerbatim() throws Exception {
        String payload = "alpha\nbeta\ngamma"; // 2 newlines → within fold threshold
        byte[] raw = bracketedPaste(payload);
        int split = raw.length / 2;

        PipedInputStream source = new PipedInputStream(4096);
        PipedOutputStream writer = new PipedOutputStream(source);
        EscapeSequenceInputStream framed =
            new EscapeSequenceInputStream(source, Duration.ofSeconds(2));
        FastTerminalInputDecoder decoder =
            new FastTerminalInputDecoder(framed, StandardCharsets.UTF_8);

        try {
            writer.write(raw, 0, split);
            writer.flush();
            assertNull(decoder.pollInput());

            writer.write(raw, split, raw.length - split);
            writer.flush();

            KeyStroke key = awaitKey(decoder, Duration.ofMillis(500));
            PasteKeyStroke paste = assertInstanceOf(PasteKeyStroke.class, key);
            assertEquals(payload, paste.getPastedText());

            InputPanel panel = new InputPanel("default");
            panel.setGuiInvoker(Runnable::run);
            panel.handleKeyForTest(paste);
            awaitPasteComplete(panel, Duration.ofMillis(500));

            assertEquals(payload, panel.getText(),
                "short multi-line paste must be inserted verbatim with newlines");
            assertTrue(panel.getPastedContents().isEmpty(),
                "short paste must not produce a chip");
        } finally {
            framed.close();
            writer.close();
        }
    }

    /**
     * Simulates the original prompt.txt scenario: a 1 822-byte paste split
     * at an arbitrary mid-sequence offset. After both chunks are delivered,
     * one chip is produced and the content round-trips byte-exact.
     */
    @Test
    void promptFileSizedPasteSplitAtMidSequenceRoundTrips() throws Exception {
        // Build a payload close to the real prompt.txt size (1822 bytes UTF-8)
        StringBuilder sb = new StringBuilder();
        int line = 0;
        while (sb.length() < 1822) {
            sb.append("line ").append(++line).append(": task action description\n");
        }
        String payload = sb.toString();
        byte[] raw = bracketedPaste(payload);

        // Split mid-way into the ESC[200~ header to maximally stress the framer
        int split = 4; // after "\033[20" — still inside the start bracket

        PipedInputStream source = new PipedInputStream(32768);
        PipedOutputStream writer = new PipedOutputStream(source);
        EscapeSequenceInputStream framed =
            new EscapeSequenceInputStream(source, Duration.ofSeconds(2));
        FastTerminalInputDecoder decoder =
            new FastTerminalInputDecoder(framed, StandardCharsets.UTF_8);

        try {
            writer.write(raw, 0, split);
            writer.flush();
            assertNull(decoder.pollInput(), "partial bracket header must not leak");

            writer.write(raw, split, raw.length - split);
            writer.flush();

            KeyStroke key = awaitKey(decoder, Duration.ofMillis(500));
            PasteKeyStroke paste = assertInstanceOf(PasteKeyStroke.class, key);
            assertEquals(payload, paste.getPastedText(), "payload must survive split");

            InputPanel panel = new InputPanel("default");
            panel.setGuiInvoker(Runnable::run);
            panel.handleKeyForTest(paste);
            awaitPasteComplete(panel, Duration.ofMillis(500));

            Map<Integer, PastedContent> contents = panel.getPastedContents();
            assertEquals(1, contents.size());
            assertEquals(payload, contents.get(1).content(),
                "stored content must be byte-exact round-trip");
        } finally {
            framed.close();
            writer.close();
        }
    }

    // ── helpers ───────────────────────────────────────────────────────────────

    private static byte[] bracketedPaste(String payload) {
        String bracketed = "\033[200~" + payload + "\033[201~";
        return bracketed.getBytes(StandardCharsets.UTF_8);
    }

    /** Spins until {@link InputPanel#isPastingForTest()} returns false or deadline passes. */
    private static void awaitPasteComplete(InputPanel panel, Duration timeout) {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (panel.isPastingForTest() && System.nanoTime() < deadline) {
            LockSupport.parkNanos(Duration.ofMillis(1).toNanos());
        }
        assertFalse(panel.isPastingForTest(),
            () -> "paste did not complete within " + timeout);
    }

    private static KeyStroke awaitKey(FastTerminalInputDecoder decoder, Duration timeout)
            throws Exception {
        long deadline = System.nanoTime() + timeout.toNanos();
        KeyStroke key;
        while ((key = decoder.pollInput()) == null && System.nanoTime() < deadline) {
            LockSupport.parkNanos(Duration.ofMillis(1).toNanos());
        }
        assertTrue(key != null, () -> "no key decoded within " + timeout);
        return key;
    }
}
