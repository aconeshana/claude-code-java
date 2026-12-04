package com.claudecode.cli;

/** Launch values resolved after settings, agent selection, and stdin processing. */
record CliResolvedLaunch(
        CliLaunchRequest request,
        String model,
        String modelPreference,
        boolean modelPinned,
        String systemPrompt,
        String appendSystemPrompt,
        String initialPrompt) {
}
