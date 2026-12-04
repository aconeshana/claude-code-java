package com.claudecode.core.engine;

import org.apache.commons.lang3.StringUtils;

import java.util.function.Function;

/**
 * Runs a forked request, retrying once on the request's configured fallback
 * model when the primary reports itself overloaded.
 */
public final class ForkFallbackRetry {

    private ForkFallbackRetry() {}

    /**
     * Applies {@code attempt} to {@code request}; if that raises
     * {@link FallbackTriggeredError} and the request names a fallback model,
     * applies it again to the same request aimed at that model.
     *
     * @param request the fork to run
     * @param attempt consumes the fork and produces its result; invoked at most twice
     * @param <T>     the caller's own result type
     * @return {@code attempt}'s result, from the primary or the fallback model
     * @throws FallbackTriggeredError when no fallback model is configured, so a
     *                                caller without one sees the original signal
     */
    public static <T> T call(
            StreamingClient.StreamRequest request,
            Function<StreamingClient.StreamRequest, T> attempt) {
        try {
            return attempt.apply(request);
        } catch (FallbackTriggeredError fallback) {
            if (StringUtils.isBlank(request.fallbackModel())) throw fallback;
            return attempt.apply(request.withModel(request.fallbackModel()));
        }
    }
}
