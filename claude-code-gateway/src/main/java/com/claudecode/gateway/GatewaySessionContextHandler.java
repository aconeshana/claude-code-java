package com.claudecode.gateway;

import static com.claudecode.gateway.GatewayRequests.readRequestJson;
import static com.claudecode.gateway.GatewayRequests.sessionIdOf;
import static com.claudecode.gateway.GatewayRequests.text;
import static com.claudecode.gateway.GatewayResponses.errorBody;
import static com.claudecode.gateway.GatewayResponses.respondJson;

import com.claudecode.core.message.Message;
import com.claudecode.core.message.TokenEstimator;
import com.claudecode.core.metrics.SessionMetricsSnapshot;
import com.claudecode.core.model.ModelContextWindows;
import com.claudecode.core.serialization.JsonUtils;
import com.claudecode.runtime.sessionhost.SessionHostEffortState;
import com.claudecode.runtime.sessionhost.SessionHostModelState;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.util.List;
import java.util.Optional;
import org.apache.commons.lang3.StringUtils;
import com.sun.net.httpserver.HttpExchange;

/**
 * {@code GET/POST /api/session/context}: one session's model selection,
 * context usage, and durable session metrics, feeding the webui composer's
 * model seat, context meter, and stats pills (mirroring dsh's remote
 * session model/context surface).
 *
 * <p>The addressed session arrives as {@code ?session_id=} (GET) or a
 * {@code session_id} body field (POST); a blank id keeps the legacy
 * target — the active TUI session. The selection and mutation halves
 * ride {@link GatewaySessionContextPort}, which the CLI composition root
 * implements against the same /model catalogue and configuration the TUI
 * serves. The usage half is computed here from the port's message list
 * with the exact claude-hud status-line accounting — {@code
 * TokenEstimator.latestFinalizedUsageSnapshot} +
 * {@code contextInputTokens} over {@code ModelContextWindows} — so the
 * meter and the status line can never drift into two computations. The
 * metrics half projects the engine's durable {@code SessionMetricsSnapshot}
 * fold verbatim (raw integers; the client owns display formatting), and
 * both GET and POST attach it — a selection change must not blank the
 * stats pills.
 */
final class GatewaySessionContextHandler {

    private final GatewaySessionContextPort context;
    private final RemoteWorkerPool remoteWorkers;

    GatewaySessionContextHandler(GatewaySessionContextPort context,
            RemoteWorkerPool remoteWorkers) {
        this.context = context;
        this.remoteWorkers = remoteWorkers;
    }

    /** Handles one {@code GET} exchange: selection plus usage in one body. */
    void handleGet(HttpExchange exchange) throws IOException {
        respondJson(exchange, 200, body(sessionIdOf(exchange)));
    }

    /**
     * Handles one {@code POST} exchange: select a model or an effort level. A
     * session hosted by another TUI process is forwarded over its Session Link,
     * so the webui's model seat and the TUI {@code /model} picker edit one
     * selection: the owning process applies it and answers with the state it
     * now reports.
     */
    void handlePost(HttpExchange exchange) throws IOException {
        JsonNode request = readRequestJson(exchange);
        if (request == null) return;
        String sessionId = StringUtils.trimToNull(text(request, "session_id"));
        String model = StringUtils.trimToNull(text(request, "model"));
        String effort = StringUtils.trimToNull(text(request, "effort"));
        if (model != null && effort != null) {
            respondJson(exchange, 400, errorBody("invalid_request",
                "model and effort cannot be changed in one request"));
            return;
        }
        if (sessionId != null && remoteWorkers != null && remoteWorkers.owns(sessionId)) {
            selectRemote(exchange, sessionId, model, effort);
            return;
        }
        GatewaySessionContextPort.SelectionResult result;
        if (model != null) {
            result = context.selectModel(sessionId, model);
        } else if (effort != null) {
            result = context.selectEffort(sessionId, effort);
        } else {
            respondJson(exchange, 400, errorBody("invalid_request",
                "either model or effort is required"));
            return;
        }
        if (!result.accepted()) {
            respondJson(exchange, 400, errorBody("invalid_request",
                StringUtils.defaultIfBlank(result.error(), "selection was rejected")));
            return;
        }
        ObjectNode response = JsonUtils.getMapper().createObjectNode();
        selectionBody(response.putObject("selection"), result.selection());
        Optional<GatewaySessionContextPort.ContextUsage> usage = usage(sessionId);
        if (usage.isPresent()) {
            usageBody(response.putObject("context"), usage.get());
        } else {
            response.putNull("context");
        }
        attachMetrics(response, sessionId);
        respondJson(exchange, 200, response);
    }

    /**
     * One forwarded selection. The worker answers with the state it now
     * reports, so the caller sees the same projection a local selection
     * returns rather than an optimistic echo; a rejection (an unknown model,
     * an unsupported effort level) becomes the caller's 400.
     */
    private void selectRemote(HttpExchange exchange, String sessionId,
            String model, String effort) throws IOException {
        if (remoteWorkers == null) {
            unsupported(exchange);
            return;
        }
        GatewaySessionContextPort.ModelSelection selection;
        GatewaySessionContextPort.EffortSelection effortState;
        try {
            if (model != null) {
                SessionHostModelState state = remoteWorkers.selectModel(sessionId, model).orElse(null);
                if (state == null) {
                    unsupported(exchange);
                    return;
                }
                // The model answer also carries the current effort state, so
                // the response keeps both halves of the selection complete.
                effortState = remoteWorkers.effort(sessionId)
                    .map(GatewaySessionContextHandler::fromRemote).orElse(null);
                selection = fromRemote(state, effortState);
            } else {
                effortState = remoteWorkers.selectEffort(sessionId, effort)
                    .map(GatewaySessionContextHandler::fromRemote).orElse(null);
                if (effortState == null) {
                    unsupported(exchange);
                    return;
                }
                GatewaySessionContextPort.EffortSelection changed = effortState;
                selection = remoteWorkers.model(sessionId)
                    .map(state -> fromRemote(state, changed)).orElse(null);
            }
        } catch (IllegalStateException rejection) {
            respondJson(exchange, 400, errorBody("invalid_request",
                StringUtils.defaultIfBlank(rejection.getMessage(), "selection was rejected")));
            return;
        }
        ObjectNode response = JsonUtils.getMapper().createObjectNode();
        if (selection != null) {
            selectionBody(response.putObject("selection"), selection);
        } else {
            response.putNull("selection");
        }
        Optional<GatewaySessionContextPort.ContextUsage> usage = usage(sessionId);
        if (usage.isPresent()) {
            usageBody(response.putObject("context"), usage.get());
        } else {
            response.putNull("context");
        }
        attachMetrics(response, sessionId);
        respondJson(exchange, 200, response);
    }

    /**
     * No live owner answered: the session stopped routing here between the
     * ownership check and the forward. The change did not happen, so this is
     * reported the way the pre-forwarding gateway reported a remote target.
     */
    private static void unsupported(HttpExchange exchange) throws IOException {
        respondJson(exchange, 501, errorBody("unsupported",
            "model and effort can only be changed from the TUI that hosts this session"));
    }

    /**
     * A remote model answer plus the effort state that rode with it; the
     * host's model and effort are one selection, so both halves of the wire
     * body come from the same projection.
     */
    private static GatewaySessionContextPort.ModelSelection fromRemote(
            SessionHostModelState state, GatewaySessionContextPort.EffortSelection effort) {
        return RemoteSelections.modelSelection(state, effort);
    }

    private static GatewaySessionContextPort.EffortSelection fromRemote(SessionHostEffortState state) {
        return RemoteSelections.remoteEffort(state);
    }

    /**
     * The addressed session's usage: the gateway computes it here from the
     * port's message list with the exact claude-hud status-line
     * accounting, so the port implementation never re-implements token
     * counting.
     */
    private Optional<GatewaySessionContextPort.ContextUsage> usage(String sessionId) {
        Optional<GatewaySessionContextPort.ModelSelection> selection =
            selectionOf(sessionId);
        String model = selection.map(GatewaySessionContextPort.ModelSelection::current)
            .filter(StringUtils::isNotBlank).orElse("");
        GatewaySessionContextPort.ContextBreakdown breakdown =
            context.breakdown(sessionId).orElse(null);
        Long configuredWindow = StringUtils.isNotBlank(model)
            ? context.contextWindow(model).stream().boxed().findFirst().orElse(null)
            : null;
        return context.messages(sessionId)
            .flatMap(messages -> usageOver(model, messages, breakdown, configuredWindow));
    }

    /**
     * The addressed session's selection: forwarded from its owning TUI when
     * another process hosts it, otherwise this gateway's own port. A remote
     * session's seat used to render blank, which read as "no model" rather
     * than "not this process's session".
     */
    private Optional<GatewaySessionContextPort.ModelSelection> selectionOf(String sessionId) {
        if (sessionId == null || remoteWorkers == null || !remoteWorkers.owns(sessionId)) {
            return context.selection(sessionId);
        }
        return remoteWorkers.modelSelection(sessionId);
    }

    private ObjectNode body(String sessionId) {
        ObjectNode response = JsonUtils.getMapper().createObjectNode();
        Optional<GatewaySessionContextPort.ModelSelection> selection =
            selectionOf(sessionId);
        if (selection.isPresent()) {
            selectionBody(response.putObject("selection"), selection.get());
        } else {
            response.putNull("selection");
        }
        Optional<GatewaySessionContextPort.ContextUsage> usage = usage(sessionId);
        if (usage.isPresent()) {
            usageBody(response.putObject("context"), usage.get());
        } else {
            response.putNull("context");
        }
        attachMetrics(response, sessionId);
        return response;
    }

    /**
     * Attaches the session's durable metrics: null when unavailable or
     * incomplete — a partial fold must never be served as a session total
     * ({@code docs/hud-metrics-specification.md} §6).
     */
    private void attachMetrics(ObjectNode response, String sessionId) {
        Optional<SessionMetricsSnapshot> metrics = context.metrics(sessionId)
            .filter(SessionMetricsSnapshot::complete);
        if (metrics.isEmpty()) {
            response.putNull("metrics");
            return;
        }
        metricsBody(response.putObject("metrics"), metrics.get());
    }

    /**
     * The durable whole-log fold, snake_case on the wire. Raw integers
     * only — the client owns display formatting (§4), so the gateway
     * stays formula-free.
     */
    private static void metricsBody(ObjectNode node, SessionMetricsSnapshot metrics) {
        node.put("turns", metrics.turns());
        node.put("steps", metrics.steps());
        node.put("llm_ms", metrics.llmMs());
        node.put("tool_ms", metrics.toolMs());
        node.put("ttft_ms", metrics.ttftMs());
        node.put("ttft_steps", metrics.ttftSteps());
        node.put("decode_ms", metrics.decodeMs());
        node.put("decode_tokens", metrics.decodeTokens());
        node.put("uncached_input_tokens", metrics.uncachedInputTokens());
        node.put("output_tokens", metrics.outputTokens());
        node.put("cache_write_tokens", metrics.cacheWriteTokens());
        node.put("cache_read_tokens", metrics.cacheReadTokens());
    }

    /**
     * The usage projection over one session's messages: the same finalized
     * usage anchor, input-token sum, and model-resolved context window the
     * claude-hud status line serves. Package-visible for the messages
     * snapshot handler's context enrichment.
     */
    static Optional<GatewaySessionContextPort.ContextUsage> usageOver(
            String modelId, List<Message> messages,
            GatewaySessionContextPort.ContextBreakdown breakdown) {
        return usageOver(modelId, messages, breakdown, null);
    }

    static Optional<GatewaySessionContextPort.ContextUsage> usageOver(
            String modelId, List<Message> messages,
            GatewaySessionContextPort.ContextBreakdown breakdown,
            Long configuredContextWindow) {
        if (messages == null) return Optional.empty();
        String model = StringUtils.defaultIfBlank(modelId, "");
        long contextWindow = (configuredContextWindow != null && configuredContextWindow > 0)
            ? configuredContextWindow
            : ModelContextWindows.defaultContextWindow(model);
        if (contextWindow <= 0) return Optional.empty();
        TokenEstimator.UsageSnapshot snapshot =
            TokenEstimator.latestFinalizedUsageSnapshot(messages);
        if (snapshot == null || snapshot.usage() == null) {
            return Optional.of(new GatewaySessionContextPort.ContextUsage(
                model, contextWindow, null, null, breakdown));
        }
        String usageModel = StringUtils.isNotBlank(snapshot.model())
            ? snapshot.model() : model;
        long usedTokens = TokenEstimator.contextInputTokens(
            snapshot.usage(), usageModel);
        int used = (int) Math.round(usedTokens * 100.0 / contextWindow);
        used = Math.clamp(used, 0, 100);
        return Optional.of(new GatewaySessionContextPort.ContextUsage(
            model, contextWindow, usedTokens, used, breakdown));
    }

    private static void selectionBody(ObjectNode node,
            GatewaySessionContextPort.ModelSelection selection) {
        node.put("current", selection.current());
        ArrayNode models = node.putArray("models");
        for (GatewaySessionContextPort.ModelChoice choice : selection.models()) {
            ObjectNode row = models.addObject();
            row.put("name", choice.name());
            row.put("label", choice.label());
            if (choice.description() != null) row.put("description", choice.description());
            row.put("default", choice.defaultOption());
        }
        if (selection.supportsEffort()) {
            ObjectNode effort = node.putObject("effort");
            effort.put("current", selection.effortCurrent());
            effort.put("effective", selection.effortEffective());
            ArrayNode choices = effort.putArray("choices");
            selection.effortChoices().forEach(choices::add);
        }
    }

    private static void usageBody(ObjectNode node,
            GatewaySessionContextPort.ContextUsage usage) {
        node.put("model", usage.model());
        node.put("context_window", usage.contextWindow());
        if (usage.measured()) {
            node.put("used_tokens", usage.usedTokens());
            node.put("used_percentage", usage.usedPercentage());
        }
        if (usage.breakdown() != null) {
            ObjectNode breakdown = node.putObject("breakdown");
            breakdown.put("system_tokens", usage.breakdown().systemTokens());
            breakdown.put("tools_tokens", usage.breakdown().toolsTokens());
            breakdown.put("message_tokens", usage.breakdown().messageTokens());
        }
    }

}
