package com.claudecode.api;

import java.util.Set;

/**
 * Per-request retry context carried as an OkHttp request tag.
 *
 * <ul>
 *   <li>retries 529 only
 *       for query sources whose result blocks the user.</li>
 *   <li>{@code src/utils/model/validateModel.ts}: the {@code /model <name>} probe passes
 *       {@code maxRetries:0}, so a failing endpoint reports at once instead of after the full
 *       backoff ladder.</li>
 * </ul>
 *
 * @param maxRetries per-request retry budget; {@link #CLIENT_DEFAULT} keeps the client's budget
 */
public record RetryRequestPolicy(boolean retryOverload, int maxRetries) {

    /** Sentinel for {@link #maxRetries}: defer to the interceptor's configured budget. */
    public static final int CLIENT_DEFAULT = -1;

    private static final Set<String> FOREGROUND_529_SOURCES = Set.of(
        "repl_main_thread",
        "repl_main_thread:outputStyle:custom",
        "repl_main_thread:outputStyle:Explanatory",
        "repl_main_thread:outputStyle:Learning",
        "sdk",
        "agent:custom",
        "agent:default",
        "agent:builtin",
        "compact",
        "hook_agent",
        "hook_prompt",
        "verification_agent",
        "side_question",
        "auto_mode",
        "bash_classifier",
        "user");

    private static final Set<String> NO_RETRY_SOURCES = Set.of("model_validation");

    public static RetryRequestPolicy forQuerySource(String querySource) {
        return new RetryRequestPolicy(
            querySource == null || FOREGROUND_529_SOURCES.contains(querySource),
            querySource != null && NO_RETRY_SOURCES.contains(querySource) ? 0 : CLIENT_DEFAULT);
    }

    int effectiveMaxRetries(int clientDefault) {
        return maxRetries < 0 ? clientDefault : maxRetries;
    }
}
