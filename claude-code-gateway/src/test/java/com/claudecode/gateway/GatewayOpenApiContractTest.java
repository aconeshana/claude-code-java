package com.claudecode.gateway;

import com.claudecode.gateway.lan.LanModelProxyHandler;
import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.snakeyaml.engine.v2.api.Load;
import org.snakeyaml.engine.v2.api.LoadSettings;
import com.claudecode.core.serialization.JsonUtils;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Enforces bidirectional parity between the live HTTP/SSE surface of
 * {@link GatewayRouter}, {@link LanModelProxyHandler}, and {@link MirrorHub}
 * and the root {@code openapi.yaml} specification.
 */
class GatewayOpenApiContractTest {

    private static final Set<String> EXPECTED_GATEWAY_ROUTES = Set.of(
        "GET /api/events",
        "POST /v1/messages",
        "POST /v1/messages/count_tokens",
        "POST /v1/chat/completions",
        "POST /v1/responses",
        "GET /v1/models",
        "GET /v1/models/{modelId}",
        "GET /v1beta/models",
        "POST /v1beta/models/{model}:generateContent",
        "POST /v1beta/models/{model}:streamGenerateContent",
        "POST /v1beta/models/{model}:countTokens",
        "GET /api/sessions",
        "POST /api/sessions/open",
        "POST /api/sessions/close",
        "GET /api/sessions/{sessionId}/messages",
        "GET /api/sessions/{sessionId}/trajectory",
        "GET /api/sessions/{sessionId}/agents/{agentId}/transcript",
        "GET /api/sessions/{sessionId}/agents/{agentId}/trajectory",
        "POST /api/sessions/{sessionId}/agents/{agentId}/prompt",
        "POST /api/sessions/{sessionId}/agents/{agentId}/stop",
        "GET /api/sessions/{sessionId}/rewind/preview",
        "POST /api/sessions/{sessionId}/rewind",
        "POST /api/sessions/{sessionId}/rename",
        "POST /api/sessions/{sessionId}/fork",
        "POST /api/sessions/{sessionId}/archive",
        "DELETE /api/sessions/{sessionId}",
        "GET /api/shells",
        "GET /api/shells/{taskId}",
        "POST /api/shells/{taskId}/stop",
        "POST /api/permissions/respond",
        "POST /api/sudo/respond",
        "GET /api/settings",
        "POST /api/settings",
        "GET /api/runtime/keepalive",
        "POST /api/runtime/keepalive",
        "POST /api/runtime/restart",
        "GET /api/schedule",
        "POST /api/schedule",
        "POST /api/schedule/{id}/run",
        "PUT /api/schedule/{id}",
        "PATCH /api/schedule/{id}",
        "DELETE /api/schedule/{id}",
        "GET /api/commands",
        "GET /api/file-suggestions",
        "GET /api/directories",
        "POST /api/directories",
        "GET /api/projects",
        "POST /api/projects",
        "PATCH /api/projects",
        "DELETE /api/projects",
        "GET /api/projects/customizations",
        "GET /api/spinner-verbs",
        "GET /api/session/context/timeline",
        "GET /api/session/context/detail",
        "GET /api/session/context/content",
        "GET /api/session/context/overview",
        "GET /api/session/capabilities",
        "POST /api/session/capabilities",
        "POST /api/session/capabilities/move",
        "GET /api/session/context",
        "POST /api/session/context",
        "GET /api/session/permission-mode",
        "POST /api/session/permission-mode",
        "POST /api/session/cancel",
        "GET /api/session/tasks",
        "GET /api/changes.summary",
        "GET /api/changes.diff",
        "GET /api/workspace-file",
        "GET /api/workspace-tree",
        "GET /api/workspace-open",
        "POST /api/workspace-open",
        "GET /api/models",
        "POST /api/models",
        "POST /api/models/discover",
        "POST /api/models/batch",
        "DELETE /api/models/{modelName}",
        "GET /api/lan-gateway",
        "POST /api/lan-gateway",
        "POST /api/lan-gateway/keys",
        "POST /api/lan-gateway/keys/{keyId}",
        "PATCH /api/lan-gateway/keys/{keyId}",
        "DELETE /api/lan-gateway/keys/{keyId}",
        "GET /api/lan-gateway/calls",
        "DELETE /api/lan-gateway/calls",
        "GET /api/cc-connect",
        "POST /api/cc-connect/attach",
        "POST /api/cc-connect/detach",
        "GET /api/cc-connect/logs",
        "POST /api/cc-connect/setup",
        "POST /api/cc-connect/setup/cancel",
        "GET /api/plugins",
        "POST /api/plugins/reload",
        "POST /api/plugins/marketplaces/add",
        "POST /api/plugins/marketplaces/update",
        "POST /api/plugins/marketplaces/remove",
        "POST /api/plugins/marketplaces/auto-update",
        "POST /api/plugins/install",
        "POST /api/plugins/toggle",
        "POST /api/plugins/update",
        "POST /api/plugins/uninstall",
        "POST /api/plugins/options",
        "GET /api/plugins/{pluginId}/ui",
        "GET /api/plugins/{pluginId}/ui/{subPath}"
    );

    private static final Set<String> EXPECTED_SSE_EVENTS = Set.of(
        "connection.ready",
        "session.activated",
        "sessions.changed",
        "cc_connect.changed",
        "turn.started",
        "output.text",
        "output.thinking",
        "output.text.delta",
        "output.thinking.delta",
        "tool.started",
        "tool.progress",
        "tool.completed",
        "turn.completed",
        "turn.cancelled",
        "session.error",
        "session.idle",
        "permission.asked",
        "permission.resolved",
        "permission.mode",
        "sudo.asked",
        "sudo.resolved",
        "task_board"
    );

    @Test
    void openApiPathsAndMirrorEventsStayInSyncWithGatewayImplementation() throws IOException {
        JsonNode root = loadOpenApiRoot();
        Set<String> documentedRoutes = extractOpenApiRoutes(root);

        List<String> missingFromOpenApi = new ArrayList<>();
        Set<String> normalizedExpected = new LinkedHashSet<>();
        for (String expected : EXPECTED_GATEWAY_ROUTES) {
            String normalized = normalizeRouteTemplate(expected);
            normalizedExpected.add(normalized);
            if (!documentedRoutes.contains(normalized)) {
                missingFromOpenApi.add(expected);
            }
        }
        assertTrue(missingFromOpenApi.isEmpty(),
            () -> "Live Gateway routes missing from openapi.yaml:\n  "
                + String.join("\n  ", missingFromOpenApi));

        List<String> staleInOpenApi = documentedRoutes.stream()
            .filter(route -> !normalizedExpected.contains(route))
            .toList();
        assertTrue(staleInOpenApi.isEmpty(),
            () -> "Stale openapi.yaml routes not served by GatewayRouter/LanModelProxyHandler:\n  "
                + String.join("\n  ", staleInOpenApi));

        Set<String> documentedEvents = new LinkedHashSet<>();
        JsonNode eventEnum = root.at("/components/schemas/MirrorFrame/properties/event/enum");
        for (JsonNode item : eventEnum) {
            documentedEvents.add(item.asText());
        }
        List<String> missingEvents = EXPECTED_SSE_EVENTS.stream()
            .filter(ev -> !documentedEvents.contains(ev))
            .toList();
        assertTrue(missingEvents.isEmpty(),
            () -> "Live MirrorHub SSE events missing from openapi.yaml MirrorFrame.event.enum:\n  "
                + String.join("\n  ", missingEvents));
    }

    private static Set<String> extractOpenApiRoutes(JsonNode root) {
        Set<String> routes = new LinkedHashSet<>();
        Set<String> httpVerbs = Set.of("get", "post", "put", "patch", "delete");
        JsonNode paths = root.path("paths");
        for (Map.Entry<String, JsonNode> pathEntry : paths.properties()) {
            String pathTemplate = pathEntry.getKey();
            for (Map.Entry<String, JsonNode> opEntry : pathEntry.getValue().properties()) {
                String verb = opEntry.getKey().toLowerCase(Locale.ROOT);
                if (httpVerbs.contains(verb)) {
                    routes.add(normalizeRouteTemplate(verb.toUpperCase(Locale.ROOT) + " " + pathTemplate));
                }
            }
        }
        return routes;
    }

    private static String normalizeRouteTemplate(String methodAndPath) {
        return methodAndPath.replaceAll("\\{[^}:/]+}", "{}");
    }

    private static JsonNode loadOpenApiRoot() throws IOException {
        Path spec = repositoryRoot().resolve("openapi.yaml");
        Load yaml = new Load(LoadSettings.builder().setMaxAliasesForCollections(200).build());
        Object parsed = yaml.loadFromString(Files.readString(spec));
        return JsonUtils.getMapper().valueToTree(parsed);
    }

    private static Path repositoryRoot() {
        Path current = Path.of("").toAbsolutePath().normalize();
        while (current != null) {
            if (Files.isRegularFile(current.resolve("openapi.yaml"))
                    && Files.isRegularFile(current.resolve("settings.gradle.kts"))) {
                return current;
            }
            current = current.getParent();
        }
        throw new IllegalStateException("Cannot locate repository root containing openapi.yaml");
    }
}
