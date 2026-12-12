package com.claudecode.gateway;

import com.claudecode.core.message.AssistantContent;
import com.claudecode.core.message.AssistantMessage;
import com.claudecode.core.message.ContentBlock;
import com.claudecode.core.message.Message;
import com.claudecode.core.message.MessageConstants;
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

/** Fan-out hub for the session mirror stream. */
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

    private static final class Draft {
        private final String kind;
        private final StringBuilder content = new StringBuilder();

        private Draft(String kind) {
            this.kind = kind;
        }
    }

    private static final int RING_CAPACITY = 2_048;

    private static final int MAX_RESULT_CHARS = 20_000;
    private static final String TRUNCATION_MARKER = "\n…[truncated]";

    private static final String TURN_MODEL = "turn.model";
    private static final String TURN_REQUEST = "turn.request";

    private static final int REMEMBERED_TOOLS = 256;

    private static final int MAX_PENDING_ASKS = 64;

    private static final int AGENT_ACTIVITY_MAX_LEN = 120;

    private final SessionHostRegistry registry;

    private final Object journalLock = new Object();
    private final ArrayDeque<MirrorFrame> ring = new ArrayDeque<>();
    private final Map<String, PendingAsk> pendingAsks = new ConcurrentHashMap<>();
    private final AtomicLong nextId = new AtomicLong();
    private final CopyOnWriteArrayList<Consumer<MirrorFrame>> sinks =
        new CopyOnWriteArrayList<>();

    private final Map<String, AutoCloseable> subscriptions = new ConcurrentHashMap<>();

    private final Map<String, String> sessionProjectDirs = new ConcurrentHashMap<>();

    private final Map<String, String> toolNamesByUseId =
        new ConcurrentHashMap<>();

    private volatile Function<String, Optional<SessionMetricsSnapshot>> metricsReader =
        _ -> Optional.empty();

    private final Map<String, SessionMetricsSnapshot> turnBaselines =
        new ConcurrentHashMap<>();

    private final Map<String, Long> turnStartClocks = new ConcurrentHashMap<>();

    private final Map<String, Long> turnFirstOutputClocks = new ConcurrentHashMap<>();

    private final Map<String, String> turnModels = new ConcurrentHashMap<>();

    private final Map<String, Integer> messageCounts = new ConcurrentHashMap<>();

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

    private void evictStaleAsks() {
        if (pendingAsks.size() <= MAX_PENDING_ASKS) return;
        pendingAsks.entrySet().stream()
            .sorted(Comparator.comparingLong(entry -> entry.getValue().frame().id()))
            .limit(pendingAsks.size() - MAX_PENDING_ASKS)
            .map(Map.Entry::getKey)
            .toList()
            .forEach(pendingAsks::remove);
    }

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
            case SDKMessage.User user -> {
                publishToolResults(sessionId, user);
                publishMidTurnUserInput(sessionId, user.message());
            }
            case SDKMessage.Progress progress -> publishProgress(sessionId, progress);
            case SDKMessage.StreamEvent(String eventType, Object data) ->
                onStreamEvent(sessionId, eventType, data);
            // A retried request streams its blocks again from the start.
            case SDKMessage.ApiRetry _ -> drafts.remove(sessionId);
            case SDKMessage.System system -> {
                if (Strings.CS.equals("ai_title", system.message().subtype())) {
                    publishSessionsChanged();
                    break;
                }
                if (!isChatNotice(system)) break;
                ObjectNode payload = object();
                payload.put("content", system.message().content());
                payload.put("synthetic", true);
                publish(sessionId, "output.text", payload);
            }
            case SDKMessage.Status status -> {
                ObjectNode payload = object();
                if (StringUtils.isNotBlank(status.status())) {
                    payload.put("status", status.status());
                } else {
                    payload.putNull("status");
                }
                publishTransient(sessionId, "status.changed", payload);
            }
            default -> { /* Control-only messages are not chat output. */ }
        }
    }

    private void recordFirstOutput(String sessionId, SDKMessage msg) {
        if (turnFirstOutputClocks.containsKey(sessionId)) return;
        if (msg instanceof SDKMessage.Assistant
                || msg instanceof SDKMessage.System system && isChatNotice(system)
                || msg instanceof SDKMessage.StreamEvent(String eventType, Object _)
                    && deltaKind(eventType) != null) {
            turnFirstOutputClocks.put(sessionId, System.currentTimeMillis());
        }
    }

    private static boolean isChatNotice(SDKMessage.System system) {
        return system.message().content() != null && !isNonChatSystemSubtype(system.message().subtype());
    }

    private static boolean isNonChatSystemSubtype(String subtype) {
        return Strings.CS.equalsAny(
            subtype, "system_init", "api_metrics", "thinking", "model_refusal_no_fallback",
            "ai_title");
    }

    private static String deltaKind(String eventType) {
        return switch (eventType) {
            case "content_block_delta" -> "text";
            case "thinking_delta" -> "thinking";
            case null, default -> null;
        };
    }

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

        SessionMetricsSnapshot baseline = turnBaselines.remove(sessionId);
        String turnModel = turnModels.remove(sessionId);
        Optional<SessionMetricsSnapshot> fold = metricsReader.apply(sessionId)
            .filter(SessionMetricsSnapshot::complete);
        if (fold.isPresent()) {
            payload.put("turn", fold.get().turns());
            if (baseline != null) {
                payload.set("turn_usage", turnUsageBody(baseline, fold.get(), turnModel));
            }
        }
        publish(sessionId, "turn.completed", payload);
    }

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

    private static String stepId(AssistantMessage message) {
        if (StringUtils.isNotBlank(message.uuid())) return message.uuid();
        AssistantContent envelope = message.message();
        return envelope == null || StringUtils.isBlank(envelope.id()) ? null : envelope.id();
    }

    private static void putStepId(ObjectNode payload, String stepId) {
        if (stepId != null) payload.put("message_id", stepId);
    }

    /**
     * The host drains a prompt typed during a running turn into that same turn,
     * so it never opens a turn of its own — no {@code turn.started} would put the
     * row in the transcript. Publish that frame here, without disturbing the
     * running turn's clocks, so every attached browser sees the insertion and
     * not only the tab that submitted it (which shows its optimistic echo).
     */
    private void publishMidTurnUserInput(String sessionId, UserMessage message) {
        if (!MessageConstants.isMidTurnUserInput(message)) return;
        MessageContent content = message.message();
        ObjectNode payload = object();
        payload.put("display_text", content.blocks() == null
            ? content.text() : textOf(content.blocks()));
        payload.put("permission_mode",
            message.permissionMode() == null ? "" : message.permissionMode());
        payload.put("origin", "web");
        payload.put("time", System.currentTimeMillis());
        publish(sessionId, "turn.started", payload);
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

    private static String textOf(List<ContentBlock> blocks) {
        if (blocks == null || blocks.isEmpty()) return "";
        StringBuilder body = new StringBuilder();
        for (ContentBlock block : blocks) {
            if (block instanceof TextBlock(String text)) body.append(text);
        }
        return body.toString();
    }

    private static String toolResultText(ToolResultBlock result) {
        if (result.content() == null || result.content().isEmpty()) return null;
        StringBuilder body = new StringBuilder();
        for (ContentBlock block : result.content()) {
            if (block instanceof TextBlock(String text1)) body.append(text1);
        }
        return body.isEmpty() ? null : body.toString();
    }

    private static String resultType(String toolName) {
        if (toolName == null) return "tool_result";
        return switch (toolName) {
            case "Bash" -> "execute_command_tool_result";
            case "Read" -> "read_file_tool_result";
            case "Write" -> "write_to_file_tool_result";
            case "Edit", "NotebookEdit" -> "replace_in_file_tool_result";
            case "Task", "Agent" -> "task_tool_result";

            case "TodoWrite" -> "todo_write_tool_result";
            default -> "tool_result";
        };
    }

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
        // A remote session's messages never reach {@link #onMessage}: the worker pushes ready-made
        // frames. Its request-start frame is where the live message count travels, so it has to be
        // read here too or a followed session keeps reporting its activation snapshot. Subsequent
        // same-model iterations arrive as `turn.request` (so IM bridges do not re-announce the
        // model) and stay internal to live count tracking without deep-copying or bloating SSE.
        if (Strings.CS.equals(TURN_REQUEST, event)) {
            recordRemoteMessageCount(sessionId, payload);
            return;
        }
        ObjectNode copy = payload != null && payload.isObject()
            ? ((ObjectNode) payload.deepCopy()) : JsonUtils.getMapper().createObjectNode();
        if (Strings.CS.equals(TURN_MODEL, event)) {
            recordRemoteMessageCount(sessionId, copy);
        }
        if (sessionId != null) {
            if (Strings.CS.equals("turn.started", event)) {
                turnStartClocks.put(sessionId, copy.path("time").asLong(System.currentTimeMillis()));
            } else if (Strings.CS.equalsAny(
                    event, "turn.completed", "turn.cancelled", "session.idle", "session.error")) {
                turnStartClocks.remove(sessionId);
            }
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
                    && (copy.has("input_tokens") || copy.has("output_tokens")
                        || copy.has("cache_creation_input_tokens")
                        || copy.has("cache_read_input_tokens"))) {
                long uncachedInput = Math.max(0L, copy.path("input_tokens").asLong(0));
                long output = Math.max(0L, copy.path("output_tokens").asLong(0));
                long cacheWrite = Math.max(0L, copy.path("cache_creation_input_tokens").asLong(0));
                long cacheRead = Math.max(0L, copy.path("cache_read_input_tokens").asLong(0));
                ObjectNode usage = copy.putObject("turn_usage");
                String model = copy.path("model").asText("");
                if (StringUtils.isBlank(model)) {
                    model = copy.path("metadata").path("model").asText("");
                }
                if (StringUtils.isNotBlank(model)) {
                    usage.put("model", model);
                }
                usage.put("uncached_input_tokens", uncachedInput);
                usage.put("output_tokens", output);
                usage.put("cache_write_tokens", cacheWrite);
                usage.put("cache_read_tokens", cacheRead);
                usage.put("total_tokens", uncachedInput + output + cacheWrite + cacheRead);
            }
            if (!copy.has("elapsed_ms")) {
                long elapsed = copy.has("duration_ms")
                    ? copy.path("duration_ms").asLong(0)
                    : copy.path("metadata").path("elapsed_ms").asLong(0);
                copy.put("elapsed_ms", Math.max(0L, elapsed));
            }
            if (!copy.has("user_cancel")) {
                copy.put("user_cancel", copy.path("metadata").path("user_cancel").asBoolean(false));
            }
            if (!copy.has("stop_reason") && copy.path("metadata").path("stop_reason").isTextual()) {
                copy.put("stop_reason", copy.path("metadata").path("stop_reason").asText());
            }
        }
        publish(sessionId, event, copy);
    }

    private void recordRemoteMessageCount(String sessionId, JsonNode payload) {
        if (sessionId == null || payload == null) return;
        JsonNode count = payload.get("message_count");
        if (count != null && count.isIntegralNumber() && count.canConvertToInt()) {
            int value = count.asInt();
            if (value >= 0) {
                messageCounts.put(sessionId, value);
            }
        }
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

    private void publishTransient(String sessionId, String event, ObjectNode payload) {
        payload.put("session_id", sessionId);
        MirrorFrame frame = new MirrorFrame(TRANSIENT_ID, event, payload.toString());
        fanOut(frame);
    }

    /**
     * Resolves and evicts any parked permission/sudo asks for a session whose
     * remote host vanished, then publishes {@code session.idle} so connected
     * browsers stop spinning and dismiss dead approval cards.
     */
    public void settleDisconnectedSession(String sessionId) {
        if (StringUtils.isBlank(sessionId) || subscriptions.containsKey(sessionId)) return;
        List<Map.Entry<String, PendingAsk>> stale = new ArrayList<>();
        for (Map.Entry<String, PendingAsk> entry : pendingAsks.entrySet()) {
            if (Strings.CS.equals(entry.getValue().sessionId(), sessionId)) {
                stale.add(entry);
            }
        }
        for (Map.Entry<String, PendingAsk> entry : stale) {
            if (!pendingAsks.remove(entry.getKey(), entry.getValue())) continue;
            ObjectNode payload = object()
                .put("request_id", entry.getKey())
                .put("resolution", "disconnected")
                .put("origin", "gateway");
            String resolvedEvent = Strings.CS.equals("sudo.asked", entry.getValue().frame().event())
                ? "sudo.resolved" : "permission.resolved";
            publish(sessionId, resolvedEvent, payload);
        }
        turnStartClocks.remove(sessionId);
        turnFirstOutputClocks.remove(sessionId);
        drafts.remove(sessionId);
        publish(sessionId, "session.idle", object());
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
        pendingAsks.values().removeIf(ask -> Strings.CS.equals(ask.sessionId(), sessionId));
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
        pendingAsks.clear();
        synchronized (journalLock) {
            ring.clear();
        }
    }

    private static ObjectNode object() {
        return JsonUtils.getMapper().createObjectNode();
    }
}
