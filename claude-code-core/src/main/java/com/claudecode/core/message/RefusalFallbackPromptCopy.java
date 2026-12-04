package com.claudecode.core.message;

import com.claudecode.core.model.ModelNames;

/**
 * What the pause dialog says while a refused turn waits for the user to pick a
 * model.
 */
public final class RefusalFallbackPromptCopy {

    private static final String THIRD_PARTY_GUIDANCE =
        "To enable automatic fallback on this provider, set "
            + "`ANTHROPIC_DEFAULT_FABLE_MODEL` to your Fable 5 model ID and "
            + "`ANTHROPIC_DEFAULT_OPUS_MODEL` to your Opus 4.8 model ID.";

    private RefusalFallbackPromptCopy() {
    }

    /**
     * Why the turn was flagged and how to report a false positive.
     *
     * @param refusedModel the model whose safeguards ended the turn
     * @param category the refusal category the server sent, or {@code null}
     */
    public static String body(String refusedModel, String category) {
        return RefusalFallbackAnnouncement.reasonClause(refusedModel, category) + " "
            + RefusalFallbackAnnouncement.FEEDBACK_LINE;
    }

    /** The option that replays the turn somewhere else. */
    public static String switchLabel(String fallbackModel) {
        return "Switch to " + ModelNames.displayName(fallbackModel);
    }

    /** The option that hands the prompt back so the user can rewrite it. */
    public static String editLabel(String refusedModel) {
        return "Edit prompt and retry with " + ModelNames.displayName(refusedModel);
    }

    /**
     * The provider hint, or {@code null} when there is nothing to configure.
     *
     * @param firstPartyLikeProvider whether the provider serves Anthropic's own
     *                               model ids, from
     *                               {@code ApiProviderScope#usesFirstPartyModelIds}
     */
    public static String guidance(boolean firstPartyLikeProvider) {
        return firstPartyLikeProvider ? null : THIRD_PARTY_GUIDANCE;
    }
}
