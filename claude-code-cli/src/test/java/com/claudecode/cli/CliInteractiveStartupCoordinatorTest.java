package com.claudecode.cli;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.claudecode.commands.CommandRegistry;
import com.claudecode.core.engine.StreamingClient;
import com.claudecode.core.state.CwdState;
import com.claudecode.runtime.query.DefaultQuerySession;
import com.claudecode.runtime.query.QuerySessionSpec;
import com.claudecode.services.hooks.FileChangedHookWatcher;
import com.claudecode.services.hooks.HookEngine;
import com.claudecode.services.hooks.HooksSettings;
import com.claudecode.services.plugins.runtime.PluginRuntimeSnapshot;
import com.claudecode.session.SessionManager;
import com.claudecode.session.TranscriptRecorder;
import com.claudecode.tools.skills.Skill;
import com.claudecode.tools.skills.SkillLoader;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CliInteractiveStartupCoordinatorTest {

    private static final StreamingClient NOOP_CLIENT = new StreamingClient() {
        @Override public Iterator<StreamingEvent> createStream(StreamRequest request) {
            return Collections.emptyIterator();
        }
        @Override public String getModel() { return "test-model"; }
    };

    @Test
    void delayedInventoryDoesNotBlockCoordinatorStartAndGatesInput(
            @TempDir Path cwd) throws Exception {
        DefaultQuerySession engine = new DefaultQuerySession(
            QuerySessionSpec.builder().llmClient(NOOP_CLIENT).build());
        HookEngine hooks = new HookEngine(HooksSettings.EMPTY, cwd.toString());
        FileChangedHookWatcher watcher = new FileChangedHookWatcher(hooks);
        TranscriptRecorder transcript = new TranscriptRecorder(new SessionManager(cwd.toString()));
        CliOutput output = CliOutput.borrowed(new PrintWriter(new StringWriter(), true));
        CliHookEffectSink effects = new CliHookEffectSink(
            engine, transcript, new SkillLoader(), watcher, output, output, true, false);
        CommandRegistry registry = new CommandRegistry();
        CompletableFuture<PluginRuntimeSnapshot> plugins = new CompletableFuture<>();
        CompletableFuture<List<Skill>> skills = new CompletableFuture<>();
        CliSessionLifecycleBootstrap.PromptInventory inventory =
            new CliSessionLifecycleBootstrap.PromptInventory(
                plugins, skills, CompletableFuture.allOf(plugins, skills),
                new CliStartupTimeline());

        CliInteractiveStartupCoordinator.Result result =
            CliInteractiveStartupCoordinator.start(
                engine, hooks, watcher, effects, null, output, registry,
                cwd, null, inventory);

        assertFalse(result.inputSemanticReady().toCompletableFuture().isDone());
        plugins.complete(PluginRuntimeSnapshot.empty());
        assertFalse(result.inputSemanticReady().toCompletableFuture().isDone());
        skills.complete(List.of(new Skill(
            "delayed-skill", "Delayed", List.of(), "body", null,
            Skill.SkillSource.USER, null, null, null,
            Map.of("commandProjection", true))));

        result.inputSemanticReady().toCompletableFuture().get(2, TimeUnit.SECONDS);
        assertTrue(registry.find("delayed-skill").isPresent());
        effects.close();
    }

    @Test
    void cwdChangedIgnoresBashCdAndTracksExplicitProjectSwitch(@TempDir Path root) throws Exception {
        Path projA = Files.createDirectories(root.resolve("proj-a"));
        Path untrusted = Files.createDirectories(root.resolve("untrusted"));
        Path projB = Files.createDirectories(root.resolve("proj-b"));
        Files.createDirectories(projA.resolve(".claude/skills/only-a"));
        Files.writeString(projA.resolve(".claude/skills/only-a/SKILL.md"), "---\nname: only-a\n---\nA\n");
        Files.createDirectories(untrusted.resolve(".claude/skills/evil"));
        Files.writeString(untrusted.resolve(".claude/skills/evil/SKILL.md"), "---\nname: evil\n---\nE\n");
        Files.createDirectories(projB.resolve(".claude/skills/only-b"));
        Files.writeString(projB.resolve(".claude/skills/only-b/SKILL.md"), "---\nname: only-b\n---\nB\n");

        Path previousOriginal = CwdState.getOriginalCwd();
        CliHookEffectSink effects = null;
        try {
            CwdState.setOriginalCwd(projA);
            DefaultQuerySession engine = new DefaultQuerySession(
                QuerySessionSpec.builder().llmClient(NOOP_CLIENT).build());
            HookEngine hooks = new HookEngine(HooksSettings.EMPTY, projA.toString());
            FileChangedHookWatcher watcher = new FileChangedHookWatcher(hooks);
            TranscriptRecorder transcript = new TranscriptRecorder(
                new SessionManager(projA.toString()));
            CliOutput output = CliOutput.borrowed(new PrintWriter(new StringWriter(), true));
            effects = new CliHookEffectSink(
                engine, transcript, new SkillLoader(), watcher, output, output, false, false);
            CommandRegistry registry = new CommandRegistry();
            effects.bindCommandRegistry(registry);
            effects.syncSkillSnapshot(registry, List.of(), projA);

            // Plain Bash cd changes shell cwd without changing CwdState.getOriginalCwd().
            effects.cwdChanged(projA, untrusted);
            effects.reloadSkills();
            assertTrue(registry.find("only-a").isPresent(),
                "Bash cd must not evict original project's skills on reload");
            assertFalse(registry.find("evil").isPresent(),
                "Bash cd target must not become the skill reload project root");

            // Explicit project switch updates CwdState.setOriginalCwd() before cwdChanged().
            CwdState.setOriginalCwd(projB);
            effects.cwdChanged(untrusted, projB);
            effects.reloadSkills();
            assertTrue(registry.find("only-b").isPresent(),
                "explicit project switch must retarget skill reload project root");
            assertFalse(registry.find("only-a").isPresent());
            assertFalse(registry.find("evil").isPresent());
        } finally {
            if (effects != null) effects.close();
            CwdState.setOriginalCwd(previousOriginal);
        }
    }

    @Test
    void reloadSkillsTracksOriginalCwdWithoutCwdChangedAndBeforeSync(@TempDir Path root)
            throws Exception {
        Path projA = Files.createDirectories(root.resolve("proj-a"));
        Path worktree = Files.createDirectories(root.resolve("proj-wt"));
        Path untrusted = Files.createDirectories(root.resolve("untrusted"));
        Files.createDirectories(projA.resolve(".claude/skills/only-a"));
        Files.writeString(projA.resolve(".claude/skills/only-a/SKILL.md"), "---\nname: only-a\n---\nA\n");
        Files.createDirectories(worktree.resolve(".claude/skills/only-wt"));
        Files.writeString(
            worktree.resolve(".claude/skills/only-wt/SKILL.md"), "---\nname: only-wt\n---\nWT\n");
        Files.createDirectories(untrusted.resolve(".claude/skills/evil"));
        Files.writeString(untrusted.resolve(".claude/skills/evil/SKILL.md"), "---\nname: evil\n---\nE\n");

        Path previousOriginal = CwdState.getOriginalCwd();
        CliHookEffectSink effects = null;
        try {
            CwdState.setOriginalCwd(projA);
            DefaultQuerySession engine = new DefaultQuerySession(
                QuerySessionSpec.builder().llmClient(NOOP_CLIENT).build());
            HookEngine hooks = new HookEngine(HooksSettings.EMPTY, projA.toString());
            FileChangedHookWatcher watcher = new FileChangedHookWatcher(hooks);
            TranscriptRecorder transcript = new TranscriptRecorder(
                new SessionManager(projA.toString()));
            CliOutput output = CliOutput.borrowed(new PrintWriter(new StringWriter(), true));
            effects = new CliHookEffectSink(
                engine, transcript, new SkillLoader(), watcher, output, output, false, false);
            CommandRegistry registry = new CommandRegistry();
            effects.bindCommandRegistry(registry);

            // Pre-sync reload must prefer CwdState.getOriginalCwd() over user.dir.
            effects.reloadSkills();
            assertTrue(registry.find("only-a").isPresent(),
                "pre-sync reloadSkills must use CwdState.getOriginalCwd()");

            // Worktree transition / async resume race: originalCwd changes before cwdChanged fires.
            effects.syncSkillSnapshot(registry, List.of(), projA);
            CwdState.setOriginalCwd(worktree);
            effects.reloadSkills();
            assertTrue(registry.find("only-wt").isPresent(),
                "reloadSkills must observe synchronous CwdState.setOriginalCwd updates");
            assertFalse(registry.find("only-a").isPresent());

            // Late stale cwdChanged notifications must not revert project root.
            effects.cwdChanged(projA, untrusted);
            effects.cwdChanged(untrusted, projA);
            effects.reloadSkills();
            assertTrue(registry.find("only-wt").isPresent());
            assertFalse(registry.find("evil").isPresent());
            assertFalse(registry.find("only-a").isPresent());
        } finally {
            if (effects != null) effects.close();
            CwdState.setOriginalCwd(previousOriginal);
        }
    }
}
