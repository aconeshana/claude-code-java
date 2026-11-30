package com.claudecode.gateway;

import static com.claudecode.gateway.GatewayRequests.queryParam;
import static com.claudecode.gateway.GatewayRequests.readRequestJson;
import static com.claudecode.gateway.GatewayRequests.sessionIdOf;
import static com.claudecode.gateway.GatewayResponses.errorBody;
import static com.claudecode.gateway.GatewayResponses.respondJson;

import com.claudecode.core.serialization.JsonUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;

import java.io.IOException;
import java.util.Locale;
import java.util.Optional;

import org.apache.commons.lang3.StringUtils;

/**
 * {@code GET /api/workspace-file?session_id=&path=} — one workspace file's
 * content for the webui file-preview tab.
 */
final class GatewayWorkspaceFileHandler {

    private final GatewayWorkspaceFilePort files;

    GatewayWorkspaceFileHandler(GatewayWorkspaceFilePort files) {
        this.files = files;
    }

    void handleGet(HttpExchange exchange) throws IOException {
        String path = StringUtils.trimToEmpty(queryParam(exchange, "path"));
        if (path.isEmpty()) {
            respondJson(exchange, 400, errorBody("invalid_request", "path is required"));
            return;
        }
        Optional<GatewayWorkspaceFilePort.TextFile> file = files.read(sessionIdOf(exchange), path);
        if (file.isEmpty()) {
            respondJson(exchange, 404, errorBody("not_found", "no readable file at " + path));
            return;
        }
        GatewayWorkspaceFilePort.TextFile content = file.get();
        ObjectNode body = JsonUtils.getMapper().createObjectNode();
        body.put("path", content.path());
        body.put("kind", content.kind().name().toLowerCase(Locale.ROOT));
        if (content.kind() == GatewayWorkspaceFilePort.TextFile.Kind.TEXT) {
            body.put("text", content.text());
        }
        respondJson(exchange, 200, body);
    }

    void handleList(HttpExchange exchange) throws IOException {
        String dir = StringUtils.trimToEmpty(queryParam(exchange, "path"));
        Optional<GatewayWorkspaceFilePort.DirectoryListing> listing =
            files.list(sessionIdOf(exchange), dir);
        if (listing.isEmpty()) {
            respondJson(exchange, 404, errorBody("not_found", "no readable directory at " + dir));
            return;
        }
        GatewayWorkspaceFilePort.DirectoryListing result = listing.get();
        ObjectNode body = JsonUtils.getMapper().createObjectNode();
        body.put("path", result.path());
        ArrayNode entries = body.putArray("entries");
        for (GatewayWorkspaceFilePort.DirectoryEntry entry : result.entries()) {
            ObjectNode row = entries.addObject();
            row.put("name", entry.name());
            row.put("path", entry.path());
            row.put("directory", entry.directory());
            row.put("size", entry.size());
        }
        respondJson(exchange, 200, body);
    }

    void handleOpen(HttpExchange exchange) throws IOException {
        JsonNode req = readRequestJson(exchange);
        if (req == null) return;
        String path = StringUtils.trimToEmpty(req.path("path").asText(""));
        if (path.isEmpty()) {
            respondJson(exchange, 400, errorBody("invalid_request", "path is required"));
            return;
        }
        String sessionId = StringUtils.trimToNull(req.path("session_id").asText(""));
        if (sessionId == null) {
            sessionId = sessionIdOf(exchange);
        }
        boolean reveal = req.path("reveal").asBoolean(false);
        String application = StringUtils.trimToNull(req.path("application").asText(""));
        // 422 means the path names no openable file on this host — it was
        // removed after the tool recorded it, or never resolved to a regular
        // file. It is NOT a workspace-boundary verdict: an absolute path
        // outside the workspace opens normally.
        GatewayWorkspaceFilePort.OpenOutcome outcome =
            files.openInHost(sessionId, path, reveal, application);
        switch (outcome) {
            case OPENED -> { }
            case UNRESOLVED_PATH -> {
                respondJson(exchange, 422, errorBody("unresolved_path",
                    "no openable file at " + path));
                return;
            }
            case LAUNCH_FAILED -> {
                respondJson(exchange, 500, errorBody("launch_failed",
                    "the host could not open " + path));
                return;
            }
        }
        ObjectNode body = JsonUtils.getMapper().createObjectNode();
        body.put("opened", true);
        body.put("path", path);
        body.put("reveal", reveal);
        respondJson(exchange, 200, body);
    }

    /**
     * {@code GET /api/workspace-open?session_id=&path=} — the desktop
     * applications registered for one workspace file, as the split button's menu
     * lists them.
     *
     * <p>An empty list is a real answer, not an error: it means the host
     * enumerates no association and the control falls back to reveal. Only a
     * missing {@code path} is a 400, because that is the only case the caller can
     * correct.
     */
    void handleOpenApplications(HttpExchange exchange) throws IOException {
        String path = StringUtils.trimToEmpty(queryParam(exchange, "path"));
        if (path.isEmpty()) {
            respondJson(exchange, 400, errorBody("invalid_request", "path is required"));
            return;
        }
        var applications = files.hostApplications(sessionIdOf(exchange), path);
        ObjectNode body = JsonUtils.getMapper().createObjectNode();
        body.put("path", path);
        ArrayNode rows = body.putArray("applications");
        for (GatewayWorkspaceFilePort.HostApplication app : applications) {
            ObjectNode row = rows.addObject();
            row.put("id", app.id());
            row.put("name", app.name());
            if (app.icon() == null) {
                row.putNull("icon");
            } else {
                row.put("icon", app.icon());
            }
            row.put("default", app.defaultApplication());
        }
        respondJson(exchange, 200, body);
    }
}
