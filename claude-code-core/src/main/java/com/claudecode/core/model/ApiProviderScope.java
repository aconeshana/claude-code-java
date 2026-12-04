package com.claudecode.core.model;

import java.util.Locale;

/** Whether a provider serves Anthropic's own model-id namespace. */
public final class ApiProviderScope {

    private ApiProviderScope() {
    }

    public static boolean usesFirstPartyModelIds(String provider) {
        String normalized = provider == null ? "firstparty"
            : provider.trim().toLowerCase(Locale.ROOT);
        return switch (normalized) {
            case "firstparty", "anthropic", "anthropicaws", "anthropic_aws", "gateway" -> true;
            default -> false;
        };
    }
}
