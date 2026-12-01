package com.claudecode.runtime.capabilities;

import com.claudecode.core.annotation.Explanation;
import com.claudecode.core.engine.SessionCapabilityFilter;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import java.util.Locale;
import org.apache.commons.lang3.Strings;

/**
 * Application port for inspecting and toggling built-in {@code Tool}s, {@code Skill}s,
 * and {@code MCP} servers/tools.
 *
 * <p>Every switch persists for the project, so a newly opened session starts without
 * what was switched off. The session that made the change applies it at once but keeps
 * its Turn-1 tool definitions, learning of the change through a reminder instead, so
 * its prompt-cache prefix survives. There is deliberately no "this session only" mode:
 * Claude Code has none, and a second axis beside the config scope a server or skill
 * lives in made the switch ambiguous about whether anything was saved.
 */
@Explanation("Presentation-neutral port shared by TUI commands/dialogs and WebUI DSH Context capability switches")
public interface SessionCapabilityPort extends SessionCapabilityFilter {

    enum Kind {
        TOOL("tool"),
        SKILL("skill"),
        MCP_SERVER("mcp_server"),
        MCP_TOOL("mcp_tool");

        private final String wire;

        Kind(String wire) {
            this.wire = wire;
        }

        public String wire() {
            return wire;
        }

        public static Kind fromWire(String raw) {
            if (raw == null) throw new IllegalArgumentException("Missing capability kind");
            String normalized = raw.strip().toLowerCase(Locale.ROOT);
            for (Kind kind : values()) {
                if (Strings.CS.equals(kind.wire, normalized)) return kind;
            }
            throw new IllegalArgumentException("Unknown capability kind: " + raw);
        }
    }

    enum DeliveryMode {
        PREFIX_EAGER("prefix_eager"),
        PROGRESSIVE_DEFERRED("progressive_deferred"),
        DISABLED("disabled");

        private final String wire;

        DeliveryMode(String wire) {
            this.wire = wire;
        }

        public String wire() {
            return wire;
        }
    }

    record BuiltInToolItem(
            String name,
            String description,
            JsonNode inputSchema,
            int tokens,
            boolean kernel,
            boolean sessionEnabled,
            boolean defaultEnabled,
            String deliveryMode) {}

    record SkillItem(
            String name,
            String source,
            String description,
            int tokens,
            boolean sessionEnabled,
            boolean defaultEnabled,
            boolean protocolVisible,
            /** Scopes the skill can be moved into; empty when it cannot move. */
            List<String> moveTargets) {
        public SkillItem {
            moveTargets = moveTargets == null ? List.of() : List.copyOf(moveTargets);
        }
    }

    record McpToolItem(
            String serverName,
            String name,
            String fullName,
            String description,
            JsonNode inputSchema,
            int tokens,
            boolean sessionEnabled,
            boolean defaultEnabled) {}

    record McpServerItem(
            String name,
            String scope,
            String transport,
            String status,
            String instructions,
            int tokens,
            boolean manageable,
            boolean sessionEnabled,
            boolean defaultEnabled,
            List<McpToolItem> tools,
            /**
             * Why the connection failed, when {@code status} is {@code failed};
             * empty otherwise. Without it the surface can only say "failed",
             * which leaves the user no way to tell a missing binary from a
             * rejected handshake from an OAuth challenge.
             */
            String error,
            /** Scopes the server can be moved into; empty when it cannot move. */
            List<String> moveTargets) {
        public McpServerItem {
            tools = tools == null ? List.of() : List.copyOf(tools);
            error = error == null ? "" : error;
            moveTargets = moveTargets == null ? List.of() : List.copyOf(moveTargets);
        }
    }

    record CapabilitiesSnapshot(
            String sessionId,
            String model,
            String protocol,
            int savedTokens,
            List<BuiltInToolItem> tools,
            List<SkillItem> skills,
            List<McpServerItem> mcpServers) {
        public CapabilitiesSnapshot {
            tools = tools == null ? List.of() : List.copyOf(tools);
            skills = skills == null ? List.of() : List.copyOf(skills);
            mcpServers = mcpServers == null ? List.of() : List.copyOf(mcpServers);
        }
    }

    record ToggleRequest(
            String sessionId,
            Kind kind,
            String name,
            String serverName,
            boolean enabled) {}

    record ToggleOutcome(
            boolean changed,
            String message,
            CapabilitiesSnapshot snapshot) {}

    /**
     * Moves a {@link Kind#SKILL} or {@link Kind#MCP_SERVER} into another config scope
     * ({@code user}, {@code project}, or {@code local} for MCP servers). With
     * {@code dryRun} nothing is written and the outcome only lists what would change,
     * so a surface can ask before touching files the user may share or commit.
     */
    record MoveRequest(
            String sessionId,
            Kind kind,
            String name,
            String target,
            boolean dryRun) {}

    /**
     * One file or directory a move writes. {@code action} is {@code add},
     * {@code remove}, or {@code relocate} (both ends in the same file);
     * {@code detail} names the entry within the file, empty for a directory.
     */
    record FileChange(String path, String action, String detail) {}

    record MoveOutcome(
            boolean moved,
            String from,
            String to,
            List<FileChange> changes,
            /**
             * Consequences worth reading before confirming, as codes a surface words
             * itself: {@code other_projects_lose}, {@code all_projects_gain},
             * {@code shared_with_collaborators}, {@code collaborators_lose}.
             */
            List<String> notes,
            String message,
            CapabilitiesSnapshot snapshot) {
        public MoveOutcome {
            changes = changes == null ? List.of() : List.copyOf(changes);
            notes = notes == null ? List.of() : List.copyOf(notes);
        }
    }

    CapabilitiesSnapshot snapshot(String sessionId, String modelOverride);

    default MoveOutcome move(MoveRequest request) {
        throw new UnsupportedOperationException("Moving capabilities between scopes is not supported here");
    }

    ToggleOutcome toggle(ToggleRequest request);

    default void bindSessionProject(String sessionId, String projectPath) {}

    default void resetSession(String sessionId) {}
}
