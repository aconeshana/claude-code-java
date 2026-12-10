package com.claudecode.core.telemetry;

import static org.junit.jupiter.api.Assertions.*;

import com.claudecode.core.serialization.JsonUtils;
import com.fasterxml.jackson.databind.JsonNode;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.apache.commons.lang3.Strings;
import org.junit.jupiter.api.Test;

class TelemetryCoreTest {

    // ── TelemetryContentPolicy ───────────────────────────────────────────────

    @Test
    void contentPolicyDefaultsAreRestricted() {
        TelemetryContentPolicy policy = TelemetryContentPolicy.fromEnvironment(Map.of());
        assertFalse(policy.logUserPrompts());
        assertFalse(policy.logAssistantResponses());
        assertFalse(policy.logToolDetails());
        assertFalse(policy.logToolContent());
        assertFalse(policy.logManagedSettings());
        assertEquals(TelemetryContentPolicy.RawApiBodiesMode.DISABLED, policy.rawApiBodiesMode());
        assertNull(policy.rawApiBodiesDir());
        assertEquals(61_440, policy.contentMaxLength());
        assertFalse(policy.propagateTraceparent());
        assertEquals(OtelNames.REDACTED, policy.promptTextOrRedacted("secret prompt"));
        assertEquals(OtelNames.REDACTED, policy.assistantResponseOrRedacted("secret reply"));
    }

    @Test
    void assistantResponsesDefaultToUserPromptsFlagUnlessOverridden() {
        TelemetryContentPolicy inherited = TelemetryContentPolicy.fromEnvironment(Map.of(
            "OTEL_LOG_USER_PROMPTS", "1"));
        assertTrue(inherited.logUserPrompts());
        assertTrue(inherited.logAssistantResponses());
        assertEquals("hello", inherited.promptTextOrRedacted("hello"));
        assertEquals("world", inherited.assistantResponseOrRedacted("world"));

        TelemetryContentPolicy overriddenOff = TelemetryContentPolicy.fromEnvironment(Map.of(
            "OTEL_LOG_USER_PROMPTS", "1",
            "OTEL_LOG_ASSISTANT_RESPONSES", "0"));
        assertTrue(overriddenOff.logUserPrompts());
        assertFalse(overriddenOff.logAssistantResponses());
        assertEquals(OtelNames.REDACTED, overriddenOff.assistantResponseOrRedacted("world"));

        TelemetryContentPolicy overriddenOn = TelemetryContentPolicy.fromEnvironment(Map.of(
            "OTEL_LOG_USER_PROMPTS", "0",
            "OTEL_LOG_ASSISTANT_RESPONSES", "true"));
        assertFalse(overriddenOn.logUserPrompts());
        assertTrue(overriddenOn.logAssistantResponses());
    }

    @Test
    void contentMaxLengthTakesMinimumAcrossAllLimitEnvVarsAndTruncates() {
        TelemetryContentPolicy policy = TelemetryContentPolicy.fromEnvironment(Map.of(
            "OTEL_LOG_USER_PROMPTS", "1",
            "CLAUDE_CODE_OTEL_CONTENT_MAX_LENGTH", "2000",
            "OTEL_ATTRIBUTE_VALUE_LENGTH_LIMIT", "120"));
        assertEquals(120, policy.contentMaxLength());

        String big = "a".repeat(250);
        TelemetryContentPolicy.TruncationResult res = policy.truncate(big);
        assertTrue(res.truncated());
        assertEquals(250, res.originalLength());
        assertEquals(120, res.content().length());
        assertTrue(Strings.CS.contains(res.content(), "[TRUNCATED - Content exceeds 120 character limit]"));

        TelemetryContentPolicy.TruncationResult small = policy.truncate("short");
        assertFalse(small.truncated());
        assertEquals("short", small.content());
    }

    @Test
    void rawApiBodiesParsesInlineAndFileDirectoryModes() {
        TelemetryContentPolicy inline = TelemetryContentPolicy.fromEnvironment(Map.of(
            "OTEL_LOG_RAW_API_BODIES", "1"));
        assertEquals(TelemetryContentPolicy.RawApiBodiesMode.INLINE, inline.rawApiBodiesMode());
        assertNull(inline.rawApiBodiesDir());

        TelemetryContentPolicy fileMode = TelemetryContentPolicy.fromEnvironment(Map.of(
            "OTEL_LOG_RAW_API_BODIES", "file:/tmp/otel-raw-bodies"));
        assertEquals(TelemetryContentPolicy.RawApiBodiesMode.FILE, fileMode.rawApiBodiesMode());
        assertEquals(Path.of("/tmp/otel-raw-bodies").toAbsolutePath().normalize(), fileMode.rawApiBodiesDir());
    }

    @Test
    void redactThinkingBlocksRedactsDeeplyWithoutMutatingInput() throws Exception {
        JsonNode original = JsonUtils.getMapper().readTree("""
            {
              "id": "msg_1",
              "content": [
                {"type": "thinking", "thinking": "private chain of thought", "signature": "sig"},
                {"type": "redacted_thinking", "data": "encrypted-blob"},
                {"type": "text", "text": "visible answer"}
              ]
            }
            """);
        JsonNode redacted = TelemetryContentPolicy.redactThinkingBlocks(original);
        assertEquals(OtelNames.REDACTED, redacted.at("/content/0/thinking").asText());
        assertEquals(OtelNames.REDACTED, redacted.at("/content/1/data").asText());
        assertEquals("visible answer", redacted.at("/content/2/text").asText());
        // Original must remain untouched.
        assertEquals("private chain of thought", original.at("/content/0/thinking").asText());
        assertEquals("encrypted-blob", original.at("/content/1/data").asText());
    }

    // ── ActiveTimeTracker ────────────────────────────────────────────────────

    @Test
    void activeTimeTrackerCountsUserWindowAndDeduplicatesOverlappingCliOperations() {
        AtomicLong clock = new AtomicLong(1_000L);
        List<String> recorded = new ArrayList<>();
        ActiveTimeTracker tracker = new ActiveTimeTracker(
            clock::get, (sec, type) -> recorded.add(type + ":" + Math.round(sec * 1000.0)));

        // First user activity only sets watermark
        tracker.recordUserActivity();
        assertTrue(recorded.isEmpty());

        // 2 seconds later (< 5s timeout) -> recorded as user
        clock.addAndGet(2_000L);
        tracker.recordUserActivity();
        assertEquals(List.of("user:2000"), recorded);

        // 6 seconds later (>= 5s timeout) -> idle gap, not counted
        clock.addAndGet(6_000L);
        tracker.recordUserActivity();
        assertEquals(List.of("user:2000"), recorded);

        // Overlapping CLI operations: counted once from first start to last end
        tracker.startCliActivity("op-1");
        clock.addAndGet(1_500L);
        tracker.recordUserActivity(); // ignored while CLI is active
        tracker.startCliActivity("op-2");
        clock.addAndGet(1_000L);
        tracker.endCliActivity("op-1"); // still active because op-2 running
        assertEquals(List.of("user:2000"), recorded);

        clock.addAndGet(500L);
        tracker.endCliActivity("op-2"); // total 3000ms CLI active
        assertEquals(List.of("user:2000", "cli:3000"), recorded);
    }

    // ── ToolTelemetryHelper ──────────────────────────────────────────────────

    @Test
    void toolParametersRespectLogToolDetailsAndSummarizeInput() throws Exception {
        JsonNode bashInput = JsonUtils.getMapper().readTree("""
            {"command": "git status --short", "timeout": 5000, "description": "Check repo"}
            """);
        Map<String, Object> restricted = ToolTelemetryHelper.buildToolParameters(
            "Bash", bashInput, null, null, false);
        assertTrue(restricted.isEmpty());

        Map<String, Object> detailed = ToolTelemetryHelper.buildToolParameters(
            "Bash", bashInput, null, null, true);
        assertEquals("git", detailed.get("bash_command"));
        assertEquals("git status --short", detailed.get("full_command"));
        assertEquals(5000L, detailed.get("timeout"));

        // MCP attribution is always allowed even when logToolDetails=false
        Map<String, Object> mcpRestricted = ToolTelemetryHelper.buildToolParameters(
            "mcp__github__list_issues", bashInput, "github", "list_issues", false);
        assertEquals("github", mcpRestricted.get("mcp_server_name"));
        assertEquals("list_issues", mcpRestricted.get("mcp_tool_name"));

        // Input summary truncates long strings, caps depth at 2, and strips internal _ keys
        JsonNode complexInput = JsonUtils.getMapper().readTree("""
            {
              "_internal": "hidden",
              "longText": "%s",
              "nested": {"level2": {"level3": "too-deep"}}
            }
            """.formatted("x".repeat(600)));
        assertNull(ToolTelemetryHelper.summarizeToolInput(complexInput, false));
        String summary = ToolTelemetryHelper.summarizeToolInput(complexInput, true);
        assertNotNull(summary);
        assertFalse(Strings.CS.contains(summary, "_internal"));
        assertTrue(Strings.CS.contains(summary, "[600 chars]"));
        assertTrue(Strings.CS.contains(summary, "<nested>"));
    }

    @Test
    void languageAndGitCommitPrDetection() {
        assertTrue(ToolTelemetryHelper.isCodeEditTool("Edit"));
        assertTrue(ToolTelemetryHelper.isCodeEditTool("Write"));
        assertTrue(ToolTelemetryHelper.isCodeEditTool("NotebookEdit"));
        assertFalse(ToolTelemetryHelper.isCodeEditTool("Bash"));

        assertEquals("java", ToolTelemetryHelper.detectLanguage("/repo/src/Main.java"));
        assertEquals("typescript", ToolTelemetryHelper.detectLanguage("app/page.tsx"));
        assertEquals("jupyter", ToolTelemetryHelper.detectLanguage("demo.ipynb"));
        assertNull(ToolTelemetryHelper.detectLanguage("Makefile"));

        assertEquals(1, ToolTelemetryHelper.detectGitCommitCount("git add . && git commit -m 'fix'"));
        assertEquals(1, ToolTelemetryHelper.detectGitCommitCount("git -C /repo commit --amend"));
        assertEquals(0, ToolTelemetryHelper.detectGitCommitCount("git status && echo commit"));

        assertEquals(1, ToolTelemetryHelper.detectPullRequestCreatedCount("gh pr create --title test"));
        assertEquals(1, ToolTelemetryHelper.detectPullRequestCreatedCount("git push && glab mr create"));
        assertEquals(0, ToolTelemetryHelper.detectPullRequestCreatedCount("gh pr view 123"));
    }

    @Test
    void detectLanguageHandlesMalformedAndWindowsLikePathsWithoutThrowing() {
        assertDoesNotThrow(() -> {
            assertEquals("java", ToolTelemetryHelper.detectLanguage("/tmp/bad\0dir/Main.java"));
            assertEquals("typescript", ToolTelemetryHelper.detectLanguage("C:\\dir:bad\\file?.ts"));
            assertEquals("python", ToolTelemetryHelper.detectLanguage("a\\b\\script.py/"));
            assertNull(ToolTelemetryHelper.detectLanguage("bad\0name"));
            assertNull(ToolTelemetryHelper.detectLanguage("foo.java\0"));
            assertNull(ToolTelemetryHelper.detectLanguage("///"));
        });
    }
}
