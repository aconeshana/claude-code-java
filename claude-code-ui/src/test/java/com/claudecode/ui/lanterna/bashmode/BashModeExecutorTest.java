package com.claudecode.ui.lanterna.bashmode;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.claudecode.runtime.interaction.SudoPasswordInteraction;
import com.claudecode.tools.bash.SudoCommandAdapter;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.commons.lang3.Strings;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

class BashModeExecutorTest {

    @Test
    void recognizesExplicitImgcatExecutablesOnly() {
        assertTrue(BashModeExecutor.isImgcatCommand("imgcat image.png"));
        assertTrue(BashModeExecutor.isImgcatCommand("  command imgcat < image.png"));
        assertTrue(BashModeExecutor.isImgcatCommand(
            "/Applications/iTerm.app/Contents/Resources/utilities/imgcat image.png"));

        assertFalse(BashModeExecutor.isImgcatCommand("echo imgcat image.png"));
        assertFalse(BashModeExecutor.isImgcatCommand("imgcatapult image.png"));
        assertFalse(BashModeExecutor.isImgcatCommand("sudo imgcat image.png"));
    }

    @Test
    void resolvesQuotedRelativeImagePathWithoutRunningShell() {
        Path cwd = Path.of("/tmp/project").toAbsolutePath();
        assertEquals(cwd.resolve("generated image.png"),
            BashModeExecutor.resolveImgcatPath(
                "imgcat 'generated image.png'", cwd));
        assertEquals(Path.of("/tmp/image.png").toAbsolutePath(),
            BashModeExecutor.resolveImgcatPath(
                "/Applications/iTerm.app/Contents/Resources/utilities/imgcat -- /tmp/image.png",
                cwd));
        assertEquals(cwd.resolve("image.png"),
            BashModeExecutor.resolveImgcatPath("imgcat < image.png", cwd));
    }

    @Test
    void bashModeDirectSudoUsesTheSharedPasswordInteraction() {
        AtomicInteger requests = new AtomicInteger();

        SudoCommandAdapter.Result result = BashModeExecutor.prepareSudoCommand(
            "sudo -v", _ -> {
                requests.incrementAndGet();
                return SudoPasswordInteraction.Result.provided("secret".toCharArray());
            });

        Assumptions.assumeTrue(result instanceof SudoCommandAdapter.Result.Prepared,
            "no trusted system sudo on this host: " + result);

        SudoCommandAdapter.Result.Prepared prepared =
            assertInstanceOf(SudoCommandAdapter.Result.Prepared.class, result);
        assertTrue(Strings.CS.startsWith(prepared.command(), "/"),
            "resolved without PATH, so the command carries an absolute path: "
                + prepared.command());
        assertTrue(Strings.CS.endsWith(prepared.command(), "/sudo -S -p '' -v"),
            prepared.command());
        assertEquals(1, requests.get());
        prepared.close();
    }
}
