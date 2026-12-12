package com.claudecode.runtime.sessionlink;

import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;
import com.claudecode.core.annotation.Explanation;
import com.claudecode.core.message.AssistantContent;
import com.claudecode.core.message.AssistantMessage;
import com.claudecode.core.message.ContentBlock;
import com.claudecode.core.message.Message;
import com.claudecode.core.message.MessageConstants;
import com.claudecode.core.message.MessageContent;
import com.claudecode.core.message.ProgressMessage;
import com.claudecode.core.message.SDKMessage;
import com.claudecode.core.message.TextBlock;
import com.claudecode.core.message.ThinkingBlock;
import com.claudecode.core.message.ToolResultBlock;
import com.claudecode.core.message.UserMessage;
import com.claudecode.core.message.ToolUseBlock;
import com.claudecode.core.message.Usage;
import com.claudecode.core.serialization.JsonUtils;
import com.claudecode.runtime.turn.SessionSink;
import com.claudecode.runtime.turn.TurnOutcome;
import com.claudecode.runtime.turn.UserInput;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/** Projects SDK/domain output into Session Link events without terminal rendering. */
@Explanation("Semantic SDKMessage projection for collaboration endpoints")
public final class SessionLinkEventSink implements SessionSink {

    private static final int ACTIVITY_MAX_LEN = 120;

    private final String sessionId;
    private final Consumer<SessionLinkFrame> publisher;
    private final Map<String, String> toolNames = new ConcurrentHashMap<>();
    private final AtomicBoolean terminalEmitted = new AtomicBoolean();
    private final AtomicReference<String> lastPublishedModel = new AtomicReference<>();

    public SessionLinkEventSink(String sessionId, Consumer<SessionLinkFrame> publisher) {
        this.sessionId = sessionId;
        this.publisher = publisher;
    }

    @Override
    public void onTurnStart(UserInput input) {
        terminalEmitted.set(false);
        lastPublishedModel.set(null);
        toolNames.clear();
        ObjectNode payload = object();
        payload.put("display_text", input.displayText());
        payload.put("permission_mode", input.permissionMode());
        payload.put("origin", input.inputOrigin());
        JsonUtils.putIfNotBlank(payload, "model_override", input.modelOverride());
        JsonUtils.putIfNotBlank(payload, "effort_override", input.effortOverride());
        publish("turn.started", payload);
    }

    @Override
    public void onMessage(SDKMessage msg) {
        switch (msg) {
            case SDKMessage.Assistant assistant -> publishAssistant(assistant);
            case SDKMessage.User user -> {
                publishToolResults(user.message().message() == null ? List.of()
                    : user.message().message().blocks());
                publishMidTurnUserInput(user.message());
            }
            case SDKMessage.System system -> {
                ObjectNode payload = object();
                payload.put("content", system.message().content());
                payload.put("synthetic", true);
                payload.putObject("metadata").put("subtype", system.message().subtype());
                publish("output.text", payload);
            }
            case SDKMessage.StreamRequestStart start -> publishRequestStart(start);
            case SDKMessage.Result result -> publishResult(result);
            case SDKMessage.Error error -> onError(error.exception(), false);
            case SDKMessage.Progress progress -> publishProgress(progress);
            default -> { /* Raw/control-only messages are not chat output. */ }
        }
    }

    /**
     * A prompt drained into the already-running turn starts no turn of its own,
     * and cc-connect only learns about a person's prompt from {@code turn.started}
     * — so without this projection a mid-turn insertion stays invisible in every
     * attached IM thread. The origin is deliberately not {@code remote}:
     * cc-connect suppresses its echo only for input the IM endpoint displayed
     * itself, and this row came from a TUI or Web submission.
     */
    private void publishMidTurnUserInput(UserMessage message) {
        if (!MessageConstants.isMidTurnUserInput(message)) return;
        ObjectNode payload = object();
        MessageContent content = message.message();
        payload.put("display_text", content.blocks() == null
            ? content.text() : textOf(content.blocks()));
        payload.put("permission_mode",
            message.permissionMode() == null ? "" : message.permissionMode());
        payload.put("origin", "web");
        publish("turn.started", payload);
    }

    private void publishProgress(SDKMessage.Progress progress) {
        ProgressMessage message = progress.message();
        if (message == null || message.data() == null) return;
        ProgressMessage.ProgressData data = message.data();
        ObjectNode payload = object();
        if (message.toolUseId() != null) payload.put("tool_use_id", message.toolUseId());
        payload.put("kind", data.type() == null ? "" : data.type());
        if (data.agentId() != null) payload.put("agent_id", data.agentId());
        if (data.prompt() != null) payload.put("prompt", data.prompt());
        if (data.progress() != null) payload.put("progress", data.progress());
        if (data.progressMessage() != null) payload.put("message", data.progressMessage());
        if (data.message() != null) {
            String text = activityText(data.message());
            if (text != null) payload.put("content", text);
        }
        if (data.output() != null && !payload.has("content")) {
            payload.put("content", data.output());
        }
        publish("tool.progress", payload);
    }

    private static String activityText(Message message) {
        if (message instanceof AssistantMessage assistant) return assistantActivity(assistant);
        if (!(message instanceof UserMessage user) || user.message() == null) return null;
        if (user.message().text() != null) return user.message().text();
        if (user.message().blocks() == null) return null;
        StringBuilder body = new StringBuilder();
        for (ContentBlock block : user.message().blocks()) {
            if (block instanceof TextBlock(String value)) body.append(value);
        }
        return body.isEmpty() ? null : body.toString();
    }

    private static String assistantActivity(AssistantMessage assistant) {
        AssistantContent content = assistant.message();
        if (content == null || content.content() == null) return null;
        StringBuilder prose = new StringBuilder();
        for (ContentBlock block : content.content()) {
            if (block instanceof ToolUseBlock tool) {
                String name = tool.name() == null ? "Tool" : tool.name();
                String summary = argsSummary(tool.input());
                return summary.isEmpty() ? name : name + "(" + summary + ")";
            }
            if (block instanceof TextBlock(String value)) prose.append(value);
        }
        return prose.isEmpty() ? null : prose.toString();
    }

    private static String argsSummary(JsonNode input) {
        if (input == null || !input.isObject()) return "";
        for (var field : input.properties()) {
            JsonNode value = field.getValue();
            if (value != null && value.isTextual()) {
                String text = value.asText().replace('\n', ' ').strip();
                if (!text.isEmpty()) {
                    return text.length() <= ACTIVITY_MAX_LEN
                        ? text : text.substring(0, ACTIVITY_MAX_LEN) + "…";
                }
            }
        }
        return "";
    }

    @Override
    public void onError(Throwable error, boolean userCancel) {
        if (userCancel) return;
        ObjectNode payload = object();
        payload.put("message", error == null ? "session turn failed" : error.getMessage());
        publish("session.error", payload);
    }

    @Override
    public void onTurnComplete(TurnOutcome outcome) {
        lastPublishedModel.set(null);
        if (!terminalEmitted.compareAndSet(false, true)) return;
        ObjectNode payload = object();
        payload.put("content", "");
        payload.put("done", true);
        payload.putObject("metadata")
            .put("fallback", true)
            .put("elapsed_ms", outcome.elapsedMs())
            .put("user_cancel", outcome.userCancel())
            .put("permission_rejected", outcome.permissionRejected());
        publish("turn.completed", payload);
    }

    @Override
    public void onIdle() {
        lastPublishedModel.set(null);
        publish("session.idle", object());
    }

    /**
     * {@code QueryLoop} emits {@link SDKMessage.StreamRequestStart} before every LLM request
     * iteration inside a turn, whereas {@code cc-connect} treats every {@code turn.model} frame as
     * a model announcement for unsolicited turns (posting a chat message in legacy progress mode).
     * Emit {@code turn.model} only on the first non-blank model of a turn or when the model
     * changes; emit {@code turn.request} on subsequent same-model iterations so {@code MirrorHub}
     * still observes live {@code message_count} updates while {@code cc-connect} ignores the
     * unknown event cleanly.
     */
    private void publishRequestStart(SDKMessage.StreamRequestStart start) {
        String model = StringUtils.trimToNull(start.model());
        ObjectNode payload = object();
        payload.put("message_count", start.messageCount());
        if (model == null) {
            publish("turn.request", payload);
            return;
        }
        String previous = lastPublishedModel.getAndSet(model);
        if (Strings.CS.equals(previous, model)) {
            publish("turn.request", payload);
            return;
        }
        payload.put("model", model);
        publish("turn.model", payload);
    }

    private void publishAssistant(SDKMessage.Assistant assistant) {
        if (assistant.message() == null || assistant.message().message() == null) return;
        List<ContentBlock> blocks = assistant.message().message().content();
        if (blocks == null) return;
        String stepId = stepId(assistant.message());
        for (ContentBlock block : blocks) {
            switch (block) {
                case TextBlock text -> {
                    ObjectNode payload = object();
                    payload.put("content", text.text());
                    payload.put("synthetic", false);
                    putStepId(payload, stepId);
                    publish("output.text", payload);
                }
                case ThinkingBlock thinking -> {
                    ObjectNode payload = object();
                    payload.put("content", thinking.thinking());
                    // No step id here: the Go client's outputThinkingPayload declares only
                    // `content`, and it decodes with DisallowUnknownFields — an extra field
                    // tears down the whole Session Link, not just this event.
                    publish("output.thinking", payload);
                }
                case ToolUseBlock tool -> {
                    if (tool.id() != null) toolNames.put(tool.id(), tool.name());
                    ObjectNode payload = object();
                    payload.put("name", tool.name());
                    if (tool.input() != null) {
                        payload.put("input", tool.input().toString());
                        payload.set("input_raw", tool.input());
                    }
                    // toolStartedPayload is closed as well (no metadata map), and cc-connect
                    // correlates a result with its call by name rather than by id.
                    publish("tool.started", payload);
                }
                default -> { /* Unsupported rich blocks stay in the local renderer. */ }
            }
        }
    }

    private static String stepId(AssistantMessage message) {
        if (StringUtils.isNotBlank(message.uuid())) return message.uuid();
        AssistantContent envelope = message.message();
        return envelope == null || StringUtils.isBlank(envelope.id()) ? null : envelope.id();
    }

    private static void putStepId(ObjectNode payload, String stepId) {
        if (stepId != null) payload.putObject("metadata").put("message_id", stepId);
    }

    private void publishToolResults(List<ContentBlock> blocks) {
        if (blocks == null) return;
        for (ContentBlock block : blocks) {
            if (!(block instanceof ToolResultBlock result)) continue;
            ObjectNode payload = object();
            // The id only resolves the tool name locally: toolCompletedPayload declares no
            // tool_use_id, and cc-connect matches the result to its call by name.
            payload.put("name", toolNames.getOrDefault(result.toolUseId(), "Tool"));
            payload.put("result", textOf(result.content()));
            payload.put("status", result.isError() ? "failed" : "completed");
            payload.put("success", !result.isError());
            publish("tool.completed", payload);
        }
    }

    private void publishResult(SDKMessage.Result result) {
        lastPublishedModel.set(null);
        if (!terminalEmitted.compareAndSet(false, true)) return;
        Usage usage = result.totalUsage() == null ? Usage.EMPTY : result.totalUsage();
        ObjectNode payload = object();
        payload.put("content", result.resultText());
        payload.put("done", true);
        payload.put("input_tokens", usage.inputTokens());
        payload.put("output_tokens", usage.outputTokens());
        payload.put("cache_creation_input_tokens", usage.cacheCreationInputTokens());
        payload.put("cache_read_input_tokens", usage.cacheReadInputTokens());
        payload.putObject("metadata")
            .put("result_type", result.resultType())
            .put("is_error", result.isError())
            .put("stop_reason", result.stopReason())
            .put("elapsed_ms", Math.max(0L, result.durationMs()));
        publish("turn.completed", payload);
    }

    private void publish(String name, JsonNode payload) {
        publisher.accept(SessionLinkFrame.event(name, sessionId, payload));
    }

    private static ObjectNode object() {
        return JsonUtils.getMapper().createObjectNode();
    }

    private static String textOf(List<ContentBlock> blocks) {
        if (blocks == null || blocks.isEmpty()) return "";
        StringBuilder result = new StringBuilder();
        for (ContentBlock block : blocks) {
            if (block instanceof TextBlock(var text)) result.append(text);
        }
        return result.toString();
    }
}
