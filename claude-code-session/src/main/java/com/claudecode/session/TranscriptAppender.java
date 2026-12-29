package com.claudecode.session;

import com.claudecode.core.annotation.Explanation;
import com.claudecode.core.io.FileUtils;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.NoSuchFileException;
import java.nio.file.NotDirectoryException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.locks.ReentrantLock;

/** Appends single JSONL records to transcript files without splicing concurrent writers. */
final class TranscriptAppender {

    @Explanation("""
        The original runs appends on Node's single-threaded event loop, which serializes them \
        implicitly; this port appends from virtual threads and needs an explicit per-file lock.""")
    private static final ConcurrentMap<Path, ReentrantLock> LOCKS = new ConcurrentHashMap<>();

    private TranscriptAppender() {
        // utility class
    }

    /** Appends one record, creating the file (but not its parent directories) when absent. */
    static void append(Path file, String line) throws IOException {
        writeLocked(file, line, true);
    }

    /**
     * Appends one record to a transcript that already exists and is non-empty.
     *
     * @return {@code false} when the file is absent or empty, matching the original's probe-then-
     *     append contract for locating a session across candidate project directories
     */
    static boolean appendToExisting(Path file, String line) throws IOException {
        return writeLocked(file, line, false);
    }

    private static boolean writeLocked(Path file, String line, boolean create) throws IOException {
        ReentrantLock lock = LOCKS.computeIfAbsent(lockKey(file), _ -> new ReentrantLock());
        lock.lock();
        try {
            return writeWholeRecord(file, line, create);
        } finally {
            lock.unlock();
        }
    }

    private static boolean writeWholeRecord(Path file, String line, boolean create)
            throws IOException {
        if (create) {
            try (FileChannel channel = FileChannel.open(file, StandardOpenOption.CREATE,
                    StandardOpenOption.WRITE, StandardOpenOption.APPEND)) {
                if (channel.size() == 0) FileUtils.trySetOwnerOnlyPermissions(file);
                drain(channel, ByteBuffer.wrap(line.getBytes(StandardCharsets.UTF_8)), file);
                return true;
            }
        }
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.WRITE,
                StandardOpenOption.APPEND)) {
            if (channel.size() <= 0) return false;
            drain(channel, ByteBuffer.wrap(line.getBytes(StandardCharsets.UTF_8)), file);
            return true;
        } catch (NoSuchFileException | NotDirectoryException _) {
            // A transcript that is not there is simply not this candidate directory's session.
            return false;
        }
    }

    private static void drain(FileChannel channel, ByteBuffer buffer, Path file)
            throws IOException {
        while (buffer.hasRemaining()) {
            if (channel.write(buffer) <= 0) {
                throw new IOException("Zero-progress short write appending to " + file
                    + " with " + buffer.remaining() + " bytes remaining");
            }
        }
    }

    private static Path lockKey(Path file) {
        return file.toAbsolutePath().normalize();
    }
}
