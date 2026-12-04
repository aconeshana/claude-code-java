package com.claudecode.gateway;

import static com.claudecode.gateway.GatewayResponses.respondJson;

import com.claudecode.core.serialization.JsonUtils;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.net.URLDecoder;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;
import com.sun.net.httpserver.HttpExchange;

/**
 * {@code GET /api/file-suggestions}: workspace path candidates for the webui
 * composer's {@code @} completion menu.
 */
final class GatewayFileSuggestionsHandler {

    private final GatewayFileSuggestionsPort files;

    GatewayFileSuggestionsHandler(GatewayFileSuggestionsPort files) {
        this.files = files;
    }

    /** Handles one {@code GET} exchange; {@code ?q=} is the live query. */
    void handleGet(HttpExchange exchange) throws IOException {
        ObjectNode response = JsonUtils.getMapper().createObjectNode();
        ArrayNode entries = response.putArray("files");
        for (GatewayFileSuggestionsPort.FileCandidate candidate
                : files.list(queryOf(exchange))) {
            ObjectNode node = entries.addObject();
            node.put("path", candidate.path());
            node.put("directory", candidate.directory());
        }
        respondJson(exchange, 200, response);
    }

    private static String queryOf(HttpExchange exchange) {
        String query = exchange.getRequestURI().getRawQuery();
        if (StringUtils.isBlank(query)) return "";
        for (String pair : query.split("&")) {
            int split = pair.indexOf('=');
            if (split <= 0) continue;
            if (!Strings.CS.equals("q", pair.substring(0, split))) continue;
            return URLDecoder.decode(pair.substring(split + 1), StandardCharsets.UTF_8);
        }
        return "";
    }

}