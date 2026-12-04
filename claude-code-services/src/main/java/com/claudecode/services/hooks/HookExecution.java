package com.claudecode.services.hooks;

/**
 * One executed hook command paired with its result and the output-driven
 * async handoff flags the compact aggregator needs.
 */
record HookExecution(HookCommand command, HookResult result,
                     boolean backgrounded, String initialOutput) {}
