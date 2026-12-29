package com.claudecode.ui.lanterna.repl;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

class WindowsConsoleInputTest {
    @Test
    void altReleaseCommitsASurrogatePairAcrossBatchesWithoutDuplicatingKeyUp() {
        StringBuilder text = new StringBuilder();
        var key = new WindowsConsoleInput.KeyEvent();
        key.character = '中';
        key.keyDown = true;
        WindowsConsoleInput.appendKey(key, text);
        key.keyDown = false;
        WindowsConsoleInput.appendKey(key, text);
        key.virtualKeyCode = 0x12;
        key.character = '\ud83d';
        WindowsConsoleInput.appendKey(key, text);
        assertEquals("中", drain(text));
        assertFalse(WindowsConsoleInput.encodeComplete(text).hasRemaining());
        key.character = '\ude42';
        WindowsConsoleInput.appendKey(key, text);
        assertEquals("🙂", drain(text));
        assertEquals(0, text.length());
    }

    @Test
    void wheelDeltaIsSignedAndButtonReleaseUsesTheSgrReleaseTerminator() {
        var event = new WindowsConsoleInput.MouseEvent();
        StringBuilder text = new StringBuilder();
        event.position.x = 3;
        event.position.y = 7;
        event.eventFlags = 4;
        event.buttonState = 120 << 16;
        WindowsConsoleInput.appendMouse(event, text);
        event.buttonState = -120 << 16;
        WindowsConsoleInput.appendMouse(event, text);
        event.eventFlags = 0;
        event.buttonState = 1;
        WindowsConsoleInput.appendMouse(event, text);
        event.buttonState = 0;
        WindowsConsoleInput.appendMouse(event, text);
        assertEquals("\033[<64;4;8M\033[<65;4;8M\033[<0;4;8M\033[<0;4;8m", text.toString());
    }

    private String drain(StringBuilder text) {
        return StandardCharsets.UTF_8.decode(WindowsConsoleInput.encodeComplete(text)).toString();
    }
}
