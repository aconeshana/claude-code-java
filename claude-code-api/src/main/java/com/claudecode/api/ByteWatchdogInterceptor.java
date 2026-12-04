package com.claudecode.api;

import okhttp3.Interceptor;
import okhttp3.Response;
import org.jetbrains.annotations.NotNull;

import java.io.IOException;

/**
 * Applies the byte-level idle watchdog to streaming responses inside the
 * interceptor chain.
 */
final class ByteWatchdogInterceptor implements Interceptor {

    @Override
    public @NotNull Response intercept(@NotNull Chain chain) throws IOException {
        Response response = chain.proceed(chain.request());
        ByteWatchdogTag tag = chain.request().tag(ByteWatchdogTag.class);
        if (tag == null) return response;
        return ByteWatchdogBody.wrap(response, new ApiTimeouts.ByteWatchdog(true, tag.idleTimeout()));
    }
}
