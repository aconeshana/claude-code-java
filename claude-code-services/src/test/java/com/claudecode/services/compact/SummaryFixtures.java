package com.claudecode.services.compact;

/** Shapes stub summarizer output the way a real one does. */
final class SummaryFixtures {

    private SummaryFixtures() {
        // test utility
    }

    /** Wraps summary body text in the {@code <summary>} block a model response carries. */
    static String asModelSummary(String body) {
        return "<summary>\n" + body + "\n</summary>";
    }
}
