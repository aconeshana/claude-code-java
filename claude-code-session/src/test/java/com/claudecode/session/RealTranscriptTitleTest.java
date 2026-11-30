package com.claudecode.session;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

/**
 * Reproduces the live defect against a verbatim transcript rather than a
 * fixture: the session whose first user row carries a ~423 KB inline
 * screenshot, so the head window cuts the row mid-JSON.
 *
 * <p>Reads the file that sits in this machine's own history. Skipped wherever
 * that path is absent, so the suite stays portable.
 */
class RealTranscriptTitleTest {

    private static final Path TRANSCRIPT = Path.of(System.getProperty("user.home"),
        ".claude", "projects", "-Users-xmly-Projects-claude-code-java",
        "3b1e9208-5597-4d77-b42b-94760076a123.jsonl");

    private static final String EXPECTED = "webui上刚刚开的会话为什么没有名字？ [Image #1]";

    @Test
    void oversizedFirstRowStillYieldsThePromptAsTheSessionTitle() throws Exception {
        assumeTrue(Files.isRegularFile(TRANSCRIPT), "captured transcript not present");

        var manager = new SessionManager(
            Path.of(System.getProperty("user.home"), ".claude"),
            "/Users/xmly/Projects/claude-code-java");
        var candidate = SessionCatalog.candidates(SessionCatalog.allProjectSources(manager))
            .stream()
            .filter(c -> c.transcript().equals(TRANSCRIPT))
            .findFirst()
            .orElseThrow(() -> new AssertionError(
                "the captured transcript was not discovered by the catalog"));

        var lite = new LiteSessionReader()
            .read(candidate.transcript(), candidate.mtime() > 0 ? candidate.mtime() : 0,
                new byte[LiteSessionReader.LITE_READ_BYTES])
            .orElseThrow();

        // The premise: the row walk alone cannot see the prompt, because the
        // window ends inside the base64 image payload.
        var info = SessionCatalog.enrich(candidate, lite, _ -> false,
                SessionCatalog.Visibility.PICKER)
            .orElseThrow(() -> new AssertionError("the row did not survive enrichment"))
            .info();

        assertEquals(EXPECTED, info.summary(),
            "the sidebar title must be the prompt, not the id prefix");
        assertEquals(EXPECTED, info.firstPrompt());
    }
}