package com.claudecode.session;

import com.claudecode.core.io.ByteArrays;
import com.claudecode.core.io.FileUtils;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.StringReader;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/**
 * How far an append-only transcript has been read, and the evidence needed to
 * tell whether the file it was read from has since only grown.
 *
 * @param fileKey the identity of the file version read
 * @param size its size when read
 * @param modified its modification time when read
 * @param parsedBytes the length of the prefix made of complete lines
 * @param parsedLines how many lines that prefix holds
 * @param prefixTail the last bytes of that prefix, the append check
 */
record AppendCursor(Object fileKey, long size, FileTime modified,
        long parsedBytes, long parsedLines, byte[] prefixTail) {

    /** Bytes before the parsed offset that must be unchanged for an append. */
    static final int TAIL_CHECK_BYTES = 4096;

    /** Nothing read yet. */
    static final AppendCursor START = new AppendCursor(null, 0, null, 0, 0, new byte[0]);

    /**
     * The lines written since one read.
     *
     * @param restarted whether the file was read from its start because it is
     *     not the previous version with lines appended; whatever was derived
     *     from earlier lines no longer applies
     * @param settledLines complete lines, which advance the cursor
     * @param firstSettledLine the 1-based file line number of the first one
     * @param unfinishedLines the unterminated last line, if any; never settled
     * @param firstUnfinishedLine the 1-based file line number of that line
     * @param cursor where the next read continues
     */
    record Appended(boolean restarted, List<String> settledLines, long firstSettledLine,
            List<String> unfinishedLines, long firstUnfinishedLine, AppendCursor cursor) {
    }

    /**
     * The lines of the file behind {@code channel} after {@code previous}, or
     * all of its lines when it is not {@code previous}'s file with lines
     * appended.
     *
     * @param previous the cursor of the last read, or {@code null} for none
     * @throws java.nio.charset.CharacterCodingException on malformed UTF-8,
     *     as {@code Files.readAllLines} fails
     */
    static Appended read(AppendCursor previous, FileChannel channel,
            BasicFileAttributes attributes) throws IOException {
        boolean continued = previous != null && previous.continuesInto(attributes, channel);
        return (continued ? previous : START).advance(channel, attributes, !continued);
    }

    /** Whether this cursor was taken at exactly the file version described. */
    boolean describes(BasicFileAttributes attributes) {
        return Objects.equals(fileKey, identity(attributes))
            && size == attributes.size()
            && Objects.equals(modified, attributes.lastModifiedTime());
    }

    private boolean continuesInto(BasicFileAttributes attributes, FileChannel channel)
            throws IOException {
        if (fileKey == null || !fileKey.equals(identity(attributes))) return false;
        if (attributes.size() < parsedBytes) return false;
        ByteBuffer current = ByteBuffer.allocate(prefixTail.length);
        FileUtils.readFully(channel, current, parsedBytes - prefixTail.length);
        return Arrays.equals(current.array(), prefixTail);
    }

    private Appended advance(FileChannel channel, BasicFileAttributes attributes,
            boolean restarted) throws IOException {
        long fileSize = attributes.size();
        int appended = Math.toIntExact(fileSize - parsedBytes);
        ByteBuffer bytes = ByteBuffer.allocate(appended);
        FileUtils.readFully(channel, bytes, parsedBytes);
        byte[] raw = bytes.array();
        int complete = ByteArrays.lastIndexOf(raw, (byte) '\n') + 1;

        List<String> settled = lines(raw, 0, complete);
        List<String> unfinished = lines(raw, complete, raw.length);
        long nextLines = parsedLines + settled.size();
        byte[] tail = complete == 0 ? prefixTail : tailOf(prefixTail, raw, complete);
        AppendCursor next = new AppendCursor(identity(attributes), fileSize,
            attributes.lastModifiedTime(), parsedBytes + complete, nextLines, tail);
        return new Appended(restarted, settled, parsedLines + 1,
            unfinished, nextLines + 1, next);
    }

    private static byte[] tailOf(byte[] previousTail, byte[] raw, int complete) {
        if (complete >= TAIL_CHECK_BYTES) {
            return Arrays.copyOfRange(raw, complete - TAIL_CHECK_BYTES, complete);
        }
        int kept = Math.min(previousTail.length, TAIL_CHECK_BYTES - complete);
        byte[] tail = new byte[kept + complete];
        System.arraycopy(previousTail, previousTail.length - kept, tail, 0, kept);
        System.arraycopy(raw, 0, tail, kept, complete);
        return tail;
    }

    // The Windows provider can omit fileKey. In that case use birth time
    // together with the byte-for-byte prefix tail check in continuesInto.
    private static Object identity(BasicFileAttributes attributes) {
        Object key = attributes.fileKey();
        return key != null ? key : attributes.creationTime();
    }

    private static List<String> lines(byte[] raw, int from, int to) throws IOException {
        if (from == to) return List.of();
        String text = StandardCharsets.UTF_8.newDecoder()
            .decode(ByteBuffer.wrap(raw, from, to - from))
            .toString();
        try (BufferedReader reader = new BufferedReader(new StringReader(text))) {
            return reader.lines().toList();
        }
    }
}
