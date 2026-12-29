package com.claudecode.cli;

import com.claudecode.session.TranscriptRecorder;
import com.claudecode.api.CustomModelJsonStore;
import com.claudecode.core.config.ClaudePaths;
import com.claudecode.core.message.Message;
import com.claudecode.core.model.CustomModelCatalog;
import com.claudecode.core.telemetry.TelemetryBridge;
import com.claudecode.core.telemetry.TelemetryContext;
import com.claudecode.gateway.GatewayHeadlessSessions;
import com.claudecode.gateway.lan.GatewayLanProxyPort;
import com.claudecode.gateway.GatewaySessionMessagesPort;
import com.claudecode.runtime.capabilities.SessionCapabilityPort;
import com.claudecode.runtime.interaction.InteractionCoordinator;
import com.claudecode.runtime.query.QuerySession;
import com.claudecode.runtime.sessionhost.SessionHostInfo;
import com.claudecode.runtime.sessionhost.SessionHostSession;
import com.claudecode.runtime.tasks.TaskBoardPort;
import com.claudecode.runtime.webworker.HeadlessSessionLink;
import com.claudecode.runtime.webworker.WebWorkerDirectory;
import com.claudecode.runtime.webworker.WebWorkerRegistration;
import com.claudecode.session.SessionManager;
import com.claudecode.session.SessionStorage;
import com.claudecode.session.TranscriptLoader;
import com.claudecode.session.TranscriptMessageCache;
import com.claudecode.tools.ToolRegistry;
import com.claudecode.tools.tasks.TaskRegistry;
import com.claudecode.tools.tasks.TaskState;
import com.claudecode.tools.tasks.TaskStatus;
import com.claudecode.tools.tasks.TaskType;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.commons.lang3.Strings;
import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The CLI implementation of the gateway's headless-session port: owns the
 * open sessions, assembles each one through {@link CliHeadlessSessionFactory},
 * and registers every live session in the global {@code TaskRegistry} so the
 * TUI footer pill counts it and the tasks dialog can view and stop it.
 */
final class CliHeadlessGatewaySessions implements GatewayHeadlessSessions {

    private static final Logger log = LoggerFactory.getLogger(CliHeadlessGatewaySessions.class);

    private final CliHeadlessSessionFactory factory;
    private final String defaultProjectPath;
    private final GatewayLanProxyPort lanProxyPort;
    private final CliPluginRuntimeView pluginRuntime;
    private final CustomModelCatalog modelCatalog;
    private final TaskBoardPort taskBoard;
    private final ConcurrentMap<String, Entry> sessions = new ConcurrentHashMap<>();

    private static final long TRANSCRIPT_CACHE_BYTES = 256L * 1024 * 1024;

    private final TranscriptMessageCache transcripts =
        new TranscriptMessageCache(new SessionStorage(), TRANSCRIPT_CACHE_BYTES);

    private record CachedRestore(long mtimeMs, long size, SessionStorage.RestoreSnapshot snapshot) {}
    private final ConcurrentMap<Path, CachedRestore> restoreCache = new ConcurrentHashMap<>();

    private record ActivitySnapshot(int messageCount, String tailUuid, Instant modifiedAt) {}

    private record Entry(
            SessionHostSession host,
            CliHeadlessSessionFactory.Assembled assembled,
            String taskId,
            Instant openedAt,
            boolean locallyOwned,
            HeadlessSessionLink link,
            AtomicReference<ActivitySnapshot> activity) {}

    CliHeadlessGatewaySessions(CliHeadlessSessionFactory factory, String defaultProjectPath) {
        this(factory, defaultProjectPath, CliLanProxyAdapter.catalogOnly(new CustomModelJsonStore()));
    }

    CliHeadlessGatewaySessions(
            CliHeadlessSessionFactory factory,
            String defaultProjectPath,
            GatewayLanProxyPort lanProxyPort) {
        this(factory, defaultProjectPath, lanProxyPort, null);
    }

    CliHeadlessGatewaySessions(
            CliHeadlessSessionFactory factory,
            String defaultProjectPath,
            GatewayLanProxyPort lanProxyPort,
            CliPluginRuntimeView pluginRuntime) {
        this(factory, defaultProjectPath, lanProxyPort, pluginRuntime, new CustomModelJsonStore());
    }

    CliHeadlessGatewaySessions(
            CliHeadlessSessionFactory factory,
            String defaultProjectPath,
            GatewayLanProxyPort lanProxyPort,
            CliPluginRuntimeView pluginRuntime,
            CustomModelCatalog modelCatalog) {
        this(factory, defaultProjectPath, lanProxyPort, pluginRuntime, modelCatalog, null);
    }

    CliHeadlessGatewaySessions(
            CliHeadlessSessionFactory factory,
            String defaultProjectPath,
            GatewayLanProxyPort lanProxyPort,
            CliPluginRuntimeView pluginRuntime,
            CustomModelCatalog modelCatalog,
            TaskBoardPort taskBoard) {
        this.factory = factory;
        this.defaultProjectPath = defaultProjectPath;
        this.lanProxyPort = lanProxyPort != null
            ? lanProxyPort : CliLanProxyAdapter.catalogOnly(new CustomModelJsonStore());
        this.pluginRuntime = pluginRuntime;
        this.modelCatalog = modelCatalog != null ? modelCatalog : new CustomModelJsonStore();
        this.taskBoard = taskBoard;
    }

    TaskBoardPort taskBoard() {
        return taskBoard;
    }

    CustomModelCatalog modelCatalog() {
        return modelCatalog;
    }

    CliPluginRuntimeView pluginRuntime() {
        return pluginRuntime;
    }

    GatewayLanProxyPort lanProxyPort() {
        return lanProxyPort;
    }

    @Override
    public SessionCapabilityPort capabilities() {
        return factory.capabilityService();
    }

    @Override
    public Optional<SessionHostSession> find(String sessionId) {
        Entry entry = sessions.get(sessionId);
        if (entry == null || !ownsHistory(entry)) return Optional.empty();
        return Optional.of(livingHost(entry));
    }

    private boolean ownsHistory(Entry entry) {
        return entry.locallyOwned();
    }

    private static SessionHostSession livingHost(Entry entry) {
        SessionHostSession host = entry.host();
        SessionHostInfo frozen = host.info();
        List<Message> currentMessages = entry.assembled().engine().conversation().getMessages();
        int messages = currentMessages.size();
        String tailUuid = tailMessageUuid(currentMessages);
        Instant modifiedAt = resolveStableModifiedAt(entry, currentMessages, messages, tailUuid);
        String summary = StringUtils.defaultIfBlank(
            entry.assembled().currentSummary(), frozen.summary());
        if (messages == frozen.messageCount()
                && Strings.CS.equals(summary, frozen.summary())
                && Objects.equals(modifiedAt, frozen.modifiedAt())) {
            return host;
        }
        return new SessionHostSession(
            new SessionHostInfo(frozen.id(), frozen.workDir(), summary, messages,
                modifiedAt, frozen.gitBranch()),
            host.events(), host.submitter(),
            host.models(), host.efforts(), host.compacts(),
            host.permissions(), host.cancels(), host.rewinds());
    }

    private static Instant resolveStableModifiedAt(
            Entry entry, List<Message> messages, int count, String tailUuid) {
        ActivitySnapshot current = entry.activity().get();
        if (count == current.messageCount() && Strings.CS.equals(tailUuid, current.tailUuid())) {
            return current.modifiedAt();
        }
        Instant candidate = latestMessageTimestamp(messages);
        Instant previous = current.modifiedAt();
        Instant nextModifiedAt;
        if (candidate != null && (previous == null || !candidate.isBefore(previous))) {
            nextModifiedAt = candidate;
        } else {
            Instant now = Instant.now();
            nextModifiedAt = previous != null && now.isBefore(previous) ? previous : now;
        }
        ActivitySnapshot updated = new ActivitySnapshot(count, tailUuid, nextModifiedAt);
        entry.activity().compareAndSet(current, updated);
        return entry.activity().get().modifiedAt();
    }

    private static String tailMessageUuid(List<Message> messages) {
        return messages == null || messages.isEmpty() ? null : messages.getLast().uuid();
    }

    private static Instant latestMessageTimestamp(List<Message> messages) {
        if (messages == null || messages.isEmpty()) {
            return null;
        }
        Instant latest = null;
        for (Message msg : messages) {
            Optional<Instant> ts = msg != null ? msg.timestamp() : Optional.empty();
            if (ts.isPresent() && (latest == null || ts.get().isAfter(latest))) {
                latest = ts.get();
            }
        }
        return latest;
    }

    /**
 * The project directory an open headless session works in, or empty when none is open under that id.
 */
    Optional<String> projectPathOf(String sessionId) {
        Entry entry = sessionId == null ? null : sessions.get(sessionId);
        return entry == null ? Optional.empty() : Optional.of(entry.assembled().projectPath());
    }

    @Override
    public List<GatewayHeadlessSessions.SessionListing> list() {
        return sessions.entrySet().stream()
            .sorted(Map.Entry.comparingByKey())
            .map(entry -> new GatewayHeadlessSessions.SessionListing(
                entry.getKey(), entry.getValue().assembled().projectPath(),
                entry.getValue().openedAt()))
            .toList();
    }

    @Override
    public Opened open(OpenRequest request) {
        String sessionId = StringUtils.defaultString(request.sessionId()).strip();
        if (!sessionId.isEmpty()) {
            Entry existing = sessions.get(sessionId);
            if (existing != null) {
                return new Opened(existing.host(), existing.assembled().projectPath(), false);
            }
        }

        String owner = owningWorkDir(sessionId);
        String projectPath;
        if (owner != null) {
            String resolvedOwner = resolveProjectPath(owner);
            if (StringUtils.isNotBlank(request.projectPath())) {
                try {
                    String requested = resolveProjectPath(request.projectPath());
                    if (!Strings.CS.equals(
                            SessionManager.canonicalizePath(requested),
                            SessionManager.canonicalizePath(resolvedOwner))) {
                        log.warn("Session {} already belongs to {}; ignoring mismatched project_path {}",
                            sessionId, resolvedOwner, requested);
                    }
                } catch (IllegalArgumentException _) {
                    log.warn("Session {} already belongs to {}; ignoring invalid project_path {}",
                        sessionId, resolvedOwner, request.projectPath());
                }
            }
            projectPath = resolvedOwner;
        } else {
            projectPath = resolveProjectPath(request.projectPath());
        }

        String id = sessionId.isEmpty() ? CliHeadlessSessionFactory.newSessionId() : sessionId;
        if (sessions.containsKey(id)) {
            throw new IllegalArgumentException("session is already open: " + id);
        }
        SessionStorage.RestoreSnapshot restoreSnapshot = loadRestoreSnapshot(id, projectPath);
        boolean resumed = restoreSnapshot != null && !restoreSnapshot.messages().isEmpty();
        CliHeadlessSessionFactory.Assembled assembled = restoreSnapshot != null
            ? factory.assemble(id, projectPath, restoreSnapshot)
            : factory.assemble(id, projectPath, List.of());
        TaskState task = TaskRegistry.global().store()
            .create(TaskType.WEB_SESSION, webSessionLabel(projectPath));
        TaskRegistry.global().store().updateStatus(task.id(), TaskStatus.RUNNING);
        List<Message> initialMessages = assembled.engine().conversation().getMessages();
        ActivitySnapshot initialActivity = new ActivitySnapshot(
            initialMessages.size(),
            tailMessageUuid(initialMessages),
            assembled.host().info().modifiedAt());
        sessions.put(id, new Entry(assembled.host(), assembled, task.id(), Instant.now(), true,
            publishForCollaboration(id, assembled), new AtomicReference<>(initialActivity)));
        // The tasks dialog's kill stops the session through this action; the
        // entry is removed by then, so close() re-runs harmlessly as a no-op.
        TaskRegistry.global().registerWebSession(task.id(), () -> close(id));
        TelemetryBridge.runWithContext(TelemetryContext.forSession(id), () ->
            TelemetryBridge.recordSessionStart(resumed ? "resume" : "startup"));
        return new Opened(assembled.host(), projectPath, resumed);
    }

    private HeadlessSessionLink publishForCollaboration(
            String sessionId, CliHeadlessSessionFactory.Assembled assembled) {
        Optional<InteractionCoordinator> interactions = factory.interactions();
        if (interactions.isEmpty()) return null;
        try {
            Path socketDirectory = CliSessionHostRuntime.createSocketDirectory(
                ClaudePaths.currentClaudeHome());
            // The call-time home, not the constant: the constant is a snapshot
            // taken at class load, so a redirected configuration home (every
            // test, and any embedded use) would publish into the real one.
            Path workerDirectory = ClaudePaths.currentClaudeHome().resolve("web-workers");
            return HeadlessSessionLink.start(assembled.host(), interactions.get(),
                socketDirectory, workerDirectory, assembled.projectPath())
                .orElse(null);
        } catch (IOException | RuntimeException failure) {
            log.warn("Session {} stays local-only: {}", sessionId, failure.toString());
            return null;
        }
    }

    private String owningWorkDir(String sessionId) {
        if (sessionId.isEmpty()) return null;
        if (isRealProjectPath(defaultProjectPath) && transcriptUnder(sessionId, defaultProjectPath)) {
            return defaultProjectPath;
        }
        Path workerDir = ClaudePaths.currentClaudeHome().resolve("web-workers");
        Optional<String> fromWorker = new WebWorkerDirectory(workerDir).scan().stream()
            .map(WebWorkerRegistration::workDir)
            .filter(workDir -> workDir != null && transcriptUnder(sessionId, workDir))
            .findFirst();
        return fromWorker.orElseGet(() -> new SessionManager(ClaudePaths.currentClaudeHome(), null)
            .findSessionWorkDir(sessionId)
            .filter(CliHeadlessGatewaySessions::isExistingDirectory)
            .orElse(null));
    }

    private static boolean isRealProjectPath(String path) {
        return StringUtils.isNotBlank(path) && !DEFAULT_WORKSPACE_SENTINEL.equals(path.strip());
    }

    private static boolean isExistingDirectory(String path) {
        if (StringUtils.isBlank(path)) return false;
        try {
            return Files.isDirectory(Path.of(path.strip()).toAbsolutePath().normalize());
        } catch (RuntimeException _) {
            return false;
        }
    }

    private static boolean transcriptUnder(String sessionId, String workDir) {
        if (!isRealProjectPath(workDir)) return false;
        try {
            return Files.isRegularFile(
                new SessionManager(ClaudePaths.currentClaudeHome(), workDir).getSessionFile(sessionId));
        } catch (RuntimeException _) {
            return false;
        }
    }

    private SessionStorage.RestoreSnapshot loadRestoreSnapshot(String sessionId, String projectPath) {
        try {
            Path file = new SessionManager(ClaudePaths.currentClaudeHome(), projectPath)
                .getSessionFile(sessionId);
            if (!Files.isRegularFile(file)) return null;
            long mtimeMs = Files.getLastModifiedTime(file).toMillis();
            long size = Files.size(file);
            CachedRestore cached = restoreCache.get(file);
            if (cached != null && cached.mtimeMs() == mtimeMs && cached.size() == size) {
                return cached.snapshot();
            }
            SessionStorage.RestoreSnapshot loaded = new SessionStorage().readRestoreSnapshot(file);
            if (restoreCache.size() >= 4) {
                restoreCache.clear();
            }
            restoreCache.put(file, new CachedRestore(mtimeMs, size, loaded));
            return loaded;
        } catch (IOException | RuntimeException _) {
            return null;
        }
    }

    @Override
    public boolean close(String sessionId) {
        Entry removed = sessions.remove(sessionId);
        if (removed == null) return false;
        TaskRegistry.global().unregisterWebSession(removed.taskId());
        // Withdraw the IM endpoint with the session itself: the target list is
        // built from registrations, so leaving this one behind would advertise a
        // session that can no longer answer.
        HeadlessSessionLink link = removed.link();
        if (link != null) link.close();
        removed.assembled().abort().abort("gateway_session_closed");
        var transcript = removed.assembled().engine().execution().getTranscriptSink();
        if (transcript instanceof TranscriptRecorder recorder) {
            if (!recorder.releaseSessionState(sessionId, 2_000)) {
                log.warn("Transcript still draining on gateway session close: {}", sessionId);
            }
        } else if (transcript != null) {
            transcript.awaitPendingWrites(sessionId, 2_000);
        }
        factory.releaseSession(sessionId);
        TaskRegistry.global().store().updateStatus(removed.taskId(), TaskStatus.COMPLETED);
        return true;
    }

    @Override
    public void closeAll() {
        for (String sessionId : List.copyOf(sessions.keySet())) {
            close(sessionId);
        }
    }

    /**
     * The live transcript path for a {@code WEB_SESSION} task id, or null for
     * any other task. The TUI's agent-transcript resolver routes here first so
     * viewing a web session reads its own project's main transcript.
     */
    Path transcriptPathForTask(String taskId) {
        for (Entry entry : sessions.values()) {
            if (Strings.CS.equals(entry.taskId(), taskId)) {
                return new SessionManager(entry.assembled().projectPath())
                    .getSessionFile(entry.host().info().id());
            }
        }
        return null;
    }

    /** Whether {@code taskId} belongs to one of the open web sessions. */
    boolean isWebSessionTask(String taskId) {
        return sessions.values().stream()
            .anyMatch(entry -> Strings.CS.equals(entry.taskId(), taskId));
    }

    /** The open headless session's live engine rows, or empty when none is open under that id. */
    Optional<List<Message>> liveMessages(String sessionId) {
        Entry entry = sessionId == null ? null : sessions.get(sessionId);
        return entry == null
            ? Optional.empty()
            : Optional.of(entry.assembled().engine().conversation().getMessages());
    }

    /** The open headless session's live engine, or empty when none is open under that id. */
    Optional<QuerySession> liveEngine(String sessionId) {
        Entry entry = sessionId == null ? null : sessions.get(sessionId);
        return entry == null ? Optional.empty() : Optional.of(entry.assembled().engine());
    }

    /** Shared tool registry backing sessions opened by this gateway. */
    ToolRegistry toolRegistry() {
        return factory.toolRegistry();
    }

    /**
     * The snapshot adapter for the gateway's messages endpoint: an open
     * headless session serves its live in-memory conversation (engine
     * messages win over the transcript, which may lag mid-turn); any other
     * known session id falls back to its on-disk transcript.
     */
    GatewaySessionMessagesPort messagesPort(String mainCwd) {
        return new GatewaySessionMessagesPort() {
            @Override public Optional<List<Message>> messages(
                    String sessionId, String headlessSessionId) {
                if (headlessSessionId != null) {
                    Entry entry = sessions.get(headlessSessionId);
                    if (entry != null) {
                        List<Message> live =
                            entry.assembled().engine().conversation().getMessages();

                        if (!live.isEmpty()) return Optional.of(live);
                    }
                }
                if (StringUtils.isBlank(sessionId)) return Optional.empty();
                // Check mainCwd first, then scan sibling project directories under
                // ~/.claude/projects so cross-project historical sessions load cleanly
                // even after a daemon restart.
                Path file = new SessionManager(ClaudePaths.currentClaudeHome(), mainCwd)
                    .findSessionFile(sessionId)
                    .orElse(null);
                if (file == null) return Optional.empty();
                try {
                    return Optional.of(transcripts.read(file));
                } catch (RuntimeException _) {
                    return Optional.empty();
                }
            }

            @Override public Optional<List<Message>> messagesInWorkDir(
                    String sessionId, String workDir) {
                if (StringUtils.isBlank(sessionId) || StringUtils.isBlank(workDir)) {
                    return Optional.empty();
                }
                Path file = new SessionManager(ClaudePaths.currentClaudeHome(), workDir)
                    .getSessionFile(sessionId);
                if (!Files.isRegularFile(file)) return Optional.empty();
                try {
                    return Optional.of(transcripts.read(file));
                } catch (RuntimeException _) {
                    return Optional.empty();
                }
            }

            /**
             * A sub-agent's transcript lives in the session's sidecar tree
             * ({@code <project>/<sessionId>/subagents/agent-<agentId>.jsonl}).
             * The resolution and the parse are deliberately the ones the TUI's
             * local-agent viewer already uses
             * ({@code CliInteractiveSessionAdapter.readAgentMessages}), so the
             * two surfaces cannot drift on which rows belong to an agent.
             */
            @Override public Optional<List<Message>> agentMessages(
                    String sessionId, String agentId) {
                if (StringUtils.isBlank(sessionId) || StringUtils.isBlank(agentId)) {
                    return Optional.empty();
                }
                // Live in-memory display transcript wins while an agent is
                // actively running (or just resumed), matching the TUI viewer.
                var liveHandle = TaskRegistry.global().getAgentHandle(agentId).orElse(null);
                if (liveHandle != null) {
                    List<Message> live = liveHandle.displayTranscript();
                    if (!live.isEmpty()) return Optional.of(live);
                }
                Path transcript = new SessionManager(ClaudePaths.currentClaudeHome(), mainCwd)
                    .findAgentTranscriptPath(sessionId, agentId)
                    .orElse(null);
                if (transcript == null) return Optional.empty();
                try {
                    return new SessionStorage().getAgentTranscript(transcript, agentId)
                        .map(TranscriptLoader.AgentTranscript::messages);
                } catch (RuntimeException _) {
                    return Optional.empty();
                }
            }
        };
    }

    /**
     * Sentinel {@code project_path} value sent by the Web UI when the user starts a
     * session in the default workspace (outside any user project directory), matching
     * upstream dsh's {@code default-workspace} concept.
     */
    static final String DEFAULT_WORKSPACE_SENTINEL = "__default_workspace__";

    /** Language-neutral leaf directory name for the default workspace (matches upstream dsh). */
    static final String DEFAULT_WORKSPACE_DIRECTORY = "default-workspace";

    private String resolveProjectPath(String requested) {
        String raw = StringUtils.defaultIfBlank(requested, defaultProjectPath);
        if (raw != null && DEFAULT_WORKSPACE_SENTINEL.equals(raw.strip())) {
            Path defaultDir = ClaudePaths.currentClaudeHome()
                .resolve(DEFAULT_WORKSPACE_DIRECTORY)
                .toAbsolutePath()
                .normalize();
            try {
                Files.createDirectories(defaultDir);
            } catch (IOException failure) {
                throw new IllegalStateException(
                    "failed to create default workspace directory: " + defaultDir, failure);
            }
            return defaultDir.toString();
        }
        String path = StringUtils.defaultString(raw).strip();
        if (path.isEmpty()) {
            throw new IllegalArgumentException("project_path is required");
        }
        Path resolved = Path.of(path).toAbsolutePath().normalize();
        if (!Files.isDirectory(resolved)) {
            throw new IllegalArgumentException("project_path is not a directory: " + resolved);
        }
        return resolved.toString();
    }

    private static String webSessionLabel(String projectPath) {
        return "web session " + projectPath;
    }
}
