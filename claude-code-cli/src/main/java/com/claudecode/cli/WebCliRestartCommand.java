package com.claudecode.cli;

import com.claudecode.core.config.ClaudePaths;
import java.nio.file.Path;
import java.util.concurrent.Callable;
import picocli.CommandLine;
import picocli.CommandLine.Command;

/**
 * {@code claude web restart}: stops the running gateway (if any) and starts a
 * fresh one in the background.
 *
 * <p>Running TUI sessions stay untouched and are picked back up from the worker
 * directory by the new gateway.
 */
@Command(
    name = "restart",
    description = "Restart the claude web gateway in the background (stops any running instance first)",
    mixinStandardHelpOptions = true
)
public class WebCliRestartCommand implements Callable<Integer> {

    private final CliOutput out = CliOutput.systemOut();
    private final CliOutput err = CliOutput.systemErr();

    @CommandLine.Mixin
    ThinkingDisplayOption thinkingDisplayOption;

    @Override
    public Integer call() {
        try {
            Path log = ClaudePaths.WEB_GATEWAY_JSON.resolveSibling("web-gateway.log");
            return WebCliLifecycle.restart(
                ClaudePaths.WEB_GATEWAY_JSON,
                new DetachedWebGateway(ClaudePaths.WEB_GATEWAY_JSON, log,
                    thinkingDisplayOption.forwardedArgs()),
                log, out, err);
        } finally {
            out.flush();
            err.flush();
        }
    }
}
