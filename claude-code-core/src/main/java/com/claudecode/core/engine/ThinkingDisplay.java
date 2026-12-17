package com.claudecode.core.engine;

import java.util.Locale;

import org.apache.commons.lang3.StringUtils;

/** The values {@code thinking.display} accepts on the wire. */
public final class ThinkingDisplay {
    public static final String SUMMARIZED = "summarized";
    public static final String OMITTED = "omitted";

    private ThinkingDisplay() {
    }

    /** Canonical lowercase value, or {@code null} when blank or unsupported. */
    public static String normalize(String value) {
        String trimmed = StringUtils.trimToNull(value);
        if (trimmed == null) return null;
        String lowered = trimmed.toLowerCase(Locale.ROOT);
        return SUMMARIZED.equals(lowered) || OMITTED.equals(lowered) ? lowered : null;
    }
}
