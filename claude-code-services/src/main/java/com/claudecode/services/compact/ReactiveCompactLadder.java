package com.claudecode.services.compact;

import com.claudecode.core.engine.MessageCompactor.ReactiveCompactContext;
import com.claudecode.core.feature.CompactFeatureGate;
import com.claudecode.core.message.AssistantMessage;
import com.claudecode.core.message.ContentBlock;
import com.claudecode.core.message.Message;
import com.claudecode.core.message.MessageConstants;
import com.claudecode.core.message.MessageFactory;
import com.claudecode.core.message.ProgressMessage;
import com.claudecode.core.message.TokenEstimator;
import com.claudecode.core.message.ToolResultBlock;
import com.claudecode.core.message.UserMessage;
import java.util.ArrayList;
import java.util.List;
import java.util.function.ToLongFunction;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;

/**
 * Reactive-compact split ladder ported from the 2.1.311 bundle ({@code Tbe}/{@code Xen}): decides
 * how many trailing API rounds stay verbatim, seeds that split from the provider's
 * prompt-too-long counts, retries with head truncation as a last resort, and re-asks once when the
 * reply has no {@code <summary>} block.
 *
 * <p>Deliberately omitted: the {@code wZo} summary-after-refusal split (gated by
 * {@code tengu_clever_garden}, default off) and the credits-boundary step ({@code dZo}, no credits
 * concept in this client).
 */
final class ReactiveCompactLadder {

    static final String RETRY_MARKER = "[earlier conversation truncated for compaction retry]";
    static final int MAX_HEAD_TRUNCATIONS = 3;

    private static final long MIN_REAL_USER_TOKENS = 1000;
    private static final long OPENING_ROUND_RESERVE = 20_000 + 5 * 5_000 + 25_000;
    private static final Pattern PTL_TOKEN_COUNTS = Pattern.compile(
        "prompt is too long[^0-9]*(\\d+)\\s*tokens?\\s*>\\s*(\\d+)", Pattern.CASE_INSENSITIVE);

    /** Outcome of one summarization call, already past media-error recovery. */
    record Attempt(CompactSummarizer.SummaryResult response, boolean stripped) {}

    /** Performs one summarization call; supplied by the strategy (media retry lives there). */
    interface Summarize {
        Attempt call(List<Message> messages, boolean stripped);
    }

    record Result(CompactSummarizer.SummaryResult summary, List<Message> messagesToKeep) {}

    private record Backoff(Long tokenGap, int summarizeEnd) {}

    private record LastResort(List<Message> toSummarize, List<Message> toKeep, int headTruncations) {}

    private record Split(List<Message> toSummarize, List<Message> toKeep) {}

    private final TokenEstimator estimator;
    private final ToLongFunction<String> contextWindow;

    ReactiveCompactLadder(TokenEstimator estimator, ToLongFunction<String> contextWindow) {
        this.estimator = estimator;
        this.contextWindow = contextWindow;
    }

    Result run(List<Message> messages, String compactPrompt, String model,
               ReactiveCompactContext context, Summarize summarize) {
        ReactiveCompactContext hints = context != null ? context : ReactiveCompactContext.EMPTY;
        List<Message> projected = MessageConstants.getMessagesAfterCompactBoundary(messages).stream()
            .filter(message -> !(message instanceof ProgressMessage))
            .toList();
        List<List<Message>> groups = MessageGrouping.groupByApiRound(projected);
        int w = groups.size();
        if (w < 2) {
            throw new CompactException("Not enough API-round groups for reactive compact");
        }

        boolean allowFallback = CompactFeatureGate.hiddenFrog();
        long[] estimates = new long[w];
        for (int i = 0; i < w; i++) estimates[i] = estimator.estimateTokenCount(groups.get(i));

        int keepRounds = 1;
        Long gap = hints.promptTooLongGap();
        if (gap != null && hints.promptTooLongActual() != null && w > 3) {
            keepRounds = seededKeepRounds(estimates, w, gap, hints, compactPrompt);
        }

        boolean openingAlone = false;
        Long openingGap = null;
        Long strippedOpeningGap = null;
        Backoff backoff = null;
        LastResort lastResort = null;
        boolean stripped = false;
        int attempts = 0;
        long window = contextWindow.applyAsLong(model);

        while (true) {
            List<Message> toSummarize;
            List<Message> toKeep;
            int end = Math.max(0, w - keepRounds);
            if (lastResort != null) {
                toSummarize = lastResort.toSummarize();
                toKeep = lastResort.toKeep();
            } else {
                toSummarize = flatten(groups, 0, end);
                toKeep = flatten(groups, end, w);
                boolean hasAssistant = toSummarize.stream().anyMatch(AssistantMessage.class::isInstance);
                if (!hasAssistant && !(openingAlone && end == 1)) {
                    if (!allowFallback) {
                        throw attempts == 0
                            ? new CompactException("Not enough completed API rounds for reactive compact")
                            : new CompactException("Reactive compact exhausted all API-round groups");
                    }
                    Split split = splitAfterLastRound(flatten(groups, 0, w));
                    long keepTokens = estimator.estimateTokenCount(split.toKeep());
                    List<Long> candidates = new ArrayList<>();
                    if (backoff != null && backoff.tokenGap() != null) {
                        candidates.add(backoff.tokenGap() + sum(estimates, backoff.summarizeEnd(), w));
                    }
                    if (gap != null) candidates.add(gap);
                    if (openingGap != null) candidates.add(openingGap + keepTokens);
                    if (strippedOpeningGap != null) candidates.add(strippedOpeningGap + sum(estimates, 1, w));
                    long needed = candidates.isEmpty() ? 0 : Math.max(0, max(candidates) - keepTokens);
                    boolean gapKnown = needed > 0;
                    boolean haveFallbackGap = gapKnown || backoff != null;
                    if (gapKnown && end == 1 && !openingAlone
                            && openingRoundFits(groups, window, max(candidates))) {
                        openingAlone = true;
                        continue;
                    }
                    List<Message> truncated = !haveFallbackGap
                        ? requireSubstantive(split.toSummarize(), List.of())
                        : requireSubstantive(
                            truncateHead(split.toSummarize(), gapKnown ? needed : null, stripped),
                            split.toKeep());
                    if (truncated == null) {
                        throw attempts == 0
                            ? new CompactException("Not enough completed API rounds for reactive compact")
                            : new CompactException("Reactive compact exhausted all API-round groups");
                    }
                    lastResort = new LastResort(truncated, split.toKeep(), gapKnown ? 0 : 1);
                    toSummarize = truncated;
                    toKeep = split.toKeep();
                }
            }

            List<Message> payload = stripped
                ? DefaultManualCompactStrategy.stripImagesFromMessages(toSummarize) : toSummarize;
            Attempt attempt = summarize.call(payload, stripped);
            attempts++;
            stripped = stripped || attempt.stripped();
            CompactSummarizer.SummaryResult response = attempt.response();
            if (StringUtils.isBlank(response.text())) {
                throw new CompactException("summarization produced empty response", response.usage());
            }
            if (!Strings.CS.startsWith(response.text(), CompactService.PROMPT_TOO_LONG_MARKER)) {
                if (!CompactService.containsSummarySection(response.text())
                        && CompactFeatureGate.dapperFountain()) {
                    Attempt second = summarize.call(payload, stripped);
                    attempts++;
                    stripped = stripped || second.stripped();
                    if (second.response().text() != null
                            && !Strings.CS.startsWith(second.response().text(),
                                CompactService.PROMPT_TOO_LONG_MARKER)) {
                        response = second.response();
                    }
                }
                if (Strings.CS.startsWith(response.text(), CompactService.PROMPT_TOO_LONG_MARKER)) {
                    throw new CompactException(CompactService.ERROR_MESSAGE_PROMPT_TOO_LONG);
                }
                return new Result(response, toKeep);
            }

            Long tokenGap = parseGap(response.text());
            if (lastResort != null) {
                if (!openingAlone && lastResort.headTruncations() == 0 && tokenGap != null
                        && openingRoundFits(groups, window,
                            tokenGap + estimator.estimateTokenCount(lastResort.toKeep()))) {
                    openingAlone = true;
                    openingGap = tokenGap;
                    lastResort = null;
                    keepRounds = w - 1;
                    continue;
                }
                if (lastResort.headTruncations() >= MAX_HEAD_TRUNCATIONS) {
                    throw new CompactException("Reactive compact exhausted all API-round groups");
                }
                List<Message> next = requireSubstantive(
                    truncateHead(lastResort.toSummarize(), tokenGap, stripped), lastResort.toKeep());
                if (next == null) {
                    throw new CompactException("Reactive compact exhausted all API-round groups");
                }
                lastResort = new LastResort(next, lastResort.toKeep(), lastResort.headTruncations() + 1);
                continue;
            }

            int summarizeEnd = Math.max(0, w - keepRounds);
            if (openingAlone) {
                strippedOpeningGap = tokenGap;
            } else {
                backoff = new Backoff(tokenGap, summarizeEnd);
            }
            keepRounds += tokenGap == null
                ? 1 : stepsToCover(estimates, summarizeEnd, tokenGap);
        }
    }

    /** Drops enough leading API rounds to cover {@code tokenGap} (20% when unknown). */
    List<Message> truncateHead(List<Message> messages, Long tokenGap, boolean stripped) {
        List<Message> input = messages;
        if (!input.isEmpty() && input.getFirst() instanceof UserMessage user && user.isMeta()
                && user.message() != null && Strings.CS.equals(RETRY_MARKER, user.message().text())) {
            input = input.subList(1, input.size());
        }
        List<List<Message>> groups = MessageGrouping.groupByApiRound(input);
        if (groups.size() < 2) return null;
        int drop;
        if (tokenGap != null) {
            long accumulated = 0;
            drop = 0;
            for (List<Message> group : groups) {
                accumulated += estimator.estimateTokenCount(stripped ? DefaultManualCompactStrategy.stripImagesFromMessages(group) : group);
                drop++;
                if (accumulated >= tokenGap) break;
            }
        } else {
            drop = Math.max(1, Math.floorDiv(groups.size() * 2, 10));
        }
        drop = Math.min(drop, groups.size() - 1);
        List<Message> result = new ArrayList<>();
        for (int i = drop; i < groups.size(); i++) result.addAll(groups.get(i));
        if (!result.isEmpty() && result.getFirst() instanceof AssistantMessage) {
            result.addFirst(MessageFactory.createUserMessage(RETRY_MARKER, true));
        }
        return result;
    }

    static Long parseGap(String text) {
        if (text == null) return null;
        Matcher matcher = PTL_TOKEN_COUNTS.matcher(text);
        if (!matcher.find()) return null;
        try {
            long gap = Long.parseLong(matcher.group(1)) - Long.parseLong(matcher.group(2));
            return gap > 0 ? gap : null;
        } catch (NumberFormatException _) {
            return null;
        }
    }

    private int seededKeepRounds(long[] estimates, int w, long gap, ReactiveCompactContext hints,
                                 String compactPrompt) {
        long total = 0;
        for (long estimate : estimates) total += estimate;
        long systemTokens = estimator.estimateTokenCount(hints.systemPrompt());
        double ratio = total > 0
            ? Math.max(1, (double) (hints.promptTooLongActual() - systemTokens) / total) : 1;
        long promptTokens = estimator.estimateTokenCount(compactPrompt);
        double needed = gap / ratio + promptTokens - estimates[w - 1];
        if (needed <= 0) return 1;
        return 1 + stepsToCover(estimates, w - 1, (long) Math.ceil(needed));
    }

    /** {@code L3e}: groups to move into the kept tail, walking back from {@code end} until covered. */
    static int stepsToCover(long[] estimates, int end, long target) {
        long accumulated = 0;
        int steps = 0;
        for (int i = end - 1; i >= 0; i--) {
            accumulated += estimates[i];
            steps++;
            if (accumulated >= target) break;
        }
        return steps >= end - 1 ? Math.max(1, end / 2) : steps;
    }

    private boolean openingRoundFits(List<List<Message>> groups, long window, long needed) {
        if (!hasSubstance(groups.getFirst())) return false;
        return window - (long) Math.ceil(window / 10.0) >= needed + OPENING_ROUND_RESERVE;
    }

    private List<Message> requireSubstantive(List<Message> summarize, List<Message> keep) {
        if (summarize == null) return null;
        List<Message> all = new ArrayList<>(summarize);
        all.addAll(keep);
        return hasSubstance(all) ? summarize : null;
    }

    private boolean hasSubstance(List<Message> messages) {
        long userTokens = 0;
        for (Message message : messages) {
            if (isApiAssistant(message)) return true;
            if (isRealUser(message)) {
                userTokens += estimator.estimateTokenCount(List.of(message));
            }
        }
        return userTokens >= MIN_REAL_USER_TOKENS;
    }

    private static Split splitAfterLastRound(List<Message> all) {
        int index = 0;
        for (int i = all.size() - 1; i >= 0; i--) {
            Message message = all.get(i);
            if (isApiAssistant(message) || isToolResultCarrier(message)) {
                index = i + 1;
                break;
            }
        }
        return new Split(new ArrayList<>(all.subList(0, index)),
            new ArrayList<>(all.subList(index, all.size())));
    }

    private static boolean isApiAssistant(Message message) {
        return message instanceof AssistantMessage assistant
            && !assistant.isApiErrorMessage() && !Boolean.TRUE.equals(assistant.isVirtual());
    }

    private static boolean isToolResultCarrier(Message message) {
        if (!(message instanceof UserMessage user) || Boolean.TRUE.equals(user.isVirtual())
                || user.message() == null || user.message().blocks() == null) {
            return false;
        }
        for (ContentBlock block : user.message().blocks()) {
            if (block instanceof ToolResultBlock) return true;
        }
        return false;
    }

    private static boolean isRealUser(Message message) {
        return message instanceof UserMessage user && !user.isMeta()
            && !Boolean.TRUE.equals(user.isVirtual()) && !user.isCompactSummary()
            && !isToolResultCarrier(message);
    }

    private static List<Message> flatten(List<List<Message>> groups, int from, int to) {
        List<Message> out = new ArrayList<>();
        for (int i = from; i < to; i++) out.addAll(groups.get(i));
        return out;
    }

    private static long sum(long[] values, int from, int to) {
        long total = 0;
        for (int i = from; i < to && i < values.length; i++) total += values[i];
        return total;
    }

    private static long max(List<Long> values) {
        long best = Long.MIN_VALUE;
        for (long value : values) best = Math.max(best, value);
        return best;
    }
}
