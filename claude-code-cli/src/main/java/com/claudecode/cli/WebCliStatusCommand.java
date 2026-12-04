package com.claudecode.cli;

import com.claudecode.core.config.ClaudePaths;
import java.util.concurrent.Callable;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

/** {@code claude web status}: reports the gateway and the sessions it serves. */
@Command(
    name = "status",
    description = "Report the running claude web gateway and its registered sessions",
    mixinStandardHelpOptions = true
)
public class WebCliStatusCommand implements Callable<Integer> {

    private final CliOutput out = CliOutput.systemOut();

    @Option(names = "--show-url",
        description = "Print the full URL including its access token; the default redacts it,"
            + " because this output otherwise ends up in shell history and bug reports")
    boolean showUrl;

    @Override
    public Integer call() {
        try {
            return WebCliLifecycle.status(
                ClaudePaths.WEB_GATEWAY_JSON, ClaudePaths.WEB_WORKERS_DIR, out, showUrl);
        } finally {
            // System.exit follows and does not drain the stream buffers; see
            // WebCliCommand#call for why this is kept despite nothing being
            // measurably lost at these sizes.
            out.flush();
        }
    }
}
