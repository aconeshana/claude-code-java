package com.claudecode.gateway;

import com.claudecode.core.annotation.Explanation;
import com.claudecode.core.message.Message;
import com.claudecode.core.message.SDKMessage;
import com.claudecode.core.metrics.SessionMetricsSnapshot;
import com.claudecode.core.model.ModelContextWindows;
import com.claudecode.core.serialization.JsonUtils;
import com.claudecode.runtime.sessionhost.SessionHostRegistry;
import com.claudecode.runtime.sessionhost.SessionHostSession;
import com.claudecode.runtime.turn.SessionSink;
import com.claudecode.runtime.turn.TurnOutcome;
import com.claudecode.runtime.turn.UserInput;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.Predicate;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;

/**
 * The per-session context-timeline ledgers behind the gateway's
 * {@code /api/session/context/{timeline,detail,content,overview}} routes:
 * one {@link ContextTimelineFold} per live session, kept current by
 * subscribing to the session's semantic hub the way {@link MirrorHub} does.
 */
@Explanation("Gateway-side stateful ledger; dsh keeps the fold in the harness's projection registry")
public final class ContextTimelineLedger {

    private static final long HEADERS_TTL_MS = 15_000;

    private static final class Entry {
        /** Monitor guarding this entry's mutable fold/header state. */
        final Object lock = new Object();
        final ContextTimelineFold fold = new ContextTimelineFold();
        volatile boolean running;
        volatile long updatedAt = System.currentTimeMillis();
        GatewaySessionContextPort.HeaderContent headers;
        long headersAt;
        int headersEpoch;
    }

    private final SessionHostRegistry registry;
    private final GatewaySessionContextPort port;
    private final Function<String, GatewayBackgroundTasksPort.AgentState> agentState;
    private final Predicate<String> isSessionRunning;
    private final Map<String, Entry> entries = new ConcurrentHashMap<>();
    private final Map<String, AutoCloseable> subscriptions = new ConcurrentHashMap<>();

    private String activeAttached;

    private final Set<String> headlessAttached = new HashSet<>();

    public ContextTimelineLedger(SessionHostRegistry registry, GatewaySessionContextPort port) {
        this(registry, port, null, null);
    }

    public ContextTimelineLedger(
            SessionHostRegistry registry,
            GatewaySessionContextPort port,
            Function<String, GatewayBackgroundTasksPort.AgentState> agentState,
            Predicate<String> isSessionRunning) {
        this.registry = Objects.requireNonNull(registry, "registry");
        this.port = Objects.requireNonNull(port, "port");
        this.agentState = agentState;
        this.isSessionRunning = isSessionRunning;
    }

    /** Marks a sub-agent stopped from an out-of-band control path (such as WebUI Stop). */
    public void agentStopped(String sessionId, String agentId) {
        if (StringUtils.isBlank(sessionId) || StringUtils.isBlank(agentId)) return;
        Entry entry = entries.get(sessionId);
        if (entry == null) return;
        long now = System.currentTimeMillis();
        synchronized (entry.lock) {
            if (entry.fold.agentStopped(agentId, now)) {
                entry.updatedAt = now;
            }
        }
    }

    /**
     * Follows an opened headless session's hub until {@link #forget} (its
     * close); re-attaching replaces the previous subscription.
     */
    public synchronized void attach(SessionHostSession session) {
        Objects.requireNonNull(session, "session");
        headlessAttached.add(session.info().id());
        follow(session);
    }

    /**
     * Follows the newly activated TUI session and forgets the one it
     * replaced: the TUI owns one live session at a time, so the previous
     * ledger would otherwise outlive its session for the process lifetime.
     * A previous id still open headless keeps its ledger.
     */
    public synchronized void activated(SessionHostSession session) {
        Objects.requireNonNull(session, "session");
        String sessionId = session.info().id();
        if (activeAttached != null && !Strings.CS.equals(activeAttached, sessionId)
                && !headlessAttached.contains(activeAttached)) {
            forget(activeAttached);
        }
        activeAttached = sessionId;
        follow(session);
    }

    private void follow(SessionHostSession session) {
        String sessionId = session.info().id();
        detach(sessionId);
        Entry entry = entries.computeIfAbsent(sessionId, _ -> new Entry());
        subscriptions.put(sessionId, session.events().subscribe(sink(sessionId)));
        syncRows(sessionId, entry);
    }

    /** Drops one session's hub subscription; the ledger entry stays (see {@link #forget}). */
    public synchronized void detach(String sessionId) {
        AutoCloseable previous = subscriptions.remove(sessionId);
        if (previous != null) {
            try {
                previous.close();
            } catch (Exception _) {
                // A closing subscription has nothing left to deliver.
            }
        }
    }

    /** Forgets a closed session's ledger entirely. */
    public synchronized void forget(String sessionId) {
        detach(sessionId);
        entries.remove(sessionId);
        headlessAttached.remove(sessionId);
        if (Strings.CS.equals(activeAttached, sessionId)) activeAttached = null;
    }

    /** Releases every subscription and ledger (gateway shutdown). */
    public synchronized void close() {
        for (String sessionId : List.copyOf(subscriptions.keySet())) detach(sessionId);
        entries.clear();
        headlessAttached.clear();
        activeAttached = null;
    }

    /**
     * How many sub-agents of {@code sessionId} are still running, reconciled
     * against the live task registry first. Zero for a session this gateway
     * does not follow.
     */
    public int runningSubagentCount(String sessionId) {
        if (StringUtils.isBlank(sessionId)) return 0;
        Entry entry = entries.get(sessionId);
        if (entry == null) return 0;
        sync(sessionId, entry, false);
        synchronized (entry.lock) {
            return entry.fold.runningAgentCount();
        }
    }

    /** The slim head for {@code sessionId} (blank = active TUI session), or empty when cold. */
    public Optional<ObjectNode> timeline(String sessionId) {
        return resolve(sessionId).map(resolved -> {
            Entry entry = resolved.entry();
            sync(resolved.id(), entry);
            SessionMetricsSnapshot metrics = metrics(resolved.id());
            synchronized (entry.lock) {
                return head(entry, metrics);
            }
        });
    }

    /** The detail payload ({@code rev/head/collections/headers/agents}), or empty when cold. */
    public Optional<ObjectNode> detail(String sessionId) {
        return resolve(sessionId).map(resolved -> {
            Entry entry = resolved.entry();
            sync(resolved.id(), entry);
            refreshHeaders(resolved.id(), entry);
            SessionMetricsSnapshot metrics = metrics(resolved.id());
            synchronized (entry.lock) {
                ObjectNode result = JsonUtils.getMapper().createObjectNode();
                result.put("rev", entry.fold.detailRev());
                result.set("head", head(entry, metrics));
                entry.fold.detailInto(result);
                result.set("headers", headersBody(entry));
                return result;
            }
        });
    }

    /**
     * One node's stored content by {@code seq}, the system prompt
     * ({@code kind=system}), or one tool's definition ({@code kind=tool&name=}).
     * Empty when the session is cold or the target is unknown.
     */
    public Optional<ObjectNode> content(String sessionId, Long seq, String kind, String name) {
        return resolve(sessionId).flatMap(resolved -> {
            Entry entry = resolved.entry();
            ObjectNode result = JsonUtils.getMapper().createObjectNode();
            if (seq != null) {
                sync(resolved.id(), entry);
                synchronized (entry.lock) {
                    ContextTimelineFold.Node node = entry.fold.nodeAt(seq);
                    if (node == null) return Optional.empty();
                    result.put("seq", node.seq);
                    result.put("cat", node.cat.wire());
                    if (node.tool != null) result.put("tool", node.tool);
                    if (node.name != null) result.put("name", node.name);
                    result.put("text", node.content == null ? "" : node.content);
                    return Optional.of(result);
                }
            }
            refreshHeaders(resolved.id(), entry);
            GatewaySessionContextPort.HeaderContent headers;
            synchronized (entry.lock) {
                headers = entry.headers;
            }
            if (headers == null) return Optional.empty();
            if (Strings.CS.equals(kind, "system")) {
                result.put("kind", "system");
                result.put("text", String.join("\n\n", headers.systemPromptParts()));
                ArrayNode parts = result.putArray("parts");
                headers.systemPromptParts().forEach(parts::add);
                return Optional.of(result);
            }
            if (Strings.CS.equals(kind, "tools")) {
                // Every tool definition in one answer (the browser's header
                // epoch opens all schemas together; one GET beats N).
                result.put("kind", "tools");
                ArrayNode tools = result.putArray("tools");
                for (GatewaySessionContextPort.HeaderTool tool : headers.tools()) {
                    toolBody(tools.addObject(), tool);
                }
                return Optional.of(result);
            }
            if (Strings.CS.equals(kind, "tool") && StringUtils.isNotBlank(name)) {
                for (GatewaySessionContextPort.HeaderTool tool : headers.tools()) {
                    if (!Strings.CS.equals(tool.name(), name)) continue;
                    result.put("kind", "tool");
                    toolBody(result, tool);
                    return Optional.of(result);
                }
            }
            return Optional.empty();
        });
    }

    /** The dashboard aggregate: every live session's head, activity, and run state. */
    public ObjectNode overview() {
        ObjectNode result = JsonUtils.getMapper().createObjectNode();
        ArrayNode sessions = result.putArray("sessions");
        for (GatewaySessionContextPort.LiveSession live : port.liveSessions()) {
            Entry entry = entryFor(live.id());
            if (entry == null) continue;
            sync(live.id(), entry);
            ObjectNode row = sessions.addObject();
            row.put("id", live.id());
            row.put("title", StringUtils.defaultString(live.title()));
            row.put("cwd", StringUtils.defaultString(live.cwd()));
            row.put("running", entry.running);
            row.put("updatedAt", live.updatedAt() != null
                ? Math.max(live.updatedAt().toEpochMilli(), entry.updatedAt) : entry.updatedAt);
            SessionMetricsSnapshot metrics = metrics(live.id());
            synchronized (entry.lock) {
                row.set("timeline", head(entry, metrics));
                row.set("activity", entry.fold.activity());
            }
        }
        result.put("time", System.currentTimeMillis());
        return result;
    }

    private static void toolBody(ObjectNode row, GatewaySessionContextPort.HeaderTool tool) {
        row.put("name", tool.name());
        if (tool.description() != null) row.put("description", tool.description());
        if (tool.inputSchema() != null) {
            row.set("schema", JsonUtils.getMapper().valueToTree(tool.inputSchema()));
        }
        if (tool.source() != null) row.put("source", tool.source());
    }

    // ------------------------------------------------------------ internals

    private record Resolved(String id, Entry entry) {}

    private Optional<Resolved> resolve(String sessionId) {
        String id = StringUtils.isBlank(sessionId) ? activeId() : sessionId;
        if (id == null) return Optional.empty();
        Entry entry = entryFor(id);
        return entry == null ? Optional.empty() : Optional.of(new Resolved(id, entry));
    }

    private Entry entryFor(String id) {
        Entry entry = entries.get(id);
        if (entry != null) return entry;
        boolean live = Strings.CS.equals(id, activeId())
            || port.liveSessions().stream().anyMatch(row -> Strings.CS.equals(row.id(), id));
        if (!live) return null;
        return entries.computeIfAbsent(id, _ -> new Entry());
    }

    private String activeId() {
        return registry.currentActivation()
            .map(activation -> activation.session().info().id())
            .filter(StringUtils::isNotBlank)
            .orElse(null);
    }

    private void sync(String id, Entry entry) {
        sync(id, entry, true);
    }

    private void syncRows(String id, Entry entry) {
        sync(id, entry, false);
    }

    private void sync(String id, Entry entry, boolean withBreakdown) {
        List<Message> rows;
        Optional<GatewaySessionContextPort.ContextBreakdown> breakdown;
        Optional<String> model;
        try {

            List<Message> live = port.messages(id).orElse(null);
            rows = live == null ? null : List.copyOf(live);
            breakdown = withBreakdown ? port.breakdown(id) : Optional.empty();
            model = port.selection(id).map(GatewaySessionContextPort.ModelSelection::current);
        } catch (RuntimeException _) {
            return;
        }
        if (rows == null) return;
        synchronized (entry.lock) {
            if (rows.isEmpty() && !entry.fold.isEmpty()) return;
            breakdown.ifPresent(value -> entry.fold.envelope(value.systemTokens(), value.toolsTokens()));
            model.ifPresent(entry.fold::model);
            try {
                boolean changed = entry.fold.sync(rows);
                // Only reconcile against local TaskRegistry / turn state for sessions
                // hosted in this JVM; remote TUI sessions have their own process-local
                // TaskRegistry and no local sink attached here.
                if (subscriptions.containsKey(id)) {
                    boolean sessionRunning = entry.running
                        || (isSessionRunning != null && isSessionRunning.test(id));
                    if (entry.fold.reconcileRunningAgents(agentState, sessionRunning)) {
                        changed = true;
                    }
                }
                if (changed) entry.updatedAt = System.currentTimeMillis();
            } catch (RuntimeException _) {
                // A snapshot the fold cannot digest is dropped; the next one heals.
            }
        }
    }

    private SessionMetricsSnapshot metrics(String id) {
        try {
            return port.metrics(id).filter(SessionMetricsSnapshot::complete).orElse(null);
        } catch (RuntimeException _) {
            return null;
        }
    }

    private void refreshHeaders(String id, Entry entry) {
        long now = System.currentTimeMillis();
        synchronized (entry.lock) {
            if (entry.headers != null && now - entry.headersAt < HEADERS_TTL_MS) return;
        }
        GatewaySessionContextPort.HeaderContent fetched;
        try {
            fetched = port.headerContent(id).orElse(null);
        } catch (RuntimeException _) {
            fetched = null;
        }
        synchronized (entry.lock) {
            entry.headersAt = now;
            if (fetched == null) return;
            boolean changed = entry.headers == null
                || !entry.headers.tools().stream().map(GatewaySessionContextPort.HeaderTool::name).toList()
                    .equals(fetched.tools().stream().map(GatewaySessionContextPort.HeaderTool::name).toList())
                || !entry.headers.systemPromptParts().equals(fetched.systemPromptParts());
            entry.headers = fetched;
            if (changed) entry.headersEpoch++;
        }
    }

    private ObjectNode head(Entry entry, SessionMetricsSnapshot metrics) {
        Long contextWindow = null;
        String model = entry.fold.model();
        if (StringUtils.isNotBlank(model)) {
            long configured = port.contextWindow(model).orElse(0L);
            long window = configured > 0 ? configured : ModelContextWindows.defaultContextWindow(model);
            if (window > 0) contextWindow = window;
        }
        ObjectNode timing = null;
        if (metrics != null) {
            timing = entry.fold.timing(metrics.llmMs(), metrics.toolMs(), metrics.ttftMs(), metrics.steps());
        }
        ObjectNode head = entry.fold.head(contextWindow, timing);
        head.put("running", entry.running);
        return head;
    }

    private ObjectNode headersBody(Entry entry) {
        ObjectNode result = JsonUtils.getMapper().createObjectNode();
        ArrayNode headers = result.putArray("headers");
        if (entry.headers == null) return result;
        ObjectNode epoch = headers.addObject();
        epoch.put("seq", 0);
        epoch.put("time", entry.headersAt);
        epoch.put("epoch", entry.headersEpoch);
        long systemChars = 0;
        for (String part : entry.headers.systemPromptParts()) systemChars += part.length();
        if (systemChars > 0) epoch.put("systemTokens", Math.ceilDiv(systemChars, 4) + 4);
        ArrayNode tools = epoch.putArray("tools");
        for (GatewaySessionContextPort.HeaderTool tool : entry.headers.tools()) {
            ObjectNode row = tools.addObject();
            row.put("name", tool.name());
            long chars = (tool.name() == null ? 0 : tool.name().length())
                + (tool.description() == null ? 0 : tool.description().length());
            if (tool.inputSchema() != null) {
                try {
                    chars += JsonUtils.getMapper().writeValueAsString(tool.inputSchema()).length();
                } catch (RuntimeException | JsonProcessingException _) {
                    // Unserializable schema: priced by name and description only.
                }
            }
            row.put("tokens", Math.ceilDiv(chars, 4));
            if (tool.source() != null) row.put("plugin", tool.source());
        }
        return result;
    }

    private void agentStarted(String sessionId, SDKMessage.Progress progress) {
        var message = progress.message();
        if (message == null || message.data() == null || message.data().agentId() == null) return;
        Entry entry = entries.get(sessionId);
        if (entry == null) return;
        synchronized (entry.lock) {
            if (entry.fold.agentStarted(message.toolUseId(), message.data().agentId())) {
                entry.updatedAt = System.currentTimeMillis();
            }
        }
    }

    private SessionSink sink(String sessionId) {
        return new SessionSink() {
            @Override public void onTurnStart(UserInput input) {
                Entry entry = entries.get(sessionId);
                if (entry == null) return;
                entry.running = true;
                entry.updatedAt = System.currentTimeMillis();
                syncRows(sessionId, entry);
            }
            @Override public void onMessage(SDKMessage msg) {
                if (msg instanceof SDKMessage.Progress progress) {
                    agentStarted(sessionId, progress);
                    return;
                }
                // Only rows that change the conversation list re-fold; stream
                // deltas, progress, and status frames would otherwise cost an
                // O(n) diff each on the engine thread under the hub lock.
                if (!(msg instanceof SDKMessage.Assistant || msg instanceof SDKMessage.User
                    || msg instanceof SDKMessage.System || msg instanceof SDKMessage.Attachment
                    || msg instanceof SDKMessage.CompactBoundary || msg instanceof SDKMessage.Tombstone
                    || msg instanceof SDKMessage.Result || msg instanceof SDKMessage.Error)) {
                    return;
                }
                Entry entry = entries.get(sessionId);
                if (entry != null) syncRows(sessionId, entry);
            }
            @Override public void onError(Throwable error, boolean userCancel) {
                Entry entry = entries.get(sessionId);
                if (entry != null) entry.running = false;
            }
            @Override public void onTurnComplete(TurnOutcome outcome) {
                Entry entry = entries.get(sessionId);
                if (entry == null) return;
                entry.running = false;
                syncRows(sessionId, entry);
            }
            @Override public void onIdle() {
                Entry entry = entries.get(sessionId);
                if (entry != null) entry.running = false;
            }
        };
    }
}
