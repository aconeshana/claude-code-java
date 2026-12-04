package com.claudecode.gateway;

import com.claudecode.runtime.sessionhost.SessionHostEffortState;
import com.claudecode.runtime.sessionhost.SessionHostInfo;
import com.claudecode.runtime.sessionhost.SessionHostModelOption;
import com.claudecode.runtime.sessionhost.SessionHostModelState;
import com.claudecode.runtime.sessionhost.SessionHostPermissionMode;
import com.claudecode.runtime.sessionhost.SessionHostPermissionState;
import com.claudecode.runtime.sessionhost.SessionHostSubmission;
import com.claudecode.runtime.webworker.WebWorkerDirectory;
import com.claudecode.runtime.webworker.WebWorkerRegistration;
import com.claudecode.runtime.sessionlink.SessionLinkEndpoint;
import com.claudecode.runtime.sessionlink.SessionLinkFrame;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.LongConsumer;
import java.util.stream.Collectors;
import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Keeps one {@link RemoteWorkerFeed} per running interactive process and reads the sessions each
 * of them hosts.
 *
 * <p>The directory is rescanned on every listing, so a process that exits drops out of the set and
 * one that starts joins it. A worker that fails to answer is detached and reconnected on the next
 * listing rather than retried in place.
 *
 * <p>A listing is also what attaches a worker's sessions, so a pool that only listed on request
 * would leave a freshly started process unfollowed until some client happened to ask: its live
 * frames went nowhere and its row stayed missing until the webui's next catalog poll. A serving
 * gateway therefore {@linkplain #startWatching watches} the directory and announces every change
 * to the set of live sessions on the mirror.
 */
final class RemoteWorkerPool implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(RemoteWorkerPool.class);

    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(3);
    private static final Duration SNAPSHOT_TTL = Duration.ofSeconds(1);

    /** How often a serving gateway looks for interactive processes that started or exited. */
    static final Duration WATCH_INTERVAL = SNAPSHOT_TTL;

    private record Snapshot(long takenAtNanos, List<SessionHostInfo> sessions) {}

    private final WebWorkerDirectory directory;
    private final MirrorHub hub;
    private final Map<String, RemoteWorkerFeed> feeds = new HashMap<>();
    private final Map<String, RemoteWorkerFeed> owners = new HashMap<>();
    /**
     * Every registration, in listing order, with the sessions it reports.
     *
     * <p>Keyed by registration rather than by pid: several headless sessions of
     * one Web daemon publish their own endpoints, so a pid-keyed map would let
     * one overwrite the other and drop it from the listing entirely.
     */
    private final Map<WebWorkerRegistration, List<SessionHostInfo>> listing = new LinkedHashMap<>();
    private final Map<Long, WebWorkerRegistration> workersByPid = new HashMap<>();
    private final Map<String, WebWorkerRegistration> workersBySession = new HashMap<>();
    private final Map<String, Long> pidBySession = new HashMap<>();
    private volatile Consumer<String> onSessionClaimed = _ -> {};
    private volatile LongConsumer onWorkerDisconnected = _ -> {};
    private Snapshot snapshot;
    private Thread watcher;
    private boolean closed;

    RemoteWorkerPool(WebWorkerDirectory directory, MirrorHub hub) {
        this.directory = directory;
        this.hub = hub;
    }

    /**
     * Rescans the directory every {@code interval} until {@link #close}, so a process that starts
     * is followed within one interval, and a process that starts or exits is announced through
     * {@link MirrorHub#publishSessionsChanged} instead of waiting for a client's next poll.
     * Idempotent.
     */
    synchronized void startWatching(Duration interval) {
        if (watcher != null || closed) return;
        watcher = Thread.ofVirtual().name("remote-worker-watch").start(() -> watch(interval));
    }

    private void watch(Duration interval) {
        Set<String> announced = null;
        while (!Thread.currentThread().isInterrupted()) {
            Set<String> live = announced;
            try {
                live = liveSessions().stream()
                    .map(SessionHostInfo::id)
                    .collect(Collectors.toUnmodifiableSet());
            } catch (RuntimeException failure) {
                log.debug("[remote-pool] directory scan failed", failure);
            }
            // The first scan announces nothing: a client that connects reads the listing itself.
            // The notice goes out here, off the pool's lock, so a slow browser lane never holds up
            // a forwarded turn.
            if (announced != null && !live.equals(announced)) {
                hub.publishSessionsChanged();
            }
            announced = live;
            try {
                Thread.sleep(interval);
            } catch (InterruptedException _) {
                return;
            }
        }
    }

    synchronized List<SessionHostInfo> liveSessions() {
        // A watcher that was waiting for this lock while the pool closed must not dial the
        // workers again behind close's back.
        if (closed) return List.of();
        long now = System.nanoTime();
        if (snapshot != null && now - snapshot.takenAtNanos() < SNAPSHOT_TTL.toNanos()) {
            return snapshot.sessions();
        }
        List<SessionHostInfo> sessions = scanSessions();
        snapshot = new Snapshot(now, sessions);
        return sessions;
    }

    /**
     * Submits a turn to the interactive process that hosts {@code sessionId}, or empty when no
     * live process lists it.
     */
    synchronized Optional<CompletableFuture<SessionLinkFrame>> submit(
            String sessionId, SessionHostSubmission submission) {
        liveSessions();
        RemoteWorkerFeed owner = owners.get(sessionId);
        return owner == null
            ? Optional.empty()
            : Optional.of(owner.submit(sessionId, submission));
    }

    /**
     * Requests cancellation of a turn on the process that owns {@code sessionId}, or empty when no
     * live process lists it.
     */
    synchronized Optional<CompletableFuture<SessionLinkFrame>> cancelTurn(String sessionId) {
        liveSessions();
        RemoteWorkerFeed owner = owners.get(sessionId);
        return owner == null
            ? Optional.empty()
            : Optional.of(owner.cancelTurn(sessionId));
    }

    synchronized Optional<CompletableFuture<SessionLinkFrame>> previewRewind(
            String sessionId, String messageId) {
        liveSessions();
        RemoteWorkerFeed owner = owners.get(sessionId);
        return owner == null
            ? Optional.empty()
            : Optional.of(owner.previewRewind(sessionId, messageId));
    }

    synchronized Optional<CompletableFuture<SessionLinkFrame>> executeRewind(
            String sessionId, String messageId, String mode) {
        liveSessions();
        RemoteWorkerFeed owner = owners.get(sessionId);
        return owner == null
            ? Optional.empty()
            : Optional.of(owner.executeRewind(sessionId, messageId, mode));
    }

    /**
     * Forwards an interaction answer to the process that owns {@code sessionId}, or empty when no
     * live process lists it.
     */
    synchronized Optional<CompletableFuture<SessionLinkFrame>> respondInteraction(
            String sessionId, ObjectNode payload) {
        liveSessions();
        RemoteWorkerFeed owner = owners.get(sessionId);
        return owner == null
            ? Optional.empty()
            : Optional.of(owner.respondInteraction(sessionId, payload));
    }

    /**
     * Registers a callback invoked whenever a genuinely remote process claims
     * ownership of a session id.
     *
     * <p>This daemon's own headless endpoints never reach it: they are listed so
     * IM can attach, but they stay out of the ownership maps, because a session
     * this process hosts is not a remote claim on itself.
     */
    void setOnSessionClaimed(Consumer<String> listener) {
        this.onSessionClaimed = listener != null ? listener : _ -> {};
    }

    /** Registers a callback invoked immediately when a connected worker's Session Link closes. */
    void setOnWorkerDisconnected(LongConsumer listener) {
        this.onWorkerDisconnected = listener != null ? listener : _ -> {};
    }

    /** Returns the PID of the online TUI currently owning {@code sessionId}, if any. */
    synchronized Optional<Long> pidOf(String sessionId) {
        if (StringUtils.isBlank(sessionId)) return Optional.empty();
        liveSessions();
        return Optional.ofNullable(pidBySession.get(sessionId));
    }

    private List<SessionHostInfo> scanSessions() {
        List<WebWorkerRegistration> workers = directory.scan();
        Set<String> sockets = workers.stream()
            .map(WebWorkerRegistration::socket)
            .collect(Collectors.toSet());
        detachMissing(sockets);
        owners.clear();
        workersByPid.clear();
        workersBySession.clear();
        listing.clear();
        pidBySession.clear();
        long localPid = ProcessHandle.current().pid();
        List<SessionHostInfo> sessions = new ArrayList<>();
        for (WebWorkerRegistration worker : workers) {
            workersByPid.putIfAbsent(worker.pid(), worker);
            if (StringUtils.isNotBlank(worker.sessionId())) {
                workersBySession.put(worker.sessionId(), worker);
            }
            // A per-session registration is a headless endpoint this daemon itself
            // published so IM can attach to that session; a process-wide one is an
            // interactive TUI, which is always another process. The shape of the
            // registration is the discriminator, not the pid — a pid only says which
            // process to ask, and this one asks itself about its own sessions.
            boolean selfHosted = worker.perSession() && worker.pid() == localPid;
            Optional<List<SessionHostInfo>> listed = listFrom(worker, selfHosted);
            if (listed.isEmpty()) continue;
            List<SessionHostInfo> found = listed.get();
            listing.put(worker, found);
            for (SessionHostInfo info : found) {
                if (StringUtils.isNotBlank(info.id())) {
                    workersBySession.putIfAbsent(info.id(), worker);
                }
            }
            // Every listed session is live, whoever hosts it — the catalog uses
            // this to mark a session open. Only the ownership maps are narrowed
            // to genuinely remote processes.
            sessions.addAll(found);
            if (selfHosted) continue;
            for (SessionHostInfo info : found) {
                pidBySession.put(info.id(), worker.pid());
                try {
                    onSessionClaimed.accept(info.id());
                } catch (RuntimeException failure) {
                    log.debug("[remote-pool] onSessionClaimed failed for {}", info.id(), failure);
                }
            }
        }
        return List.copyOf(sessions);
    }

    /**
     * Every live Session Link endpoint together with the session it serves, in
     * listing order: the interactive TUIs and this daemon's own headless
     * sessions, which publish endpoints so IM can attach to them too.
     */
    synchronized List<GatewayCcConnectPort.LiveWorker> liveWorkers() {
        if (closed) return List.of();
        liveSessions();
        List<GatewayCcConnectPort.LiveWorker> result = new ArrayList<>(listing.size());
        for (Map.Entry<WebWorkerRegistration, List<SessionHostInfo>> entry : listing.entrySet()) {
            WebWorkerRegistration worker = entry.getKey();
            SessionHostInfo active = entry.getValue().isEmpty() ? null : entry.getValue().getFirst();
            result.add(new GatewayCcConnectPort.LiveWorker(
                worker.pid(),
                worker.socket(),
                worker.token(),
                worker.workDir(),
                worker.version(),
                active == null ? "" : active.id(),
                active == null ? "" : active.summary()));
        }
        result.sort(Comparator
            .comparingLong(GatewayCcConnectPort.LiveWorker::pid)
            .thenComparing(GatewayCcConnectPort.LiveWorker::sessionId));
        return List.copyOf(result);
    }

    Optional<GatewayCcConnectPort.CollaborationState> getCollaboration(long pid, String sessionId) {
        return withFeed(pid, sessionId, feed -> {
            try {
                JsonNode payload = feed.getCollaboration(StringUtils.isBlank(sessionId) ? null : sessionId)
                    .get(REQUEST_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS).payload();
                return Optional.of(parseCollaborationState(payload));
            } catch (ExecutionException | TimeoutException _) {
                return Optional.empty();
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
                return Optional.empty();
            }
        });
    }

    Optional<GatewayCcConnectPort.CollaborationState> setCollaboration(
            long pid, String sessionId, String channel, boolean enabled) {
        return withFeed(pid, sessionId, feed -> {
            JsonNode payload = requestState(
                feed.setCollaboration(StringUtils.isBlank(sessionId) ? null : sessionId, channel, enabled),
                "the session's host did not answer the collaboration change in time");
            return Optional.of(parseCollaborationState(payload));
        });
    }

    private <T> Optional<T> withFeed(
            long pid, String sessionId, Function<RemoteWorkerFeed, Optional<T>> action) {
        RemoteWorkerFeed feed = null;
        synchronized (this) {
            if (closed) return Optional.empty();
            liveSessions();
            // Resolve by sessionId FIRST: a single Web daemon PID hosts multiple
            // per-session HeadlessSessionLink sockets, so pid-first lookup hits an
            // arbitrary sibling session's socket instead of the target session's socket.
            if (StringUtils.isNotBlank(sessionId)) {
                WebWorkerRegistration bySession = workersBySession.get(sessionId);
                if (bySession != null) {
                    RemoteWorkerFeed candidate = feeds.get(bySession.socket());
                    if (candidate != null && candidate.isOpen()) {
                        feed = candidate;
                    }
                }
                if (feed == null) {
                    feed = owners.get(sessionId);
                }
            }
            if (feed == null && pid > 0) {
                WebWorkerRegistration worker = workersByPid.get(pid);
                if (worker != null) {
                    RemoteWorkerFeed byPid = feeds.get(worker.socket());
                    if (byPid != null && byPid.isOpen()) {
                        feed = byPid;
                    }
                }
            }
        }
        return feed == null ? Optional.empty() : action.apply(feed);
    }

    private static GatewayCcConnectPort.CollaborationState parseCollaborationState(JsonNode payload) {
        if (payload == null || payload.isNull()) {
            return new GatewayCcConnectPort.CollaborationState("", "", false, List.of());
        }
        List<String> channels = new ArrayList<>();
        for (JsonNode item : payload.path("available_channels")) {
            if (item.isTextual()) channels.add(item.asText());
        }
        return new GatewayCcConnectPort.CollaborationState(
            payload.path("session_id").asText(""),
            payload.path("channel").asText(""),
            payload.path("enabled").asBoolean(false),
            channels);
    }

    synchronized boolean owns(String sessionId) {
        liveSessions();
        return owners.containsKey(sessionId);
    }

    /**
     * Forwards one permission-mode read to the worker that hosts {@code sessionId},
     * answering the state exactly as the worker projected it.
     *
     * <p>Empty means the session is not remote-owned here. A worker that rejects
     * the request (a mode the gate does not know) completes exceptionally, so the
     * caller can surface its message instead of an invented default.
     */
    Optional<SessionHostPermissionState> permissionMode(String sessionId) {
        return withOwner(sessionId, feed -> {
            try {
                return Optional.of(parsePermissionState(feed.getPermissionMode(sessionId)
                    .get(REQUEST_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS).payload()));
            } catch (ExecutionException | TimeoutException _) {
                return Optional.empty();
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
                return Optional.empty();
            }
        });
    }

    /** Forwards one permission-mode selection to the owning worker; same contract as above. */
    Optional<SessionHostPermissionState> selectPermissionMode(String sessionId, String mode) {
        return withOwner(sessionId, feed -> {
            try {
                return Optional.of(parsePermissionState(feed.setPermissionMode(sessionId, mode)
                    .get(REQUEST_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS).payload()));
            } catch (ExecutionException exception) {
                throw new IllegalStateException(linkFailureMessage(exception), exception);
            } catch (TimeoutException _) {
                throw new IllegalStateException("the session's host did not answer in time");
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted while waiting for the session's host");
            }
        });
    }

    /**
     * Forwards one model read to the worker that hosts {@code sessionId}.
     *
     * <p>Empty means the session is not remote-owned here, or its host did not
     * answer; a rejection the worker raises propagates as an
     * {@link IllegalStateException} carrying its message.
     */
    Optional<SessionHostModelState> model(String sessionId) {
        return withOwner(sessionId, feed -> Optional.of(parseModelState(requestState(
            feed.getModel(sessionId),
            "the session's host did not answer the model request in time"))));
    }

    /** Forwards one model selection to the owning worker; same contract as above. */
    Optional<SessionHostModelState> selectModel(String sessionId, String model) {
        return withOwner(sessionId, feed -> Optional.of(parseModelState(requestState(
            feed.setModel(sessionId, model),
            "the session's host did not answer the model change in time"))));
    }

    /** Forwards one effort read to the worker that hosts {@code sessionId}. */
    Optional<SessionHostEffortState> effort(String sessionId) {
        return withOwner(sessionId, feed -> Optional.of(parseEffortState(requestState(
            feed.getEffort(sessionId),
            "the session's host did not answer the effort request in time"))));
    }

    /**
     * A remote session's model selection and effort level as one
     * {@link GatewaySessionContextPort.ModelSelection}. Empty when this
     * gateway does not own the session. The model answer carries the
     * catalogue and the effort answer the levels, so both round trips are
     * needed for a complete seat.
     */
    Optional<GatewaySessionContextPort.ModelSelection> modelSelection(String sessionId) {
        Optional<SessionHostModelState> models = model(sessionId);
        if (models.isEmpty()) return Optional.empty();
        SessionHostModelState state = models.get();
        Optional<SessionHostEffortState> efforts = effort(sessionId);
        return Optional.of(new GatewaySessionContextPort.ModelSelection(
            state.current(),
            state.models().stream()
                .map(option -> new GatewaySessionContextPort.ModelChoice(option.name(),
                    option.label(), option.description(), option.defaultOption()))
                .toList(),
            efforts.map(SessionHostEffortState::current).orElse(""),
            efforts.map(SessionHostEffortState::effective).orElse(""),
            efforts.map(SessionHostEffortState::efforts).orElse(List.of())));
    }

    /** Forwards one effort selection to the owning worker; same contract as above. */
    Optional<SessionHostEffortState> selectEffort(String sessionId, String effort) {
        return withOwner(sessionId, feed -> Optional.of(parseEffortState(requestState(
            feed.setEffort(sessionId, effort),
            "the session's host did not answer the effort change in time"))));
    }

    /**
     * One blocking round trip to the owning worker. A host-side rejection
     * (an unknown model, an unsupported effort level) is the worker's answer
     * about the request, so it surfaces as a rejection; an interrupted caller
     * keeps its interrupt flag and reports the same shape.
     */
    private static JsonNode requestState(CompletableFuture<SessionLinkFrame> pending,
            String timeoutMessage) {
        try {
            return pending.get(REQUEST_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS).payload();
        } catch (ExecutionException failure) {
            throw new IllegalStateException(linkFailureMessage(failure), failure);
        } catch (TimeoutException _) {
            throw new IllegalStateException(timeoutMessage);
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted while waiting for the session's host");
        }
    }

    private static SessionHostModelState parseModelState(JsonNode payload) {
        if (payload == null || payload.isNull()) return null;
        List<SessionHostModelOption> models = new ArrayList<>();
        for (JsonNode row : payload.path("models")) {
            models.add(new SessionHostModelOption(
                row.path("name").asText(""), row.path("label").asText(""),
                row.path("description").asText(""), row.path("alias").asText(""),
                row.path("default").asBoolean(false)));
        }
        return new SessionHostModelState(payload.path("current").asText(""), models);
    }

    private static SessionHostEffortState parseEffortState(JsonNode payload) {
        if (payload == null || payload.isNull()) return null;
        List<String> efforts = new ArrayList<>();
        for (JsonNode row : payload.path("efforts")) {
            if (row.isTextual()) efforts.add(row.asText());
        }
        return new SessionHostEffortState(
            payload.path("current").asText("auto"),
            payload.path("effective").asText(""), efforts);
    }

    /**
     * Runs {@code action} against the worker currently claiming {@code sessionId}, or returns
     * empty when not remote-owned. Polls the same snapshot {@link #owns} uses so a freshly
     * activated session routes here too.
     */
    private <T> Optional<T> withOwner(
            String sessionId, Function<RemoteWorkerFeed, Optional<T>> action) {
        if (sessionId == null || !owns(sessionId)) return Optional.empty();
        RemoteWorkerFeed feed = owners.get(sessionId);
        return feed == null ? Optional.empty() : action.apply(feed);
    }

    private static SessionHostPermissionState parsePermissionState(JsonNode payload) {
        if (payload == null || payload.isNull()) {
            return null;
        }
        List<SessionHostPermissionMode> modes = new ArrayList<>();
        JsonNode rawModes = payload.get("modes");
        if (rawModes != null && rawModes.isArray()) {
            for (JsonNode row : rawModes) {
                modes.add(new SessionHostPermissionMode(
                    row.path("value").asText(""), row.path("title").asText(""),
                    row.path("short_title").asText(""), row.path("symbol").asText(""),
                    row.path("color_key").asText(""),
                    row.path("available").asBoolean(false)));
            }
        }
        return new SessionHostPermissionState(
            payload.path("current").asText(""), modes,
            payload.path("bypass_permissions_available").asBoolean(false),
            payload.path("bypass_permissions_disabled_by_policy").asBoolean(false));
    }

    /**
     * The worker's rejection message, unwrapped from the completion wrapper. A
     * link error that carries no message still needs to read as a rejection
     * rather than as an empty reason.
     */
    private static String linkFailureMessage(ExecutionException failure) {
        Throwable cause = failure.getCause() == null ? failure : failure.getCause();
        String message = cause.getMessage();
        return StringUtils.isBlank(message)
            ? "the session's host rejected the permission mode"
            : message;
    }

    synchronized Optional<String> workDirOf(String sessionId) {
        return liveSessions().stream()
            .filter(session -> session.id().equals(sessionId))
            .map(SessionHostInfo::workDir)
            .filter(StringUtils::isNotEmpty)
            .findFirst();
    }

    /**
     * Reads {@code worker}'s session listing.
     *
     * <p>{@code selfHosted} marks an endpoint published by this very process —
     * one of the daemon's headless sessions. Its link is followed so the session
     * is listed and can be subscribed to, but it is never entered into
     * {@code owners}: that map is what the submission, cancel, rewind and
     * interaction paths consult to decide a session belongs to another process,
     * and claiming a locally-hosted session there would route its turns back to
     * itself over the link instead of to the engine holding it.
     */
    private Optional<List<SessionHostInfo>> listFrom(
            WebWorkerRegistration worker, boolean selfHosted) {
        RemoteWorkerFeed feed = feeds.get(worker.socket());
        if (feed != null && !feed.isOpen()) {
            // The host ended this link (a restart, a re-attach); nothing will
            // ever answer on it again, so drop it and dial a fresh one rather
            // than pinning a dead connection for the life of this process.
            try (RemoteWorkerFeed dead = feeds.remove(worker.socket())) {
                if (dead != null) {
                    owners.entrySet().removeIf(entry -> entry.getValue() == dead);
                }
            }
            feed = null;
        }
        if (feed == null) {
            if (!connectAndRegister(worker, selfHosted)) return Optional.empty();
            feed = feeds.get(worker.socket());
        }
        try {
            JsonNode response = feed.listSessions()
                .get(REQUEST_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS).payload();
            List<SessionHostInfo> sessions = parseSessions(response);
            if (selfHosted) return Optional.of(sessions);
            // A session already running when the link opens never sends session.activated,
            // so every listed session is attached here; repeats are no-ops in the feed.
            for (SessionHostInfo session : sessions) {
                feed.subscribe(session.id());
                owners.put(session.id(), feed);
            }
            // A worker lists the session it is on (and only that one), so a listing is its
            // whole ownership claim: ids it no longer lists must stop routing here even though
            // this connection still holds their attachment (the TUI switched away).
            Set<String> listed = sessions.stream()
                .map(SessionHostInfo::id)
                .collect(Collectors.toSet());
            RemoteWorkerFeed owner = feed;
            owners.entrySet()
                .removeIf(entry -> entry.getValue() == owner && !listed.contains(entry.getKey()));
            return Optional.of(sessions);
        } catch (ExecutionException | TimeoutException _) {
            try (RemoteWorkerFeed _ = feeds.remove(worker.socket())) {
                return Optional.empty();
            }
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            return Optional.empty();
        }
    }

    private boolean connectAndRegister(WebWorkerRegistration worker, boolean selfHosted) {
        SessionLinkEndpoint endpoint;
        try {
            endpoint = SessionLinkEndpoint.parse(worker.socket());
        } catch (IllegalArgumentException _) {
            return false;
        }
        long pid = worker.pid();
        try {
            feeds.put(worker.socket(), RemoteWorkerFeed.connect(
                hub, endpoint, worker.token(), selfHosted, () -> notifyWorkerDisconnected(pid)));
            return true;
        } catch (IOException _) {
            return false;
        }
    }

    private void notifyWorkerDisconnected(long pid) {
        if (closed) return;
        try {
            onWorkerDisconnected.accept(pid);
        } catch (RuntimeException failure) {
            log.debug("[remote-pool] worker-disconnected listener failed for pid={}", pid, failure);
        }
    }

    private void detachMissing(Set<String> liveSockets) {
        Iterator<Map.Entry<String, RemoteWorkerFeed>> entries = feeds.entrySet().iterator();
        while (entries.hasNext()) {
            Map.Entry<String, RemoteWorkerFeed> entry = entries.next();
            if (liveSockets.contains(entry.getKey())) continue;
            entry.getValue().close();
            entries.remove();
            owners.values().removeIf(owner -> owner == entry.getValue());
        }
    }

    private static List<SessionHostInfo> parseSessions(JsonNode response) {
        List<SessionHostInfo> sessions = new ArrayList<>();
        for (JsonNode node : response.path("sessions")) {
            String id = node.path("id").asText("");
            if (id.isEmpty()) continue;
            sessions.add(new SessionHostInfo(
                id,
                node.path("work_dir").asText(""),
                node.path("summary").asText(""),
                node.path("message_count").asInt(0),
                instant(node.path("modified_at").asText("")),
                node.path("git_branch").asText("")));
        }
        return sessions;
    }

    private static Instant instant(String value) {
        if (value.isEmpty()) return null;
        try {
            return Instant.parse(value);
        } catch (DateTimeParseException _) {
            return null;
        }
    }

    @Override
    public synchronized void close() {
        closed = true;
        if (watcher != null) watcher.interrupt();
        feeds.values().forEach(RemoteWorkerFeed::close);
        feeds.clear();
        owners.clear();
        workersByPid.clear();
        listing.clear();
        pidBySession.clear();
        snapshot = null;
    }
}
