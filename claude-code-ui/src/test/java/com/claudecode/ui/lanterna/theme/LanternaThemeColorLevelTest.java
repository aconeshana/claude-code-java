package com.claudecode.ui.lanterna.theme;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Map;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.Test;

class LanternaThemeColorLevelTest {

    private static final Map<String, String> XTERM = Map.of("TERM", "xterm-256color", "COLORTERM", "truecolor");

    private static int level(Map<String, String> overlay, Map<String, String> process) {
        UnaryOperator<String> overlayEnv = overlay::get;
        UnaryOperator<String> processEnv = process::get;
        return LanternaTheme.resolveChalkLevel(overlayEnv, processEnv);
    }

    @Test
    void numericForceColorWinsOverEverythingElse() {
        assertEquals(0, level(Map.of("FORCE_COLOR", "0", "CLAUDE_CODE_FORCE_TRUECOLOR", "1"), XTERM));
        assertEquals(3, level(Map.of("FORCE_COLOR", "3", "NO_COLOR", ""), Map.of("TERM", "dumb")));
    }

    @Test
    void invalidOrOutOfRangeForceColorIsIgnored() {
        assertEquals(2, level(Map.of("FORCE_COLOR", "4"), XTERM));
        assertEquals(0, level(Map.of("FORCE_COLOR", "yes", "NO_COLOR", ""), XTERM));
    }

    @Test
    void noColorBeatsForcedTruecolor() {
        assertEquals(0, level(Map.of("NO_COLOR", "", "CLAUDE_CODE_FORCE_TRUECOLOR", "1"), XTERM));
    }

    @Test
    void forcedTruecolorRequiresTheLiteralOne() {
        assertEquals(3, level(Map.of("CLAUDE_CODE_FORCE_TRUECOLOR", "1"), Map.of("TERM", "dumb")));
        assertEquals(2, level(Map.of("CLAUDE_CODE_FORCE_TRUECOLOR", "true"), XTERM));
    }

    @Test
    void dumbOrAbsentTerminalIdentityIsLevelOne() {
        assertEquals(1, level(Map.of(), Map.of("TERM", "dumb", "COLORTERM", "truecolor")));
        assertEquals(1, level(Map.of(), Map.of()));
        assertEquals(2, level(Map.of(), Map.of("TERM_PROGRAM", "iTerm.app")));
    }

    @Test
    void terminalIdentityIsNotReadFromTheOverlay() {
        assertEquals(1, level(Map.of("TERM", "xterm-256color"), Map.of()));
    }

    @Test
    void normalTerminalStaysAtLevelTwoEvenWhenItAdvertisesTruecolor() {
        assertEquals(2, level(Map.of(), XTERM));
    }

    @Test
    void ansi256QuantizationRoundsToTheNearestCubeSample() {
        assertEquals(174, LanternaTheme.rgbToAnsi256(215, 119, 87));
        assertEquals(168, LanternaTheme.rgbToAnsi256(219, 39, 119));
    }

    @Test
    void ansi256GrayscaleUsesTheGrayRampWithCubeEndpoints() {
        assertEquals(16, LanternaTheme.rgbToAnsi256(7, 7, 7));
        assertEquals(231, LanternaTheme.rgbToAnsi256(249, 249, 249));
        assertEquals(244, LanternaTheme.rgbToAnsi256(128, 128, 128));
    }
}
