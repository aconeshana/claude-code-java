package com.claudecode.cli;

import com.claudecode.core.config.VersionInfo;
import com.claudecode.core.platform.Platform;
import com.claudecode.runtime.gateway.GatewaySupervisorPort;
import com.claudecode.runtime.webworker.WebWorkerDirectory;
import com.claudecode.runtime.webworker.WebWorkerRegistration;
import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;

/**
 * The observable half of {@code claude web}'s lifecycle: what is running, how to
 * stop it, and what a reused gateway means.
 */
final class WebCliLifecycle {

    private static final Duration STOP_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration WINDOWS_STOP_GRACE = Duration.ofSeconds(3);
    private static final long POLL_MILLIS = 100;

    private WebCliLifecycle() {
    }

    /**
     * Stops the running gateway, if any.
     *
     * <p>Reports "nothing to do" rather than an error when none is running: a stop
     * that leaves things stopped has succeeded, and a script should not have to
     * check first.
     *
     * @return 0 when the gateway is stopped or was never running, 1 when one is
     *         running and did not stop in time
     */
    static int stop(Path recordFile, CliOutput out, CliOutput err) {
        Optional<WebGatewayRecord> live = WebGatewayRecord.readLive(recordFile);
        if (live.isEmpty()) {
            out.println("No claude web gateway is running.");
            return 0;
        }
        WebGatewayRecord gateway = live.get();
        Optional<ProcessHandle> handle = ProcessHandle.of(gateway.pid());
        if (handle.isEmpty() || !handle.get().isAlive()) {
            // readLive already treats a dead owner as stale, so this is a race
            // rather than a state worth reporting as a failure.
            out.println("No claude web gateway is running.");
            return 0;
        }

        // Windows terminates a process without running its shutdown hooks.
        // Give the gateway a chance to close its sessions and release its
        // scheduler lease. Older gateways only understand process signals.
        if (!Platform.IS_WINDOWS || !requestWindowsStop(recordFile, gateway, handle.get())) {
            handle.get().destroy();
        }
        if (!awaitGone(handle.get(), STOP_TIMEOUT)) {
            err.println("claude web (pid " + gateway.pid() + ") did not stop within "
                + STOP_TIMEOUT.toSeconds() + "s.");
            if (Platform.IS_WINDOWS) {
                err.println("Check the process in Task Manager and retry 'claude web stop'.");
            } else {
                err.println("It may be wedged; 'kill -9 " + gateway.pid() + "' will end it,"
                    + " but its discovery record will need 'rm " + recordFile + "' afterwards.");
            }
            return 1;
        }

        // The hook removes the record on its way out. This covers a gateway that
        // exited between the signal and the hook, so a stopped gateway never
        // leaves a record pointing at a port nothing is listening on.
        WebGatewayRecord.removeIfOwnedBy(recordFile, gateway.pid());
        out.println("Stopped claude web (pid " + gateway.pid() + ").");
        return 0;
    }

    /** Reports what is running: the gateway, and the sessions it can serve. */
    static int status(Path recordFile, Path workersDirectory, CliOutput out, boolean showUrl) {
        Optional<WebGatewayRecord> live = WebGatewayRecord.readLive(recordFile);
        if (live.isEmpty()) {
            out.println("claude web is not running.");
            return 0;
        }
        WebGatewayRecord gateway = live.get();
        out.println("claude web is running");
        out.println("  pid      " + gateway.pid());
        out.println("  version  " + gateway.version());
        out.println("  url      " + (showUrl ? gateway.url() : redactToken(gateway.url())));
        out.println("  uptime   " + uptime(gateway.startedAtMillis()));

        List<WebWorkerRegistration> workers = new WebWorkerDirectory(workersDirectory).scan();
        if (workers.isEmpty()) {
            out.println();
            out.println("No sessions are registered; start a TUI to serve one.");
            return 0;
        }
        out.println();
        out.println("sessions (" + workers.size() + " registered):");
        workers.stream()
            .sorted(Comparator.comparingLong(WebWorkerRegistration::pid))
            .forEach(worker -> out.println("  " + workerLine(worker, gateway.version())));
        return 0;
    }

    /**
     * Explains that this invocation attached to an existing gateway instead of
     * starting one.
     *
     * <p>This is the case that misled a user into thinking an upgrade had taken
     * effect: the command printed a URL and exited 0, exactly as a successful start
     * does, while the browser kept talking to the older process. Naming the version
     * the running gateway was built from is what makes the difference visible.
     */
    static void describeReuse(WebGatewayRecord gateway, CliOutput out) {
        out.println("A claude web gateway is already running.");
        out.println("  pid      " + gateway.pid());
        out.println("  url      " + redactToken(gateway.url()));
        out.println("  version  " + gateway.version());

        String mine = VersionInfo.version();
        if (StringUtils.isBlank(gateway.version())
                || WebGatewayRecord.UNKNOWN_VERSION.equals(gateway.version())) {
            out.println("  (its build is unknown, so it may predate this one)");
        } else if (!Strings.CS.equals(gateway.version(), mine)) {
            out.println("  this jar is " + mine);
        }

        out.println();
        out.println("This process did NOT start a gateway, and is exiting; the running one"
            + " keeps serving, so a browser already open on it is running that version's code.");
        out.println("Run 'claude web restart' to replace it, 'claude web stop' to end it,"
            + " or 'claude web status' for details.");
    }

    /**
     * Starts the gateway in a process of its own and returns once it serves
     * ({@code claude web -d}).
     *
     * @return 0 once the gateway serves, 1 when it did not come up
     */
    static int detach(GatewaySupervisorPort gateway, Path logFile, CliOutput out, CliOutput err) {
        GatewaySupervisorPort.Started started;
        try {
            started = gateway.start();
        } catch (IllegalStateException failure) {
            err.println(failure.getMessage());
            return 1;
        }
        out.println(started.url());
        out.println();
        out.println("claude web is running in the background; its output goes to " + logFile + ".");
        out.println("Run 'claude web stop' to end it, or 'claude web status' to inspect it.");
        return 0;
    }

    /**
     * Restarts the gateway in the background: stops any running instance first,
     * then launches a fresh detached gateway.
     *
     * @return 0 when the fresh gateway is serving, 1 when stop or start failed
     */
    static int restart(Path recordFile, GatewaySupervisorPort gateway, Path logFile,
                       CliOutput out, CliOutput err) {
        int stopped = stop(recordFile, out, err);
        if (stopped != 0) {
            return stopped;
        }
        return detach(gateway, logFile, out, err);
    }

    // ------------------------------------------------------------- internals

    /** Wait for a shutdown hook, or a local Windows stop request for this instance. */
    static void awaitStop(Path recordFile, CountDownLatch stopped) throws InterruptedException {
        Optional<WebGatewayRecord> current = Platform.IS_WINDOWS
            ? WebGatewayRecord.readLive(recordFile)
                .filter(gateway -> gateway.pid() == ProcessHandle.current().pid())
            : Optional.empty();
        if (current.isEmpty()) {
            stopped.await();
            return;
        }
        Path request = stopFile(recordFile, current.get());
        while (!stopped.await(250, TimeUnit.MILLISECONDS)) {
            if (Files.isRegularFile(request, LinkOption.NOFOLLOW_LINKS)) return;
        }
    }

    private static Path stopFile(Path recordFile, WebGatewayRecord gateway) {
        return recordFile.resolveSibling("web-gateway-" + gateway.pid() + "-"
            + gateway.startedAtMillis() + ".stop");
    }

    private static boolean requestWindowsStop(Path recordFile, WebGatewayRecord gateway,
                                              ProcessHandle handle) {
        Path request = stopFile(recordFile, gateway);
        try {
            Files.createFile(request);
        } catch (FileAlreadyExistsException _) {
            // A concurrent stop owns the marker and will clean it up.
            return awaitGone(handle, WINDOWS_STOP_GRACE);
        } catch (IOException _) {
            return false;
        }
        try {
            return awaitGone(handle, WINDOWS_STOP_GRACE);
        } finally {
            try { Files.deleteIfExists(request); } catch (IOException _) { }
        }
    }

    private static boolean awaitGone(ProcessHandle handle, Duration timeout) {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (!handle.isAlive()) return true;
            sleepPoll();
        }
        return !handle.isAlive();
    }

    private static void sleepPoll() {
        try {
            Thread.sleep(POLL_MILLIS);
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
        }
    }

    private static String workerLine(WebWorkerRegistration worker, String gatewayVersion) {
        String version = StringUtils.defaultIfBlank(worker.version(), WebGatewayRecord.UNKNOWN_VERSION);
        String note = Strings.CS.equals(version, gatewayVersion) ? "" : "  (differs from the gateway)";
        return worker.pid() + "  " + version + "  " + worker.workDir() + note;
    }

    /** Keeps the scheme, host and port; the token is a live credential. */
    static String redactToken(String url) {
        if (StringUtils.isBlank(url)) return "";
        int token = url.indexOf("token=");
        if (token < 0) return url;
        int end = url.indexOf('&', token);
        String suffix = end < 0 ? "" : url.substring(end);
        return url.substring(0, token) + "token=<redacted>" + suffix;
    }

    private static String uptime(long startedAtMillis) {
        if (startedAtMillis <= 0) return "unknown";
        Duration elapsed = Duration.between(Instant.ofEpochMilli(startedAtMillis), Instant.now());
        if (elapsed.isNegative()) return "unknown";
        long days = elapsed.toDays();
        long hours = elapsed.toHoursPart();
        long minutes = elapsed.toMinutesPart();
        if (days > 0) return days + "d " + hours + "h";
        if (hours > 0) return hours + "h " + minutes + "m";
        return minutes + "m";
    }
}
