package com.claudecode.services.agent;

import com.claudecode.core.annotation.CacheTier;
import com.claudecode.core.engine.AbortController;
import com.claudecode.core.engine.ForkFallbackRetry;
import com.claudecode.core.engine.SessionCostState;
import com.claudecode.core.engine.StreamingClient;
import com.claudecode.core.message.AssistantMessage;
import com.claudecode.core.message.HumanTurns;
import com.claudecode.core.message.Message;
import com.claudecode.core.message.MessageConstants;
import com.claudecode.core.message.SystemMessage;
import com.claudecode.core.message.UserMessage;
import com.claudecode.runtime.query.QuerySession;
import com.claudecode.services.config.RuntimeSettings;
import org.apache.commons.lang3.Strings;
import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** Shared recap generation for the away summary and {@code /recap}. */
public class AwaySummaryService {

    private static final Logger log = LoggerFactory.getLogger(AwaySummaryService.class);

    static final String RECAP_PROMPT =
        "The user stepped away and is coming back. Recap in under 40 words, "
        + "1-2 plain sentences, no markdown. Lead with the overall goal and "
        + "current task, then the one next action. Skip root-cause narrative, "
        + "fix internals, secondary to-dos, and em-dash tangents.";

    static final int RECAP_CHAR_CAP = 400;

    static final int MIN_USER_MESSAGES = 3;

    static final int MIN_NEW_USER_MESSAGES = 2;

    /** Suffix appended to the first few recaps (). */
    static final String DISABLE_HINT = " (disable recaps in /config)";

    /** How many recaps carry the disable hint (236 counter limit). */
    static final int DISABLE_HINT_COUNT = 3;

    /** /{@code forkLabel} for the recap fork. */
    static final String QUERY_SOURCE = "away_summary";

    private final StreamingClient streamingClient;
    private final Supplier<QuerySession> engineSupplier;

    /**
     * @param streamingClient transport used to run the recap fork
     * @param engineSupplier  late-bound because the away-summary service is
     *                        constructed alongside, not after, its engine
     */
    public AwaySummaryService(StreamingClient streamingClient,
                              Supplier<QuerySession> engineSupplier) {
        this.streamingClient = Objects.requireNonNull(streamingClient, "streamingClient");
        this.engineSupplier = Objects.requireNonNull(engineSupplier, "engineSupplier");
    }

    /** The terminal state of a recap attempt —'s result kinds. */
    public enum Kind {
        /** A recap was produced. */
        OK,
        /** No fork parameters and nothing worth recapping (). */
        NO_TURN,
        /** Generation could not complete (API error or internal failure). */
        FAILED,
        /** The caller's abort signal fired before a recap was read (). */
        ABORTED
    }

    /**
     * @param kind terminal state
     * @param text recap text when {@link Kind#OK}, otherwise {@code null}
     */
    public record RecapResult(Kind kind, String text) {

        static RecapResult ok(String text) {
            return new RecapResult(Kind.OK, text);
        }

        static RecapResult noTurn() {
            return new RecapResult(Kind.NO_TURN, null);
        }

        static RecapResult failed() {
            return new RecapResult(Kind.FAILED, null);
        }

        static RecapResult aborted() {
            return new RecapResult(Kind.ABORTED, null);
        }
    }

    /** Whether the feature is enabled via {@code settings.awaySummaryEnabled}. */
    public boolean isEnabled() {
        return RuntimeSettings.loadAwaySummaryEnabled();
    }

    /**
     * Generates a recap, mirroring: fork the main loop's
     * cache-safe parameters with {@link #RECAP_PROMPT} appended as a final user
     * turn, then read that turn as assistant text.
     */
    @CacheTier(CacheTier.Tier.FORKED_PREFIX)
    public RecapResult synthesizeRecap(List<Message> messages, AbortController abort) {
        Objects.requireNonNull(abort, "abort");
        QuerySession engine = engineSupplier.get();
        if (engine == null) return RecapResult.noTurn();
        if (abort.isAborted()) return RecapResult.aborted();

        StreamingClient.StreamRequest request;
        try {
            request = buildRecapRequest(engine, messages, abort);
        } catch (RuntimeException failure) {
            log.debug("[awaySummary] fork params rebuild failed: {}", failure.toString());
            return RecapResult.failed();
        }
        if (request == null) return RecapResult.noTurn();
        if (abort.isAborted()) return RecapResult.aborted();

        try {
            long startedAt = System.currentTimeMillis();

            AtomicReference<StreamingClient.StreamRequest> attempted =
                new AtomicReference<>(request);
            AtomicReference<Iterator<StreamingClient.StreamingEvent>> attemptedStream =
                new AtomicReference<>();
            ForkedTextStream.Result result = ForkFallbackRetry.call(request, fork -> {
                attempted.set(fork);
                Iterator<StreamingClient.StreamingEvent> stream =
                    streamingClient.createStream(fork);
                attemptedStream.set(stream);
                return ForkedTextStream.consume(stream);
            });
            recordCost(attempted.get(), result, attemptedStream.get(), startedAt);
            if (abort.isAborted()) return RecapResult.aborted();
            if (StringUtils.isBlank(result.text())) {
                if (!result.requestedTools().isEmpty()) {
                    log.debug("[awaySummary] recap turn was spent calling tools: {}",
                        String.join(", ", result.requestedTools()));
                }
                return RecapResult.failed();
            }
            return RecapResult.ok(capRecapText(result.text().strip()));
        } catch (Exception failure) {
            // A cancelled HTTP call surfaces as an exception; it is the
            // user's abort, not a generation failure.
            if (abort.isAborted()) return RecapResult.aborted();

            log.warn("[awaySummary] generation failed: {}", failure.toString());
            return RecapResult.failed();
        }
    }

    /**
     * Recap text for the focus-driven watcher, or {@code null} when there is
     * nothing to show. The watcher draws no distinction between the
     * {@code no-turn} and {@code failed} kinds.
     */
    public String generateAwaySummary(List<Message> messages) {
        RecapResult result = synthesizeRecap(messages, new AbortController());
        return result.kind() == Kind.OK ? result.text() : null;
    }

    private StreamingClient.StreamRequest buildRecapRequest(
            QuerySession engine, List<Message> messages, AbortController abort) {
        StreamingClient.StreamRequest saved = engine.forks().getLastCacheSafeForkRequest();
        if (saved != null) return appendRecapPrompt(saved, abort);
        if (!hasRecappableContent(messages)) return null;
        StreamingClient.StreamRequest rebuilt = engine.forks().buildCacheSharingRequest(
            stripUnfinishedTurn(messages), RECAP_PROMPT, QUERY_SOURCE);
        return rebuilt == null ? null : rebuilt.withAbortController(abort);
    }

    private static StreamingClient.StreamRequest appendRecapPrompt(
            StreamingClient.StreamRequest parent, AbortController abort) {
        List<StreamingClient.StreamRequest.RequestMessage> messages =
            new ArrayList<>(parent.messages());
        messages.add(new StreamingClient.StreamRequest.RequestMessage("user", RECAP_PROMPT));
        return parent.asFork(messages, QUERY_SOURCE, abort);
    }

    /**
     * 's gate: a rebuild is only worth issuing when the
     * conversation holds something summarizable — a real assistant reply, a
     * compact summary, or a turn the user actually typed. Expressed with the
     * shared predicates rather than a second copy of the synthetic/tag lists:
     * {@link MessageConstants#isSyntheticMessage} ≙, and
     * {@link HumanTurns#isTypedTurn} ≙ combined with
     * {@code !kHe(...)}.
     */
    public static boolean hasRecappableContent(List<Message> messages) {
        if (messages == null || messages.isEmpty()) return false;
        for (Message message : messages) {
            switch (message) {
                case AssistantMessage assistant -> {
                    if (!assistant.isApiErrorMessage()
                            && !MessageConstants.isSyntheticMessage(assistant)) {
                        return true;
                    }
                }
                case UserMessage user -> {
                    if (user.isCompactSummary() || HumanTurns.isTypedTurn(user)) return true;
                }
                default -> { /* progress/attachment/system rows carry no recap material */ }
            }
        }
        return false;
    }

    private static List<Message> stripUnfinishedTurn(List<Message> messages) {
        if (messages.isEmpty()) return messages;
        return messages.getLast() instanceof AssistantMessage assistant
            && assistant.message() != null
            && assistant.message().stopReason() == null
            ? messages.subList(0, messages.size() - 1)
            : messages;
    }

    private static void recordCost(
            StreamingClient.StreamRequest request, ForkedTextStream.Result result,
            Iterator<StreamingClient.StreamingEvent> stream, long startedAt) {
        long completedAt = System.currentTimeMillis();
        long finalAttemptStartMs =
            stream instanceof StreamingClient.TimedStreamingIterator timed
                && timed.lastAttemptStartMs() > 0L
                    ? timed.lastAttemptStartMs() : startedAt;
        SessionCostState.get().recordApiRequest(
            StringUtils.defaultIfBlank(result.model(), request.model()),
            result.usage(),
            Math.max(0L, completedAt - startedAt),
            Math.max(0L, completedAt - finalAttemptStartMs));
    }

    /**
     * Generates (if enabled and conversation gates pass) and publishes the recap
     * via {@code sink}. Mirrors minus the experiment-only gates.
     */
    public void maybePublishAwaySummary(List<Message> messages, Consumer<String> sink) {
        if (!isEnabled()) return;
        if (!shouldRecap(messages)) return;
        if (lastMessageIsAwaySummary(messages)) return;
        String text = generateAwaySummary(messages);
        if (text != null) sink.accept(text);
    }

    public boolean shouldRecap(List<Message> messages) {
        if (messages == null || messages.isEmpty()) return false;
        int userCount = 0;
        int lastRecapIndex = -1;
        for (int i = 0; i < messages.size(); i++) {
            Message m = messages.get(i);
            if (isRealUserMessage(m)) userCount++;
            if (isAwaySummary(m)) lastRecapIndex = i;
        }
        if (userCount < MIN_USER_MESSAGES) return false;
        if (lastRecapIndex == -1) return true;
        int newUserCount = 0;
        for (int i = lastRecapIndex + 1; i < messages.size(); i++) {
            if (isRealUserMessage(messages.get(i))) newUserCount++;
        }
        return newUserCount >= MIN_NEW_USER_MESSAGES;
    }

    public boolean lastMessageIsAwaySummary(List<Message> messages) {
        if (messages == null || messages.isEmpty()) return false;
        return isAwaySummary(messages.getLast());
    }

    private static boolean isAwaySummary(Message m) {
        return m instanceof SystemMessage sys && Strings.CS.equals("away_summary", sys.subtype());
    }

    static boolean isRealUserMessage(Message m) {
        return m instanceof UserMessage um && !um.isMeta() && !um.isCompactSummary();
    }

    static String capRecapText(String text) {
        if (text.length() <= RECAP_CHAR_CAP) return text;
        String head = text.substring(0, RECAP_CHAR_CAP - 1);
        int boundary = lastWordBoundary(head);
        String candidate = boundary == -1 ? "" : head.substring(0, boundary).stripTrailing();
        String trimmed = head.stripTrailing();
        return (candidate.length() > RECAP_CHAR_CAP / 2 ? candidate : trimmed) + "…";
    }

    private static int lastWordBoundary(String head) {
        for (int i = head.length() - 1; i > 0; i--) {
            if (Character.isWhitespace(head.charAt(i))) return i;
        }
        return -1;
    }

    /** 236 appends the disable hint to the first {@link #DISABLE_HINT_COUNT} recaps. */
    public static String withDisableHint(String text, int publishedCount) {
        return publishedCount < DISABLE_HINT_COUNT ? text + DISABLE_HINT : text;
    }
}
