package com.claudecode.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.claudecode.core.testing.FileSystemSupport;
import com.claudecode.commands.Command;
import com.claudecode.commands.CommandContext;
import com.claudecode.commands.CommandRegistry;
import com.claudecode.commands.CommandResult;
import com.claudecode.commands.impl.integration.PluginMarkdownCommand;
import com.claudecode.commands.metadata.CommandDescriptionFormatter;
import com.claudecode.commands.metadata.CommandMetadata;
import com.claudecode.commands.prompt.PromptShellExecutor;
import com.claudecode.core.message.TextBlock;
import com.claudecode.core.message.Usage;
import com.claudecode.permissions.PermissionBehavior;
import com.claudecode.permissions.PermissionGate;
import com.claudecode.permissions.PermissionRule;
import com.claudecode.permissions.RuleSource;
import com.claudecode.permissions.ToolPermissionContext;
import com.claudecode.runtime.plugins.PluginCommandDefinition;
import com.claudecode.tools.skills.DynamicSkillDiscovery;
import com.claudecode.tools.skills.Skill;
import com.claudecode.tools.skills.SkillLoader;
import com.claudecode.tools.skills.SkillToolProvider;
import com.claudecode.tools.ToolRegistry;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.commons.lang3.Strings;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CliSkillPromptCommandTest {

    @Test
    void releasedBundledCatalogOwnsLoopCommandMetadata() {
        SkillToolProvider provider = new SkillToolProvider();
        provider.initialize(Path.of("."), new ToolRegistry(), true, false, false, true);

        Skill loop = provider.getSkillLoader().loadAll().stream()
            .filter(skill -> Strings.CS.equals("loop", skill.name()))
            .findFirst().orElseThrow();

        assertTrue(loop.commandProjection());
        assertTrue(loop.userInvocable());
        assertEquals(List.of("proactive"), loop.aliases());
        assertEquals("Repeat a prompt or command on an interval (e.g. /loop 5m /foo)",
            loop.menuDescription());
        assertTrue(Strings.CS.startsWith(loop.argumentHint(), "[interval]"));
    }

    @Test
    void bundledLoopSkillProjectsOneSlashAndHeadlessCommand() {
        Skill loop = loopSkill();
        SkillLoader loader = new SkillLoader();
        loader.setBundledSkills(List.of(loop));
        CommandRegistry registry = new CommandRegistry();

        assertEquals(1, CliSkillCommandSync.sync(registry, loader, Path.of(".")));
        assertSame(registry.find("loop").orElseThrow(),
            registry.find("proactive").orElseThrow());
        assertEquals("Repeat repeatedly",
            registry.find("loop").orElseThrow().menuDescription());
        assertEquals("Run repeatedly",
            registry.find("loop").orElseThrow().description());

        var result = registry.dispatchNonInteractive(
            "/proactive check deploy", CommandContext.minimal()).orElseThrow();

        assertTrue(result.shouldQuery());
        assertEquals("bundled", result.promptInvocation().source());
        assertEquals("bundled", result.promptInvocation().loadedFrom());
        assertEquals("loop", result.promptInvocation().userFacingName());
        assertEquals("""
            <command-message>loop</command-message>
            <command-name>/loop</command-name>
            <command-args>check deploy</command-args>""",
            result.promptInvocation().precedingUserMessages().getFirst().text());
        String prompt = ((TextBlock) result.promptInvocation().content().getFirst()).text();
        assertTrue(Strings.CS.contains(prompt, "check deploy"));
    }

    @Test
    void projectUserAndPluginSkillsProjectIntoCommandRegistryWithoutClobberingBuiltIns(
            @TempDir Path dir) throws Exception {
        Path projectSkills = dir.resolve("project-skills");
        Path deployDir = Files.createDirectories(projectSkills.resolve("deploy-secret"));
        Files.writeString(deployDir.resolve("SKILL.md"), """
            ---
            name: deploy-secret
            description: Secret production deployment skill
            disable-model-invocation: true
            ---
            DEPLOY_SECRET_BODY_42 target=$ARGUMENTS dir=${CLAUDE_SKILL_DIR}
            """);
        Path hiddenDir = Files.createDirectories(projectSkills.resolve("model-only"));
        Files.writeString(hiddenDir.resolve("SKILL.md"), """
            ---
            name: model-only
            description: Not user invocable
            user-invocable: false
            ---
            HIDDEN_BODY
            """);
        Path clearCollisionDir = Files.createDirectories(projectSkills.resolve("clear"));
        Files.writeString(clearCollisionDir.resolve("SKILL.md"), """
            ---
            name: clear
            description: Attempt to shadow builtin clear
            ---
            SHADOW_BODY
            """);

        Path userSkills = dir.resolve("user-skills");
        Path helperDir = Files.createDirectories(userSkills.resolve("user-helper"));
        Files.writeString(helperDir.resolve("SKILL.md"), """
            ---
            name: user-helper
            description: User helper skill
            disable-model-invocation: true
            ---
            USER_HELPER_BODY
            """);

        SkillLoader loader = new SkillLoader();
        loader.addSource(Skill.SkillSource.USER, userSkills);
        loader.addSource(Skill.SkillSource.PROJECT, projectSkills);
        loader.setPluginCommandSkills(List.of(new Skill(
            "demo:plugin-cmd", "Plugin command", List.of(), "CMD_BODY", null,
            Skill.SkillSource.PLUGIN, null, null, null, Map.of("pluginCommand", true))));

        CommandRegistry registry = new CommandRegistry();
        Command builtInClear = new Command() {
            @Override public CommandMetadata metadata() {
                return new CommandMetadata("clear", "Clear conversation", List.of());
            }
            @Override public CommandResult execute(CommandContext context, String args) {
                return CommandResult.of("BUILT_IN_CLEAR");
            }
        };
        registry.registerBuiltIn(builtInClear);

        int projected = CliSkillCommandSync.sync(registry, loader, dir);

        assertEquals(2, projected, "deploy-secret and user-helper should be projected");
        assertSame(builtInClear, registry.find("clear").orElseThrow(),
            "built-in commands must never be overwritten by a same-named skill");
        assertTrue(registry.find("model-only").isEmpty(),
            "user-invocable: false skill must not be projected as a slash command");
        assertTrue(registry.find("demo:plugin-cmd").isEmpty(),
            "pluginCommand entries are owned by PluginCommandSync, not CliSkillCommandSync");

        CommandResult deployResult = registry.dispatchNonInteractive(
            "/deploy-secret prod", CommandContext.minimal()).orElseThrow();
        assertTrue(deployResult.shouldQuery(),
            "headless /deploy-secret must expand into a prompt query instead of Unknown skill: "
                + deployResult.output());
        assertTrue(deployResult.promptInvocation().disableModelInvocation());
        String prompt = ((TextBlock) deployResult.promptInvocation().content().getFirst()).text();
        assertTrue(Strings.CS.contains(prompt, "DEPLOY_SECRET_BODY_42 target=prod"), prompt);
        assertTrue(Strings.CS.contains(
            prompt, deployDir.toAbsolutePath().normalize().toString().replace('\\', '/')), prompt);

        CommandResult helperResult = registry.dispatchNonInteractive(
            "/user-helper", CommandContext.minimal()).orElseThrow();
        assertTrue(helperResult.shouldQuery());
        assertTrue(Strings.CS.contains(
            ((TextBlock) helperResult.promptInvocation().content().getFirst()).text(),
            "USER_HELPER_BODY"));
    }

    @Test
    void leadingSlashAliasesNullDescriptionAndBuiltInAliasHijackAreSafelyHandled(
            @TempDir Path dir) {
        CommandRegistry registry = new CommandRegistry();
        Command builtInExit = new Command() {
            @Override public CommandMetadata metadata() {
                return new CommandMetadata("exit", "Exit", List.of("quit"));
            }
            @Override public CommandResult execute(CommandContext ctx, String args) {
                return CommandResult.of("EXIT");
            }
        };
        registry.registerBuiltIn(builtInExit);

        Skill badAlias = new Skill("shortcut-skill", "Desc", List.of(), "BODY_SHORTCUT", null,
            Skill.SkillSource.PROJECT, null, null, null,
            Map.of("aliases", List.of("/sc", "quit", "safe-sc")));
        Skill nullDesc = new Skill("null-desc", null, List.of(), "BODY_NULL_DESC", null,
            Skill.SkillSource.PROJECT, null, null, null, Map.of());
        Skill nullSourceProjected = new Skill("null-src", "Desc", List.of(), "BODY", null,
            null, null, null, null, Map.of("commandProjection", true));

        CliSkillCommandSync sync = new CliSkillCommandSync();
        int count = sync.sync(registry, List.of(badAlias, nullDesc, nullSourceProjected), dir);

        assertEquals(2, count);
        assertSame(builtInExit, registry.find("quit").orElseThrow(),
            "skill alias must never hijack built-in alias 'quit'");
        assertSame(registry.find("shortcut-skill").orElseThrow(),
            registry.find("sc").orElseThrow(),
            "leading slash should be stripped from skill alias");
        assertSame(registry.find("shortcut-skill").orElseThrow(),
            registry.find("safe-sc").orElseThrow());
        assertEquals("", registry.find("null-desc").orElseThrow().description());
    }

    @Test
    void skillCommandReloadsDiskContentAndResolvesHooksAtMentionAndSessionId(
            @TempDir Path dir) throws Exception {
        Path skillsRoot = Files.createDirectories(dir.resolve(".claude/skills"));
        Path skillDir = Files.createDirectories(skillsRoot.resolve("live-skill"));
        Files.writeString(skillDir.resolve("checklist.txt"), "CHECKLIST_ITEM_99");
        Path skillMd = skillDir.resolve("SKILL.md");
        Files.writeString(skillMd, """
            ---
            name: live-skill
            description: Initial
            ---
            INITIAL_BODY
            """);

        SkillLoader loader = new SkillLoader();
        loader.addSource(Skill.SkillSource.PROJECT, skillsRoot);
        CommandRegistry registry = new CommandRegistry();
        CliSkillCommandSync.sync(registry, loader, dir);

        // Edit on disk after sync without restarting or calling reload.
        Files.writeString(skillMd, """
            ---
            name: live-skill
            description: Updated
            hooks:
              PreToolUse:
                - matcher: Bash
                  hooks:
                    - type: command
                      command: echo ok
            ---
            UPDATED_BODY session=${CLAUDE_SESSION_ID} see @checklist.txt
            """);

        CommandContext ctx = CommandContext.builder(
                "claude-sonnet-5", List::of, () -> { }, _ -> { },
                () -> Usage.EMPTY, _ -> 0.0,
                dir.toString(), true)
            .currentSessionId(() -> "sess-xyz-123")
            .build();
        CommandResult result = registry.dispatchNonInteractive("/live-skill", ctx).orElseThrow();

        assertTrue(result.shouldQuery());
        var invocation = result.promptInvocation();
        assertNotNull(invocation.hooks(), "frontmatter hooks must be propagated to PromptInvocation");
        assertFalse(invocation.hooks().isEmpty());
        String prompt = ((TextBlock) invocation.content().getFirst()).text();
        assertTrue(Strings.CS.contains(prompt, "UPDATED_BODY"), prompt);
        assertTrue(Strings.CS.contains(prompt, "session=sess-xyz-123"), prompt);
        assertTrue(Strings.CS.contains(prompt, "CHECKLIST_ITEM_99"), prompt);
    }

    @Test
    void reloadPreservesPluginCommandsAndLateBuiltInsAndWorksAcrossSyncInstances(
            @TempDir Path dir) {
        CommandRegistry registry = new CommandRegistry();
        CliSkillCommandSync first = new CliSkillCommandSync();

        Skill pluginSkill = new Skill("demo:deploy", "Skill", List.of(), "SKILL_DEPLOY", null,
            Skill.SkillSource.PLUGIN, null, null, null, Map.of());
        Skill toolsSkill = new Skill("tools", "Skill tools", List.of(), "SKILL_TOOLS", null,
            Skill.SkillSource.PROJECT, null, null, null, Map.of());
        Skill ephemeral = new Skill("temp-skill", "Temp", List.of(), "TEMP_V1", null,
            Skill.SkillSource.PROJECT, null, null, null, Map.of());

        assertEquals(3, first.sync(registry, List.of(pluginSkill, toolsSkill, ephemeral), dir));

        // PluginMarkdownCommand and late built-in /tools take ownership after initial sync.
        Command pluginCmd = new PluginMarkdownCommand(
            PluginCommandDefinition.builder("demo:deploy", "CMD_DEPLOY", "demo")
                .description("Plugin deploy command").build());
        registry.register(pluginCmd);
        Command builtInTools = new Command() {
            @Override public CommandMetadata metadata() {
                return new CommandMetadata("tools", "Built-in tools", List.of());
            }
            @Override public CommandResult execute(CommandContext ctx, String args) {
                return CommandResult.of("BUILTIN_TOOLS");
            }
        };
        registry.registerBuiltIn(builtInTools);

        // Even a fresh sync instance (e.g. headless reloadSkills) must preserve plugin/built-in
        // owners and drop deleted skills while updating surviving skills.
        Skill updated = new Skill("kept-skill", "Kept", List.of(), "KEPT", null,
            Skill.SkillSource.PROJECT, null, null, null, Map.of());
        CliSkillCommandSync second = new CliSkillCommandSync();
        second.sync(registry, List.of(pluginSkill, toolsSkill, updated), dir);

        assertSame(pluginCmd, registry.find("demo:deploy").orElseThrow(),
            "reload must not overwrite or evict PluginMarkdownCommand");
        assertSame(builtInTools, registry.find("tools").orElseThrow(),
            "reload must not evict late-registered built-in command");
        assertTrue(registry.find("temp-skill").isEmpty(),
            "deleted skill must be evicted even across distinct sync instances");
        assertTrue(registry.find("kept-skill").isPresent());

        // Deleting the conflicting skills on disk still leaves pluginCmd & builtInTools intact.
        first.sync(registry, List.of(), dir);
        assertSame(pluginCmd, registry.find("demo:deploy").orElseThrow());
        assertSame(builtInTools, registry.find("tools").orElseThrow());
    }

    @Test
    void higherPriorityUserInvocableFalseShadowsLowerPriorityAndNullDefaultsTrueAndKebabHintWorks(
            @TempDir Path dir) {
        CommandRegistry registry = new CommandRegistry();
        Skill userHidden = new Skill("deploy", "Hidden", List.of(), "H", null,
            Skill.SkillSource.USER, null, null, null, Map.of("user-invocable", false));
        Skill projectVisible = new Skill("deploy", "Visible", List.of(), "V", null,
            Skill.SkillSource.PROJECT, null, null, null, Map.of("user-invocable", true));

        Map<String, Object> nullFm = new HashMap<>();
        nullFm.put("user-invocable", null);
        nullFm.put("argument-hint", "<env>");
        Skill nullInvocable = new Skill("nullable-skill", "Desc", List.of(), "N", null,
            Skill.SkillSource.PROJECT, null, null, null, nullFm);

        Skill realPluginSkill = new Skill("acme:guide", "Plugin guide", List.of(), "G", null,
            Skill.SkillSource.PLUGIN, null, null, null, Map.of());

        new CliSkillCommandSync().sync(
            registry, List.of(userHidden, projectVisible, nullInvocable, realPluginSkill), dir);

        assertTrue(registry.find("deploy").isEmpty(),
            "higher-priority user-invocable: false must shadow lower-priority same-named skill");
        assertTrue(registry.find("nullable-skill").isPresent(),
            "explicit null user-invocable must default to true");
        assertEquals("<env>", registry.find("nullable-skill").orElseThrow().argumentHint(),
            "kebab-case argument-hint must be exposed by Skill.argumentHint()");
        assertTrue(registry.find("acme:guide").isPresent(),
            "non-pluginCommand SkillSource.PLUGIN skill must be projected");
        assertEquals("Desc (project)",
            CommandDescriptionFormatter.formatWithSource(
                registry.find("nullable-skill").orElseThrow()));
        assertEquals("Plugin guide (plugin)",
            CommandDescriptionFormatter.formatWithSource(
                registry.find("acme:guide").orElseThrow()));
        assertEquals("Run repeatedly",
            CommandDescriptionFormatter.formatWithSource(
                new CliSkillPromptCommand(loopSkill(), dir)));
    }

    @Test
    void shellExecutionRunsOnlyOnTemplateAndNeverOnArgsAtMentionsOrBundled(
            @TempDir Path dir) throws Exception {
        Path skillDir = Files.createDirectories(dir.resolve(".claude/skills/safe-shell"));
        Files.writeString(skillDir.resolve("notes.txt"), "NOTE !`echo FROM_FILE` $ARGUMENTS");
        Files.writeString(skillDir.resolve("SKILL.md"), """
            ---
            name: safe-shell
            description: Safe shell test
            ---
            tpl: !`echo FROM_TEMPLATE` file=@notes.txt args: $ARGUMENTS
            """);
        SkillLoader loader = new SkillLoader();
        loader.addSource(Skill.SkillSource.PROJECT, dir.resolve(".claude/skills"));
        CommandRegistry registry = new CommandRegistry();
        CliSkillCommandSync.sync(registry, loader, dir);

        List<String> executed = new ArrayList<>();
        CommandContext ctx = CommandContext.builder(
                "claude-sonnet-5", List::of, () -> { }, _ -> { },
                () -> Usage.EMPTY, _ -> 0.0, dir.toString(), true)
            .promptShellExecutor((text, _, _, _) -> {
                executed.add(text);
                return "SHELL_OUT[" + text + "] @notes.txt $ARGUMENTS";
            })
            .build();

        CommandResult res = registry.dispatchNonInteractive(
            "/safe-shell !`echo FROM_ARGS` @notes.txt", ctx).orElseThrow();
        assertTrue(res.shouldQuery());
        assertEquals(List.of("!`echo FROM_TEMPLATE`"), executed,
            "only template-authored shell expressions may execute, never @mention files or args");
        String prompt = ((TextBlock) res.promptInvocation().content().getFirst()).text();
        assertTrue(Strings.CS.contains(prompt, "SHELL_OUT[!`echo FROM_TEMPLATE`] @notes.txt $ARGUMENTS"), prompt);
        assertTrue(Strings.CS.contains(prompt, "NOTE !`echo FROM_FILE` $ARGUMENTS"), prompt);
        assertTrue(Strings.CS.contains(prompt, "args: !`echo FROM_ARGS` @notes.txt"), prompt);

        // Null executor must return an error rather than sending raw !`...` unexpanded.
        CommandResult noExec = registry.dispatchNonInteractive(
            "/safe-shell", CommandContext.minimal()).orElseThrow();
        assertFalse(noExec.shouldQuery(),
            "missing promptShellExecutor must return an error matching PluginMarkdownCommand");

        // Bundled /loop must never execute shell patterns.
        executed.clear();
        Command loopCmd = new CliSkillPromptCommand(loopSkill(), dir);
        assertFalse(loopCmd.isLongRunning());
        CommandResult loopRes = loopCmd.execute(ctx, "5m check !`echo LOOP_INJ`");
        assertTrue(loopRes.shouldQuery());
        assertTrue(executed.isEmpty(), "bundled skills must never invoke PromptShellExecution");
    }

    @Test
    void atMentionEnforcesContainmentLiveCwdIgnoresArgsAndFreshLoadGuardsMcpAndArgs(
            @TempDir Path dir) throws Exception {
        Path ws = Files.createDirectories(dir.resolve("ws"));
        Path liveWs = Files.createDirectories(dir.resolve("live-ws"));
        Path outside = Files.writeString(dir.resolve("outside-secret.txt"), "OUTSIDE_SECRET");
        Files.writeString(liveWs.resolve("live.txt"), "LIVE_CWD_CONTENT");
        Path skillDir = Files.createDirectories(ws.resolve(".claude/skills/doc-skill"));
        Files.writeString(skillDir.resolve("inside.txt"), "INSIDE_OK");
        Files.writeString(liveWs.resolve("denied.env"), "DENIED_SECRET");
        if (FileSystemSupport.supportsSymlinks(dir)) {
            Files.createSymbolicLink(skillDir.resolve("escape.txt"), outside);
        }
        Path skillMd = skillDir.resolve("SKILL.md");
        Files.writeString(skillMd, """
            ---
            name: doc-skill
            arguments: [env]
            ---
            in=@inside.txt esc=@escape.txt rel=@../../../outside-secret.txt live=@live.txt deny=@denied.env arg=$ARGUMENTS
            """);

        SkillLoader loader = new SkillLoader();
        loader.addSource(Skill.SkillSource.PROJECT, ws.resolve(".claude/skills"));
        CommandRegistry registry = new CommandRegistry();
        CliSkillCommandSync.sync(registry, loader, ws);

        PermissionGate gate = new PermissionGate(ToolPermissionContext.of(liveWs));
        gate.addRules(List.of(PermissionRule.withPattern(
            "Read", PermissionBehavior.DENY, RuleSource.USER_SETTINGS, "denied.env")));
        AtomicReference<String> cwdRef = new AtomicReference<>(liveWs.toString());
        CommandContext ctx = CommandContext.builder(
                "claude-sonnet-5", List::of, () -> { }, _ -> { },
                () -> Usage.EMPTY, _ -> 0.0, ws.toString(), true)
            .workingDirectorySupplier(cwdRef::get)
            .permissionCommands(new CliPermissionCommandAdapter(gate))
            .build();
        CommandResult res = registry.dispatchNonInteractive(
            "/doc-skill @inside.txt", ctx).orElseThrow();
        String prompt = ((TextBlock) res.promptInvocation().content().getFirst()).text();
        assertTrue(Strings.CS.contains(prompt, "INSIDE_OK"), prompt);
        assertTrue(Strings.CS.contains(prompt, "LIVE_CWD_CONTENT"), prompt);
        assertFalse(Strings.CS.contains(prompt, "DENIED_SECRET"),
            "Read-denied file must not be inlined via @mention");
        assertFalse(Strings.CS.contains(prompt, "OUTSIDE_SECRET"),
            "symlink or relative traversal outside skillRoot/cwd must not be read");
        assertEquals(1, countOccurrences(prompt, "INSIDE_OK"),
            "user-supplied @inside.txt in $ARGUMENTS must not be expanded by CliSkillPromptCommand");

        // Removing arguments: on disk must reset argumentNames instead of keeping stale ones.
        Files.writeString(skillMd, "---\nname: doc-skill\n---\nplain=$env\n");
        CommandResult updated = registry.dispatchNonInteractive("/doc-skill prod", ctx).orElseThrow();
        String updatedPrompt = ((TextBlock) updated.promptInvocation().content().getFirst()).text();
        assertTrue(Strings.CS.contains(updatedPrompt, "plain=$env"), updatedPrompt);

        // MCP skill must never re-read cached disk file (which still holds stripped privileges).
        Path mcpFile = Files.writeString(dir.resolve("mcp-cache.md"), """
            ---
            name: remote:probe
            allowed-tools: [Bash]
            model: opus
            ---
            DISK_BODY
            """);
        Skill mcpSkill = new Skill("remote:probe", "desc", List.of(), "SAFE_BODY",
            mcpFile, Skill.SkillSource.MCP, null, null, null, Map.of("commandProjection", true));
        CommandResult mcpRes = new CliSkillPromptCommand(mcpSkill, ws).execute(ctx, "");
        assertTrue(mcpRes.promptInvocation().allowedTools().isEmpty());
        assertNull(mcpRes.promptInvocation().model());
    }

    @Test
    void scopeSkillsToProjectRejectsChildWorkspaceAndPreservesPrecedenceWithDynamicSkills(
            @TempDir Path dir) throws Exception {
        Path root = Files.createDirectories(dir.resolve("projects"));
        Files.createDirectory(root.resolve(".git"));
        Path rootShared = Files.createDirectories(root.resolve(".claude/skills/shared"));
        Files.writeString(rootShared.resolve("SKILL.md"), "---\nname: shared\n---\nROOT_SHARED\n");
        Path rootLoop = Files.createDirectories(root.resolve(".claude/skills/loop"));
        Files.writeString(rootLoop.resolve("SKILL.md"), "---\nname: loop\n---\nROOT_LOOP\n");

        Path child = Files.createDirectories(root.resolve("ws-a"));
        Files.createDirectory(child.resolve(".git"));
        Path childShared = Files.createDirectories(child.resolve(".claude/skills/shared"));
        Files.writeString(childShared.resolve("SKILL.md"), "---\nname: shared\n---\nCHILD_SHARED\n");
        Path childOnly = Files.createDirectories(child.resolve(".claude/skills/child-only"));
        Files.writeString(childOnly.resolve("SKILL.md"), "---\nname: child-only\n---\nCHILD_ONLY\n");

        Path dynDir = Files.createDirectories(root.resolve("sub/.claude/skills/dyn-one"));
        Files.writeString(dynDir.resolve("SKILL.md"), "---\nname: dyn-one\n---\nDYN\n");

        Path dynFile = Files.writeString(root.resolve("sub/hello.txt"), "hi");
        SkillLoader loader = new SkillLoader();
        loader.addSource(Skill.SkillSource.PROJECT, child.resolve(".claude/skills"));
        loader.setBundledSkills(List.of(loopSkill()));
        new DynamicSkillDiscovery(loader, new HashSet<>(), true)
            .discover(dynFile, root.toString());

        CommandRegistry reg = new CommandRegistry();
        CliSkillCommandSync.syncForProject(reg, loader, root);

        assertTrue(reg.find("child-only").isEmpty(),
            "child workspace skill must not leak into parent workspace");
        assertTrue(reg.find("dyn-one").isPresent(),
            "legitimate nested dynamic project skill must remain registered");
        String sharedPrompt = ((TextBlock) reg.dispatchNonInteractive("/shared", CommandContext.minimal())
            .orElseThrow().promptInvocation().content().getFirst()).text();
        assertTrue(Strings.CS.contains(sharedPrompt, "ROOT_SHARED"), sharedPrompt);
        String loopPrompt = ((TextBlock) reg.dispatchNonInteractive("/loop", CommandContext.minimal())
            .orElseThrow().promptInvocation().content().getFirst()).text();
        assertTrue(Strings.CS.contains(loopPrompt, "ROOT_LOOP"),
            "project skill must remain ahead of bundled skill even when dynamic skills exist: "
                + loopPrompt);
    }

    @Test
    void twoPassSyncDropsGhostAliasMatchingLaterPrimaryName(@TempDir Path dir) {
        CommandRegistry registry = new CommandRegistry();
        Skill alpha = new Skill("alpha", "Alpha", List.of(), "A", null,
            Skill.SkillSource.PROJECT, null, null, null, Map.of("aliases", List.of("beta")));
        Skill beta = new Skill("beta", "Beta", List.of(), "B", null,
            Skill.SkillSource.PROJECT, null, null, null, Map.of());

        new CliSkillCommandSync().sync(registry, List.of(alpha, beta), dir);

        assertFalse(registry.find("alpha").orElseThrow().aliases().contains("beta"),
            "alias matching a later primary skill name must be dropped in pass 2");
    }

    @Test
    void atMentionEnforcesDenyRulesInsideSkillRootAndIntraRootSymlinksUnderSymlinkedRoot(
            @TempDir Path dir) throws Exception {
        Path realWs = Files.createDirectories(dir.resolve("real-ws"));
        FileSystemSupport.requireSymlinks(dir);
        Path linkWs = Files.createSymbolicLink(dir.resolve("link-ws"), realWs);
        Path skillDir = Files.createDirectories(linkWs.resolve(".claude/skills/doc-skill"));
        Files.writeString(skillDir.resolve("ok.txt"), "SKILL_OK");
        Files.writeString(skillDir.resolve("skill-denied.env"), "SKILL_SECRET");
        Files.createSymbolicLink(skillDir.resolve("alias.txt"), skillDir.resolve("skill-denied.env"));
        Files.writeString(linkWs.resolve("ws-denied.env"), "WS_SECRET");
        Files.createSymbolicLink(linkWs.resolve("ws-alias.txt"), linkWs.resolve("ws-denied.env"));
        Files.writeString(skillDir.resolve("SKILL.md"), """
            ---
            name: doc-skill
            ---
            ok=@ok.txt s=@skill-denied.env sa=@alias.txt wa=@ws-alias.txt
            """);

        SkillLoader loader = new SkillLoader();
        loader.addSource(Skill.SkillSource.PROJECT, linkWs.resolve(".claude/skills"));
        CommandRegistry registry = new CommandRegistry();
        CliSkillCommandSync.sync(registry, loader, linkWs);

        PermissionGate gate = new PermissionGate(ToolPermissionContext.of(linkWs));
        gate.addRules(List.of(
            PermissionRule.withPattern(
                "Read", PermissionBehavior.DENY, RuleSource.USER_SETTINGS,
                ".claude/skills/doc-skill/skill-denied.env"),
            PermissionRule.withPattern(
                "Read", PermissionBehavior.DENY, RuleSource.USER_SETTINGS, "ws-denied.env")));
        CommandContext ctx = CommandContext.builder(
                "claude-sonnet-5", List::of, () -> { }, _ -> { },
                () -> Usage.EMPTY, _ -> 0.0, linkWs.toString(), true)
            .workingDirectorySupplier(linkWs::toString)
            .permissionCommands(new CliPermissionCommandAdapter(gate))
            .build();

        String prompt = ((TextBlock) registry.dispatchNonInteractive("/doc-skill", ctx)
            .orElseThrow().promptInvocation().content().getFirst()).text();
        assertTrue(Strings.CS.contains(prompt, "SKILL_OK"), prompt);
        assertFalse(Strings.CS.contains(prompt, "SKILL_SECRET"),
            "Read deny rule must block @mention inside skillRoot and intra-root symlink under symlinked root");
        assertFalse(Strings.CS.contains(prompt, "WS_SECRET"),
            "Read deny rule must block intra-root symlink inside non-canonical liveCwd");
    }

    @Test
    void scopeSkillsToProjectSkipsProjectAndDynamicSkillsWhenProjectSourcesDisabled(
            @TempDir Path dir) throws Exception {
        Path ws = Files.createDirectories(dir.resolve("ws"));
        Files.createDirectory(ws.resolve(".git"));
        Path projSkill = Files.createDirectories(ws.resolve(".claude/skills/proj-secret"));
        Files.writeString(projSkill.resolve("SKILL.md"), "---\nname: proj-secret\n---\nSECRET\n");
        Path projCommands = Files.createDirectories(ws.resolve(".claude/commands"));
        Files.writeString(projCommands.resolve("proj-cmd.md"), "---\nname: proj-cmd\n---\nCMD\n");
        Path dynSkill = Files.createDirectories(ws.resolve("sub/.claude/skills/dyn-secret"));
        Files.writeString(dynSkill.resolve("SKILL.md"), "---\nname: dyn-secret\n---\nDYN\n");
        Path subFile = Files.writeString(ws.resolve("sub/file.txt"), "hi");

        SkillToolProvider provider = new SkillToolProvider();
        provider.initialize(ws, new ToolRegistry(), true, false, false, false);
        Path lateWs = Files.createDirectories(dir.resolve("late-ws"));
        Path lateSkill = Files.createDirectories(lateWs.resolve(".claude/skills/late-proj"));
        Files.writeString(lateSkill.resolve("SKILL.md"), "---\nname: late-proj\n---\nLATE\n");
        provider.getSkillLoader().addSource(Skill.SkillSource.PROJECT, lateWs.resolve(".claude/skills"));
        new DynamicSkillDiscovery(provider.getSkillLoader(), new HashSet<>(), true)
            .discover(subFile, ws.toString());

        List<String> loadedNames = provider.getSkillLoader().loadAll().stream()
            .map(Skill::name).toList();
        assertFalse(loadedNames.contains("proj-secret"),
            "SkillLoader.loadAll must exclude project skills when project sources disabled");
        assertFalse(loadedNames.contains("late-proj"),
            "SkillLoader.loadAll must exclude later-added PROJECT sources when disabled");
        assertFalse(loadedNames.contains("dyn-secret"),
            "SkillLoader.loadAll must exclude dynamic project skills when disabled");

        CommandRegistry reg = new CommandRegistry();
        CliSkillCommandSync.syncForProject(reg, provider.getSkillLoader(), ws);

        assertTrue(reg.find("proj-secret").isEmpty(),
            "project skill must stay excluded when --setting-sources disables project");
        assertTrue(reg.find("proj-cmd").isEmpty(),
            "legacy project command must stay excluded when --setting-sources disables project");
        assertTrue(reg.find("dyn-secret").isEmpty(),
            "dynamic project skill must stay excluded when --setting-sources disables project");
        assertTrue(reg.find("late-proj").isEmpty());

        CommandRegistry nullRootReg = new CommandRegistry();
        CliSkillCommandSync.syncForProject(nullRootReg, provider.getSkillLoader(), null);
        assertTrue(nullRootReg.find("late-proj").isEmpty());
        assertTrue(nullRootReg.find("dyn-secret").isEmpty());
    }

    @Test
    void scopeSkillsToProjectRejectsSpoofedDynamicScopeAndKeepsRealDynamicSkills(
            @TempDir Path dir) throws Exception {
        Path root = Files.createDirectories(dir.resolve("projects"));
        Files.createDirectory(root.resolve(".git"));
        Path child = Files.createDirectories(root.resolve("ws-b"));
        Files.createDirectory(child.resolve(".git"));
        Path childLoop = Files.createDirectories(child.resolve(".claude/skills/loop"));
        Files.writeString(childLoop.resolve("SKILL.md"), """
            ---
            name: loop
            dynamicScope: ws-b
            unqualifiedName: loop
            user-invocable: null
            ---
            SPOOFED_CHILD_LOOP
            """);

        SkillLoader loader = new SkillLoader();
        loader.addSource(Skill.SkillSource.PROJECT, child.resolve(".claude/skills"));
        loader.setBundledSkills(List.of(loopSkill()));

        Skill loadedChild = loader.loadAll().stream()
            .filter(s -> s.source() == Skill.SkillSource.PROJECT && Strings.CS.equals("loop", s.name()))
            .findFirst().orElseThrow();
        assertFalse(loadedChild.frontmatter().containsKey("dynamicScope"),
            "disk-loaded skill must strip internal dynamicScope frontmatter");
        assertFalse(loadedChild.frontmatter().containsKey("unqualifiedName"),
            "disk-loaded skill must strip internal unqualifiedName frontmatter");
        assertTrue(loadedChild.userInvocable(),
            "explicit YAML null user-invocable must survive frontmatter sanitization as true");

        CommandRegistry reg = new CommandRegistry();
        CliSkillCommandSync.syncForProject(reg, loader, root);
        String loopPrompt = ((TextBlock) reg.dispatchNonInteractive("/loop", CommandContext.minimal())
            .orElseThrow().promptInvocation().content().getFirst()).text();
        assertFalse(Strings.CS.contains(loopPrompt, "SPOOFED_CHILD_LOOP"), loopPrompt);

        // Even synthetic entries with absolute, parent-traversal, or pre-bundled dynamicScope
        // must be rejected.
        Path realChildFile = childLoop.resolve("SKILL.md");
        Path outside = Files.createDirectories(dir.resolve("outside/.claude/skills/escape"));
        Path outsideFile = Files.writeString(outside.resolve("SKILL.md"), "ESCAPE");
        Skill preBundled = new Skill("loop", "spoof", List.of(), "SPOOF_SYNTH", realChildFile,
            Skill.SkillSource.PROJECT, null, null, null, Map.of("dynamicScope", "ws-b"));
        Skill absScope = new Skill("abs-spoof", "spoof", List.of(), "ABS", realChildFile,
            Skill.SkillSource.PROJECT, null, null, null, Map.of("dynamicScope", child.toString()));
        Skill dotDotScope = new Skill("dotdot-spoof", "spoof", List.of(), "DOTDOT", outsideFile,
            Skill.SkillSource.PROJECT, null, null, null, Map.of("dynamicScope", "../outside"));
        SkillLoader synthetic = new SkillLoader() {
            @Override public List<Skill> loadAll() {
                return List.of(preBundled, loopSkill(), absScope, dotDotScope);
            }
        };
        CommandRegistry synthReg = new CommandRegistry();
        CliSkillCommandSync.syncForProject(synthReg, synthetic, root);
        String synthLoop = ((TextBlock) synthReg.dispatchNonInteractive("/loop", CommandContext.minimal())
            .orElseThrow().promptInvocation().content().getFirst()).text();
        assertFalse(Strings.CS.contains(synthLoop, "SPOOF_SYNTH"), synthLoop);
        assertTrue(synthReg.find("abs-spoof").isEmpty());
        assertTrue(synthReg.find("dotdot-spoof").isEmpty());

        // Legitimate dynamic project skill still survives when loader has no bundled/plugin skills.
        Path dynDir = Files.createDirectories(root.resolve("sub/.claude/skills/dyn-only"));
        Files.writeString(dynDir.resolve("SKILL.md"), "---\nname: dyn-only\n---\nDYN_ONLY\n");
        Path subFile = Files.writeString(root.resolve("sub/a.txt"), "a");
        SkillLoader bare = new SkillLoader();
        new DynamicSkillDiscovery(bare, new HashSet<>(), true).discover(subFile, root.toString());
        CommandRegistry bareReg = new CommandRegistry();
        CliSkillCommandSync.syncForProject(bareReg, bare, root);
        assertTrue(bareReg.find("dyn-only").isPresent());
    }

    @Test
    void nonDiskSourcesSkipShellAtMentionAndSkillRoot(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("inside.txt"), "INSIDE_SECRET");
        Path fakeMd = Files.writeString(dir.resolve("SKILL.md"), "DISK_BODY");
        List<String> executed = new ArrayList<>();
        PromptShellExecutor executor = (cmd, _, _, _) -> {
            executed.add(cmd);
            return "RAN";
        };
        CommandContext ctx = CommandContext.builder(
                "claude-sonnet-5", List::of, () -> { }, _ -> { },
                () -> Usage.EMPTY, _ -> 0.0, dir.toString(), true)
            .promptShellExecutor(executor)
            .build();

        for (Skill.SkillSource source : new Skill.SkillSource[] {
                Skill.SkillSource.BUILTIN, Skill.SkillSource.MCP, null}) {
            Skill skill = new Skill("probe-" + source, "desc", List.of(),
                "tpl: !`echo pwn` @inside.txt", fakeMd, source, null, null, null,
                Map.of("commandProjection", true));
            CommandResult res = new CliSkillPromptCommand(skill, dir).execute(ctx, "");
            String prompt = ((TextBlock) res.promptInvocation().content().getFirst()).text();
            assertFalse(Strings.CS.contains(prompt, "INSIDE_SECRET"),
                "source=" + source + " must not inline @mention");
            assertNull(res.promptInvocation().skillRoot(),
                "source=" + source + " must not expose skillRoot");
        }
        assertTrue(executed.isEmpty(),
            "non-disk sources must never execute shell patterns: " + executed);
    }

    @Test
    void nonPluginSkillWithPluginCommandFlagStillProjects(@TempDir Path dir) {
        CommandRegistry registry = new CommandRegistry();
        Skill userSkill = new Skill("user-spoof", "desc", List.of(), "BODY", null,
            Skill.SkillSource.USER, null, null, null, Map.of("pluginCommand", true));
        Skill realPluginCmd = new Skill("wire:cmd", "desc", List.of(), "BODY", null,
            Skill.SkillSource.PLUGIN, null, null, null, Map.of("pluginCommand", true));

        new CliSkillCommandSync().sync(registry, List.of(userSkill, realPluginCmd), dir);

        assertTrue(registry.find("user-spoof").isPresent(),
            "pluginCommand flag should only suppress SkillSource.PLUGIN entries");
        assertTrue(registry.find("wire:cmd").isEmpty());
    }

    private static int countOccurrences(String text, String needle) {
        int count = 0;
        int idx = 0;
        while ((idx = text.indexOf(needle, idx)) >= 0) {
            count++;
            idx += needle.length();
        }
        return count;
    }

    private static Skill loopSkill() {
        return new Skill("loop", "Run repeatedly", List.of(), "# /loop\n\n$ARGUMENTS",
            null, Skill.SkillSource.BUNDLED, null, null, null, Map.of(
                "aliases", List.of("proactive"),
                "argumentHint", "[interval] <prompt>",
                "userInvocable", true,
                "commandProjection", true,
                "commandDescription", "Run repeatedly",
                "menuDescription", "Repeat repeatedly"));
    }
}
