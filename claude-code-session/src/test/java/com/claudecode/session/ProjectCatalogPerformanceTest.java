package com.claudecode.session;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.UUID;
import org.apache.commons.lang3.Strings;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Performance and incremental-revalidation baseline for {@link ProjectCatalog}.
 *
 * <p>Guards against regressions that re-scan an entire directory when a single live
 * session appends a line, or repeat per-session filesystem syscalls during aggregation.
 */
class ProjectCatalogPerformanceTest {

    private static final int PROJECT_COUNT = 10;
    private static final int SESSIONS_PER_PROJECT = 30;

    @Test
    void incrementalSingleFileAppendAndDeleteStayWithinLatencyBaseline(@TempDir Path tempDir)
            throws Exception {
        Path configHome = tempDir.resolve("claude-home");
        Path workRoot = tempDir.resolve("workspaces");
        Path indexPath = configHome.resolve("cache").resolve("project-index.json");

        Path hotTranscript = null;
        String hotSessionId = null;
        Path doomedTranscript = null;
        String doomedSessionId = null;

        for (int p = 0; p < PROJECT_COUNT; p++) {
            Path projWork = Files.createDirectories(workRoot.resolve("proj-" + p));
            SessionManager mgr = new SessionManager(configHome, projWork.toString());
            Path projDir = mgr.getProjectDir();
            Files.createDirectories(projDir);
            for (int s = 0; s < SESSIONS_PER_PROJECT; s++) {
                String id = UUID.randomUUID().toString();
                Path file = projDir.resolve(id + ".jsonl");
                writeSession(file, id, projWork.toString(), "Prompt " + p + "-" + s);
                if (p == 0 && s == 0) {
                    hotTranscript = file;
                    hotSessionId = id;
                } else if (p == 0 && s == 1) {
                    doomedTranscript = file;
                    doomedSessionId = id;
                }
            }
        }

        ProjectCatalog catalog = new ProjectCatalog(
            new SessionManager(configHome, null),
            new FileProjectIndexStore(indexPath),
            _ -> false,
            Runnable::run);

        // Cold full scan establishes the baseline index across 300 sessions / 10 projects.
        List<ProjectInfo> initial = catalog.listProjects();
        assertEquals(PROJECT_COUNT, initial.size());
        int totalSessions = initial.stream().mapToInt(ProjectInfo::sessionCount).sum();
        assertEquals(PROJECT_COUNT * SESSIONS_PER_PROJECT, totalSessions);

        // Cached in-memory snapshot must be near-instant (no disk I/O).
        long cacheStartNs = System.nanoTime();
        List<ProjectInfo> cached = catalog.cachedProjects();
        long cacheMs = (System.nanoTime() - cacheStartNs) / 1_000_000L;
        assertEquals(PROJECT_COUNT, cached.size());
        assertTrue(cacheMs < 50, "cachedProjects() took " + cacheMs + "ms (budget < 50ms)");

        // Append a custom-title to 1 live session in a 30-session directory and verify
        // incremental revalidation picks it up quickly without re-reading untouched sessions.
        Files.writeString(hotTranscript,
            "{\"type\":\"custom-title\",\"customTitle\":\"Hot Updated\",\"sessionId\":\""
                + hotSessionId + "\"}\n",
            StandardCharsets.UTF_8,
            StandardOpenOption.APPEND);

        long incStartNs = System.nanoTime();
        List<ProjectInfo> afterAppend = catalog.listProjects();
        long incMs = (System.nanoTime() - incStartNs) / 1_000_000L;

        String targetHotId = hotSessionId;
        String updatedTitle = afterAppend.stream()
            .flatMap(p -> p.sessions().stream())
            .filter(ref -> Strings.CS.equals(ref.info().id(), targetHotId))
            .findFirst()
            .orElseThrow()
            .info()
            .customTitle();
        assertEquals("Hot Updated", updatedTitle);
        assertTrue(incMs < 500, "incremental append revalidation took " + incMs + "ms (budget < 500ms)");

        // Delete 1 session and verify it disappears cleanly without full rescan.
        Files.delete(doomedTranscript);
        List<ProjectInfo> afterDelete = catalog.listProjects();
        int totalAfterDelete = afterDelete.stream().mapToInt(ProjectInfo::sessionCount).sum();
        assertEquals(PROJECT_COUNT * SESSIONS_PER_PROJECT - 1, totalAfterDelete);
        String deletedId = doomedSessionId;
        assertTrue(afterDelete.stream()
            .flatMap(p -> p.sessions().stream())
            .noneMatch(ref -> Strings.CS.equals(ref.info().id(), deletedId)));
    }

    private static void writeSession(Path file, String sessionId, String cwd, String prompt)
            throws IOException {
        String content = "{\"type\":\"user\",\"uuid\":\"u1\",\"sessionId\":\"" + sessionId
            + "\",\"cwd\":\"" + cwd.replace("\\", "\\\\")
            + "\",\"message\":{\"role\":\"user\",\"content\":\"" + prompt + "\"}}\n"
            + "{\"type\":\"assistant\",\"uuid\":\"a1\",\"sessionId\":\"" + sessionId
            + "\",\"message\":{\"role\":\"assistant\",\"content\":[{\"type\":\"text\",\"text\":\"ok\"}]}}\n";
        Files.writeString(file, content, StandardCharsets.UTF_8);
    }
}
