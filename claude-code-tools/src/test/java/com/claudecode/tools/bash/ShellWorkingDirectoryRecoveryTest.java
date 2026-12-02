package com.claudecode.tools.bash;

import com.claudecode.core.engine.AbortController;
import com.claudecode.core.engine.ToolExecutionContext;
import com.claudecode.core.engine.WorkingDirectoryController;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.apache.commons.lang3.Strings;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ShellWorkingDirectoryRecoveryTest {

    @Test
    void intactDirectoryReturnsIntactWithoutUpdatingController(@TempDir Path tempDir) throws Exception {
        Path existing = Files.createDirectories(tempDir.resolve("sub"));
        AtomicReference<Path> updated = new AtomicReference<>();
        WorkingDirectoryController controller = mutableController(tempDir, updated);

        var result = ShellWorkingDirectoryTracker.recoverIfMissing(
            existing, controller, _ -> null, tempDir.toString(), tempDir.toString());

        var intact = assertInstanceOf(ShellWorkingDirectoryTracker.CwdRecovery.Intact.class, result);
        assertEquals(existing, intact.cwd());
        assertEquals(null, updated.get());
    }

    @Test
    void deletedSubdirectoryRecoversToOriginalCwdAndRunsBashCommand(@TempDir Path tempDir) throws Exception {
        Path original = tempDir.toRealPath();
        Path deletedSub = Files.createDirectories(original.resolve("cc-pane"));
        Files.delete(deletedSub);

        AtomicReference<Path> currentCwd = new AtomicReference<>(deletedSub);
        WorkingDirectoryController controller = new WorkingDirectoryController() {
            @Override public boolean mutable() { return true; }
            @Override public Path originalDirectory() { return original; }
            @Override public List<Path> allowedDirectories() { return List.of(original); }
            @Override public void update(Path previous, Path current) { currentCwd.set(current); }
        };

        ToolExecutionContext context = ToolExecutionContext.builder(new AbortController(), "test-cwd-recovery")
            .workingDirectory(deletedSub.toString())
            .workingDirectoryController(controller)
            .build();

        ObjectNode input = new ObjectMapper().createObjectNode();
        input.put("command", "pwd -P");
        Object output = new BashTool().call(input, context);

        assertEquals(original, currentCwd.get());
        assertTrue(Strings.CS.contains(output.toString(), original.toString()),
            "expected command to execute in recovered originalCwd, got: " + output);
    }

    @Test
    void deletedOriginalDirectoryFallsBackToHomeAndAsksToReissue(@TempDir Path tempDir) throws Exception {
        Path deletedOriginal = tempDir.resolve("gone-project");
        Path homeFallback = Files.createDirectories(tempDir.resolve("home")).toRealPath();
        Path tmpFallback = Files.createDirectories(tempDir.resolve("tmp")).toRealPath();

        AtomicReference<Path> updated = new AtomicReference<>();
        WorkingDirectoryController controller = mutableController(deletedOriginal, updated);

        var result = ShellWorkingDirectoryTracker.recoverIfMissing(
            deletedOriginal.resolve("sub"), controller, _ -> null,
            homeFallback.toString(), tmpFallback.toString());

        var refused = assertInstanceOf(ShellWorkingDirectoryTracker.CwdRecovery.Refused.class, result);
        assertEquals(homeFallback, updated.get());
        assertTrue(Strings.CS.contains(refused.message(), "was deleted; shell cwd recovered to \"" + homeFallback + "\""));
        assertTrue(Strings.CS.contains(refused.message(), "Re-issue your command"));
    }

    @Test
    void fallsBackToTmpDirWhenOriginalAndHomeAreMissing(@TempDir Path tempDir) throws Exception {
        Path deletedOriginal = tempDir.resolve("gone-project");
        Path deletedHome = tempDir.resolve("gone-home");
        Path tmpFallback = Files.createDirectories(tempDir.resolve("custom-tmp")).toRealPath();

        AtomicReference<Path> updated = new AtomicReference<>();
        WorkingDirectoryController controller = mutableController(deletedOriginal, updated);

        var result = ShellWorkingDirectoryTracker.recoverIfMissing(
            deletedOriginal, controller,
            key -> Strings.CS.equals("CLAUDE_CODE_TMPDIR", key) ? tmpFallback.toString() : null,
            deletedHome.toString(), tempDir.resolve("unused-tmp").toString());

        var refused = assertInstanceOf(ShellWorkingDirectoryTracker.CwdRecovery.Refused.class, result);
        assertEquals(tmpFallback, updated.get());
        assertTrue(Strings.CS.contains(refused.message(), tmpFallback.toString()));
    }

    @Test
    void refusesWithRestartHintWhenNoCandidateExists(@TempDir Path tempDir) {
        Path missing = tempDir.resolve("missing");
        WorkingDirectoryController controller = mutableController(tempDir.resolve("missing-orig"), new AtomicReference<>());

        var result = ShellWorkingDirectoryTracker.recoverIfMissing(
            missing, controller,
            key -> Strings.CS.equals("CLAUDE_CODE_TMPDIR", key) ? tempDir.resolve("missing-tmp").toString() : null,
            tempDir.resolve("missing-home").toString(), tempDir.resolve("missing-sys-tmp").toString());

        var refused = assertInstanceOf(ShellWorkingDirectoryTracker.CwdRecovery.Refused.class, result);
        assertTrue(Strings.CS.contains(refused.message(), "Please restart Claude from an existing directory."));
    }

    private static WorkingDirectoryController mutableController(
            Path original, AtomicReference<Path> updated) {
        return new WorkingDirectoryController() {
            @Override public boolean mutable() { return true; }
            @Override public Path originalDirectory() { return original; }
            @Override public List<Path> allowedDirectories() { return List.of(original); }
            @Override public void update(Path previous, Path current) { updated.set(current); }
        };
    }
}
