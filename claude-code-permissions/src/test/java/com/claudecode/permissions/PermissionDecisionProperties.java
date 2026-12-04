package com.claudecode.permissions;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.LinkedHashMap;
import java.util.Map;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.Combinators;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import java.nio.file.Path;
import java.util.List;
import org.apache.commons.lang3.Strings;
import static org.junit.jupiter.api.Assertions.*;

/** CP-3 Permission decision consistency property-based tests. */
class PermissionDecisionProperties {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private final PermissionEngine engine = new PermissionEngine();

    // ========== Property: Determinism — same rules + same input → same decision ==========

    @Property(tries = 200)
    void sameRulesAndInputProduceSameDecision(
        @ForAll("toolNames") String toolName,
        @ForAll("toolInputs") JsonNode input,
        @ForAll("permissionContexts") ToolPermissionContext context
    ) {
        PermissionDecision first = engine.evaluateDetailed(toolName, input, context).decision();
        PermissionDecision second = engine.evaluateDetailed(toolName, input, context).decision();

        assertEquals(first, second,
            "Same rules + same input must always produce the same decision");
    }

    // ========== Property: Deny rules take precedence over allow rules ==========

    @Property(tries = 200)
    void denyRulesTakePrecedenceOverAllowRules(
        @ForAll("toolNames") String toolName,
        @ForAll("toolInputs") JsonNode input,
        @ForAll("ruleSources") RuleSource denySource,
        @ForAll("ruleSources") RuleSource allowSource
    ) {
        List<PermissionRule> rules = List.of(
            PermissionRule.of(toolName, PermissionBehavior.DENY, denySource),
            PermissionRule.of(toolName, PermissionBehavior.ALLOW, allowSource)
        );

        ToolPermissionContext context = ToolPermissionContext.builder()
            .workingDirectory(Path.of("."))
            .mode(PermissionMode.DEFAULT)
            .rules(rules)
            .build();

        PermissionDecision decision = engine.evaluateDetailed(toolName, input, context).decision();

        assertInstanceOf(PermissionDecision.Deny.class, decision,
            "Deny rules must always take precedence over allow rules");
    }

    // ========== Property: BYPASS_PERMISSIONS mode always returns ALLOW ==========

    @Property(tries = 200)
    void bypassPermissionsModeAlwaysAllows(
        @ForAll("toolNames") String toolName,
        @ForAll("toolInputs") JsonNode input,
        @ForAll("allowOnlyRules") List<PermissionRule> allowRules
    ) {
        ToolPermissionContext context = ToolPermissionContext.builder()
            .workingDirectory(Path.of("."))
            .mode(PermissionMode.BYPASS_PERMISSIONS)
            .rules(allowRules)
            .build();

        PermissionDecision decision = engine.evaluateDetailed(toolName, input, context).decision();

        assertInstanceOf(PermissionDecision.Allow.class, decision,
            "BYPASS_PERMISSIONS mode must always return ALLOW when no deny rules exist");
    }

    // ========== Property: Rule CRUD operations preserve other rules ==========

    @Property(tries = 200)
    void addRulesPreservesExistingRules(
        @ForAll("permissionRuleLists") List<PermissionRule> existingRules,
        @ForAll("permissionRuleLists") List<PermissionRule> newRules
    ) {
        ToolPermissionContext original = ToolPermissionContext.builder()
            .workingDirectory(Path.of("."))
            .mode(PermissionMode.DEFAULT)
            .rules(existingRules)
            .build();

        ToolPermissionContext updated = original.addRules(newRules);

        // All existing rules should still be present
        for (PermissionRule existing : existingRules) {
            assertTrue(updated.rules().contains(existing),
                "Existing rule must be preserved after addRules: " + existing);
        }

        // All new rules should be present
        for (PermissionRule added : newRules) {
            assertTrue(updated.rules().contains(added),
                "New rule must be present after addRules: " + added);
        }

        // Total size should be sum
        assertEquals(existingRules.size() + newRules.size(), updated.rules().size(),
            "Total rules count must be sum of existing + new");
    }

    @Property(tries = 200)
    void removeRulesPreservesNonMatchingRules(
        @ForAll("permissionRuleLists") List<PermissionRule> rules,
        @ForAll("ruleSources") RuleSource sourceToRemove
    ) {
        ToolPermissionContext original = ToolPermissionContext.builder()
            .workingDirectory(Path.of("."))
            .mode(PermissionMode.DEFAULT)
            .rules(rules)
            .build();

        ToolPermissionContext updated = original.removeRules(r -> r.source() == sourceToRemove);

        // Non-matching rules should be preserved
        List<PermissionRule> expectedRemaining = rules.stream()
            .filter(r -> r.source() != sourceToRemove)
            .toList();

        assertEquals(expectedRemaining, updated.rules(),
            "Non-matching rules must be preserved after removeRules");
    }

    @Property(tries = 200)
    void replaceRulesReplacesAllRules(
        @ForAll("permissionRuleLists") List<PermissionRule> originalRules,
        @ForAll("permissionRuleLists") List<PermissionRule> replacementRules
    ) {
        ToolPermissionContext original = ToolPermissionContext.builder()
            .workingDirectory(Path.of("."))
            .mode(PermissionMode.DEFAULT)
            .rules(originalRules)
            .build();

        ToolPermissionContext updated = original.replaceRules(replacementRules);

        assertEquals(replacementRules, updated.rules(),
            "replaceRules must completely replace all rules");
    }

    // ========== Property: Mode transitions preserve rules and directories ==========

    @Property(tries = 200)
    void modeTransitionsPreserveRulesAndDirs(
        @ForAll("permissionContexts") ToolPermissionContext original,
        @ForAll("permissionModes") PermissionMode newMode
    ) {
        ToolPermissionContext updated = original.setMode(newMode);

        assertEquals(newMode, updated.mode(),
            "Mode must be updated");
        assertEquals(original.rules(), updated.rules(),
            "Rules must be preserved after mode change");
        assertEquals(original.additionalDirs(), updated.additionalDirs(),
            "Additional directories must be preserved after mode change");
        assertEquals(original.workingDirectory(), updated.workingDirectory(),
            "Working directory must be preserved after mode change");
    }

    // ========== Property: Directory CRUD preserves rules and mode ==========

    @Property(tries = 100)
    void addDirectoriesPreservesRulesAndMode(
        @ForAll("permissionContexts") ToolPermissionContext original,
        @ForAll("pathLists") List<Path> newDirs
    ) {
        ToolPermissionContext updated = original.addDirectories(newDirs);

        assertEquals(original.mode(), updated.mode(),
            "Mode must be preserved after adding directories");
        assertEquals(original.rules(), updated.rules(),
            "Rules must be preserved after adding directories");

        // All original dirs should still be present
        for (Path dir : original.additionalDirs().keySet()) {
            assertTrue(updated.additionalDirs().containsKey(dir),
                "Existing directory must be preserved: " + dir);
        }
    }

    // ========== Property: Immutability — original context is never modified ==========

    @Property(tries = 100)
    void mutationOperationsAreImmutable(
        @ForAll("permissionContexts") ToolPermissionContext original,
        @ForAll("permissionModes") PermissionMode newMode,
        @ForAll("permissionRuleLists") List<PermissionRule> newRules
    ) {
        // Capture original state
        PermissionMode origMode = original.mode();
        List<PermissionRule> origRules = List.copyOf(original.rules());
        List<Path> origDirs = List.copyOf(original.additionalDirs().keySet());

        // Perform mutations
        original.setMode(newMode);
        original.addRules(newRules);
        original.replaceRules(newRules);
        original.removeRules(_ -> true);
        original.addDirectories(List.of(Path.of("/tmp/new")));
        original.removeDirectories(List.of(Path.of("/tmp/new")));

        // Original must be unchanged
        assertEquals(origMode, original.mode(), "Original mode must not change");
        assertEquals(origRules, original.rules(), "Original rules must not change");
        assertEquals(origDirs, List.copyOf(original.additionalDirs().keySet()), "Original dirs must not change");
    }

    // ========== Property: DONT_ASK mode never returns Ask ==========

    @Property(tries = 200)
    void dontAskModeNeverProducesAskDecision(
        @ForAll("toolNames") String toolName,
        @ForAll("toolInputs") JsonNode input,
        @ForAll("permissionRuleLists") List<PermissionRule> rules
    ) {
        ToolPermissionContext context = ToolPermissionContext.builder()
            .workingDirectory(Path.of("."))
            .mode(PermissionMode.DONT_ASK)
            .rules(rules)
            .build();

        PermissionDecision decision = engine.evaluateDetailed(toolName, input, context).decision();
        assertFalse(decision instanceof PermissionDecision.Ask,
            "DONT_ASK mode must convert every Ask into Deny and never prompt: got " + decision);
    }

    // ========== Property: PLAN mode never auto-allows write tools and denies file writes ==========

    @Property(tries = 200)
    void planModeBlocksWriteToolsWithoutAllowRules(
        @ForAll("writeToolNames") String writeTool,
        @ForAll("toolInputs") JsonNode input,
        @ForAll("nonAllowRuleLists") List<PermissionRule> nonAllowRules
    ) {
        ToolPermissionContext context = ToolPermissionContext.builder()
            .workingDirectory(Path.of("/workspace/project"))
            .mode(PermissionMode.PLAN)
            .rules(nonAllowRules)
            .build();

        PermissionDecision decision = engine.evaluateDetailed(writeTool, input, context).decision();
        assertFalse(decision instanceof PermissionDecision.Allow,
            "PLAN mode must never allow write/shell tools when no explicit allow rule matches: " + writeTool);

        if (!Strings.CS.equals("Bash", writeTool)) {
            JsonNode fileTarget = createInput("file_path", "/workspace/project/src/App.java");
            PermissionDecision fileDecision = engine.evaluateDetailed(writeTool, fileTarget, context).decision();
            assertInstanceOf(PermissionDecision.Deny.class, fileDecision,
                "PLAN mode must strictly deny non-plan file writes: " + writeTool);
        }
    }

    // ========== Property: Bypass-immune AskBreaker survives BYPASS_PERMISSIONS unless denied ==========

    @Property(tries = 200)
    void bypassImmuneAskBreakerSurvivesBypassPermissionsUnlessDenied(
        @ForAll("toolNames") String toolName,
        @ForAll("toolInputs") JsonNode input,
        @ForAll("allowOnlyRules") List<PermissionRule> allowRules
    ) {
        ToolPermissionContext context = ToolPermissionContext.builder()
            .workingDirectory(Path.of("."))
            .mode(PermissionMode.BYPASS_PERMISSIONS)
            .rules(allowRules)
            .build();
        PermissionDecision.Ask dangerousAsk = new PermissionDecision.Ask(
            "/", input, "Dangerous rm operation", null, null, List.of(),
            PermissionDecision.Ask.AskBreaker.DANGEROUS_REMOVAL);

        PermissionDecision merged = engine.evaluateDetailed(
            toolName, input, context, dangerousAsk).decision();
        assertInstanceOf(PermissionDecision.Ask.class, merged,
            "Bypass-immune AskBreaker must still surface in BYPASS_PERMISSIONS mode");
    }

    // ========== Arbitraries ==========

    @Provide
    Arbitrary<String> writeToolNames() {
        return Arbitraries.of("Bash", "Write", "Edit", "NotebookEdit");
    }

    @Provide
    Arbitrary<List<PermissionRule>> nonAllowRuleLists() {
        return Combinators.combine(
            toolNames(),
            Arbitraries.of(PermissionBehavior.DENY, PermissionBehavior.ASK),
            ruleSources()
        ).as(PermissionRule::of).list().ofMinSize(0).ofMaxSize(4);
    }

    @Provide
    Arbitrary<String> toolNames() {
        return Arbitraries.of("Bash", "Write", "Edit", "Read", "Grep", "Glob", "NotebookEdit");
    }

    @Provide
    Arbitrary<JsonNode> toolInputs() {
        return Arbitraries.of(
            createInput("command", "ls -la"),
            createInput("command", "git status"),
            createInput("command", "rm -rf /"),
            createInput("file_path", "/tmp/test.txt"),
            createInput("path", "/home/user/file.java"),
            MAPPER.createObjectNode()
        );
    }

    @Provide
    Arbitrary<PermissionMode> permissionModes() {
        return Arbitraries.of(PermissionMode.values());
    }

    @Provide
    Arbitrary<RuleSource> ruleSources() {
        return Arbitraries.of(RuleSource.values());
    }

    @Provide
    Arbitrary<PermissionRule> permissionRules() {
        return Combinators.combine(
            toolNames(),
            Arbitraries.of(PermissionBehavior.ALLOW, PermissionBehavior.DENY, PermissionBehavior.ASK),
            ruleSources()
        ).as(PermissionRule::of);
    }

    @Provide
    Arbitrary<List<PermissionRule>> permissionRuleLists() {
        return permissionRules().list().ofMinSize(0).ofMaxSize(5);
    }

    @Provide
    Arbitrary<List<PermissionRule>> allowOnlyRules() {
        return Combinators.combine(
            toolNames(),
            ruleSources()
        ).as((name, source) -> PermissionRule.of(name, PermissionBehavior.ALLOW, source))
            .list().ofMinSize(0).ofMaxSize(3);
    }

    @Provide
    Arbitrary<List<Path>> pathLists() {
        return Arbitraries.of(
            Path.of("/tmp"), Path.of("/home"), Path.of("/var/log")
        ).list().ofMinSize(0).ofMaxSize(3);
    }

    @Provide
    Arbitrary<ToolPermissionContext> permissionContexts() {
        return Combinators.combine(
            permissionModes(),
            permissionRuleLists(),
            pathLists()
        ).as((mode, rules, dirs) ->
            ToolPermissionContext.builder()
                .workingDirectory(Path.of("."))
                .mode(mode)
                .rules(rules)
                .additionalDirs(dirMap(dirs))
                .build()
        );
    }

    private static Map<Path, RuleSource> dirMap(List<Path> dirs) {
        Map<Path, RuleSource> map = new LinkedHashMap<>();
        for (Path d : dirs) {
            map.put(d, RuleSource.SESSION);
        }
        return map;
    }

    // ========== Helpers ==========

    private static JsonNode createInput(String key, String value) {
        ObjectNode node = MAPPER.createObjectNode();
        node.put(key, value);
        return node;
    }
}
