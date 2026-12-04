package com.claudecode.ui.lanterna.transcript;

import java.util.function.Function;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Cell-boundary rules for wide (CJK) glyphs when a selection is turned into
 * text. Every expectation below is a recorded observation from the 2.1.236
 * bundle: a wide glyph owns its leading cell plus the padding cell to its right,
 * a selection edge on the leading cell includes the whole glyph, and an edge on
 * the padding owns no character.
 */
class SelectionWideCharBoundaryTest {

    private static final String ROW = "0123456789\u4e2d\u6587";

    private static final Function<Integer, String> ROWS = row -> row == 0 ? ROW : "";

    private static String copy(int startCell, int endCell) {
        Selection sel = new Selection();
        sel.startSelection(startCell, 0);
        sel.updateSelection(endCell, 0);
        return sel.getSelectedText(ROWS);
    }

    @Test
    void aSelectionEndingOnAWideGlyphLeadingCellIncludesTheWholeGlyph() {

        assertEquals("89\u4e2d", copy(8, 10),
            "ending on 中's leading cell must include the whole glyph");

        assertEquals("9\u4e2d", copy(9, 10));
    }

    @Test
    void aSelectionEndingOnAWideGlyphPaddingCellAlsoIncludesIt() {

        assertEquals("89\u4e2d", copy(8, 11));
        assertEquals("9\u4e2d", copy(9, 11),
            "the padding cell belongs to 中, so the glyph is included once");
    }

    @Test
    void aSelectionStartingOnAWideGlyphPaddingCellExcludesIt() {

        assertEquals("\u6587", copy(11, 12),
            "a start on 中's padding cell must skip 中 entirely");
    }

    @Test
    void selectingBothCellsOfAWideGlyphYieldsItExactlyOnce() {
        assertEquals("\u4e2d", copy(10, 11));
        assertEquals("\u6587", copy(12, 13));
    }

    @Test
    void aSelectionCrossingTwoWideGlyphsKeepsBoth() {

        assertEquals("\u4e2d\u6587", copy(10, 12));
        assertEquals("\u4e2d\u6587", copy(10, 13));
    }

    @Test
    void pureAsciiRowsAreUnaffected() {
        assertEquals("0123456789", copy(0, 9));
        assertEquals("89", copy(8, 9));
    }
}