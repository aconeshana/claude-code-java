package com.claudecode.gateway;

import static com.claudecode.gateway.GatewayRequests.readRequestJson;
import static com.claudecode.gateway.GatewayRequests.text;
import static com.claudecode.gateway.GatewayResponses.errorBody;
import static com.claudecode.gateway.GatewayResponses.respondJson;

import com.claudecode.core.serialization.JsonUtils;
import com.claudecode.runtime.sessionhost.SessionHostSession;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;
import org.apache.commons.lang3.StringUtils;
import com.sun.net.httpserver.HttpExchange;

/**
 * {@code POST /api/sessions/open} and {@code POST /api/sessions/close}: the
 * headless-session lifecycle endpoints.
 *
 * <p>Open mints (or resumes) one parallel headless session bound to a project
 * directory; close shuts one down. The body carries {@code session_id}
 * (optional on open — empty mints a fresh id; required on close) and
 * {@code project_path} (optional on open — defaults to the process project).
 * The two-level catalog listing itself lives on {@code GET /api/sessions}
 * (ProjectCatalog shape with per-session open/active annotations).
 */
final class GatewaySessionsHandler {

    /** Mirror-side hooks for headless-session lifecycle transitions. */
    interface Lifecycle {
        default void onOpened(SessionHostSession session) {}
        default void onClosed(String sessionId) {}
    }

    /** Metadata of an online TUI already owning a requested session id. */
    record RemoteOwner(long pid, String workDir) {}

    private final GatewayHeadlessSessions headless;
    private final Lifecycle lifecycle;
    private final Function<String, Optional<RemoteOwner>> remoteOwnerLookup;
    private final ConcurrentHashMap<String, ReentrantLock> openLocks = new ConcurrentHashMap<>();

    GatewaySessionsHandler(GatewayHeadlessSessions headless) {
        this(headless, new Lifecycle() {}, _ -> Optional.empty());
    }

    GatewaySessionsHandler(GatewayHeadlessSessions headless, Lifecycle lifecycle) {
        this(headless, lifecycle, _ -> Optional.empty());
    }

    GatewaySessionsHandler(
            GatewayHeadlessSessions headless,
            Lifecycle lifecycle,
            Function<String, Optional<RemoteOwner>> remoteOwnerLookup) {
        this.headless = headless;
        this.lifecycle = lifecycle == null ? new Lifecycle() {} : lifecycle;
        this.remoteOwnerLookup = remoteOwnerLookup == null ? _ -> Optional.empty() : remoteOwnerLookup;
    }

    /** Handles one open or close exchange. */
    void handle(HttpExchange exchange, boolean open) throws IOException {
        JsonNode request = readRequestJson(exchange);
        if (request == null) return;
        String sessionId = text(request, "session_id");
        String projectPath = text(request, "project_path");
        if (open) {
            handleOpen(exchange, sessionId, projectPath);
        } else {
            handleClose(exchange, sessionId);
        }
    }

    private void handleOpen(HttpExchange exchange, String sessionId, String projectPath)
            throws IOException {
        if (StringUtils.isNotBlank(sessionId) && sessionId.length() > 256) {
            respondJson(exchange, 400, errorBody("invalid_request",
                "session_id must be at most 256 characters"));
            return;
        }
        if (StringUtils.isNotBlank(sessionId)) {
            Optional<RemoteOwner> tuiOwner = remoteOwnerLookup.apply(sessionId.strip());
            if (tuiOwner.isPresent()) {
                // Orthogonal Matrix M1: an online TUI already owns this session.
                // Never mint a duplicate headless engine that would fork the transcript.
                RemoteOwner owner = tuiOwner.get();
                ObjectNode result = JsonUtils.getMapper().createObjectNode();
                result.put("session_id", sessionId.strip());
                result.put("project_path", StringUtils.defaultString(owner.workDir()));
                result.put("resumed", false);
                result.put("headless", false);
                result.put("owner", "tui");
                result.put("tui_attached", true);
                if (owner.pid() > 0) result.put("tui_pid", owner.pid());
                respondJson(exchange, 200, result);
                return;
            }
        }
        String lockKey = StringUtils.isNotBlank(sessionId) ? sessionId.strip() : null;
        ReentrantLock sessionLock = lockKey != null
            ? openLocks.computeIfAbsent(lockKey, _ -> new ReentrantLock())
            : null;
        if (sessionLock != null) {
            sessionLock.lock();
        }
        GatewayHeadlessSessions.Opened opened;
        try {
            opened = headless.open(new GatewayHeadlessSessions.OpenRequest(sessionId, projectPath));
        } catch (IllegalArgumentException failure) {
            respondJson(exchange, 400, errorBody("invalid_request",
                StringUtils.defaultIfBlank(failure.getMessage(), "invalid open request")));
            return;
        } catch (RuntimeException failure) {
            respondJson(exchange, 500, errorBody("api_error",
                "failed to open session: " + failure.getMessage()));
            return;
        } finally {
            if (sessionLock != null) {
                sessionLock.unlock();
            }
        }
        lifecycle.onOpened(opened.session());
        ObjectNode result = JsonUtils.getMapper().createObjectNode();
        result.put("session_id", opened.session().info().id());
        result.put("project_path", opened.projectPath());
        result.put("resumed", opened.resumed());
        result.put("headless", true);
        result.put("owner", "headless");
        respondJson(exchange, 200, result);
    }

    private void handleClose(HttpExchange exchange, String sessionId) throws IOException {
        if (StringUtils.isBlank(sessionId)) {
            respondJson(exchange, 400, errorBody("invalid_request",
                "session_id is required"));
            return;
        }
        boolean closed;
        try {
            closed = headless.close(sessionId);
        } catch (RuntimeException failure) {
            respondJson(exchange, 500, errorBody("api_error",
                "failed to close session: " + failure.getMessage()));
            return;
        }
        if (!closed) {
            respondJson(exchange, 404, errorBody("not_found",
                "unknown session: " + sessionId));
            return;
        }
        lifecycle.onClosed(sessionId);
        ObjectNode result = JsonUtils.getMapper().createObjectNode();
        result.put("session_id", sessionId);
        result.put("closed", true);
        respondJson(exchange, 200, result);
    }

    /** Closes every open headless session (gateway shutdown path). */
    void closeAll() {
        try {
            headless.closeAll();
        } catch (RuntimeException _) {
            // Shutdown path: individual session cleanup failures must not
            // block the remaining teardown.
        }
    }

}
