package com.claudecode.session;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import org.apache.commons.lang3.Strings;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Performance baseline and regression tests for {@link SessionManager#reAppendSessionMetadata}. */
class SessionMetadataReAppendPerformanceTest {

    @Test
    void reAppendSessionMetadataLargeTranscriptStaysWithinLatencyBaseline(@TempDir Path tempDir)
            throws Exception {
        Path configHome = tempDir.resolve("claude-home");
        Path workDir = Files.createDirectories(tempDir.resolve("workspace"));
        SessionManager manager = new SessionManager(configHome, workDir.toString());
        String sessionId = manager.createSession();
        Path transcript = manager.getSessionFile(sessionId);
        Files.createDirectories(transcript.getParent());

        writeLargeTranscriptWithMetadataAtHead(transcript, sessionId, workDir.toString(), 4_500);
        long sizeBytes = Files.size(transcript);
        assertTrue(sizeBytes > 25L * 1024L * 1024L,
            "fixture must exceed 25 MB to represent a long session, got " + sizeBytes + " bytes");

        // Warm up Jackson / file page cache once on a tiny session so JVM classloading is excluded.
        String warmupId = manager.createSession();
        Path warmupFile = manager.getSessionFile(warmupId);
        Files.writeString(warmupFile,
            "{\"type\":\"custom-title\",\"customTitle\":\"warmup\",\"sessionId\":\"" + warmupId + "\"}\n",
            StandardCharsets.UTF_8);
        manager.reAppendSessionMetadata(warmupId);

        long startNanos = System.nanoTime();
        SessionManager.MetadataScanStats stats = manager.reAppendSessionMetadataWithStats(sessionId);
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);

        // Deterministically verify that all 9,001 conversation rows were skipped at the raw UTF-8
        // byte level and only the 9 real metadata entries underwent JSON DOM parsing.
        assertEquals(9, stats.parsedLines(),
            "only the 9 real metadata entries may undergo JSON DOM parsing");
        assertEquals(9_001, stats.skippedLines(),
            "all conversation rows must be skipped without UTF-8 decoding or DOM parsing");

        // Verify metadata correctness: real head metadata must be re-appended at EOF, and
        // misleading JSON fragments inside assistant message text must NOT override real entries.
        assertEquals("Real Title", manager.readCustomTitle(sessionId));
        assertEquals("lead", manager.readAgentName(sessionId));
        assertEquals("blue", manager.readAgentColor(sessionId));
        assertEquals("parent-origin", manager.readParentSessionId(sessionId));
        assertEquals("branch", manager.readParentRelation(sessionId));

        // Tail 4 KB must contain all 9 re-appended metadata entries.
        byte[] allBytes = Files.readAllBytes(transcript);
        String tail = new String(
            allBytes, Math.max(0, allBytes.length - 4096),
            Math.min(allBytes.length, 4096), StandardCharsets.UTF_8);
        assertTrue(Strings.CS.contains(tail, "\"type\":\"custom-title\""), "custom-title at tail");
        assertTrue(Strings.CS.contains(tail, "\"tag\":\"perf-tag\""), "tag at tail");
        assertTrue(Strings.CS.contains(tail, "\"mode\":\"plan\""), "mode at tail");
        assertTrue(Strings.CS.contains(tail, "\"type\":\"last-prompt\""), "last-prompt at tail");
        assertTrue(Strings.CS.contains(tail, "\"type\":\"agent-name\""), "agent-name at tail");
        assertTrue(Strings.CS.contains(tail, "\"type\":\"agent-color\""), "agent-color at tail");
        assertTrue(Strings.CS.contains(tail, "\"type\":\"agent-setting\""), "agent-setting at tail");
        assertTrue(Strings.CS.contains(tail, "\"type\":\"worktree-state\""), "worktree-state at tail");
        assertTrue(Strings.CS.contains(tail, "\"type\":\"parent-session\""), "parent-session at tail");

        // Keep a generous wall-clock guardrail tolerant of parallel CI runner contention;
        // the deterministic zero-DOM-parse invariant is locked above by MetadataScanStats.
        assertTrue(elapsedMs < 1_000L,
            "reAppendSessionMetadata on a " + (sizeBytes / (1024 * 1024))
                + " MB transcript must stay well under full-DOM-parse latency (budget < 1000ms, took "
                + elapsedMs + "ms)");
    }

    @Test
    void reAppendSessionMetadataHandlesBomReorderedKeysLongLinesAndCrlf(@TempDir Path tempDir)
            throws Exception {
        Path configHome = tempDir.resolve("claude-home");
        Path workDir = Files.createDirectories(tempDir.resolve("workspace"));
        SessionManager manager = new SessionManager(configHome, workDir.toString());
        String sessionId = manager.createSession();
        Path transcript = manager.getSessionFile(sessionId);
        Files.createDirectories(transcript.getParent());

        // > 300 KB assistant line crosses the 256 KB streaming chunk boundary, preceded by UTF-8 BOM
        // and reordered JSON keys, followed by CRLF and a final line without trailing newline.
        String hugePayload = "z".repeat(310_000);
        String content = "\uFEFF"
            + "{\"sessionId\":\"" + sessionId + "\", \"type\" : \"custom-title\", \"customTitle\":\"BOM Title\"}\r\n"
            + "{\"type\":\"assistant\",\"uuid\":\"huge-1\",\"sessionId\":\"" + sessionId
            + "\",\"message\":{\"role\":\"assistant\",\"content\":[{\"type\":\"text\",\"text\":\""
            + hugePayload + "\"}]}}\r\n"
            + "{\"uuid\":\"reordered-asst\",\"type\":\"assistant\",\"nested\":{\"type\":\"custom-title\","
            + "\"customTitle\":\"Nested Fake\"}}\r\n"
            + "{\"sessionId\":\"" + sessionId + "\",\"type\":\"agent-name\",\"agentName\":\"scout\"}";
        Files.writeString(transcript, content, StandardCharsets.UTF_8);

        manager.reAppendSessionMetadata(sessionId);

        assertEquals("BOM Title", manager.readCustomTitle(sessionId));
        assertEquals("scout", manager.readAgentName(sessionId));
    }

    private static void writeLargeTranscriptWithMetadataAtHead(
            Path file, String sessionId, String cwd, int turns) throws IOException {
        String escapedCwd = cwd.replace("\\", "\\\\");
        StringBuilder blocks = new StringBuilder(6_200);
        blocks.append('[');
        for (int i = 0; i < 24; i++) {
            if (i > 0) blocks.append(',');
            blocks.append("{\"type\":\"text\",\"text\":\"block-")
                .append(i)
                .append(": ")
                .repeat("0123456789abcdef", 14)
                .append("\"}");
        }
        blocks.append(']');
        String contentBlocks = blocks.toString();

        try (BufferedWriter writer = Files.newBufferedWriter(file, StandardCharsets.UTF_8)) {
            writer.write("{\"type\":\"custom-title\",\"customTitle\":\"Real Title\",\"sessionId\":\""
                + sessionId + "\"}\n");
            writer.write("{\"type\":\"tag\",\"tag\":\"perf-tag\",\"sessionId\":\"" + sessionId + "\"}\n");
            writer.write("{\"type\":\"agent-name\",\"agentName\":\"lead\",\"sessionId\":\"" + sessionId + "\"}\n");
            writer.write("{\"type\":\"agent-color\",\"agentColor\":\"blue\",\"sessionId\":\"" + sessionId + "\"}\n");
            writer.write("{\"type\":\"agent-setting\",\"agentSetting\":\"reviewer\",\"sessionId\":\""
                + sessionId + "\"}\n");
            writer.write("{\"type\":\"mode\",\"mode\":\"plan\",\"sessionId\":\"" + sessionId + "\"}\n");
            writer.write("{\"type\":\"worktree-state\",\"worktreeSession\":{\"path\":\"/tmp/wt\"},\"sessionId\":\""
                + sessionId + "\"}\n");
            writer.write("{\"type\":\"parent-session\",\"parentSessionId\":\"parent-origin\","
                + "\"relation\":\"branch\",\"sessionId\":\"" + sessionId + "\"}\n");
            writer.write("{\"type\":\"last-prompt\",\"lastPrompt\":\"head prompt\",\"sessionId\":\""
                + sessionId + "\"}\n");

            // Include one assistant row whose text mentions a fake custom-title fragment to prove
            // pre-filtering still validates the real top-level "type" field via Jackson.
            writer.write("{\"type\":\"assistant\",\"uuid\":\"fake-meta-mention\",\"sessionId\":\"" + sessionId
                + "\",\"message\":{\"role\":\"assistant\",\"content\":[{\"type\":\"text\","
                + "\"text\":\"example {\\\"type\\\":\\\"custom-title\\\",\\\"customTitle\\\":\\\"Fake\\\"}\"}]}}\n");

            for (int i = 0; i < turns; i++) {
                writer.write("{\"type\":\"user\",\"uuid\":\"u-");
                writer.write(Integer.toString(i));
                writer.write("\",\"sessionId\":\"");
                writer.write(sessionId);
                writer.write("\",\"cwd\":\"");
                writer.write(escapedCwd);
                writer.write("\",\"message\":{\"role\":\"user\",\"content\":\"Prompt ");
                writer.write(Integer.toString(i));
                writer.write("\"}}\n");

                writer.write("{\"type\":\"assistant\",\"uuid\":\"a-");
                writer.write(Integer.toString(i));
                writer.write("\",\"sessionId\":\"");
                writer.write(sessionId);
                writer.write("\",\"cwd\":\"");
                writer.write(escapedCwd);
                writer.write("\",\"message\":{\"role\":\"assistant\",\"content\":");
                writer.write(contentBlocks);
                writer.write(",\"stop_reason\":\"end_turn\"}}\n");
            }
        }
    }
}
