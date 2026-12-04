package com.claudecode.tools;

import com.claudecode.http.SharedHttpClient;
import okhttp3.OkHttpClient;

import java.time.Duration;

/** OkHttp profiles used by built-in tools while retaining tool-specific policy. */
public final class ToolHttpClient {

    private static final OkHttpClient STANDARD = SharedHttpClient.shared().newBuilder()
        .connectTimeout(Duration.ZERO)
        .readTimeout(Duration.ZERO)
        .writeTimeout(Duration.ZERO)
        .callTimeout(Duration.ZERO)
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .build();

    private static final OkHttpClient WEB_FETCH = SharedHttpClient.shared().newBuilder()
        .connectTimeout(Duration.ZERO)
        .readTimeout(Duration.ZERO)
        .writeTimeout(Duration.ZERO)
        .callTimeout(Duration.ZERO)
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .build();

    private ToolHttpClient() {}

    public static OkHttpClient standard() {
        return STANDARD;
    }

    public static OkHttpClient webFetch() {
        return WEB_FETCH;
    }

}
