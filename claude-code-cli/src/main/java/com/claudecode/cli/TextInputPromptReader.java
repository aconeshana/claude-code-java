package com.claudecode.cli;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PushbackInputStream;
import java.io.StringWriter;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Resolves the one-shot text prompt supplied to print mode.
 *
 * <ul>
 *   <li>reads non-TTY text stdin and
 *       appends it to the positional prompt with one separator newline.</li>
 *   <li>waits up to three
 *       seconds for the first byte, then waits unconditionally for EOF once a
 *       producer has started writing.</li>
 * </ul>
 */
final class TextInputPromptReader {

    record Result(String prompt, boolean timedOut) {}

    private TextInputPromptReader() {}

    /** Decode redirected text and SDK input identically, including Windows PowerShell files. */
    static BufferedReader openReader(InputStream stdin) throws IOException {
        return openReader(stdin, stdin.read());
    }

    private static BufferedReader openReader(InputStream stdin, int firstByte) throws IOException {
        PushbackInputStream input = new PushbackInputStream(stdin, 3);
        if (firstByte >= 0) input.unread(firstByte);
        Charset charset = StandardCharsets.UTF_8;
        // Only probe a possible BOM. A live SDK sender may be waiting for a response.
        if (firstByte == 0xef || firstByte == 0xff || firstByte == 0xfe) {
            byte[] prefix = input.readNBytes(firstByte == 0xef ? 3 : 2);
            if (Arrays.equals(prefix, "\uFEFF".getBytes(StandardCharsets.UTF_16LE))) {
                charset = StandardCharsets.UTF_16LE;
            } else if (Arrays.equals(prefix, "\uFEFF".getBytes(StandardCharsets.UTF_16BE))) {
                charset = StandardCharsets.UTF_16BE;
            } else if (!Arrays.equals(prefix, "\uFEFF".getBytes(StandardCharsets.UTF_8))) {
                input.unread(prefix);
            }
        }
        return new BufferedReader(new InputStreamReader(input, charset));
    }

    static Result resolve(String argvPrompt, InputStream stdin, boolean stdinIsTty,
                          Duration firstByteTimeout) throws IOException {
        String prompt = argvPrompt == null ? "" : argvPrompt;
        if (stdinIsTty) return new Result(prompt, false);

        FutureTask<Integer> firstByteRead = new FutureTask<>(stdin::read);
        Thread.ofVirtual().name("claude-stdin-text-peek").start(firstByteRead);

        final int firstByte;
        try {
            firstByte = firstByteRead.get(
                Math.max(0L, firstByteTimeout.toMillis()), TimeUnit.MILLISECONDS);
        } catch (TimeoutException _) {
            firstByteRead.cancel(true);
            return new Result(prompt, true);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while reading stdin", e);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof IOException io) throw io;
            throw new IOException("Failed to read stdin", cause);
        }

        if (firstByte < 0) return new Result(prompt, false);

        StringWriter text = new StringWriter();
        openReader(stdin, firstByte).transferTo(text);
        String stdinText = text.toString();
        if (prompt.isEmpty()) return new Result(stdinText, false);
        if (stdinText.isEmpty()) return new Result(prompt, false);
        return new Result(prompt + "\n" + stdinText, false);
    }
}
