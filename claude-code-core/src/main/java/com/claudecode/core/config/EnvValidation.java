package com.claudecode.core.config;

import org.apache.commons.lang3.StringUtils;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Validates bounded-integer environment variables. */
public final class EnvValidation {

    private static final Pattern LEADING_INTEGER = Pattern.compile("^\\s*([+-]?\\d+)");

    private EnvValidation() {}

    /** {@code status} is one of {@code "valid"}, {@code "capped"}, {@code "invalid"}. */
    public record Result(long effective, String status, String message) {}

    /**
     * @param name         env var name (only used in the message text)
     * @param value        raw env value (may be null/blank → uses default)
     * @param defaultValue value to use when unset or invalid
     * @param upperLimit   values above this are capped down to it
     */
    public static Result validateBoundedIntEnvVar(String name, String value,
                                                  long defaultValue, long upperLimit) {
        if (StringUtils.isBlank(value)) {
            return new Result(defaultValue, "valid", null);
        }
        Long parsed = parseLeadingInt(value);
        if (parsed == null || parsed <= 0) {
            return new Result(defaultValue, "invalid",
                "Invalid value \"" + value + "\" (using default: " + defaultValue + ")");
        }
        if (parsed > upperLimit) {
            return new Result(upperLimit, "capped", "Capped from " + parsed + " to " + upperLimit);
        }
        return new Result(parsed, "valid", null);
    }

    private static Long parseLeadingInt(String value) {
        Matcher m = LEADING_INTEGER.matcher(value);
        if (!m.find()) {
            return null;
        }
        try {
            return Long.parseLong(m.group(1));
        } catch (NumberFormatException _) {
            return null;
        }
    }
}
