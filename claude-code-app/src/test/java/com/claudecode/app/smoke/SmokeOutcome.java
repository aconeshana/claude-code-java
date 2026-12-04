package com.claudecode.app.smoke;

import java.util.List;
import java.util.Set;

/** What one smoke launch produced, and the questions worth asking of it. */
record SmokeOutcome(int exitCode, String stdout, String stderr, boolean timedOut) {

    private static final Set<String> CRASH_SIGNATURES = Set.of(
        "MissingReflectionRegistrationError",
        "MissingResourceRegistrationError",
        "NoClassDefFoundError",
        "ExceptionInInitializerError",
        "UnsatisfiedLinkError",
        "ClassNotFoundException",
        "Exception in thread \"main\"");

    /** Signatures actually present, so a failure message can name them instead of hinting. */
    List<String> crashSignatures() {
        String combined = stdout + '\n' + stderr;
        return CRASH_SIGNATURES.stream().filter(combined::contains).sorted().toList();
    }

    /** Both channels, labelled, for a failure message that does not require re-running by hand. */
    String transcript() {
        return """

            --- exit code: %s%s
            --- stdout ---
            %s
            --- stderr ---
            %s"""
            .formatted(exitCode, timedOut ? " (timed out)" : "", truncate(stdout), truncate(stderr));
    }

    private static String truncate(String text) {
        int limit = 4_000;
        return text.length() <= limit
            ? text
            : "…(" + (text.length() - limit) + " earlier characters omitted)\n"
                + text.substring(text.length() - limit);
    }
}
