package com.claudecode.gateway;

import com.claudecode.core.message.AssistantContent;
import com.claudecode.core.message.AssistantMessage;
import com.claudecode.core.message.ContentBlock;
import com.claudecode.core.message.Message;
import com.claudecode.core.message.MessageContent;
import com.claudecode.core.message.PastedContent;
import com.claudecode.core.message.ProgressMessage;
import com.claudecode.core.message.SDKMessage;
import com.claudecode.core.message.TextBlock;
import com.claudecode.core.message.ThinkingBlock;
import com.claudecode.core.message.ToolResultBlock;
import com.claudecode.core.message.ToolUseBlock;
import com.claudecode.core.message.UserMessage;
import com.claudecode.core.metrics.SessionMetricsSnapshot;
import com.claudecode.core.paste.PastedRefParser;
import com.claudecode.core.serialization.JsonUtils;
import com.claudecode.runtime.sessionhost.SessionHostInfo;
import com.claudecode.runtime.sessionhost.SessionHostPermissionState;
import com.claudecode.runtime.sessionhost.SessionHostRegistry;
import com.claudecode.runtime.sessionhost.SessionHostSession;
import com.claudecode.runtime.tasks.TaskBoardPort;
import com.claudecode.runtime.turn.SessionSink;
import com.claudecode.runtime.turn.TurnOutcome;
import com.claudecode.runtime.turn.UserInput;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;

/**
 * Fan-out hub for the session mirror stream.
 *
 * <p>One long-lived hub subscription follows the application's active session
 * (gated by {@code SessionHostRegistry.isCurrent}, the same shape
 * {@code SessionLinkServer.AttachedSession} uses), re-projects each semantic
 * event as a gateway mirror frame, journals a bounded ring of frames with
 * monotonically increasing ids, and fans frames out to connected clients.
 * A reconnecting client replays the ring from its {@code Last-Event-ID};
 * a client with no cursor starts live.
 *
 * <p>Every frame carries the originating {@code session_id} so a multi-session
 * client (active TUI session plus open headless sessions) can route each frame
 * to the right conversation view; open headless sessions are attached alongside
 * the active one so the web view follows them too.
 *
 * <p>Frame production never blocks on a client: this hub only offers to each
 * connection's bounded lane, so a lagging tab disconnects itself without
 * stalling the semantic event pipeline.
 *
 * <p>Step projection: one assistant message becomes one frame per content
 * block, so every such frame carries {@code message_id} — the step identity
 * the snapshot path serves as its assistant entry id. Without it a client
 * cannot tell a turn's tool steps from its final answer, because the
 * per-block fan-out erases the message boundary.
 *
 * <p>Tool-result projection: {@code tool.started} frames remember each tool
 * use's name (the {@code ToolUseBlock} is the only place it appears), and
 * {@code tool.completed} frames re-project the result content into the typed
 * {@code result} object of the alignment spec's {@code ToolResult} schema —
 * a type discriminator per tool family, the textual payload, and error
 * fields, bounded by {@link #MAX_RESULT_CHARS} so one huge tool result
 * cannot crowd the journal ring.
 *
 * <p>Live stream projection: while the model streams a text or thinking
 * block, each delta fans out as a transient {@code output.text.delta} /
 * {@code output.thinking.delta} frame carrying the appended {@code content}
 * and the draft {@code offset} it lands at. Transient frames are never
 * journaled and carry no cursor (dsh's live-assistant-stream frames: the
 * settled {@code output.text}/{@code output.thinking} block frame replaces
 * the draft, and a reconnect resumes from the settled journal rather than
 * from a delta). The block streaming right now is kept as the session's
 * draft so a snapshot taken mid-block can seed it ({@link #streamingDraft}).
 */
public final class MirrorHub {

    /** The id of a transient frame: fanned out live, never journaled, no SSE cursor. */
    static final long TRANSIENT_ID = 0;

    /** One mirrored session event: a named SSE event with its JSON payload. */
    public record MirrorFrame(long id, String event, String data) {
        /** False for a transient live-stream frame, which has no journal cursor. */
        public boolean journaled() {
            return id != TRANSIENT_ID;
        }
    }

    /**
     * The block a session is streaming right now: {@code kind} is
     * {@code text} or {@code thinking}, {@code content} the deltas so far.
     */
    public record StreamingDraft(String kind, String content) {}

    /** One session's in-flight block: its kind and the text streamed so far. */
    private static final class Draft {
        private final String kind;
        private final StringBuilder content = new StringBuilder();

        private Draft(String kind) {
            this.kind = kind;
        }
    }

    private static final int RING_CAPACITY = 2_048;

    /**
     * Upper bound for one tool result's projected text payload. The mirror is
     * a rendering channel, not a data channel: the on-disk transcript stays
     * the source of truth for full tool output, so the frame carries a
     * bounded excerpt with a truncation marker instead of the whole payload.
     */
    private static final int MAX_RESULT_CHARS = 20_000;
    private static final String TRUNCATION_MARKER = "\n…[truncated]";
    /** The frame carrying a request's model and the message count at the head of that request. */
    private static final String TURN_MODEL = "turn.model";

    /** Bounded recent tool-use names by id, for typing later result frames. */
    private static final int REMEMBERED_TOOLS = 256;

    /**
     * Most permission asks replayed to a cursorless subscriber. An ask that is
     * never answered (its host crashed or the link dropped mid-dialog) cannot
     * be pruned by a resolution, so the parked set needs its own ceiling.
     */
    private static final int MAX_PENDING_ASKS = 64;

    /**
     * Longest argument excerpt in a sub-agent activity line. The live progress
     * channel is a ticker a reader follows while the child works, not a record
     * of the calls themselves — the sidechain transcript is where those live in
     * full — so one line stays one line.
     */
    private static final int AGENT_ACTIVITY_MAX_LEN = 120;

    private final SessionHostRegistry registry;
    /**
     * Guards the journal ring. Kept apart from this hub's monitor: session event
     * callbacks publish into the ring while the session hub's lock is held, and
     * {@link #detach()} holds this monitor while closing those subscriptions, so
     * sharing the monitor would invert the lock order.
     */
    private final Object journalLock = new Object();
    private final ArrayDeque<MirrorFrame> ring = new ArrayDeque<>();
    private final Map<String, PendingAsk> pendingAsks = new ConcurrentHashMap<>();
    private final AtomicLong nextId = new AtomicLong();
    private final CopyOnWriteArrayList<Consumer<MirrorFrame>> sinks =
        new CopyOnWriteArrayList<>();
    /** Per-session subscriptions: the active session plus open headless ones. */
    private final Map<String, AutoCloseable> subscriptions = new ConcurrentHashMap<>();
    /** Each followed session's project root, for transcript-path projection. */
    private final Map<String, String> sessionProjectDirs = new ConcurrentHashMap<>();
    /**
     * Recent tool-use names by tool use id, consumed when the matching result
     * frame needs a type discriminator. The {@code ToolResultBlock} carries
     * only the id — the name lives in the earlier {@code ToolUseBlock}.
     */
    private final Map<String, String> toolNamesByUseId =
        new ConcurrentHashMap<>();
    /**
     * The durable metrics reader (the session-context port's projection),
     * consulted at turn boundaries to fold one turn's delta frame. Absent
     * (tests, unwired compositions) leaves the frame without the delta.
     */
    private volatile Function<String, Optional<SessionMetricsSnapshot>> metricsReader =
        _ -> Optional.empty();
    /** Each followed session's fold at its last turn start (the diff baseline). */
    private final Map<String, SessionMetricsSnapshot> turnBaselines =
        new ConcurrentHashMap<>();
    /**
     * Each followed session's wall clock at its last turn start, for the
     * completion frame's TTFT (time to first stream output). A turn that
     * errors before any output carries no reading. Present exactly while the
     * turn runs, so it doubles as the snapshot's {@code running_since} fact.
     */
    private final Map<String, Long> turnStartClocks = new ConcurrentHashMap<>();
    /**
     * Each followed session's first stream-output wall clock for the running
     * turn, recorded once; the first text/thinking delta, Assistant or System
     * message counts as the first token (Progress frames are control-plane,
     * not model output).
     */
    private final Map<String, Long> turnFirstOutputClocks = new ConcurrentHashMap<>();
    /**
     * Each followed session's last-seen model id for the running turn, from
     * the Assistant messages' {@code model} field. The completion frame's
     * turn-usage body carries it as the usage dialog's model-route row; a
     * turn whose stream never reported a model stays without the field.
     */
    private final Map<String, String> turnModels = new ConcurrentHashMap<>();
    /**
     * Each followed session's most recent message count, from the
     * {@code StreamRequestStart} the TUI publishes at the head of every model
     * request. The session listing otherwise has only the count frozen into
     * {@code SessionHostInfo} at activation, so a session the user keeps
     * talking in would report the number it started with.
     */
    private final Map<String, Integer> messageCounts = new ConcurrentHashMap<>();
    /**
     * Each followed session's in-flight text/thinking block, built from the
     * stream deltas and dropped when the block settles into its Assistant
     * message (or the turn ends without one).
     */
    private final Map<String, Draft> drafts = new ConcurrentHashMap<>();

    public MirrorHub(SessionHostRegistry registry) {
        this.registry = Objects.requireNonNull(registry, "registry");
    }

    /**
     * Wires the durable metrics reader the turn-completion delta folds read.
     * The reader must resolve the same live-engine fold the session-context
     * endpoint serves; the hub never derives token counts client-side.
     */
    public void metricsReader(Function<String, Optional<SessionMetricsSnapshot>> reader) {
        this.metricsReader = Objects.requireNonNull(reader, "reader");
    }

    /**
     * Attaches to the currently active session, if any. Re-attaching replaces
     * the previous active-session subscription; the journal is kept because
     * headless-session frames and reconnecting clients still reference it —
     * a {@code session.activated} frame marks the switch point instead.
     */
    public synchronized void attachCurrent() {
        registry.currentActivation().map(SessionHostRegistry.ActivationResult::session)
            .ifPresent(this::attach);
    }

    /** Subscribes to one session's semantic hub under the active-session slot. */
    public synchronized void attach(SessionHostSession session) {
        Objects.requireNonNull(session, "session");
        String sessionId = session.info().id();
        closeSubscription(sessionId);
        subscriptions.put(sessionId, session.events().subscribe(
            attributedSink(sessionId, () -> registry.isCurrent(sessionId))));
        sessionProjectDirs.put(sessionId, session.info().workDir());
    }

    /**
     * Subscribes to one open headless session's hub. The subscription lives
     * until {@link #detachSession} or {@link #detach} — a headless session
     * never replaces the active-session slot.
     */
    public synchronized void attachSession(SessionHostSession session) {
        Objects.requireNonNull(session, "session");
        String sessionId = session.info().id();
        closeSubscription(sessionId);
        subscriptions.put(sessionId, session.events().subscribe(
            attributedSink(sessionId, () -> true)));
        sessionProjectDirs.put(sessionId, session.info().workDir());
    }

    /**
     * Epoch ms at which {@code sessionId}'s running turn started, or empty
     * when no turn is running. Serves the message snapshot's
     * {@code running_since}: a web client that opens mid-turn (a TUI-run turn
     * already under way) has no {@code turn.started} frame to reduce, so the
     * snapshot carries the running fact and its clock origin instead.
     */
    /**
     * The message count the followed session reported at its last model request, or empty before
     * it has made one. This is fresher than the count in {@code SessionHostInfo}, which is the
     * snapshot taken when the session was activated.
     */
    public OptionalInt liveMessageCount(String sessionId) {
        Integer count = messageCounts.get(sessionId);
        return count == null ? OptionalInt.empty() : OptionalInt.of(count);
    }

    public OptionalLong runningSince(String sessionId) {
        Long started = turnStartClocks.get(sessionId);
        return started == null ? OptionalLong.empty() : OptionalLong.of(started);
    }

    /**
     * The block {@code sessionId} is streaming right now, or empty between
     * blocks. Serves the message snapshot's {@code streaming} baseline: the
     * snapshot holds only settled messages, so a client that opens mid-block
     * seeds its draft here and the following delta frames' offsets line up.
     */
    public Optional<StreamingDraft> streamingDraft(String sessionId) {
        Draft draft = drafts.get(sessionId);
        if (draft == null) return Optional.empty();
        synchronized (draft) {
            return Optional.of(new StreamingDraft(draft.kind, draft.content.toString()));
        }
    }

    /** Drops one headless session's mirror subscription (session closed). */
    public synchronized void detachSession(String sessionId) {
        closeSubscription(sessionId);
    }

    /** Registers a frame consumer; returns its subscription. */
    public AutoCloseable subscribe(Consumer<MirrorFrame> sink) {
        Objects.requireNonNull(sink, "sink");
        sinks.add(sink);
        return () -> sinks.remove(sink);
    }

    /** Frames after {@code lastEventId}, in id order; empty cursor replays nothing. */
    public List<MirrorFrame> replayAfter(long lastEventId) {
        List<MirrorFrame> missed = new ArrayList<>();
        synchronized (journalLock) {
            for (MirrorFrame frame : ring) {
                if (frame.id() > lastEventId) missed.add(frame);
            }
        }
        return missed;
    }

    /** The latest journal id, for clients that want to start live. */
    public long latestId() {
        synchronized (journalLock) {
            MirrorFrame last = ring.peekLast();
            return last == null ? 0 : last.id();
        }
    }

    /** Publishes one session-activation notice so mirrors can rebind. */
    public void publishActivated(SessionHostInfo info, String origin) {
        ObjectNode payload = object();
        payload.put("id", info.id());
        if (StringUtils.isNotBlank(info.summary())) payload.put("summary", info.summary());
        payload.put("message_count", info.messageCount());
        if (info.modifiedAt() != null) {
            payload.put("modified_at", info.modifiedAt().toString());
        }
        payload.put("origin", origin);
        publish(info.id(), "session.activated", payload);
    }

    /**
     * Tells clients the set of live sessions changed without a switch: an
     * interactive process started or exited. It carries no catalog of its own;
     * a client re-reads the listing. Transient, because a reconnecting client
     * reads the listing anyway, and a journaled notice would only evict frames
     * a replay needs.
     */
    public void publishSessionsChanged() {
        publishTransient("", "sessions.changed", object());
    }

    /**
     * Tells clients CC Connector status changed (attached/detached/setup/sidecar exit).
     * Transient: reconnecting clients fetch {@code GET /api/cc-connect}.
     */
    public void publishCcConnectChanged() {
        publishTransient("", "cc_connect.changed", object());
    }

    /** Publishes one pending permission ask raised by a followed session. */
    public void publishPermissionAsked(String sessionId, ObjectNode payload) {
        String requestId = payload.path("request_id").asText("");
        if (requestId.isEmpty()) {
            publish(sessionId, "permission.asked", payload);
            return;
        }
        MirrorFrame frame = publish(sessionId, "permission.asked", payload);
        // Recording the owning session lets a cursorless subscriber be handed
        // only its own asks instead of every followed session's.
        pendingAsks.put(requestId, new PendingAsk(sessionId, frame));
        evictStaleAsks();
    }

    /**
     * Publishes one pending sudo password ask raised by a followed session.
     *
     * <p>Replayed to a cursorless subscriber just like a permission ask, so a
     * browser opened while a {@code sudo} is already blocked still shows the
     * prompt. The payload names the executable and command but never a
     * password: answers travel in the respond request, not this stream.
     */
    public void publishSudoAsked(String sessionId, ObjectNode payload) {
        String requestId = payload.path("request_id").asText("");
        if (requestId.isEmpty()) {
            publish(sessionId, "sudo.asked", payload);
            return;
        }
        MirrorFrame frame = publish(sessionId, "sudo.asked", payload);
        pendingAsks.put(requestId, new PendingAsk(sessionId, frame));
        evictStaleAsks();
    }

    /** Publishes the resolution of one earlier sudo ask. */
    public void publishSudoResolved(String sessionId, ObjectNode payload) {
        publish(sessionId, "sudo.resolved", payload);
        String requestId = payload.path("request_id").asText("");
        if (!requestId.isEmpty()) pendingAsks.remove(requestId);
    }

    /** Publishes the resolution of one earlier permission ask. */
    public void publishPermissionResolved(String sessionId, ObjectNode payload) {
        // Publish first, forget second: a sink that throws would otherwise drop
        // the ask from the replay set while every client still shows its dialog.
        publish(sessionId, "permission.resolved", payload);
        String requestId = payload.path("request_id").asText("");
        if (!requestId.isEmpty()) pendingAsks.remove(requestId);
    }

    /**
     * Permission asks still awaiting an answer, oldest first, narrowed to
     * {@code sessionId} when one is given. A client that connects without a
     * cursor starts live and would otherwise never learn of an ask published
     * before it attached.
     */
    public List<MirrorFrame> pendingPermissionFrames(String sessionId) {
        Collection<PendingAsk> asks = pendingAsks.values();
        return asks.stream()
            .filter(ask -> sessionId == null || Strings.CS.equals(ask.sessionId(), sessionId))
            .map(PendingAsk::frame)
            .sorted(Comparator.comparingLong(MirrorFrame::id))
            .toList();
    }

    /**
     * Bounds the replay set. An ask normally leaves through
     * {@link #publishPermissionResolved}; one whose host vanished mid-ask never
     * gets that callback, and every entry holds a whole ask payload, so an
     * unpruned map grows for the life of the gateway. Oldest go first — their
     * dialog is the one a reconnect is least likely to still need.
     */
    private void evictStaleAsks() {
        if (pendingAsks.size() <= MAX_PENDING_ASKS) return;
        pendingAsks.entrySet().stream()
            .sorted(Comparator.comparingLong(entry -> entry.getValue().frame().id()))
            .limit(pendingAsks.size() - MAX_PENDING_ASKS)
            .map(Map.Entry::getKey)
            .toList()
            .forEach(pendingAsks::remove);
    }

    /** One parked ask: the session that owns it, and its journaled frame. */
    private record PendingAsk(String sessionId, MirrorFrame frame) { }

    /**
     * Publishes one session's new permission mode so a mirror client (the
     * webui composer chip) can follow a change made on another surface — the
     * shared gate's TUI side. The payload is the same projection
     * {@code GET /api/session/permission-mode} answers with, so the live frame
     * and the polled body cannot drift.
     */
    public void publishPermissionMode(String sessionId, SessionHostPermissionState state) {
        ObjectNode payload = object();
        ObjectNode mode = payload.putObject("permission_mode");
        GatewayPermissionModeHandler.writeState(mode, state);
        publish(sessionId, "permission.mode", payload);
    }

    /**
     * Publishes one session's to-do board so a mirror client (the webui to-do
     * dock above the composer) follows the list the model maintains, without
     * polling. The payload is the same projection
     * {@code GET /api/session/tasks} answers with, so the live frame and the
     * cold-loaded body cannot drift.
     *
     * <p>Like {@code permission.mode} this is a whole snapshot, not a delta:
     * the board's own {@code revision} lets a client ignore a frame it has
     * already applied, and a snapshot keeps a client that missed frames from
     * drifting out of sync.
     */
    public void publishTaskBoard(String sessionId, TaskBoardPort.Snapshot snapshot) {
        ObjectNode payload = object();
        GatewayTaskBoardHandler.writeSnapshot(payload, snapshot, GatewayTaskBoardHandler.SOURCE_EVENT);
        publish(sessionId, "task_board", payload);
    }

    private SessionSink attributedSink(String sessionId, BooleanSupplier live) {
        return new SessionSink() {
            @Override public void onTurnStart(UserInput input) {
                if (live.getAsBoolean() && isFollowed(sessionId)) {
                    MirrorHub.this.onTurnStart(sessionId, input);
                }
            }
            @Override public void onMessage(SDKMessage msg) {
                if (live.getAsBoolean() && isFollowed(sessionId)) {
                    MirrorHub.this.onMessage(sessionId, msg);
                }
            }
            @Override public void onError(Throwable error, boolean userCancel) {
                if (live.getAsBoolean() && isFollowed(sessionId)) {
                    MirrorHub.this.onError(sessionId, error, userCancel);
                }
            }
            @Override public void onTurnComplete(TurnOutcome outcome) {
                if (live.getAsBoolean() && isFollowed(sessionId)) {
                    MirrorHub.this.onTurnComplete(sessionId, outcome);
                }
            }
            @Override public void onIdle() {
                if (live.getAsBoolean() && isFollowed(sessionId)) {
                    MirrorHub.this.onIdle(sessionId);
                }
            }
        };
    }

    /** True while {@code sessionId} still owns a mirror subscription. */
    private boolean isFollowed(String sessionId) {
        return subscriptions.containsKey(sessionId);
    }

    private void onTurnStart(String sessionId, UserInput input) {
        // Baseline the durable fold before the turn starts: the completion
        // frame's per-turn delta is this session's fold diffed against it.
        metricsReader.apply(sessionId)
            .filter(SessionMetricsSnapshot::complete)
            .ifPresent(baseline -> turnBaselines.put(sessionId, baseline));
        // TTFT anchor: the turn's wall clock, diffed against the first
        // stream output when it lands.
        turnStartClocks.put(sessionId, System.currentTimeMillis());
        turnFirstOutputClocks.remove(sessionId);
        turnModels.remove(sessionId);
        drafts.remove(sessionId);
        ObjectNode payload = object();
        ArrayNode images = pastedImages(input);
        // The chip token traveling in displayText is the TUI's stand-in for
        // an image a terminal can't render inline; webui gets the real
        // thumbnail from `images` below, so the token is redundant here.
        String displayText = images.isEmpty()
            ? input.displayText() : stripImageChipTokens(input.displayText());
        payload.put("display_text", displayText);
        payload.put("permission_mode", input.permissionMode());
        payload.put("origin", input.inputOrigin());
        // Epoch ms for the live user row's leading clock label — the same
        // fact the snapshot path stamps on its user entries.
        payload.put("time", System.currentTimeMillis());
        if (!images.isEmpty()) payload.set("images", images);
        publish(sessionId, "turn.started", payload);
    }

    /**
     * The turn's pasted images, chip-id order — the same {@code {media_type,
     * data}} shape the snapshot path projects from {@code ImageBlock}, so
     * the live and replay paths render identically.
     */
    private static ArrayNode pastedImages(UserInput input) {
        ArrayNode images = JsonUtils.getMapper().createArrayNode();
        input.pasted().entrySet().stream()
            .sorted(Map.Entry.comparingByKey())
            .map(Map.Entry::getValue)
            .filter(PastedContent::isImage)
            .forEach(pasted -> {
                ObjectNode node = images.addObject();
                if (pasted.mediaType() != null) node.put("media_type", pasted.mediaType());
                node.put("data", pasted.content());
            });
        return images;
    }

    /**
     * Removes {@code [Image #N]} chip tokens from text, leaving
     * {@code [Pasted text #N]} and other references untouched — only the
     * image chip is redundant once the same turn carries a real thumbnail.
     * Mirrors {@code GatewayMessagesSnapshotHandler}'s helper of the same
     * name; both files independently strip the same textual artifact and
     * neither shares a common projection module.
     */
    private static String stripImageChipTokens(String text) {
        if (text == null) return null;
        List<PastedRefParser.Ref> refs = PastedRefParser.parseReferences(text);
        if (refs.isEmpty()) return text;
        StringBuilder body = new StringBuilder(text);
        for (int i = refs.size() - 1; i >= 0; i--) {
            PastedRefParser.Ref ref = refs.get(i);
            if (!Strings.CS.startsWith(ref.match(), "[Image")) continue;
            int start = ref.index();
            int end = start + ref.match().length();
            if (start > 0 && body.charAt(start - 1) == ' ') start--;
            body.delete(start, end);
        }
        return body.toString().strip();
    }

    private void onMessage(String sessionId, SDKMessage msg) {
        recordFirstOutput(sessionId, msg);
        if (msg instanceof SDKMessage.StreamRequestStart(_, var messageCount)) {
            // The head of a model request carries the running message count, which is the only
            // live reading this process gets of a session it merely follows.
            messageCounts.put(sessionId, messageCount);
        }
        if (msg instanceof SDKMessage.Assistant assistant
                && StringUtils.isNotBlank(assistant.model())) {
            // The usage dialog's model-route row: the last model the stream
            // reported for this turn (a mid-turn /model switch overwrites).
            turnModels.put(sessionId, assistant.model());
        }
        switch (msg) {
            case SDKMessage.Assistant assistant -> {
                // The settled block replaces the draft its deltas built.
                drafts.remove(sessionId);
                publishAssistant(sessionId, assistant);
            }
            case SDKMessage.User user -> publishToolResults(sessionId, user);
            case SDKMessage.Progress progress -> publishProgress(sessionId, progress);
            case SDKMessage.StreamEvent(String eventType, Object data) ->
                onStreamEvent(sessionId, eventType, data);
            // A retried request streams its blocks again from the start.
            case SDKMessage.ApiRetry _ -> drafts.remove(sessionId);
            case SDKMessage.System system -> {
                if (!isChatNotice(system)) break;
                ObjectNode payload = object();
                payload.put("content", system.message().content());
                payload.put("synthetic", true);
                publish(sessionId, "output.text", payload);
            }
            default -> { /* Control-only messages are not chat output. */ }
        }
    }

    /**
     * Latches the turn's first stream-output clock, once per turn: the first
     * text/thinking delta, Assistant message, or System notice the chat shows
     * (Progress is control-plane, not model output). The engine's own
     * bookkeeping notices — the session-init line it emits the instant a turn
     * starts, metrics — are not output; latching on them read every headless
     * turn's TTFT as zero. Turn-completion frames read the latch for the TTFT
     * row; a turn with no recorded output carries no reading.
     */
    private void recordFirstOutput(String sessionId, SDKMessage msg) {
        if (turnFirstOutputClocks.containsKey(sessionId)) return;
        if (msg instanceof SDKMessage.Assistant
                || msg instanceof SDKMessage.System system && isChatNotice(system)
                || msg instanceof SDKMessage.StreamEvent(String eventType, Object _)
                    && deltaKind(eventType) != null) {
            turnFirstOutputClocks.put(sessionId, System.currentTimeMillis());
        }
    }

    /** Whether a system message is a notice the chat shows rather than engine bookkeeping. */
    private static boolean isChatNotice(SDKMessage.System system) {
        return system.message().content() != null && !isNonChatSystemSubtype(system.message().subtype());
    }

    private static boolean isNonChatSystemSubtype(String subtype) {
        return Strings.CS.equalsAny(
            subtype, "system_init", "api_metrics", "thinking", "model_refusal_no_fallback");
    }

    /** The draft kind a stream event appends to, or null for control events. */
    private static String deltaKind(String eventType) {
        return switch (eventType) {
            case "content_block_delta" -> "text";
            case "thinking_delta" -> "thinking";
            case null, default -> null;
        };
    }

    /**
     * Projects one stream event. Text and thinking deltas append to the
     * session's draft and fan out as transient delta frames; a streaming
     * fallback restarts the blocks from scratch, so the draft resets and the
     * next delta lands at offset 0 (which a client reads as "replace").
     * Other stream events are control-plane.
     */
    private void onStreamEvent(String sessionId, String eventType, Object data) {
        if (Strings.CS.equals(eventType, "streaming_fallback_began")) {
            drafts.remove(sessionId);
            return;
        }
        String kind = deltaKind(eventType);
        if (kind == null || !(data instanceof String text) || text.isEmpty()) return;
        // A block of another kind starting without the previous one settling
        // (it cannot under the Messages protocol) still starts a fresh draft.
        Draft draft = drafts.compute(sessionId, (_, current) ->
            current != null && Strings.CS.equals(current.kind, kind) ? current : new Draft(kind));
        int offset;
        synchronized (draft) {
            offset = draft.content.length();
            draft.content.append(text);
        }
        ObjectNode payload = object();
        payload.put("content", text);
        payload.put("offset", offset);
        publishTransient(sessionId, "output." + kind + ".delta", payload);
    }

    /**
     * Projects one tool/agent progress message — the sub-agent's live content
     * channel. A web client follows a running sub-agent through these frames,
     * keyed by {@code tool_use_id}; the agent id doubles as the sidechain
     * transcript key for a client that wants the on-disk transcript instead.
     * <p>
     * Three fields answer three different questions, and a reader needs all
     * three to follow a child honestly: {@code prompt} is what the sub-agent was
     * asked, {@code content} is the one-line activity it is on *now* (see
     * {@link #agentText} — a tool call reads as `Read(path)`, prose reads as
     * prose), and {@code message} is the producer's own status line when it has
     * one. {@code content} is an activity ticker, not a transcript: the child's
     * full output lives in the sidechain, which is why the frame carries a single
     * line and the client is expected to offer the transcript for the rest.
     * <p>
     * {@code content} falls back to {@code output} only when no child message
     * produced one, so the two projections never overwrite each other.
     */
    private void publishProgress(String sessionId, SDKMessage.Progress progress) {
        ProgressMessage message = progress.message();
        if (message == null || message.data() == null) return;
        ProgressMessage.ProgressData data = message.data();
        ObjectNode payload = object();
        if (message.toolUseId() != null) payload.put("tool_use_id", message.toolUseId());
        payload.put("kind", data.type() == null ? "" : data.type());
        if (data.agentId() != null) payload.put("agent_id", data.agentId());
        if (data.prompt() != null) payload.put("prompt", data.prompt());
        if (data.progress() != null) payload.put("progress", data.progress());
        if (data.progressMessage() != null) {
            payload.put("message", data.progressMessage());
        }
        if (data.message() != null) {
            String text = agentText(data.message());
            if (text != null) payload.put("content", text);
        }
        if (data.output() != null && !payload.has("content")) {
            payload.put("content", data.output());
        }
        publish(sessionId, "tool.progress", payload);
    }

    /**
     * One line of sub-agent activity for the live progress channel, or null when
     * the message carries nothing a reader can follow.
     * <p>
     * A running sub-agent's progress arrives as the child's own messages, and the
     * useful line is not always prose: an assistant turn *calling* a tool is the
     * activity, so it is projected as `Name(args)` — the same vocabulary the TUI's
     * agent progress presenter renders, kept deliberately instead of dropped,
     * because an agent that reads files emits tool calls rather than narration and
     * a text-only projection shows the reader nothing at all.
     * <p>
     * Only the first tool use becomes the line: one frame is one activity, and the
     * subsequent blocks of the same assistant turn are separate frames' worth of
     * work that the next message will carry.
     */
    private static String agentText(Message message) {
        if (message instanceof AssistantMessage assistant) return assistantActivity(assistant);
        if (!(message instanceof UserMessage user)) return null;
        MessageContent content = user.message();
        if (content == null) return null;
        if (content.text() != null) return content.text();
        if (content.blocks() == null) return null;
        StringBuilder body = new StringBuilder();
        for (ContentBlock block : content.blocks()) {
            if (block instanceof TextBlock(String text1)) body.append(text1);
        }
        return body.isEmpty() ? null : body.toString();
    }

    /** An assistant turn's activity line: its first tool use, else its prose. */
    private static String assistantActivity(AssistantMessage assistant) {
        AssistantContent content = assistant.message();
        if (content == null || content.content() == null) return null;
        StringBuilder prose = new StringBuilder();
        for (ContentBlock block : content.content()) {
            if (block instanceof ToolUseBlock toolUse) {
                String name = toolUse.name() == null ? "Tool" : toolUse.name();
                String summary = toolArgsSummary(toolUse.input());
                return summary.isEmpty() ? name : name + "(" + summary + ")";
            }
            // A turn with no tool call still said something; that text is the
            // activity, so it is collected as the fallback rather than dropped.
            if (block instanceof TextBlock(String text)) prose.append(text);
        }
        return prose.isEmpty() ? null : prose.toString();
    }

    /**
     * The most telling string argument of a tool use, for the activity line — the
     * first textual value in the input object, which for this product's tools is
     * the command, path, pattern, or prompt that identifies the work. Kept short:
     * this is a one-line progress tick, not a rendering of the call.
     */
    private static String toolArgsSummary(JsonNode input) {
        if (input == null || !input.isObject()) return "";
        for (var field : input.properties()) {
            JsonNode value = field.getValue();
            if (value != null && value.isTextual()) {
                String text = value.asText().replace('\n', ' ').strip();
                if (!text.isEmpty()) {
                    return text.length() <= AGENT_ACTIVITY_MAX_LEN
                        ? text : text.substring(0, AGENT_ACTIVITY_MAX_LEN) + "…";
                }
            }
        }
        return "";
    }

    private void onError(String sessionId, Throwable error, boolean userCancel) {
        drafts.remove(sessionId);
        turnStartClocks.remove(sessionId);
        turnFirstOutputClocks.remove(sessionId);
        turnBaselines.remove(sessionId);
        turnModels.remove(sessionId);
        if (userCancel) {
            publish(sessionId, "turn.cancelled", object());
            return;
        }
        ObjectNode payload = object();
        payload.put("message", error == null ? "session turn failed" : error.getMessage());
        publish(sessionId, "session.error", payload);
    }

    private void onTurnComplete(String sessionId, TurnOutcome outcome) {
        drafts.remove(sessionId);
        ObjectNode payload = object();
        payload.put("done", true);
        payload.put("elapsed_ms", outcome.elapsedMs());
        payload.put("user_cancel", outcome.userCancel());
        // TTFT: the turn-start clock diffed against the latched first
        // stream-output clock. Absent when the turn produced no output
        // (error, cancel, or a permission refusal before any model byte).
        Long startClock = turnStartClocks.remove(sessionId);
        Long firstOutput = turnFirstOutputClocks.remove(sessionId);
        if (startClock != null && firstOutput != null) {
            payload.put("ttft_ms", Math.max(0, firstOutput - startClock));
        }
        // Epoch ms for the turn-tail's trailing clock label — the same fact
        // the snapshot path stamps on its assistant entries.
        payload.put("time", System.currentTimeMillis());
        // The per-turn delta: this session's durable fold diffed against the
        // baseline captured at the turn's start. The reader resolves the same
        // live-engine fold the session-context endpoint serves, so the frame
        // never carries a client-side derivation (spec §6). Absent baseline
        // or unavailable fold leaves the frame without the delta.
        SessionMetricsSnapshot baseline = turnBaselines.remove(sessionId);
        String turnModel = turnModels.remove(sessionId);
        Optional<SessionMetricsSnapshot> fold = baseline == null
            ? Optional.empty()
            : metricsReader.apply(sessionId).filter(SessionMetricsSnapshot::complete);
        if (fold.isPresent()) {
            payload.put("turn", fold.get().turns());
            payload.set("turn_usage", turnUsageBody(baseline, fold.get(), turnModel));
        }
        publish(sessionId, "turn.completed", payload);
    }

    /** One completed turn's token-bucket delta between two durable folds. */
    private static ObjectNode turnUsageBody(
            SessionMetricsSnapshot baseline, SessionMetricsSnapshot fold, String model) {
        ObjectNode usage = object();
        // The model-route row's attribution (upstream's provider/model routes
        // collapse to the one model id this gateway's stream reported).
        if (model != null) usage.put("model", model);
        usage.put("uncached_input_tokens",
            fold.uncachedInputTokens() - baseline.uncachedInputTokens());
        usage.put("output_tokens", fold.outputTokens() - baseline.outputTokens());
        usage.put("cache_write_tokens",
            fold.cacheWriteTokens() - baseline.cacheWriteTokens());
        usage.put("cache_read_tokens",
            fold.cacheReadTokens() - baseline.cacheReadTokens());
        usage.put("total_tokens",
            (fold.billedInputTokens() + fold.outputTokens())
                - (baseline.billedInputTokens() + baseline.outputTokens()));
        return usage;
    }

    private void onIdle(String sessionId) {
        // Idle settles the session: a turn whose completion never arrived
        // must not keep reporting itself as running to later snapshots.
        turnStartClocks.remove(sessionId);
        drafts.remove(sessionId);
        publish(sessionId, "session.idle", object());
    }

    private void publishAssistant(String sessionId, SDKMessage.Assistant assistant) {
        if (assistant.message() == null || assistant.message().message() == null) return;
        List<ContentBlock> blocks =
            assistant.message().message().content();
        if (blocks == null) return;
        String stepId = stepId(assistant.message());
        for (ContentBlock block : blocks) {
            switch (block) {
                case TextBlock text -> {
                    ObjectNode payload = object();
                    payload.put("content", text.text());
                    putStepId(payload, stepId);
                    publish(sessionId, "output.text", payload);
                }
                case ThinkingBlock thinking -> {
                    ObjectNode payload = object();
                    payload.put("content", thinking.thinking());
                    putStepId(payload, stepId);
                    publish(sessionId, "output.thinking", payload);
                }
                case ToolUseBlock tool -> {
                    rememberToolName(tool.id(), tool.name());
                    ObjectNode payload = object();
                    payload.put("name", tool.name());
                    payload.put("tool_use_id", tool.id());
                    if (tool.input() != null) payload.set("input", tool.input());
                    putStepId(payload, stepId);
                    publish(sessionId, "tool.started", payload);
                }
                default -> { /* Rich blocks stay in the local renderer. */ }
            }
        }
    }

    /**
     * This assistant step's identity: the message uuid the snapshot path
     * serves as its assistant entry id, falling back to the provider
     * envelope's message id. The per-block frames carry it so a client can
     * reassemble the step boundary this projection would otherwise flatten —
     * frames sharing one id are one assistant message, which is what keeps a
     * turn's tool steps separate rows from its final answer. A synthetic
     * System message has no step of its own and carries no id.
     */
    private static String stepId(AssistantMessage message) {
        if (StringUtils.isNotBlank(message.uuid())) return message.uuid();
        AssistantContent envelope = message.message();
        return envelope == null || StringUtils.isBlank(envelope.id()) ? null : envelope.id();
    }

    private static void putStepId(ObjectNode payload, String stepId) {
        if (stepId != null) payload.put("message_id", stepId);
    }

    private void publishToolResults(String sessionId, SDKMessage.User user) {
        if (user.message() == null || user.message().message() == null) return;
        List<ContentBlock> blocks =
            user.message().message().blocks();
        if (blocks == null) return;
        for (ContentBlock block : blocks) {
            if (!(block instanceof ToolResultBlock result)) continue;
            ObjectNode payload = object();
            payload.put("status", result.isError() ? "failed" : "completed");
            payload.put("tool_use_id", result.toolUseId());
            // The remembered name is consumed here once: the projected type
            // and the transcript-path lookup share it.
            String toolName = toolNamesByUseId.remove(result.toolUseId());
            ObjectNode projected = projectToolResult(result, toolName);
            String transcriptPath = agentTranscriptPath(
                sessionId, toolName, user.message().toolUseResult());
            if (transcriptPath != null) projected.put("transcript_path", transcriptPath);
            List<String> locations = toolLocations(toolName, user.message().toolUseResult());
            if (!locations.isEmpty()) {
                ArrayNode array = projected.putArray("locations");
                locations.forEach(array::add);
            }
            payload.set("result", projected);
            publish(sessionId, "tool.completed", payload);
        }
    }

    /**
     * The sidechain transcript path for a completed sub-agent tool, or null.
     *
     * <p>Agent-family tools attach a structured {@code toolUseResult} payload
     * carrying the {@code agentId}; the transcript file lives under the
     * session's project directory in the {@code SessionManager} sidechain
     * shape ({@code <project>/<sessionId>/subagents/agent-<agentId>.jsonl}),
     * the same path the TUI's local-agent viewer polls.
     */
    private String agentTranscriptPath(String sessionId, String toolName, Object toolUseResult) {
        if (toolUseResult == null
                || !(Strings.CS.equals("Task", toolName) || Strings.CS.equals("Agent", toolName))) {
            return null;
        }
        JsonNode payload;
        try {
            payload = JsonUtils.getMapper().valueToTree(toolUseResult);
        } catch (RuntimeException _) {
            return null;
        }
        JsonNode agentId = payload.path("agentId");
        if (!agentId.isTextual() || StringUtils.isBlank(agentId.asText())) return null;
        String projectDir = sessionProjectDirs.get(sessionId);
        if (StringUtils.isBlank(projectDir)) return null;
        return projectDir + "/" + sessionId + "/subagents/agent-" + agentId.asText()
            + ".jsonl";
    }

    /**
     * The file path(s) a Write/Edit/NotebookEdit tool produced, or empty for
     * every other tool. Write/Edit carry the path on {@code FileChangeResult}'s
     * {@code filePath} field; NotebookEdit's structured result is a raw
     * {@code ObjectNode} with a differently-named {@code notebook_path} field.
     */
    private static List<String> toolLocations(String toolName, Object toolUseResult) {
        String field = switch (toolName) {
            case "Write", "Edit" -> "filePath";
            case "NotebookEdit" -> "notebook_path";
            case null, default -> null;
        };
        if (field == null || toolUseResult == null) return List.of();
        JsonNode payload;
        try {
            payload = JsonUtils.getMapper().valueToTree(toolUseResult);
        } catch (RuntimeException _) {
            return List.of();
        }
        JsonNode path = payload.path(field);
        return path.isTextual() && StringUtils.isNotBlank(path.asText())
            ? List.of(path.asText()) : List.of();
    }

    /**
     * Projects one tool result into the alignment spec's {@code ToolResult}
     * shape: a type discriminator per tool family, the concatenated textual
     * payload (bounded, with an explicit truncation marker), and the error
     * message on failed results. Non-text blocks (images) carry no mirror
     * text; the transcript stays the source of truth for full output.
     */
    private ObjectNode projectToolResult(ToolResultBlock result, String toolName) {
        ObjectNode node = object();
        node.put("type", resultType(toolName));
        String text = toolResultText(result);
        if (text == null) {
            node.putNull("data");
        } else if (text.length() > MAX_RESULT_CHARS) {
            node.put("data", text.substring(0, MAX_RESULT_CHARS) + TRUNCATION_MARKER);
        } else {
            node.put("data", text);
        }
        if (result.isError()) {
            node.put("errorMessage", text);
            node.put("errorCode", "tool_error");
        }
        return node;
    }

    /** Concatenates the result's textual content blocks, or null when none. */
    private static String toolResultText(ToolResultBlock result) {
        if (result.content() == null || result.content().isEmpty()) return null;
        StringBuilder body = new StringBuilder();
        for (ContentBlock block : result.content()) {
            if (block instanceof TextBlock(String text1)) body.append(text1);
        }
        return body.isEmpty() ? null : body.toString();
    }

    /** The typed result discriminator for the tool family, when known. */
    private static String resultType(String toolName) {
        if (toolName == null) return "tool_result";
        return switch (toolName) {
            case "Bash" -> "execute_command_tool_result";
            case "Read" -> "read_file_tool_result";
            case "Write" -> "write_to_file_tool_result";
            case "Edit", "NotebookEdit" -> "replace_in_file_tool_result";
            case "Task", "Agent" -> "task_tool_result";
            // The legacy single-shot to-do list. The live board the webui dock
            // renders is the v2 task board (TaskBoardPort, pushed as
            // `task_board`); this discriminator only keeps a v1 result from
            // rendering as a generic I/O card when that path is re-enabled.
            case "TodoWrite" -> "todo_write_tool_result";
            default -> "tool_result";
        };
    }

    /** Remembers one tool use's name for the later result frame, bounded. */
    private void rememberToolName(String toolUseId, String toolName) {
        if (toolUseId == null || toolName == null) return;
        toolNamesByUseId.put(toolUseId, toolName);
        if (toolNamesByUseId.size() > REMEMBERED_TOOLS) {
            Iterator<String> eldest = toolNamesByUseId.keySet().iterator();
            if (eldest.hasNext()) eldest.next();
            eldest.remove();
        }
    }

    /**
     * Projects one event forwarded from another process's Session Link stream.
     *
     * <p>Remote TUI sessions reach this hub already in the wire vocabulary the
     * local projection uses ({@code turn.started}, {@code output.text},
     * {@code tool.progress}, ...), so the payload is republished unchanged and
     * journaled like any local frame: a reconnecting browser replays it.
     */
    public void publishRemote(String sessionId, String event, JsonNode payload) {
        if (sessionId != null && subscriptions.containsKey(sessionId)) {
            // Defense-in-depth: a session already followed directly in-process by this hub must
            // never accept looped-back remote mirror frames, which would otherwise publish a
            // second copy of every output.text / output.thinking / tool.started event under a new
            // journal id.
            return;
        }
        if (Strings.CS.equals("output.text", event)
                && payload != null
                && payload.path("synthetic").asBoolean(false)) {
            String subtype = payload.path("metadata").path("subtype").asText("");
            if (isNonChatSystemSubtype(subtype)) {
                return;
            }
        }
        ObjectNode copy = payload != null && payload.isObject()
            ? ((ObjectNode) payload.deepCopy()) : JsonUtils.getMapper().createObjectNode();
        // A remote session's messages never reach {@link #onMessage}: the worker pushes ready-made
        // frames. Its request-start frame is where the live message count travels, so it has to be
        // read here too or a followed session keeps reporting its activation snapshot.
        if (TURN_MODEL.equals(event) && copy.hasNonNull("message_count")) {
            messageCounts.put(sessionId, copy.path("message_count").asInt());
        }
        // SessionLinkEventSink encodes tool.started input as a JSON string for IM consumers
        // and carries the structured object on input_raw. Promote the object onto input so
        // remote TUI tool calls carry the same args shape as local headless tool calls.
        if (Strings.CS.equals("tool.started", event)) {
            if (!copy.has("tool_use_id") && copy.path("metadata").path("tool_use_id").isTextual()) {
                copy.put("tool_use_id", copy.path("metadata").path("tool_use_id").asText());
            }
            JsonNode rawInput = copy.get("input_raw");
            if (rawInput != null && rawInput.isObject()) {
                copy.set("input", rawInput);
            } else {
                JsonNode existingInput = copy.get("input");
                if (existingInput != null && existingInput.isTextual()) {
                    try {
                        JsonNode parsed = JsonUtils.getMapper().readTree(existingInput.asText());
                        if (parsed != null && parsed.isObject()) {
                            copy.set("input", parsed);
                        }
                    } catch (Exception _) {
                        // Keep the original textual input when it is not a JSON object.
                    }
                }
            }
        }
        // Promote nested metadata.message_id to top-level message_id for OpenAPI MirrorFrame parity.
        if (!copy.has("message_id") && copy.path("metadata").path("message_id").isTextual()) {
            copy.put("message_id", copy.path("metadata").path("message_id").asText());
        }
        // Normalize remote TUI turn.completed payload to include turn_usage and elapsed_ms.
        if (Strings.CS.equals("turn.completed", event)) {
            if (!copy.has("turn_usage")
                    && (copy.has("input_tokens") || copy.has("output_tokens"))) {
                ObjectNode usage = copy.putObject("turn_usage");
                usage.put("input_tokens", copy.path("input_tokens").asLong(0));
                usage.put("output_tokens", copy.path("output_tokens").asLong(0));
                usage.put("cache_creation_input_tokens",
                    copy.path("cache_creation_input_tokens").asLong(0));
                usage.put("cache_read_input_tokens",
                    copy.path("cache_read_input_tokens").asLong(0));
            }
            if (!copy.has("elapsed_ms")) {
                copy.put("elapsed_ms", copy.path("duration_ms").asLong(0));
            }
            if (!copy.has("stop_reason") && copy.path("metadata").path("stop_reason").isTextual()) {
                copy.put("stop_reason", copy.path("metadata").path("stop_reason").asText());
            }
        }
        publish(sessionId, event, copy);
    }

    private MirrorFrame publish(String sessionId, String event, ObjectNode payload) {
        payload.put("session_id", sessionId);
        MirrorFrame frame = new MirrorFrame(
            nextId.incrementAndGet(), event, payload.toString());
        synchronized (journalLock) {
            ring.addLast(frame);
            while (ring.size() > RING_CAPACITY) ring.removeFirst();
        }
        fanOut(frame);
        return frame;
    }

    /**
     * Delivers one frame to every subscriber, isolating each subscriber's failure.
     *
     * <p>A sink writes to one SSE lane, and it throws as soon as that lane's
     * browser has gone: the exchange's output stream rejects the next write. The
     * fan-out runs on whichever thread published — for a remote session that is
     * the {@code session-link-client-reader} thread — so an escaping exception
     * would end that reader and close the whole Session Link, failing every later
     * forward to that TUI with {@code session-link connection closed} until the
     * pool rediscovered it. One closed tab must not cost the gateway its link to a
     * worker, and it must not starve the other subscribers of the same frame.
     */
    private void fanOut(MirrorFrame frame) {
        for (Consumer<MirrorFrame> sink : sinks) {
            try {
                sink.accept(frame);
            } catch (RuntimeException _) {
                // The lane reports its own disconnect by throwing; the journal
                // above already holds the frame, so a reconnecting client
                // resumes from it.
            }
        }
    }

    /**
     * Fans one live-stream frame out without journaling it: a reconnecting
     * client resumes from the settled journal, never from a delta, and the
     * deltas would otherwise evict the settled frames from the ring.
     */
    private void publishTransient(String sessionId, String event, ObjectNode payload) {
        payload.put("session_id", sessionId);
        MirrorFrame frame = new MirrorFrame(TRANSIENT_ID, event, payload.toString());
        fanOut(frame);
    }

    private void closeSubscription(String sessionId) {
        AutoCloseable subscription = subscriptions.remove(sessionId);
        sessionProjectDirs.remove(sessionId);
        turnBaselines.remove(sessionId);
        turnStartClocks.remove(sessionId);
        turnFirstOutputClocks.remove(sessionId);
        turnModels.remove(sessionId);
        messageCounts.remove(sessionId);
        drafts.remove(sessionId);
        if (subscription != null) {
            try { subscription.close(); } catch (Exception _) {
                // Journal and fan-out state remain authoritative if an old
                // subscription cannot detach cleanly.
            }
        }
    }

    /** Stops following every session and clears the journal. */
    public synchronized void detach() {
        for (String sessionId : List.copyOf(subscriptions.keySet())) {
            closeSubscription(sessionId);
        }
        synchronized (journalLock) {
            ring.clear();
        }
    }

    private static ObjectNode object() {
        return JsonUtils.getMapper().createObjectNode();
    }
}
