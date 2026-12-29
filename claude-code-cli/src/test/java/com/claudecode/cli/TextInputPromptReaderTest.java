package com.claudecode.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;

class TextInputPromptReaderTest {

    @Test
    void ttyLeavesTheArgvPromptUntouched() throws Exception {
        TextInputPromptReader.Result result = TextInputPromptReader.resolve(
            "ARGV", new ByteArrayInputStream("IGNORED".getBytes(StandardCharsets.UTF_8)),
            true, Duration.ofMillis(20));

        assertEquals("ARGV", result.prompt());
        assertFalse(result.timedOut());
    }

    @Test
    void eofWithoutBytesDoesNotCountAsTheThreeSecondTimeout() throws Exception {
        TextInputPromptReader.Result result = TextInputPromptReader.resolve(
            "ARGV", InputStream.nullInputStream(), false, Duration.ofMillis(20));

        assertEquals("ARGV", result.prompt());
        assertFalse(result.timedOut());
    }

    @Test
    void stripsOnlyTheLeadingByteOrderMarkForTextAndStreamJson() throws Exception {
        for (var charset : List.of(StandardCharsets.UTF_8, StandardCharsets.UTF_16LE,
                StandardCharsets.UTF_16BE)) {
            String body = "中文 🌏\r\n内部\uFEFF标记";
            byte[] bytes = ("\uFEFF" + body).getBytes(charset);
            var result = TextInputPromptReader.resolve("ARGV", new ByteArrayInputStream(bytes),
                false, Duration.ofSeconds(1));
            assertEquals("ARGV\n" + body, result.prompt());
            try (var reader = TextInputPromptReader.openReader(new ByteArrayInputStream(bytes))) {
                assertEquals("中文 🌏", reader.readLine());
                assertEquals("内部\uFEFF标记", reader.readLine());
            }
        }
    }

    @Test
    void keepsUtf8CharactersSharingAPrefixWithTheBom() throws Exception {
        String body = "ＡＢＣ";
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        var result = TextInputPromptReader.resolve("", new ByteArrayInputStream(bytes), false,
            Duration.ofSeconds(1));
        assertEquals(body, result.prompt());
    }

    @Test
    void inheritedOpenPipeTimesOutWhenNoByteEverArrives() throws Exception {
        try (PipedInputStream idlePipe = new PipedInputStream();
             PipedOutputStream _ = new PipedOutputStream(idlePipe)) {
            TextInputPromptReader.Result result = TextInputPromptReader.resolve(
                "ARGV", idlePipe, false, Duration.ofMillis(20));

            assertEquals("ARGV", result.prompt());
            assertTrue(result.timedOut());
        }
    }
}
