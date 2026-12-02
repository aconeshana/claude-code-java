package com.claudecode.core.effort;

import com.claudecode.core.constants.Figures;
import org.apache.commons.lang3.Strings;

import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;


class EffortHelpersTest {

    @Test
    void modelSupportsEffort_releasedPickerModels() {
        assertTrue(EffortHelpers.modelSupportsEffort("claude-opus-4-6"));
        assertTrue(EffortHelpers.modelSupportsEffort("claude-sonnet-4-6"));
        assertTrue(EffortHelpers.modelSupportsEffort("claude-opus-4-8"));
        assertTrue(EffortHelpers.modelSupportsEffort("anthropic.claude-sonnet-5"));
        assertTrue(EffortHelpers.modelSupportsEffort("gpt-5.6-sol"));
        // Whitespace and case-insensitive
        assertTrue(EffortHelpers.modelSupportsEffort("CLAUDE-OPUS-4-6"));
    }

    @Test
    void modelSupportsEffort_excludesLegacyClaudeModels() {

        assertFalse(EffortHelpers.modelSupportsEffort("claude-3-5-haiku-20241022"));
        assertFalse(EffortHelpers.modelSupportsEffort("claude-3-5-sonnet-20241022"));
        assertFalse(EffortHelpers.modelSupportsEffort("claude-3-opus-20240229"));
    }

    @Test
    void modelSupportsEffort_unknownModelsDefaultTrue() {

        // as 1P-style since we don't have the 3P override table.
        assertTrue(EffortHelpers.modelSupportsEffort("some-future-model"));
    }

    @Test
    void modelSupportsEffort_nullOrBlank() {
        assertFalse(EffortHelpers.modelSupportsEffort(null));
        assertFalse(EffortHelpers.modelSupportsEffort(""));
    }

    @Test
    void modelSupportsMaxEffort_usesKnownModelCapabilities() {
        assertTrue(EffortHelpers.modelSupportsMaxEffort("claude-opus-4-6"));
        assertTrue(EffortHelpers.modelSupportsMaxEffort("claude-sonnet-4-6"));
        assertTrue(EffortHelpers.modelSupportsMaxEffort("anthropic.claude-sonnet-5"));
        assertTrue(EffortHelpers.modelSupportsMaxEffort("gpt-5.6-sol"));
        assertFalse(EffortHelpers.modelSupportsMaxEffort("claude-3-5-haiku-20241022"));
    }

    @Test
    void resolveAppliedEffort_preservesSupportedMax() {
        assertEquals("max",
            EffortHelpers.resolveAppliedEffort("claude-sonnet-4-6", "max"));
        assertEquals("max",
            EffortHelpers.resolveAppliedEffort("gpt-5.6-sol", "max"));
    }

    @Test
    void resolveAppliedEffort_maxOnOpus46Passes() {
        assertEquals("max",
            EffortHelpers.resolveAppliedEffort("claude-opus-4-6", "max"));
    }

    @Test
    void resolveAppliedEffort_unsupportedModelReturnsNull() {
        // Haiku doesn't support the effort parameter at all — we suppress it
        // entirely so the API gets a clean request body without the beta header.
        assertNull(EffortHelpers.resolveAppliedEffort("claude-3-5-haiku-20241022", "high"));
    }

    @Test
    void resolveAppliedEffort_nullAppStateUsesReleased197CatalogDefault() {
        assertEquals("high", EffortHelpers.resolveAppliedEffort("claude-opus-4-6", null));
        assertEquals("high", EffortHelpers.resolveAppliedEffort("claude-opus-4-6", ""));
        assertEquals("high", EffortHelpers.resolveAppliedEffort("claude-sonnet-4-6", null));
    }

    @Test
    void resolveAppliedEffort_unknownFirstPartyRetains197Default() {
        assertEquals("high", EffortHelpers.resolveAppliedEffort("glm-5.2", null));
    }

    @Test
    void resolveAppliedEffort_unknownCustomUsesAutoUntilExplicitlySelected() {
        assertNull(EffortHelpers.resolveAppliedEffort("gateway-alias", null, true));
        assertEquals("high",
            EffortHelpers.resolveAppliedEffort("gateway-alias", "high", true));
    }

    @Test
    void knownModelRejectsUnsupportedLevelInsteadOfSilentlyRemapping() {
        assertNull(EffortHelpers.resolveAppliedEffort("claude-sonnet-4-6", "xhigh"));
        assertNull(EffortHelpers.resolveAppliedEffort("claude-opus-4-6", "none"));
    }

    @Test
    void supportedLevelsAreModelSpecific() {
        assertEquals(
            List.of("none", "low", "medium", "high", "xhigh", "max"),
            EffortHelpers.supportedEffortLevels("gpt-5.6-sol"));
        assertEquals(
            List.of("minimal", "low", "medium", "high"),
            EffortHelpers.supportedEffortLevels("gpt-5"));
        assertEquals(
            List.of("low", "medium", "high", "max"),
            EffortHelpers.supportedEffortLevels("claude-sonnet-4-6"));
    }

    @Test
    void getEffortSuffix_supportedModel() {

        // (note the leading space) so the caller doesn't have to glue strings.
        assertEquals(" with high effort",
            EffortHelpers.getEffortSuffix("claude-opus-4-6", "high"));
        assertEquals(" with low effort",
            EffortHelpers.getEffortSuffix("claude-sonnet-4-6", "low"));
    }

    @Test
    void getEffortSuffix_maxOnSonnetShowsAppliedMax() {
        assertEquals(" with max effort",
            EffortHelpers.getEffortSuffix("claude-sonnet-4-6", "max"));
    }

    @Test
    void getEffortSuffix_emptyWhenNoEffortSent() {

        assertEquals("", EffortHelpers.getEffortSuffix("claude-opus-4-6", null));
        assertEquals("", EffortHelpers.getEffortSuffix("claude-opus-4-6", ""));
        // Unsupported model → no suffix even with a value set
        assertEquals("", EffortHelpers.getEffortSuffix("claude-3-5-haiku-20241022", "high"));
    }

    @Test
    void getEffortValueDescription_allFourLevels() {
        assertEquals("Quick, straightforward implementation with minimal overhead",
            EffortHelpers.getEffortValueDescription("low"));
        assertEquals("Balanced approach with standard implementation and testing",
            EffortHelpers.getEffortValueDescription("medium"));
        assertEquals("Comprehensive implementation with extensive testing and documentation",
            EffortHelpers.getEffortValueDescription("high"));
        assertEquals("Maximum capability with deepest reasoning (Opus 4.6 only)",
            EffortHelpers.getEffortValueDescription("max"));
    }

    @Test
    void toPersistableEffort_alwaysPersistsLowMediumHigh() {
        assertEquals("low",    EffortHelpers.toPersistableEffort("low"));
        assertEquals("medium", EffortHelpers.toPersistableEffort("medium"));
        assertEquals("high",   EffortHelpers.toPersistableEffort("high"));
    }

    @Test
    void toPersistableEffort_maxOnlyForAnt() {




        if (!Strings.CS.equals("ant", System.getenv("USER_TYPE"))) {
            assertNull(EffortHelpers.toPersistableEffort("max"),
                "non-ant builds must NOT persist max (session-only)");
        }
    }

    @Test
    void isEffortLevel() {
        for (String v : new String[]{"none", "minimal", "low", "medium", "high", "xhigh", "max"}) {
            assertTrue(EffortHelpers.isEffortLevel(v));
        }
        assertFalse(EffortHelpers.isEffortLevel("auto"));   // auto is a control word, not a level
        assertFalse(EffortHelpers.isEffortLevel("HIGH"));   // case-sensitive check (callers lowercase first)
        assertFalse(EffortHelpers.isEffortLevel(null));
        assertFalse(EffortHelpers.isEffortLevel(""));
    }

    // ── /model picker helpers ──────────────────────────────────────────────

    @Test
    void convertEffortValueToLevel_passesValidElseHigh() {
        assertEquals("low", EffortHelpers.convertEffortValueToLevel("low"));
        assertEquals("xhigh", EffortHelpers.convertEffortValueToLevel("xhigh"));
        assertEquals("high", EffortHelpers.convertEffortValueToLevel("bogus"));
        assertEquals("high", EffortHelpers.convertEffortValueToLevel(null));
    }

    @Test
    void defaultEffortLevelForModel_isHighForPublic() {


        assertEquals("high", EffortHelpers.getDefaultEffortForModel("claude-opus-4-6"));
        assertEquals("high", EffortHelpers.getDefaultEffortForModel("claude-sonnet-4-6"));
        assertEquals("high", EffortHelpers.defaultEffortLevelForModel("claude-opus-4-6"));
        assertEquals("high", EffortHelpers.defaultEffortLevelForModel("claude-sonnet-4-6"));
    }

    @Test
    void cycleEffortLevel_wrapsAndGatesMax() {
        // Opus 4.6 supports max → cycle includes max, wraps low→...→max→low.
        assertEquals("medium", EffortHelpers.cycleEffortLevel("low", 1, "claude-opus-4-6"));
        assertEquals("low", EffortHelpers.cycleEffortLevel("max", 1, "claude-opus-4-6")); // wrap
        assertEquals("max", EffortHelpers.cycleEffortLevel("low", -1, "claude-opus-4-6")); // wrap back
        // Sonnet 4.6 supports max but not xhigh.
        assertEquals("low", EffortHelpers.cycleEffortLevel("max", 1, "claude-sonnet-4-6"));
        assertEquals("max", EffortHelpers.cycleEffortLevel("high", 1, "claude-sonnet-4-6"));
        // current not in cycle clamps to the model default, then steps.
        assertEquals("max", EffortHelpers.cycleEffortLevel("xhigh", 1, "claude-sonnet-4-6"));
        assertEquals("low", EffortHelpers.cycleEffortLevel("none", 1, "gpt-5.6-sol"));
    }

    @Test
    void resolvePickerEffortPersistence_modelAloneWhenDefaultAndUntouched() {
        // Never toggled, no prior persisted, picked == model default → null (set model alone).
        assertNull(EffortHelpers.resolvePickerEffortPersistence("high", "high", null, false));
        // Toggled in picker → keep the picked value even if it equals default.
        assertEquals("high",
            EffortHelpers.resolvePickerEffortPersistence("high", "high", null, true));
        // Prior persisted exists → keep (sticky) even at default, untouched.
        assertEquals("high",
            EffortHelpers.resolvePickerEffortPersistence("high", "high", "high", false));
        // Picked differs from default → keep regardless.
        assertEquals("low",
            EffortHelpers.resolvePickerEffortPersistence("low", "high", null, false));
    }

    @Test
    void effortLevelToSymbol_givesUltracodeItsOwnGlyph() {
        // ultracode folds to xhigh on the wire but must not borrow its circle in the UI.
        assertEquals(Figures.EFFORT_XHIGH, EffortHelpers.effortLevelToSymbol("xhigh"));
        assertEquals(Figures.EFFORT_MAX, EffortHelpers.effortLevelToSymbol("max"));
        assertEquals(Figures.EFFORT_ULTRACODE, EffortHelpers.effortLevelToSymbol("ultracode"));
        assertEquals(Figures.EFFORT_ULTRACODE, EffortHelpers.effortLevelToSymbol("ULTRACODE"));
    }

    @Test
    void effortLevelToSymbol_followsThe236LevelTable() {
        assertEquals(Figures.EFFORT_LOW, EffortHelpers.effortLevelToSymbol("low"));
        assertEquals(Figures.EFFORT_MEDIUM, EffortHelpers.effortLevelToSymbol("medium"));
        assertEquals(Figures.EFFORT_HIGH, EffortHelpers.effortLevelToSymbol("high"));
        // 236's kQi enumerates only the five real levels: the GPT-family values none/minimal
        // have no case and fall through to the default (high's glyph), not low's.
        assertEquals(Figures.EFFORT_HIGH, EffortHelpers.effortLevelToSymbol("none"));
        assertEquals(Figures.EFFORT_HIGH, EffortHelpers.effortLevelToSymbol("minimal"));
        // Edo coalesces a null level to "low" before calling kQi.
        assertEquals(Figures.EFFORT_LOW, EffortHelpers.effortLevelToSymbol(null));
    }

    @Test
    void effortNotification_swapsTheWholeTailForUltracode() {
        String model = "claude-opus-4-8"; // xhigh-capable, so ultracode can resolve
        assertEquals(Figures.EFFORT_MEDIUM + " medium · /effort",
            EffortHelpers.getEffortNotificationText("medium", model));

        String ultra = EffortHelpers.getEffortNotificationText("ultracode", model);
        assertEquals(Figures.EFFORT_ULTRACODE + " ultracode · "
            + EffortHelpers.ULTRACODE_NOTIFICATION_DETAIL, ultra);
        // The ordinary row's "· /effort" tail is replaced, not appended to.
        assertFalse(Strings.CS.contains(ultra, "/effort"));
    }

    @Test
    void effortNotification_absentWhenTheModelHasNoEffortControl() {
        assertNull(EffortHelpers.getEffortNotificationText("ultracode", "claude-3-5-haiku-20241022"));
    }

    @Test
    void effortNotification_degradesWhenUltracodeCannotApply() {
        // Opus 4.6 has no xhigh, so ultracode cannot resolve and must not be announced.
        String text = EffortHelpers.getEffortNotificationText("ultracode", "claude-opus-4-6");
        assertFalse(Strings.CS.contains(text, "ultracode"));
        assertTrue(Strings.CS.contains(text, "/effort"));
    }

    @Test
    void projection_offersUltracodeWhenWorkflowsBackIt() {
        EffortHelpers.EffortProjection projection =
            EffortHelpers.projectEffort("claude-opus-4-8", null, true, null);
        assertTrue(projection.choices().contains("ultracode"));
        assertTrue(projection.offers("ultracode"));
        // The real levels still come first, in capability order.
        assertEquals(List.of("low", "medium", "high", "xhigh", "max", "ultracode"),
            projection.choices());
    }

    @Test
    void projection_hidesUltracodeWithoutWorkflows() {
        EffortHelpers.EffortProjection projection =
            EffortHelpers.projectEffort("claude-opus-4-8", null, false, null);
        assertFalse(projection.choices().contains("ultracode"));
        assertFalse(projection.offers("ultracode"));
    }

    @Test
    void projection_hidesUltracodeWhenTheModelLacksXhigh() {
        // Opus 4.6 has no xhigh, so there is nothing for ultracode to fold onto.
        EffortHelpers.EffortProjection projection =
            EffortHelpers.projectEffort("claude-opus-4-6", null, true, null);
        assertFalse(projection.choices().contains("ultracode"));
    }

    @Test
    void projection_hidesUltracodeUnderAnOrganizationCeiling() {
        EffortHelpers.EffortProjection projection =
            EffortHelpers.projectEffort("claude-opus-4-8", null, true, "high");
        assertFalse(projection.choices().contains("ultracode"));
    }

    @Test
    void projection_showsUltracodeAsTheSelectionButFoldsTheWireLevel() {
        EffortHelpers.EffortProjection projection =
            EffortHelpers.projectEffort("claude-opus-4-8", "ultracode", true, null);
        // What the status surfaces render...
        assertEquals("ultracode", projection.selection());
        // ...versus what actually reaches the wire. The fold is deliberate.
        assertEquals("xhigh", projection.effective());
        assertEquals("xhigh",
            EffortHelpers.resolveAppliedEffort("claude-opus-4-8", "ultracode"));
    }

    @Test
    void projection_matchesTheTuiHelpersItReplaced() {
        // The bug was the session host picking the ultracode-blind halves of two helper pairs
        // while the TUI picked the aware ones. Both front ends now agree by construction.
        String model = "claude-opus-4-8";
        for (String configured : new String[] {null, "medium", "xhigh", "ultracode"}) {
            EffortHelpers.EffortProjection projection =
                EffortHelpers.projectEffort(model, configured, true, null);
            assertEquals(EffortHelpers.getDisplayedEffortSelection(model, configured),
                projection.selection(), "selection for " + configured);
            assertEquals(EffortHelpers.getDisplayedEffortLevel(model, configured),
                projection.effective(), "effective for " + configured);
        }
    }

    @Test
    void projection_ordinaryLevelsAreUnaffectedByTheUltracodeSlot() {
        EffortHelpers.EffortProjection projection =
            EffortHelpers.projectEffort("claude-opus-4-8", "medium", true, null);
        assertEquals("medium", projection.selection());
        assertEquals("medium", projection.effective());
    }

    @Test
    void projection_customModelOnAutoLeavesEffectiveEmptyInsteadOfHigh() {
        EffortHelpers.EffortProjection autoProjection =
            EffortHelpers.projectEffort("glm-5.3", null, false, null, true);
        assertEquals("auto", autoProjection.selection());
        assertEquals("", autoProjection.effective());

        EffortHelpers.EffortProjection explicitProjection =
            EffortHelpers.projectEffort("glm-5.3", "high", false, null, true);
        assertEquals("high", explicitProjection.selection());
        assertEquals("high", explicitProjection.effective());
    }
}
