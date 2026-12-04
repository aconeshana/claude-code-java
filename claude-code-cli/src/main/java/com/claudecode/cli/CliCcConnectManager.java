package com.claudecode.cli;

import com.claudecode.core.config.ClaudePaths;
import com.claudecode.core.process.ProcessUtils;
import com.claudecode.core.serialization.JsonUtils;
import com.claudecode.gateway.GatewayCcConnectPort;
import com.claudecode.runtime.sessionhost.CollaborationSetupPort;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Supervises {@code cc-connect} IM collaboration sidecars inside the standalone
 * {@code claude web} daemon.
 *
 * <p>Each attached target gets its own lightweight {@code cc-connect} child
 * process connected directly to that target's Session Link Unix domain socket,
 * preserving full {@code sessionhost} semantics without modifying the bundled Go
 * binary. A target is a Session Link endpoint, not a process: a TUI publishes one
 * for the session it is showing, and each headless session opened from the Web UI
 * publishes its own, so one process can be listening on several at once.
 */
final class CliCcConnectManager implements GatewayCcConnectPort, AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(CliCcConnectManager.class);
    private static final Duration HANDSHAKE_TIMEOUT = Duration.ofSeconds(8);
    private static final long HANDSHAKE_POLL_MS = 150L;
    private static final long WATCHDOG_FALLBACK_INTERVAL_MS = 15_000L;

    /**
     * Identifies one collaboration target.
     *
     * <p>A pid alone stopped being an identity once the Web daemon's headless
     * sessions began publishing their own endpoints: several targets share the
     * process of the TUI that hosts them. A sidecar dials one endpoint, so it
     * belongs to a target — the pid that must stay alive for it to be useful,
     * plus the session that endpoint serves. Two sessions in one process need
     * two sidecars, and keying by pid would silently give the second the first's.
     *
     * @param pid       the process that must be alive for the target to exist
     * @param sessionId the session the endpoint serves; empty for a process-wide
     *                  endpoint, which is the whole process's one target
     */
    private record TargetKey(long pid, String sessionId) implements Comparable<TargetKey> {

        TargetKey {
            sessionId = sessionId == null ? "" : sessionId;
        }

        /** The target a worker names. */
        static TargetKey of(GatewayCcConnectPort.LiveWorker worker) {
            return new TargetKey(worker.pid(), worker.sessionId());
        }

        /** Every target hosted by {@code pid}, whatever session each serves. */
        boolean hostedBy(long candidatePid) {
            return pid == candidatePid;
        }

        @Override
        public int compareTo(TargetKey other) {
            int byPid = Long.compare(pid, other.pid);
            return byPid != 0 ? byPid : sessionId.compareTo(other.sessionId);
        }
    }

    private final Map<TargetKey, ManagedSidecar> sidecars = new ConcurrentHashMap<>();
    private final String defaultWorkDir;
    private volatile Path sourceConfig;
    private volatile RemoteBridge bridge;
    private final AtomicReference<Process> setupProcess = new AtomicReference<>();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final CountDownLatch closeSignal = new CountDownLatch(1);
    private final Thread watchdog;

    CliCcConnectManager(String defaultWorkDir) {
        this(CcConnectSupport.resolveDefaultConfig(ClaudePaths.currentClaudeHome()), defaultWorkDir);
    }

    CliCcConnectManager(Path sourceConfig, String defaultWorkDir) {
        this.sourceConfig = sourceConfig;
        this.defaultWorkDir = StringUtils.isBlank(defaultWorkDir)
            ? System.getProperty("user.dir") : defaultWorkDir;
        this.watchdog = Thread.ofVirtual().name("cc-connect-watchdog").start(this::watchSidecars);
    }

    @Override
    public void bindRemoteBridge(RemoteBridge bridge) {
        this.bridge = bridge;
    }

    @Override
    public void onWorkerDisconnected(long pid) {
        if (closed.get() || pid <= 0 || !hostsAnyTarget(pid)) {
            return;
        }
        // Only tear down if the TUI process actually exited; a transient Session Link drop
        // (e.g. during /resume re-attach) while the process is still alive should keep the sidecar.
        if (isProcessAlive(pid)) {
            return;
        }
        Thread.ofVirtual().name("cc-connect-reap-" + pid).start(() -> {
            // Every target the process published dies with it, so all of them go.
            if (!closed.get() && stopAndCleanupHostedBy(pid)) {
                log.info("TUI pid={} disconnected and exited; stopped managed cc-connect sidecars", pid);
                notifyChanged();
            }
        });
    }

    /**
     * Stops the sidecar serving a headless session whose endpoint just went away.
     *
     * <p>Unlike a TUI going offline, no process exits here: the daemon withdraws
     * one session's endpoint and its discovery record while itself staying up, so
     * the target can never be reaped by liveness. Left alone, its sidecar would
     * hold a Feishu connection open for a session that no longer exists.
     */
    @Override
    public void onSessionClosed(String sessionId) {
        if (closed.get() || StringUtils.isBlank(sessionId)) {
            return;
        }
        Thread.ofVirtual().name("cc-connect-reap-session").start(() -> {
            // The key carries the pid that hosted the session, which the caller
            // does not know here — only the session identifies it. A pid-agnostic
            // scan is therefore the lookup, not a placeholder pid: a record's
            // equality includes every component, so (0, session) would match
            // nothing and the sidecar would outlive the session it serves.
            if (closed.get() || !stopAndCleanupServing(sessionId)) {
                return;
            }
            log.info("Session {} closed; stopped its managed cc-connect sidecar", sessionId);
            notifyChanged();
        });
    }

    /**
     * Stops the target serving {@code sessionId}, whatever pid hosts it.
     *
     * <p>A session id identifies one endpoint on its own; the pid is only part
     * of the key so two processes could never collide. A caller closing a
     * session knows which session and nothing else, so the lookup is by session.
     */
    private boolean stopAndCleanupServing(String sessionId) {
        boolean changed = false;
        for (TargetKey key : List.copyOf(sidecars.keySet())) {
            if (Strings.CS.equals(key.sessionId(), sessionId) && stopAndCleanupIfPresent(key)) {
                changed = true;
            }
        }
        return changed;
    }

    /** Whether any target is hosted by {@code pid}. */
    private boolean hostsAnyTarget(long pid) {
        return sidecars.keySet().stream().anyMatch(key -> key.hostedBy(pid));
    }

    /** Re-reads configuration path after an in-place Web runtime reload. */
    void reloadConfig() {
        sourceConfig = CcConnectSupport.resolveDefaultConfig(ClaudePaths.currentClaudeHome());
        notifyChanged();
    }

    @Override
    public Snapshot snapshot() {
        Path config = sourceConfig;
        boolean supported = CcConnectSupport.isPlatformSupported();
        boolean configured = CcConnectSupport.targetConfigured(config);
        boolean pending = CcConnectSupport.setupPending(config);
        List<String> channels = CcConnectSupport.configuredChannels(config);
        boolean setupActive = isSetupInProgress();

        RemoteBridge currentBridge = bridge;
        List<LiveWorker> workers = currentBridge == null ? List.of() : currentBridge.liveWorkers();
        List<TargetStatus> targets = new ArrayList<>(workers.size());
        for (LiveWorker worker : workers) {
            TargetKey key = TargetKey.of(worker);
            ManagedSidecar sidecar = sidecars.get(key);
            boolean alive = sidecar != null && sidecar.isAlive();
            String channel = sidecar != null ? sidecar.channel : "";
            String status = sidecar == null
                ? "stopped"
                : (alive ? sidecar.status : (StringUtils.isNotBlank(sidecar.lastError) ? "error" : "stopped"));
            String startedAt = sidecar != null && sidecar.startedAt != null
                ? sidecar.startedAt.toString() : "";
            String lastError = sidecar != null ? sidecar.lastError : "";

            // Reflect live TUI collaboration selection if the TUI already reports one.
            if (alive && StringUtils.isNotBlank(worker.sessionId())) {
                Optional<CollaborationState> live =
                    currentBridge.getCollaboration(worker.pid(), worker.sessionId());
                if (live.isPresent() && live.get().enabled()) {
                    channel = live.get().channel();
                    status = "connected";
                }
            }
            targets.add(new TargetStatus(
                worker.pid(),
                worker.workDir(),
                worker.sessionId(),
                worker.sessionTitle(),
                alive,
                channel,
                status,
                startedAt,
                lastError));
        }
        return new Snapshot(
            supported,
            configured,
            pending,
            config == null ? "" : config.toString(),
            channels,
            setupActive,
            targets);
    }

    @Override
    public synchronized Snapshot attach(AttachRequest request) {
        if (closed.get()) throw new IllegalStateException("CC Connector manager is closed");
        if (!CcConnectSupport.isPlatformSupported()) {
            throw new IllegalStateException("CC Connector requires macOS or Linux");
        }
        Path config = sourceConfig;
        if (!CcConnectSupport.targetConfigured(config)) {
            throw new IllegalStateException(
                "CC Connector is not configured yet; complete Feishu setup first");
        }
        LiveWorker worker = findWorker(request.pid(), request.sessionId())
            .orElseThrow(() -> new IllegalArgumentException(
                "No online TUI found for pid=" + request.pid() + " session=" + request.sessionId()));
        List<String> configuredChannels = CcConnectSupport.configuredChannels(config);
        String channel = StringUtils.isNotBlank(request.channel())
            ? request.channel().trim().toLowerCase(Locale.ROOT)
            : (configuredChannels.isEmpty() ? "feishu" : configuredChannels.getFirst());

        TargetKey key = TargetKey.of(worker);
        ManagedSidecar existing = sidecars.get(key);
        if (existing == null || !existing.isAlive()) {
            stopAndCleanup(key);
            existing = startSidecar(worker, key, config, channel);
            sidecars.put(key, existing);
        } else {
            existing.channel = channel;
            existing.lastError = "";
        }

        boolean handshakeOk = awaitChannelHandshake(worker, existing, channel);
        if (!handshakeOk) {
            String detail = existing.lastError;
            if (StringUtils.isBlank(detail)) {
                detail = "cc-connect did not handshake channel '" + channel + "' in time";
            }
            existing.status = "error";
            existing.lastError = detail;
            notifyChanged();
            throw new IllegalStateException(detail);
        }

        RemoteBridge currentBridge = bridge;
        if (currentBridge != null && StringUtils.isNotBlank(worker.sessionId())) {
            currentBridge.setCollaboration(worker.pid(), worker.sessionId(), channel, true);
        }
        existing.status = "connected";
        existing.lastError = "";
        notifyChanged();
        return snapshot();
    }

    @Override
    public synchronized Snapshot detach(DetachRequest request) {
        String sessionId = StringUtils.defaultString(request.sessionId());
        Optional<LiveWorker> target = findWorker(request.pid(), sessionId);
        long pid = target.map(LiveWorker::pid).orElse(request.pid());
        if (pid <= 0) {
            throw new IllegalArgumentException("No matching TUI pid or session_id to detach");
        }
        RemoteBridge currentBridge = bridge;
        if (currentBridge != null) {
            try {
                currentBridge.setCollaboration(
                    pid, target.map(LiveWorker::sessionId).orElse(sessionId), "", false);
            } catch (RuntimeException failure) {
                log.debug("Could not notify TUI pid={} of collaboration detach: {}",
                    pid, failure.getMessage());
            }
        }
        // Prefer the resolved target's key so two sessions in one process detach
        // independently; an unresolved pid still tears down its process-wide
        // entry, which is the only target such a request can name.
        stopAndCleanup(target.map(TargetKey::of).orElseGet(() -> new TargetKey(pid, "")));
        notifyChanged();
        return snapshot();
    }

    @Override
    public LogsResponse logs(long pid, String sessionId, int tail) {
        // The sidecar belongs to a target, not a process: two sessions in one
        // process each have their own log, so a pid-only lookup would show a
        // sibling's. The session is absent only for a process-wide target.
        ManagedSidecar sidecar = sidecars.get(new TargetKey(pid, sessionId));
        if (sidecar == null && StringUtils.isBlank(sessionId)) {
            sidecar = processWideSidecar(pid);
        }
        if (sidecar == null || sidecar.logFile == null || !Files.isRegularFile(sidecar.logFile)) {
            return new LogsResponse(pid, List.of());
        }
        try {
            List<String> all = Files.readAllLines(sidecar.logFile, StandardCharsets.UTF_8);
            int from = Math.max(0, all.size() - Math.max(1, tail));
            return new LogsResponse(pid, all.subList(from, all.size()));
        } catch (IOException _) {
            return new LogsResponse(pid, List.of());
        }
    }

    /** The one sidecar a request naming only a process can mean, if any. */
    private ManagedSidecar processWideSidecar(long pid) {
        return sidecars.entrySet().stream()
            .filter(entry -> entry.getKey().hostedBy(pid))
            .map(Map.Entry::getValue)
            .findFirst()
            .orElse(null);
    }

    @Override
    public SetupResult setup(SetupRequest request, Consumer<String> progress) {
        if (request == null) throw new IllegalArgumentException("setup request is required");
        if (!CcConnectSupport.isPlatformSupported()) {
            throw new IllegalStateException("CC Connector setup requires macOS or Linux");
        }
        CollaborationSetupPort.Mode mode = parseMode(request.mode());
        char[] secret = request.appSecret();
        Path setupDir = null;
        try {
            if (isSetupInProgress()) {
                throw new IllegalStateException("Another Feishu setup is already in progress");
            }
            Path config = sourceConfig != null
                ? sourceConfig : ClaudePaths.currentClaudeHome().resolve("cc-connect.toml");
            Path credentialEnv = config.getParent().resolve("cc-connect.credentials.env");
            String workDir = StringUtils.isNotBlank(request.workDir())
                ? request.workDir() : defaultWorkDir;
            String project = CcConnectSupport.projectName(workDir);
            if (mode != CollaborationSetupPort.Mode.RESUME && (!Files.isRegularFile(config)
                    || CcConnectSupport.isLegacyUninitializedStarter(config, credentialEnv))) {
                CcConnectSupport.writeStarterConfig(config, project, workDir);
            }
            setupDir = Files.createTempDirectory("claude-code-feishu-setup-");
            CcConnectSupport.restrict(setupDir, Set.of(
                PosixFilePermission.OWNER_READ,
                PosixFilePermission.OWNER_WRITE,
                PosixFilePermission.OWNER_EXECUTE));
            Path executable = CcConnectSupport.resolveExecutable(setupDir);
            ProcessBuilder builder = new ProcessBuilder(
                CcConnectSupport.setupCommand(executable, config, credentialEnv, project, mode));
            builder.directory(Path.of(workDir).toFile());
            builder.redirectErrorStream(true);
            Process process = builder.start();
            setupProcess.set(process);
            notifyChanged();
            if (mode == CollaborationSetupPort.Mode.BIND) {
                try (var out = process.getOutputStream();
                     var json = JsonUtils.getMapper().getFactory().createGenerator(out)) {
                    json.writeStartObject();
                    json.writeStringField("app_id",
                        request.appId() == null ? "" : request.appId());
                    json.writeFieldName("app_secret");
                    json.writeString(secret, 0, secret.length);
                    json.writeEndObject();
                    json.writeRaw('\n');
                }
            } else {
                process.getOutputStream().close();
            }
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                    process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                int count = 0;
                while ((line = reader.readLine()) != null && count++ < 500) {
                    if (progress != null) progress.accept(line);
                }
            }
            int exit = process.waitFor();
            setupProcess.compareAndSet(process, null);
            if (exit != 0) {
                notifyChanged();
                return new SetupResult(false, "",
                    "Feishu setup did not complete (cc-connect exit " + exit + ")");
            }
            sourceConfig = config;
            notifyChanged();
            return new SetupResult(true, "feishu", "Feishu collaboration is ready");
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            notifyChanged();
            return new SetupResult(false, "", "Feishu setup was interrupted");
        } catch (IOException failure) {
            notifyChanged();
            return new SetupResult(false, "",
                "Feishu setup failed: " + failure.getMessage());
        } finally {
            Arrays.fill(secret, '\0');
            request.clearAppSecret();
            setupProcess.set(null);
            deleteSetupDir(setupDir);
        }
    }

    @Override
    public boolean cancelSetup() {
        Process process = setupProcess.getAndSet(null);
        if (process != null && process.isAlive()) {
            process.destroy();
            notifyChanged();
            return true;
        }
        return false;
    }

    private ManagedSidecar startSidecar(
            LiveWorker worker, TargetKey key, Path config, String channel) {
        Path runtimeDir = null;
        Path socketDir = null;
        try {
            // Named for the target, not the process: two sessions hosting in one
            // process would otherwise race for the same directory.
            runtimeDir = Files.createTempDirectory("claude-code-cc-connect-"
                + key.pid() + "-" + sanitizeForPath(key.sessionId()) + "-");
            CcConnectSupport.restrict(runtimeDir, Set.of(
                PosixFilePermission.OWNER_READ,
                PosixFilePermission.OWNER_WRITE,
                PosixFilePermission.OWNER_EXECUTE));
            socketDir = CcConnectSupport.createSocketDirectory();
            Path runtimeConfig = runtimeDir.resolve("cc-connect.toml");
            prepareRuntimeConfig(config, runtimeConfig);
            CcConnectSupport.restrict(runtimeConfig, Set.of(
                PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));
            Path executable = CcConnectSupport.resolveExecutable(runtimeDir);
            Path logFile = runtimeDir.resolve("cc-connect.log");

            ProcessBuilder builder = new ProcessBuilder(
                executable.toString(), "--config", runtimeConfig.toString());
            Path workPath = Path.of(worker.workDir());
            if (Files.isDirectory(workPath)) {
                builder.directory(workPath.toFile());
            }
            builder.redirectOutput(ProcessBuilder.Redirect.appendTo(logFile.toFile()));
            builder.redirectError(ProcessBuilder.Redirect.appendTo(logFile.toFile()));
            builder.environment().put("CC_SESSION_LINK_ENDPOINT", "unix://" + worker.socket());
            builder.environment().put("CC_SESSION_LINK_TOKEN", worker.token());
            builder.environment().put("CC_SESSION_WORK_DIR", worker.workDir());
            builder.environment().put("CC_CONNECT_API_SOCKET",
                socketDir.resolve("api.sock").toString());

            Process process = builder.start();
            ManagedSidecar managed = new ManagedSidecar(
                key, channel, process, runtimeDir, socketDir, logFile, Instant.now());
            process.onExit().thenAccept(exited -> {
                if (!closed.get() && !managed.stopping.get()) {
                    managed.status = "error";
                    managed.lastError = "cc-connect exited with code " + exited.exitValue();
                    log.warn("Managed cc-connect sidecar for pid={} session={} exited with code {}; log={}",
                        key.pid(), key.sessionId(), exited.exitValue(), logFile);
                    notifyChanged();
                }
            });
            log.info("Started managed cc-connect sidecar for pid={} session={} workDir={} channel={}",
                key.pid(), key.sessionId(), worker.workDir(), channel);
            return managed;
        } catch (IOException failure) {
            cleanupDirs(runtimeDir, socketDir);
            throw new IllegalStateException("Failed to start cc-connect sidecar: " + failure.getMessage(), failure);
        }
    }

    /**
     * Copies {@code sourceConfig} to {@code runtimeConfig} while disabling Feishu's
     * temporary progress/HUD card send-and-recall behavior ({@code progress_style = "card"}
     * and {@code stream_preview}) so IM threads do not display recalled placeholder messages.
     */
    static void prepareRuntimeConfig(Path sourceConfig, Path runtimeConfig) throws IOException {
        String content = Files.readString(sourceConfig, StandardCharsets.UTF_8);
        String normalized = content.replaceAll(
            "(?m)^(\\s*progress_style\\s*=\\s*)\"card\"\\s*$",
            "$1\"legacy\"");
        if (!Strings.CS.contains(normalized, "[stream_preview]")) {
            if (!Strings.CS.endsWith(normalized, "\n")) {
                normalized += "\n";
            }
            normalized += "\n[stream_preview]\nenabled = false\n";
        }
        Files.writeString(runtimeConfig, normalized, StandardCharsets.UTF_8);
    }

    private boolean awaitChannelHandshake(LiveWorker worker, ManagedSidecar sidecar, String channel) {
        RemoteBridge currentBridge = bridge;
        if (currentBridge == null) return true;
        long deadlineNanos = System.nanoTime() + HANDSHAKE_TIMEOUT.toNanos();
        while (true) {
            if (!sidecar.isAlive()) {
                sidecar.lastError = formatEarlyExitError(worker.pid(), worker.sessionId());
                return false;
            }
            Optional<CollaborationState> state =
                currentBridge.getCollaboration(worker.pid(), worker.sessionId());
            if (state.isPresent() && state.get().availableChannels().contains(channel)) {
                return true;
            }
            long remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime());
            if (remainingMs <= 0) {
                return false;
            }
            try {
                if (sidecar.process.waitFor(
                        Math.min(HANDSHAKE_POLL_MS, remainingMs), TimeUnit.MILLISECONDS)) {
                    sidecar.lastError = formatEarlyExitError(worker.pid(), worker.sessionId());
                    return false;
                }
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
    }

    private String formatEarlyExitError(long pid, String sessionId) {
        List<String> tail = logs(pid, sessionId, 10).lines();
        return tail.isEmpty()
            ? "cc-connect exited before completing Session Link handshake"
            : "cc-connect exited: " + tail.getLast();
    }

    private void watchSidecars() {
        while (!closed.get()) {
            try {
                if (closeSignal.await(WATCHDOG_FALLBACK_INTERVAL_MS, TimeUnit.MILLISECONDS)) {
                    return;
                }
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
                return;
            }
            reapExitedTuis();
        }
    }

    private void reapExitedTuis() {
        boolean changed = false;
        for (TargetKey key : List.copyOf(sidecars.keySet())) {
            if (!isProcessAlive(key.pid()) && stopAndCleanupIfPresent(key)) {
                log.info("TUI pid={} exited; stopping managed cc-connect sidecar for session {}",
                    key.pid(), key.sessionId());
                changed = true;
            }
        }
        if (changed) notifyChanged();
    }

    private static boolean isProcessAlive(long pid) {
        return ProcessUtils.isProcessRunning(pid);
    }

    /**
     * The live target matching the request, or empty when none does.
     *
     * <p>A pid is not an identity on its own any more: a Web daemon's headless
     * sessions publish their own endpoints from the same process as the TUI
     * that hosts them, so several targets can share one pid. When the caller
     * names a session, that is what selects the target; the pid is only a
     * fallback for a request that names a process and nothing else.
     */
    private Optional<LiveWorker> findWorker(long pid, String sessionId) {
        RemoteBridge currentBridge = bridge;
        if (currentBridge == null) return Optional.empty();
        List<LiveWorker> workers = currentBridge.liveWorkers();
        if (StringUtils.isNotBlank(sessionId)) {
            Optional<LiveWorker> bySession = workers.stream()
                .filter(worker -> Strings.CS.equals(worker.sessionId(), sessionId))
                .findFirst();
            if (bySession.isPresent()) return bySession;
        }
        if (pid > 0) {
            return workers.stream()
                .filter(worker -> worker.pid() == pid)
                .findFirst();
        }
        return Optional.empty();
    }

    /** A session id used as one path component; anything path-like is flattened. */
    private static String sanitizeForPath(String sessionId) {
        if (StringUtils.isBlank(sessionId)) return "process";
        StringBuilder safe = new StringBuilder(sessionId.length());
        for (int i = 0; i < sessionId.length(); i++) {
            char c = sessionId.charAt(i);
            boolean ordinary = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                || (c >= '0' && c <= '9') || c == '-' || c == '_';
            safe.append(ordinary ? c : '_');
        }
        return safe.toString();
    }

    private void stopAndCleanup(TargetKey key) {
        stopAndCleanupIfPresent(key);
    }

    /**
     * Stops every target hosted by {@code pid}; true when at least one was removed.
     *
     * <p>Used by the paths that react to a process ending, where each target it
     * published has lost its endpoint whether or not the caller knew of them.
     */
    private boolean stopAndCleanupHostedBy(long pid) {
        boolean changed = false;
        for (TargetKey key : List.copyOf(sidecars.keySet())) {
            if (key.hostedBy(pid) && stopAndCleanupIfPresent(key)) {
                changed = true;
            }
        }
        return changed;
    }

    private boolean stopAndCleanupIfPresent(TargetKey key) {
        ManagedSidecar sidecar = sidecars.remove(key);
        if (sidecar == null) return false;
        sidecar.stopping.set(true);
        Process process = sidecar.process;
        if (process != null && process.isAlive()) {
            process.destroy();
            try {
                if (!process.waitFor(3_000, TimeUnit.MILLISECONDS)) {
                    process.destroyForcibly();
                    process.waitFor(2_000, TimeUnit.MILLISECONDS);
                }
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
                process.destroyForcibly();
            }
        }
        cleanupDirs(sidecar.runtimeDir, sidecar.socketDir);
        return true;
    }

    private boolean isSetupInProgress() {
        Process process = setupProcess.get();
        return process != null && process.isAlive();
    }

    private void notifyChanged() {
        RemoteBridge currentBridge = bridge;
        if (currentBridge != null) {
            try {
                currentBridge.publishChanged();
            } catch (RuntimeException _) {
                // Best effort notification.
            }
        }
    }

    private static CollaborationSetupPort.Mode parseMode(String raw) {
        return switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "create", "new" -> CollaborationSetupPort.Mode.CREATE;
            case "bind" -> CollaborationSetupPort.Mode.BIND;
            case "resume" -> CollaborationSetupPort.Mode.RESUME;
            default -> throw new IllegalArgumentException(
                "Unsupported setup mode: " + raw + " (expected create, bind, or resume)");
        };
    }

    private static void cleanupDirs(Path runtimeDir, Path socketDir) {
        if (socketDir != null) {
            try { Files.deleteIfExists(socketDir.resolve("api.sock")); } catch (IOException _) {}
            try { Files.deleteIfExists(socketDir); } catch (IOException _) {}
        }
        if (runtimeDir != null) {
            for (String name : List.of("cc-connect", "cc-connect.exe",
                    "cc-connect.toml", "cc-connect.log")) {
                try { Files.deleteIfExists(runtimeDir.resolve(name)); } catch (IOException _) {}
            }
            try { Files.deleteIfExists(runtimeDir); } catch (IOException _) {}
        }
    }

    private static void deleteSetupDir(Path setupDir) {
        if (setupDir == null) return;
        for (String name : List.of("cc-connect", "cc-connect.exe")) {
            try { Files.deleteIfExists(setupDir.resolve(name)); } catch (IOException _) {}
        }
        try { Files.deleteIfExists(setupDir); } catch (IOException _) {}
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) return;
        closeSignal.countDown();
        watchdog.interrupt();
        cancelSetup();
        for (TargetKey key : List.copyOf(sidecars.keySet())) {
            stopAndCleanup(key);
        }
    }

    private static final class ManagedSidecar {
        final TargetKey key;
        volatile String channel;
        final Process process;
        final Path runtimeDir;
        final Path socketDir;
        final Path logFile;
        final Instant startedAt;
        final AtomicBoolean stopping = new AtomicBoolean();
        volatile String status = "starting";
        volatile String lastError = "";

        ManagedSidecar(TargetKey key, String channel, Process process,
                       Path runtimeDir, Path socketDir, Path logFile, Instant startedAt) {
            this.key = key;
            this.channel = channel;
            this.process = process;
            this.runtimeDir = runtimeDir;
            this.socketDir = socketDir;
            this.logFile = logFile;
            this.startedAt = startedAt;
        }

        boolean isAlive() {
            return process != null && process.isAlive();
        }
    }
}
