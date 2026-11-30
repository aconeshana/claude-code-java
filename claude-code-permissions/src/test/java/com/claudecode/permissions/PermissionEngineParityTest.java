package com.claudecode.permissions;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;


class PermissionEngineParityTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private PermissionEngine engine;

    /**
     * Working directory for the cases that need a real file on disk. It must be a
     * temporary directory rather than a path inside the project: the earlier
     * version wrote into the gitignored {@code claude-code-permissions/target/}
     * without creating it, so these cases passed only on a tree that already had
     * build leftovers and failed on every fresh checkout.
     */
    @TempDir
    private Path workDir;

    @BeforeEach
    void setUp() {
        engine = new PermissionEngine();
    }

    private static JsonNode input(String key, String value) {
        ObjectNode node = MAPPER.createObjectNode();
        node.put(key, value);
        return node;
    }

    // Finding 1: content (path) rules are bucketed by the canonical file-tool name
    // (FILE_EDIT_TOOL_NAME="Edit" / FILE_READ_TOOL_NAME="Read"). An "Edit(...)" rule
    // must also match Write / NotebookEdit invocations. Only content rules bucket —
    // a bare rule keeps strict name matching.

    @Test
    void editBucketRuleAllowsWriteAndNotebookEditTools() throws Exception {
        // The working directory must be absolute and symlink-resolved: the file
        // matcher roots relative path rules at it; a literal "." would make
        // isWithin(candidate, ".") fail and the allow rule would never fire.
        // The rule keeps a nested pattern so the relative match spans a directory
        // separator rather than a bare file name.
        Path cwd = workDir.toRealPath();
        Path rel = cwd.resolve("nested/perm-rel.txt");
        Files.createDirectories(rel.getParent());
        Files.writeString(rel, "x");

        ToolPermissionContext ctx = ToolPermissionContext.builder()
            .workingDirectory(cwd)
            .mode(PermissionMode.DEFAULT)
            .rules(List.of(PermissionRule.withPattern("Edit", PermissionBehavior.ALLOW,
                RuleSource.SESSION, "nested/perm-rel.txt")))
            .build();
        // Write / NotebookEdit in DEFAULT mode are not auto-allowed inside the WD,
        // so Allow can only come from the Edit-bucket rule matching these tools.
        assertInstanceOf(PermissionDecision.Allow.class,
            engine.evaluateDetailed("Write", input("file_path", rel.toString()), ctx).decision());
        assertInstanceOf(PermissionDecision.Allow.class,
            engine.evaluateDetailed("NotebookEdit", input("notebook_path", rel.toString()), ctx).decision());
        // The same rule also matches a literal Edit invocation.
        assertInstanceOf(PermissionDecision.Allow.class,
            engine.evaluateDetailed("Edit", input("file_path", rel.toString()), ctx).decision());
    }

    // Finding 4: trailing /** must be glob-aware, not a literal prefix compare.
    // "foo-*/**" must match "foo-bar/baz" (segment glob in the prefix) and the
    // bare "foo-bar" directory, but must NOT match a mid-path "x/foo-bar/baz".
    @Test
    void globPrefixDoubleStarMatchesSegmentGlob() {
        ToolPermissionContext ctx = ToolPermissionContext.builder()
            .workingDirectory(Path.of("/wd"))
            .mode(PermissionMode.DEFAULT)
            .rules(List.of(PermissionRule.withPattern("Edit", PermissionBehavior.ALLOW,
                RuleSource.SESSION, "foo-*/**")))
            .build();
        assertInstanceOf(PermissionDecision.Allow.class,
            engine.evaluateDetailed("Edit", input("file_path", "/wd/foo-bar/baz"), ctx).decision());
        assertInstanceOf(PermissionDecision.Allow.class,
            engine.evaluateDetailed("Edit", input("file_path", "/wd/foo-bar"), ctx).decision());
        assertInstanceOf(PermissionDecision.Ask.class,
            engine.evaluateDetailed("Edit", input("file_path", "/wd/x/foo-bar/baz"), ctx).decision());
        assertInstanceOf(PermissionDecision.Ask.class,
            engine.evaluateDetailed("Edit", input("file_path", "/wd/foobar/baz"), ctx).decision());
    }


    // runs BEFORE the 1.7 safety check). Editing on would
    // otherwise hit the safety gate and return Ask.
    @Test
    void sessionClaudeFolderAllowBypassesSafety(@TempDir Path dir) throws Exception {
        Path cwd = dir.toRealPath();
        Path settings = cwd.resolve(".claude/settings.json");
        Files.createDirectories(settings.getParent());
        Files.writeString(settings, "{}");

        ToolPermissionContext ctx = ToolPermissionContext.builder()
            .workingDirectory(cwd)
            .mode(PermissionMode.DEFAULT)
            .rules(List.of(PermissionRule.withPattern("Edit", PermissionBehavior.ALLOW,
                RuleSource.SESSION, "/.claude/**")))
            .build();
        assertInstanceOf(PermissionDecision.Allow.class,
            engine.evaluateDetailed("Write", input("file_path", settings.toString()), ctx).decision());
    }

    // Negative: the 1.6 bypass is restricted to SESSION-sourced rules and to
    // patterns ending in /**, so a project-scoped .claude rule (or a session rule
    // without /**) must NOT bypass the safety gate.
    @Test
    void nonSessionClaudeFolderRuleDoesNotBypassSafety(@TempDir Path dir) throws Exception {
        Path cwd = dir.toRealPath();
        Path settings = cwd.resolve(".claude/settings.json");
        Files.createDirectories(settings.getParent());
        Files.writeString(settings, "{}");

        ToolPermissionContext projectScoped = ToolPermissionContext.builder()
            .workingDirectory(cwd)
            .mode(PermissionMode.DEFAULT)
            .rules(List.of(PermissionRule.withPattern("Edit", PermissionBehavior.ALLOW,
                RuleSource.PROJECT_SETTINGS, "/.claude/**")))
            .build();
        assertInstanceOf(PermissionDecision.Ask.class,
            engine.evaluateDetailed("Write", input("file_path", settings.toString()), projectScoped).decision());

        ToolPermissionContext noGlob = ToolPermissionContext.builder()
            .workingDirectory(cwd)
            .mode(PermissionMode.DEFAULT)
            .rules(List.of(PermissionRule.withPattern("Edit", PermissionBehavior.ALLOW,
                RuleSource.SESSION, "/.claude")))
            .build();
        assertInstanceOf(PermissionDecision.Ask.class,
            engine.evaluateDetailed("Write", input("file_path", settings.toString()), noGlob).decision());
    }


    // ordinary path-safety asks. In bypassPermissions, sensitive file writes and
    // untrusted network reads therefore fall through to the mode Allow. Explicit
    // ask/deny rules remain higher-priority checks.
    @Test
    void bypassModeSkipsOrdinaryPathSafetyChecks(@TempDir Path dir) {
        Path cwd = dir.toAbsolutePath().normalize();
        ToolPermissionContext bypass = ToolPermissionContext.builder()
            .workingDirectory(cwd)
            .mode(PermissionMode.BYPASS_PERMISSIONS)
            .build();

        assertInstanceOf(PermissionDecision.Allow.class,
            engine.evaluateDetailed("Write",
                input("file_path", cwd.resolve(".git/config").toString()), bypass).decision());
        assertInstanceOf(PermissionDecision.Allow.class,
            engine.evaluateDetailed("Write",
                input("file_path", cwd.resolve(".claude/settings.json").toString()), bypass).decision());
        assertInstanceOf(PermissionDecision.Allow.class,
            engine.evaluateDetailed("Read",
                input("file_path", "//server/share/file.txt"), bypass).decision());
    }

    @Test
    void defaultModeStillAsksForSensitivePaths(@TempDir Path dir) {
        Path cwd = dir.toAbsolutePath().normalize();
        ToolPermissionContext defaults = ToolPermissionContext.builder()
            .workingDirectory(cwd)
            .mode(PermissionMode.DEFAULT)
            .build();

        assertInstanceOf(PermissionDecision.Ask.class,
            engine.evaluateDetailed("Write",
                input("file_path", cwd.resolve(".git/config").toString()), defaults).decision());
        assertInstanceOf(PermissionDecision.Ask.class,
            engine.evaluateDetailed("Read",
                input("file_path", "//server/share/file.txt"), defaults).decision());
    }

    // An explicit DENY rule outranks bypass; an explicit ASK rule does not.
    //
    // The ask half was previously asserted the other way round, which is what made
    // a bypassed session prompt on every write. The original's rule layer returns
    // its ask as a tool-level verdict (2.1.311's Bash `_8` returns
    // `{behavior:"ask", decisionReason:{type:"rule"}}` and its callers pass it up
    // unchanged), and the mode layer then adjudicates it against the same
    // effective-mode predicate that decides everything else. `bypassPermissions`
    // there is grouped with `default` — it is the mode layer, not the rule layer,
    // that owns the bypass outcome. Deny is evaluated ahead of both and is never
    // swallowed.
    @Test
    void bypassModeStillRespectsExplicitDenyRulesButSwallowsExplicitAskRules(@TempDir Path dir) {
        Path cwd = dir.toAbsolutePath().normalize();
        Path sensitive = cwd.resolve(".git/config");
        ToolPermissionContext explicitAsk = ToolPermissionContext.builder()
            .workingDirectory(cwd)
            .mode(PermissionMode.BYPASS_PERMISSIONS)
            .rules(List.of(PermissionRule.of(
                "Write", PermissionBehavior.ASK, RuleSource.PROJECT_SETTINGS)))
            .build();
        ToolPermissionContext explicitDeny = ToolPermissionContext.builder()
            .workingDirectory(cwd)
            .mode(PermissionMode.BYPASS_PERMISSIONS)
            .rules(List.of(PermissionRule.of(
                "Write", PermissionBehavior.DENY, RuleSource.POLICY_SETTINGS)))
            .build();

        assertInstanceOf(PermissionDecision.Allow.class,
            engine.evaluateDetailed("Write",
                input("file_path", sensitive.toString()), explicitAsk).decision());
        assertInstanceOf(PermissionDecision.Deny.class,
            engine.evaluateDetailed("Write",
                input("file_path", sensitive.toString()), explicitDeny).decision());
    }

    // Sanity check on the ask rule itself: outside bypass it must still ask, so the
    // swallowing above is attributable to the mode and not to the rule being lost.
    @Test
    void explicitAskRuleStillAsksOutsideBypass(@TempDir Path dir) {
        Path cwd = dir.toAbsolutePath().normalize();
        ToolPermissionContext defaults = ToolPermissionContext.builder()
            .workingDirectory(cwd)
            .mode(PermissionMode.DEFAULT)
            .rules(List.of(PermissionRule.of(
                "Write", PermissionBehavior.ASK, RuleSource.PROJECT_SETTINGS)))
            .build();

        assertInstanceOf(PermissionDecision.Ask.class,
            engine.evaluateDetailed("Write",
                input("file_path", cwd.resolve(".git/config").toString()),
                defaults).decision());
    }

    // dontAsk turns the swallowed ask into a deny, not an allow: bypass and dontAsk
    // differ in what an ordinary ask becomes. Getting this wrong would let a
    // dontAsk session write where it must refuse.
    @Test
    void dontAskModeDeniesARuleSourcedAsk(@TempDir Path dir) {
        Path cwd = dir.toAbsolutePath().normalize();
        ToolPermissionContext dontAsk = ToolPermissionContext.builder()
            .workingDirectory(cwd)
            .mode(PermissionMode.DONT_ASK)
            .rules(List.of(PermissionRule.of(
                "Write", PermissionBehavior.ASK, RuleSource.PROJECT_SETTINGS)))
            .build();

        assertInstanceOf(PermissionDecision.Deny.class,
            engine.evaluateDetailed("Write",
                input("file_path", cwd.resolve(".git/config").toString()),
                dontAsk).decision());
    }

    // Finding 8: an unrecognized content rule (input has no known field such as
    // file_path/command/content) must NOT match the whole serialized JSON — it
    // returns null and falls through to the mode decision (Ask in DEFAULT mode),
    // instead of letting input.toString spuriously match a glob.
    @Test
    void unrecognizedContentRuleDoesNotMatchWholeJson() {
        ToolPermissionContext ctx = ToolPermissionContext.builder()
            .workingDirectory(Path.of("."))
            .mode(PermissionMode.DEFAULT)
            .rules(List.of(PermissionRule.withPattern("StrangeTool", PermissionBehavior.ALLOW,
                RuleSource.SESSION, "*")))
            .build();
        // No recognized field → the rule must not fire.
        ObjectNode weird = MAPPER.createObjectNode();
        weird.put("weird", "value");
        assertInstanceOf(PermissionDecision.Ask.class,
            engine.evaluateDetailed("StrangeTool", weird, ctx).decision());
        // A recognized "content" field IS extracted and matched.
        ObjectNode withContent = MAPPER.createObjectNode();
        withContent.put("content", "hello");
        ToolPermissionContext contentCtx = ToolPermissionContext.builder()
            .workingDirectory(Path.of("."))
            .mode(PermissionMode.DEFAULT)
            .rules(List.of(PermissionRule.withPattern("StrangeTool", PermissionBehavior.ALLOW,
                RuleSource.SESSION, "hello")))
            .build();
        assertInstanceOf(PermissionDecision.Allow.class,
            engine.evaluateDetailed("StrangeTool", withContent, contentCtx).decision());
    }

    // A rule-sourced ask is an ordinary ask: bypassPermissions still swallows it.
    // The original routes every decision through the effective-mode predicate
    // (2.1.311 `fu`, `mode==="bypassPermissions" || mode==="plan" && isBypassPermissionsModeAvailable`)
    // and only a bypass-immune circuit breaker may survive; the rule that produced
    // the ask is irrelevant to that. Returning the ask rule first is what made the
    // WebUI prompt on every out-of-directory write even with Bypass on.
    @Test
    void bypassModeSwallowsRuleSourcedAsk(@TempDir Path dir) throws Exception {
        Path cwd = dir.toRealPath();
        ToolPermissionContext bypass = ToolPermissionContext.builder()
            .workingDirectory(cwd)
            .mode(PermissionMode.BYPASS_PERMISSIONS)
            .rules(List.of(PermissionRule.withPattern("Write", PermissionBehavior.ASK,
                RuleSource.PROJECT_SETTINGS, "scratch/**")))
            .build();

        assertInstanceOf(PermissionDecision.Allow.class,
            engine.evaluateDetailed("Write",
                input("file_path", cwd.resolve("scratch/inspect_head.py").toString()),
                bypass).decision());
    }

    // The same swallowing applies to plan-entered-from-bypass, which is the other
    // half of the effective-mode predicate. Plain plan (no bypass at launch) must
    // still ask.
    @Test
    void planCarriedBypassAlsoSwallowsRuleSourcedAsk(@TempDir Path dir) throws Exception {
        Path cwd = dir.toRealPath();
        ToolPermissionContext carried = new ToolPermissionContext(
            cwd, PermissionMode.PLAN,
            List.of(PermissionRule.withPattern("Write", PermissionBehavior.ASK,
                RuleSource.PROJECT_SETTINGS, "scratch/**")),
            Map.of(), PermissionPathContext.defaults(cwd), true);

        assertInstanceOf(PermissionDecision.Allow.class,
            engine.evaluateDetailed("Write",
                input("file_path", cwd.resolve("scratch/inspect_head.py").toString()),
                carried).decision());
    }

    // An explicit deny rule outranks bypass in both the original and here; the
    // swallowing must not turn a deny into an allow.
    @Test
    void bypassModeStillHonoursDenyRuleDespiteSwallowingAsks(@TempDir Path dir) throws Exception {
        Path cwd = dir.toRealPath();
        ToolPermissionContext bypass = ToolPermissionContext.builder()
            .workingDirectory(cwd)
            .mode(PermissionMode.BYPASS_PERMISSIONS)
            .rules(List.of(
                PermissionRule.withPattern("Write", PermissionBehavior.DENY,
                    RuleSource.POLICY_SETTINGS, "scratch/**"),
                PermissionRule.withPattern("Write", PermissionBehavior.ASK,
                    RuleSource.PROJECT_SETTINGS, "scratch/**")))
            .build();

        assertInstanceOf(PermissionDecision.Deny.class,
            engine.evaluateDetailed("Write",
                input("file_path", cwd.resolve("scratch/inspect_head.py").toString()),
                bypass).decision());
    }

    @Test
    void readBucketRuleAllowsGrepTool() {
        ToolPermissionContext ctx = ToolPermissionContext.builder()
            .workingDirectory(Path.of("/wd"))
            .mode(PermissionMode.DEFAULT)
            .rules(List.of(PermissionRule.withPattern("Read", PermissionBehavior.ALLOW,
                RuleSource.SESSION, "data.log")))
            .build();
        assertInstanceOf(PermissionDecision.Allow.class,
            engine.evaluateDetailed("Grep", input("file_path", "/wd/data.log"), ctx).decision());
    }


    // Finding 1, inverse direction: the bucket is one-way. A "Write(...)" rule must
    // NOT allow an Edit invocation, because the lookup always fetches rules by the
    // canonical "Edit" bucket name, never "Write".
    @Test
    void writeRuleDoesNotMatchEditTool() throws Exception {
        Path cwd = workDir.toRealPath();
        Path rel = cwd.resolve("nested/perm-rel.txt");
        Files.createDirectories(rel.getParent());
        Files.writeString(rel, "x");

        ToolPermissionContext ctx = ToolPermissionContext.builder()
            .workingDirectory(cwd)
            .mode(PermissionMode.DEFAULT)
            .rules(List.of(PermissionRule.withPattern("Write", PermissionBehavior.ALLOW,
                RuleSource.SESSION, "nested/perm-rel.txt")))
            .build();
        assertInstanceOf(PermissionDecision.Ask.class,
            engine.evaluateDetailed("Edit", input("file_path", rel.toString()), ctx).decision());
    }

    // Finding 2: legacy :* prefix syntax (e.g. "git:*") was dead — the regex builder
    // turned it into the literal "git:*" and matched nothing. It must now match the
    // command itself or a "command " word-boundary prefix.
    @Test
    void colonStarPrefixMatchesBashCommand() {
        ToolPermissionContext ctx = ToolPermissionContext.builder()
            .workingDirectory(Path.of("."))
            .mode(PermissionMode.DEFAULT)
            .rules(List.of(PermissionRule.withPattern("Bash", PermissionBehavior.ALLOW,
                RuleSource.SESSION, "git:*")))
            .build();
        assertInstanceOf(PermissionDecision.Allow.class,
            engine.evaluateDetailed("Bash", input("command", "git status"), ctx).decision());
        assertInstanceOf(PermissionDecision.Allow.class,
            engine.evaluateDetailed("Bash", input("command", "git"), ctx).decision());
        // Word boundary: "gitx" must not satisfy the "git:*" prefix.
        assertInstanceOf(PermissionDecision.Ask.class,
            engine.evaluateDetailed("Bash", input("command", "gitx"), ctx).decision());
        // Unrelated command is not allowed.
        assertInstanceOf(PermissionDecision.Ask.class,
            engine.evaluateDetailed("Bash", input("command", "rm -rf /"), ctx).decision());
    }

    // Finding 5: DENY/ASK path rules must also block the resolved symlink form

    @Test
    void denyRuleBlocksSymlinkTarget(@TempDir Path dir) throws Exception {
        // Follow links so the rule root and the symlink-resolved candidate share the
        // same canonical spelling (avoids the macOS /tmp -> /private/tmp rewrite).
        Path realDir = dir.toRealPath();
        Path secret = realDir.resolve("secret.txt");
        Files.writeString(secret, "x");
        Path link = realDir.resolve("link.txt");
        Files.createSymbolicLink(link, secret);

        ToolPermissionContext ctx = ToolPermissionContext.builder()
            .workingDirectory(realDir)
            .mode(PermissionMode.DEFAULT)
            .rules(List.of(PermissionRule.withPattern("Read", PermissionBehavior.DENY,
                RuleSource.SESSION, "secret.txt")))
            .build();
        // Reading through the symlink must still be denied.
        assertInstanceOf(PermissionDecision.Deny.class,
            engine.evaluateDetailed("Read", input("file_path", link.toString()), ctx).decision());
    }
}
