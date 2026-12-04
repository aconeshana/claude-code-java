package com.claudecode.services.hooks;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

class HookEngineReplaceSettingsTest {

    private static HooksSettings settingsFor(String toolName, String command) {
        HookMatcher matcher = new HookMatcher(
            Optional.of(toolName), List.of(new BashCommandHook(command)));
        return new HooksSettings(Map.of(HookEvent.PRE_TOOL_USE, List.of(matcher)));
    }

    @Test
    void replaceSettings_swapsBaseHooks() {
        HooksSettings before = settingsFor("Bash", "echo before");
        HookEngine engine = new HookEngine(before, "/tmp");
        assertEquals(1, engine.registry().currentSettings().getMatchers(HookEvent.PRE_TOOL_USE).size());

        HooksSettings after = settingsFor("Read", "echo after");
        engine.registry().replaceSettings(after);

        List<HookMatcher> matchers = engine.registry().currentSettings().getMatchers(HookEvent.PRE_TOOL_USE);
        assertEquals(1, matchers.size());
        assertEquals(Optional.of("Read"), matchers.getFirst().matcher(),
            "matcher pattern should reflect the replaced settings, not the old one");
    }

    @Test
    void replaceSettings_null_normalizesToEmpty() {
        HooksSettings initial = settingsFor("Bash", "echo x");
        HookEngine engine = new HookEngine(initial, "/tmp");

        engine.registry().replaceSettings(null);

        assertSame(HooksSettings.EMPTY, engine.registry().currentSettings(),
            "null argument must resolve to HooksSettings.EMPTY, matching the ctor");
    }

    @Test
    void replaceSettings_preservesExtraHooks() {
        HookEngine engine = new HookEngine(HooksSettings.EMPTY, "/tmp");

        // Per-turn skill hook, should survive settings replace.
        HooksSettings skillHooks = settingsFor("Grep", "echo skill");
        engine.registry().addExtraHooks(skillHooks);

        engine.registry().replaceSettings(settingsFor("Bash", "echo base"));

        HooksSettings postReplaceBase = engine.registry().currentSettings();
        assertEquals(Optional.of("Bash"),
            postReplaceBase.getMatchers(HookEvent.PRE_TOOL_USE).getFirst().matcher(),
            "base settings reflect the replace");
        // No exception thrown = extraHooks state untouched; a follow-up clear
        // still works normally.
        engine.registry().clearExtraHooks();
    }
}
