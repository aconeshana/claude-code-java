package com.claudecode.gateway;

import static com.claudecode.gateway.GatewayResponses.errorBody;
import static com.claudecode.gateway.GatewayResponses.respondJson;

import com.claudecode.core.annotation.Explanation;
import com.claudecode.core.message.AssistantContent;
import com.claudecode.core.message.AssistantMessage;
import com.claudecode.core.message.CompactMetadata;
import com.claudecode.core.message.ContentBlock;
import com.claudecode.core.message.ImageBlock;
import com.claudecode.core.message.Message;
import com.claudecode.core.message.MessageConstants;
import com.claudecode.core.message.MessageContent;
import com.claudecode.core.message.SummarizeMetadata;
import com.claudecode.core.message.SystemMessage;
import com.claudecode.core.message.TextBlock;
import com.claudecode.core.message.ThinkingBlock;
import com.claudecode.core.message.ToolResultBlock;
import com.claudecode.core.message.ToolUseBlock;
import com.claudecode.core.message.Usage;
import com.claudecode.core.message.UserMessage;
import com.claudecode.core.paste.PastedRefParser;
import com.claudecode.core.serialization.JsonUtils;
import com.claudecode.session.SessionManager;
import com.claudecode.session.SessionStorage;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;
import com.sun.net.httpserver.HttpExchange;

/**
 * {@code GET /api/sessions/{sessionId}/messages}: the authoritative message
 * snapshot of one session.
 */
@Explanation("Snapshot replay endpoint of the alignment model over HTTP")
final class GatewayMessagesSnapshotHandler {

    private static final int MAX_RESULT_CHARS = 20_000;
    private static final String TRUNCATION_MARKER = "\n…[truncated]";

    private record ToolOutcome(ToolResultBlock result, Object toolUseResult) {}

    private final GatewayHeadlessSessions headless;
    private final GatewaySessionMessagesPort messages;

    private final Function<String, OptionalLong> runningSince;

    private final Function<String, Optional<MirrorHub.StreamingDraft>> streaming;

    private final Predicate<String> isLiveSession;
    private final Path configHome;

    GatewayMessagesSnapshotHandler(
            GatewayHeadlessSessions headless, GatewaySessionMessagesPort messages,
            Function<String, OptionalLong> runningSince,
            Function<String, Optional<MirrorHub.StreamingDraft>> streaming) {
        this(headless, messages, runningSince, streaming, headless::isOpen, null);
    }

    GatewayMessagesSnapshotHandler(
            GatewayHeadlessSessions headless, GatewaySessionMessagesPort messages,
            Function<String, OptionalLong> runningSince,
            Function<String, Optional<MirrorHub.StreamingDraft>> streaming,
            Predicate<String> isLiveSession) {
        this(headless, messages, runningSince, streaming, isLiveSession, null);
    }

    GatewayMessagesSnapshotHandler(
            GatewayHeadlessSessions headless, GatewaySessionMessagesPort messages,
            Function<String, OptionalLong> runningSince,
            Function<String, Optional<MirrorHub.StreamingDraft>> streaming,
            Predicate<String> isLiveSession,
            Path configHome) {
        this.headless = Objects.requireNonNull(headless, "headless");
        this.messages = messages == null ? new GatewaySessionMessagesPort() {} : messages;
        this.runningSince = Objects.requireNonNull(runningSince, "runningSince");
        this.streaming = Objects.requireNonNull(streaming, "streaming");
        this.isLiveSession = isLiveSession == null ? headless::isOpen : isLiveSession;
        this.configHome = configHome;
    }

    /** Handles one snapshot exchange; {@code sessionId} from the URL path. */
    void handle(HttpExchange exchange, String sessionId) throws IOException {
        List<Message> rows;
        String openHeadlessId = headless.isOpen(sessionId) ? sessionId : null;
        try {
            rows = messages.messages(sessionId, openHeadlessId).orElse(null);
        } catch (RuntimeException _) {
            rows = null;
        }
        if (rows == null && configHome != null) {
            rows = loadFromDiskTranscript(sessionId);
        }
        if (rows == null) {
            if (isLiveSession.test(sessionId)) {
                rows = List.of();
            } else {
                respondJson(exchange, 404, errorBody("not_found",
                    "unknown session: " + sessionId));
                return;
            }
        }
        OptionalLong startedAt = runningSince.apply(sessionId);
        ObjectNode body = snapshot(sessionId, rows, true, startedAt.isPresent());
        startedAt.ifPresent(started -> body.put("running_since", started));
        streaming.apply(sessionId).ifPresent(draft -> {
            ObjectNode node = body.putObject("streaming");
            node.put("kind", draft.kind());
            node.put("content", draft.content());
        });
        respondJson(exchange, 200, body);
    }

    private List<Message> loadFromDiskTranscript(String sessionId) {
        try {
            SessionManager mgr = new SessionManager(configHome, ".");
            Path file = mgr.findSessionFile(sessionId).orElse(null);
            if (file == null || !Files.isRegularFile(file)) {
                return null;
            }
            return new SessionStorage().readMessages(file);
        } catch (RuntimeException _) {
            return null;
        }
    }

    /**
     * Handles one sub-agent transcript exchange; both ids come from the URL
     * path. A sub-agent's rows are projected through the same wire shape as
     * the parent snapshot, so a client renders them with its ordinary row
     * renderer.
     */
    void handleAgent(HttpExchange exchange, String sessionId, String agentId) throws IOException {
        handleAgent(exchange, sessionId, agentId, false);
    }

    void handleAgent(HttpExchange exchange, String sessionId, String agentId, boolean running)
            throws IOException {
        List<Message> rows;
        try {
            rows = messages.agentMessages(sessionId, agentId).orElse(null);
        } catch (RuntimeException _) {
            rows = null;
        }
        if (rows == null) {
            respondJson(exchange, 404, errorBody("not_found",
                "unknown agent: " + agentId + " in session " + sessionId));
            return;
        }
        ObjectNode body = snapshot(sessionId, rows, false, running);
        body.put("agent_id", agentId);
        body.put("running", running);
        respondJson(exchange, 200, body);
    }

    /**
     * Projects the message list into the snapshot shape.
     *
     * @param numbered whether rows carry turn numbering; true for a session's
     *        own conversation, false for a sub-agent's transcript (see
     *        {@link #handleAgent})
     */
    private static ObjectNode snapshot(
            String sessionId, List<Message> rows, boolean numbered, boolean running) {
        // Tool results pair with their tool_use entries by id; collect them
        // in one pass so each assistant message can look them up.
        Map<String, ToolOutcome> resultsByUseId = collectToolOutcomes(rows);
        long totalTurns = 0;
        if (numbered) {
            for (Message row : rows) {
                if (row instanceof UserMessage user && opensTurn(user)) totalTurns += 1;
            }
        }

        ObjectNode body = JsonUtils.getMapper().createObjectNode();
        body.put("session_id", sessionId);
        ArrayNode messagesNode = body.putArray("messages");

        long openTurn = 0;
        for (Message row : rows) {
            if (row instanceof AssistantMessage assistant) {
                boolean allowPending = running && (!numbered || openTurn == totalTurns);
                messagesNode.add(assistantEntry(assistant, resultsByUseId,
                    numbered ? openTurn : 0, allowPending));
            } else if (row instanceof UserMessage user) {
                if (isInterruptionMessage(user)) {
                    applyInterruptionMarker(messagesNode, user, numbered ? openTurn : 0);
                } else {
                    if (numbered && opensTurn(user)) openTurn += 1;
                    ObjectNode entry = userEntry(user);
                    if (entry != null) messagesNode.add(entry);
                }
            } else if (row instanceof SystemMessage system) {
                ObjectNode entry = systemEntry(system);
                if (entry != null) messagesNode.add(entry);
            }
            // progress/attachment/bookkeeping rows stay out of the conversation snapshot.
        }
        return body;
    }

    private static Map<String, ToolOutcome> collectToolOutcomes(List<Message> rows) {
        Map<String, ToolOutcome> resultsByUseId = new HashMap<>();
        for (Message row : rows) {
            if (!(row instanceof UserMessage user) || user.message() == null) continue;
            List<ContentBlock> blocks = user.message().blocks();
            if (blocks == null) continue;
            for (ContentBlock block : blocks) {
                if (block instanceof ToolResultBlock result && result.toolUseId() != null) {
                    resultsByUseId.put(result.toolUseId(),
                        new ToolOutcome(result, user.toolUseResult()));
                }
            }
        }
        return resultsByUseId;
    }

    private static boolean opensTurn(UserMessage user) {
        if (user.isMeta() || user.isCompactSummary() || user.toolUseResult() != null
                || isInterruptionMessage(user)) {
            return false;
        }
        if (user.message() == null || user.message().blocks() == null) return true;
        return user.message().blocks().stream()
            .noneMatch(ToolResultBlock.class::isInstance);
    }

    private static boolean isInterruptionMessage(UserMessage user) {
        if (user == null || user.isMeta() || user.isCompactSummary()) return false;
        MessageContent content = user.message();
        if (content == null) return false;
        String text = content.text();
        if (text == null && content.blocks() != null) {
            StringBuilder body = new StringBuilder();
            for (ContentBlock block : content.blocks()) {
                if (block instanceof ToolResultBlock || block instanceof ImageBlock) {
                    return false;
                }
                if (block instanceof TextBlock(String text1)) {
                    body.append(text1);
                }
            }
            text = body.toString();
        }
        if (text == null) return false;
        String trimmed = text.trim();
        return MessageConstants.INTERRUPT_MESSAGE.equals(trimmed)
            || MessageConstants.INTERRUPT_MESSAGE_FOR_TOOL_USE.equals(trimmed);
    }

    private static void applyInterruptionMarker(
            ArrayNode messagesNode, UserMessage interruptUser, long turn) {
        if (!messagesNode.isEmpty()
                && messagesNode.get(messagesNode.size() - 1) instanceof ObjectNode last
                && !Strings.CS.equals("user", last.path("role").asText())) {
            last.put("stopped", true);
            return;
        }
        ObjectNode entry = JsonUtils.getMapper().createObjectNode();
        if (interruptUser.uuid() != null) entry.put("id", interruptUser.uuid());
        entry.put("role", "assistant");
        entry.put("complete", true);
        entry.put("stopped", true);
        interruptUser.timestamp().map(Instant::toEpochMilli)
            .ifPresent(time -> entry.put("time", time));
        if (turn > 0) entry.put("turn", turn);
        entry.putArray("content");
        messagesNode.add(entry);
    }

    private static ObjectNode assistantEntry(
            AssistantMessage message, Map<String, ToolOutcome> resultsByUseId,
            long turn, boolean allowPending) {
        ObjectNode entry = JsonUtils.getMapper().createObjectNode();
        if (message.uuid() != null) entry.put("id", message.uuid());
        if (message.requestId() != null) entry.put("request_id", message.requestId());
        entry.put("complete", true);
        // Epoch ms for the turn-tail clock label — the same fact the TUI
        // transcript row stamps. Absent on synthetic rows (no durable time).
        message.timestamp().map(Instant::toEpochMilli)
            .ifPresent(time -> entry.put("time", time));
        if (turn > 0) {
            entry.put("turn", turn);
            // The step's provider-reported buckets, raw integers — the same
            // contract the turn.completed frame's delta serves.
            AssistantContent envelope = message.message();
            Usage usage = envelope == null ? null : envelope.usage();
            if (usage != null && hasAnyTokens(usage)) {
                entry.set("turn_usage", turnUsageBody(usage, envelope.model()));
            }
        }
        ArrayNode content = entry.putArray("content");
        AssistantContent envelope = message.message();
        if (envelope == null || envelope.content() == null) return entry;
        for (ContentBlock block : envelope.content()) {
            switch (block) {
                case TextBlock text -> content.add(objectOf(
                    "type", "text", "text", text.text()));
                case ThinkingBlock thinking -> content.add(objectOf(
                    "type", "thinking", "thinking", thinking.thinking()));
                case ToolUseBlock tool -> content.add(toolCallEntry(tool, resultsByUseId, allowPending));
                default -> { /* Rich blocks stay in the local renderer. */ }
            }
        }
        return entry;
    }

    private static boolean hasAnyTokens(Usage usage) {
        return usage.inputTokens() + usage.outputTokens()
            + usage.cacheCreationInputTokens() + usage.cacheReadInputTokens() > 0;
    }

    private static ObjectNode turnUsageBody(Usage usage, String model) {
        ObjectNode node = JsonUtils.getMapper().createObjectNode();
        if (model != null) node.put("model", model);
        node.put("uncached_input_tokens", usage.inputTokens());
        node.put("output_tokens", usage.outputTokens());
        node.put("cache_write_tokens", usage.cacheCreationInputTokens());
        node.put("cache_read_tokens", usage.cacheReadInputTokens());
        node.put("total_tokens", usage.inputTokens() + usage.outputTokens()
            + usage.cacheCreationInputTokens() + usage.cacheReadInputTokens());
        return node;
    }

    private static ObjectNode userEntry(UserMessage message) {
        if (message.isMeta() || Boolean.TRUE.equals(message.isVisibleInTranscriptOnly())
                || isInterruptionMessage(message)) {
            return null;
        }
        if (message.isCompactSummary()) return compactSummaryEntry(message);
        MessageContent content = message.message();
        if (content == null) return null;
        String text = content.text();
        ArrayNode images = JsonUtils.getMapper().createArrayNode();
        if (text == null && content.blocks() != null) {
            StringBuilder body = new StringBuilder();
            for (ContentBlock block : content.blocks()) {
                if (block instanceof TextBlock(String text1)) body.append(text1);
                else if (block instanceof ImageBlock image) addImage(images, image);
            }
            text = body.isEmpty() ? null : body.toString();
        } else if (content.blocks() != null) {
            for (ContentBlock block : content.blocks()) {
                if (block instanceof ImageBlock image) addImage(images, image);
            }
        }

        if (!images.isEmpty()) text = stripImageChipTokens(text);
        if (images.isEmpty() && text != null) {
            String localStdout = firstTagBody(LOCAL_COMMAND_STDOUT_TAG, text);
            if (localStdout != null) {
                if (StringUtils.isBlank(localStdout)) return null;
                return syntheticNoticeEntry(message.uuid(), message.timestamp().orElse(null),
                    localStdout.trim());
            }
            String commandName = firstTagBody(COMMAND_NAME_TAG, text);
            if (commandName != null) {
                String commandArgs = firstTagBody(COMMAND_ARGS_TAG, text);
                text = StringUtils.isBlank(commandArgs)
                    ? commandName.trim()
                    : commandName.trim() + " " + commandArgs.trim();
            }
        }
        if (StringUtils.isBlank(text) && images.isEmpty()) return null;
        ObjectNode entry = JsonUtils.getMapper().createObjectNode();
        if (message.uuid() != null) entry.put("id", message.uuid());
        entry.put("role", "user");
        entry.put("complete", true);
        // Epoch ms for the user row's leading clock label (upstream places
        // the clock before the copy/branch icons on user rows).
        message.timestamp().map(Instant::toEpochMilli)
            .ifPresent(time -> entry.put("time", time));
        if (StringUtils.isNotBlank(text)) entry.put("text", text);
        if (!images.isEmpty()) entry.set("images", images);
        return entry;
    }

    private static final Pattern COMMAND_NAME_TAG = Pattern.compile(
        "<command-name>(.*?)</command-name>", Pattern.DOTALL);
    private static final Pattern COMMAND_ARGS_TAG = Pattern.compile(
        "<command-args>(.*?)</command-args>", Pattern.DOTALL);
    private static final Pattern LOCAL_COMMAND_STDOUT_TAG = Pattern.compile(
        "<local-command-stdout>(.*?)</local-command-stdout>", Pattern.DOTALL);

    private static ObjectNode systemEntry(SystemMessage system) {
        String subtype = system.subtype();
        if (Strings.CS.equals("local_command", subtype)) {
            if (StringUtils.isBlank(system.content())) return null;
            return syntheticNoticeEntry(system.uuid(), system.timestamp().orElse(null),
                system.content());
        }
        if (Strings.CS.equals("compact_boundary", subtype)) {
            String text = formatCompactBoundaryText(system);
            return syntheticNoticeEntry(system.uuid(), system.timestamp().orElse(null), text);
        }
        return null;
    }

    private static String formatCompactBoundaryText(SystemMessage system) {
        String base = StringUtils.defaultIfBlank(system.content(), "Conversation compacted");
        CompactMetadata meta = system.compactMetadata();
        if (meta != null && meta.preTokens() != null && meta.postTokens() != null) {
            return base + " (" + formatTokenCount(meta.preTokens())
                + " \u2192 " + formatTokenCount(meta.postTokens()) + " tokens)";
        }
        return base;
    }

    private static String formatTokenCount(long tokens) {
        if (tokens >= 1_000_000L) {
            return String.format(Locale.ROOT, "%.1fM", tokens / 1_000_000.0);
        }
        if (tokens >= 1_000L) {
            return String.format(Locale.ROOT, "%.1fk", tokens / 1_000.0);
        }
        return Long.toString(tokens);
    }

    private static ObjectNode syntheticNoticeEntry(String uuid, Instant timestamp, String text) {
        ObjectNode entry = JsonUtils.getMapper().createObjectNode();
        if (uuid != null) entry.put("id", uuid);
        entry.put("role", "assistant");
        entry.put("complete", true);
        entry.put("synthetic", true);
        if (timestamp != null) entry.put("time", timestamp.toEpochMilli());
        ArrayNode content = entry.putArray("content");
        content.add(objectOf("type", "text", "text", text));
        return entry;
    }

    /**
     * Returns the first match's group 1, or null when the tag is absent. Unlike {@code
     * XmlTagUtils.extractTag} this does not treat an empty body as absent: {@code
     * <local-command-stdout></local-command-stdout>} is a real signal here (it means the
     * local command produced no output and the row must be hidden), which an empty
     * {@link Optional} could not express.
     */
    private static String firstTagBody(Pattern pattern, String text) {
        Matcher matcher = pattern.matcher(text);
        return matcher.find() ? matcher.group(1) : null;
    }

    private static ObjectNode compactSummaryEntry(UserMessage message) {
        SummarizeMetadata metadata = message.summarizeMetadata();
        StringBuilder text = new StringBuilder(
            metadata == null ? "Compact summary" : "Summarized conversation");
        if (metadata != null) {
            String position = Strings.CS.equals("up_to", metadata.direction())
                ? "up to this point" : "from this point";
            text.append("\nSummarized ").append(metadata.messagesSummarized())
                .append(" messages ").append(position);
            if (StringUtils.isNotBlank(metadata.userContext())) {
                text.append("\nContext: \u201c").append(metadata.userContext()).append('\u201d');
            }
        }
        ObjectNode entry = JsonUtils.getMapper().createObjectNode();
        if (message.uuid() != null) entry.put("id", message.uuid());
        entry.put("role", "user");
        entry.put("complete", true);
        message.timestamp().map(Instant::toEpochMilli)
            .ifPresent(time -> entry.put("time", time));
        entry.put("text", text.toString());
        return entry;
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

    private static void addImage(ArrayNode images, ImageBlock image) {
        JsonNode source = image.source();
        if (source == null) return;
        String data = source.path("data").asText(null);
        if (data == null) return;
        ObjectNode node = images.addObject();
        String mediaType = source.path("media_type").asText(null);
        if (mediaType != null) node.put("media_type", mediaType);
        node.put("data", data);
    }

    private static ObjectNode toolCallEntry(
            ToolUseBlock tool, Map<String, ToolOutcome> resultsByUseId, boolean allowPending) {
        ObjectNode node = JsonUtils.getMapper().createObjectNode();
        node.put("type", "tool_call");
        ObjectNode call = node.putObject("tool");
        call.put("tool_use_id", tool.id());
        call.put("name", tool.name());
        if (tool.input() != null) call.set("args", tool.input());
        ToolOutcome outcome = tool.id() == null ? null : resultsByUseId.get(tool.id());
        if (outcome == null) {
            call.put("status", allowPending ? "pending" : "failed");
            call.put("ready", !allowPending);
            return node;
        }
        call.put("status", outcome.result().isError() ? "failed" : "executed");
        call.put("ready", true);
        call.set("result", projectResult(tool.name(), outcome.result(), outcome.toolUseResult()));
        return node;
    }

    private static ObjectNode projectResult(
            String toolName, ToolResultBlock result, Object toolUseResult) {
        ObjectNode node = JsonUtils.getMapper().createObjectNode();
        node.put("type", resultType(toolName));
        String text = resultText(result);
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
        List<String> locations = toolLocations(toolName, toolUseResult);
        if (!locations.isEmpty()) {
            ArrayNode array = node.putArray("locations");
            locations.forEach(array::add);
        }
        return node;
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

    private static String resultText(ToolResultBlock result) {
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
            default -> "tool_result";
        };
    }

    private static ObjectNode objectOf(String... pairs) {
        ObjectNode node = JsonUtils.getMapper().createObjectNode();
        for (int i = 0; i + 1 < pairs.length; i += 2) {
            node.put(pairs[i], pairs[i + 1]);
        }
        return node;
    }
}
