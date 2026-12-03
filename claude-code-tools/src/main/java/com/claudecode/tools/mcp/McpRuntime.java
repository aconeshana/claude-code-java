package com.claudecode.tools.mcp;

import com.claudecode.mcp.McpClientRuntime;
import com.claudecode.mcp.McpConfig;
import com.claudecode.mcp.McpPromptInfo;
import com.claudecode.mcp.McpServerConfig;
import com.claudecode.mcp.McpServerScope;
import com.claudecode.mcp.McpToolInfo;
import com.claudecode.tools.ToolRegistry;
import com.claudecode.tools.skills.SkillLoader;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

/**
 * Non-owning session view of the configured MCP runtime.
 */
public interface McpRuntime {

    CompletableFuture<Void> whenReady();

    Map<String, String> snapshotServerStatuses();

    List<String> pendingServerNames();

    List<McpToolProvider.ServerStatusSnapshot> snapshotServerDetails();

    List<McpToolProvider.ToolDisplaySnapshot> snapshotToolDisplays();

    List<String> promptCommandNames();

    void refreshToolDisplays(String serverName, List<McpToolInfo> tools);

    void configureMcpSkills(boolean enabled, SkillLoader loader, Path claudeHome);

    void initialize(McpConfig config, Path projectDir, ToolRegistry registry);

    McpClientRuntime clientRuntime();

    void reconnectServer(String serverName);

    void toggleServer(String serverName, boolean enabled);

    /**
     * Connects a configured (possibly default-disabled) MCP server in-process without mutating
     * persisted {@code ~/.claude.json} defaults, so a single session can temporarily enable it.
     */
    default void ensureServerConnected(String serverName) {
        reconnectServer(serverName);
    }

    /**
     * Non-blocking variant of {@link #ensureServerConnected(String)} used on session-open paths
     * so cold-starting stdio/remote MCP servers never stalls {@code POST /api/sessions/open}.
     */
    default CompletableFuture<Void> ensureServerConnectedAsync(String serverName) {
        return CompletableFuture.runAsync(() -> ensureServerConnected(serverName),
            command -> Thread.ofVirtual().name("mcp-ensure-" + serverName).start(command));
    }

    /**
     * Connects (or reconnects when shadowed by a higher-precedence project/local config) an MCP
     * server using an explicit session-scoped {@link McpServerConfig}.
     */
    default CompletableFuture<Void> ensureServerConnectedAsync(
            String serverName, McpServerConfig desiredConfig, McpServerScope desiredScope) {
        return ensureServerConnectedAsync(serverName);
    }

    void clearServerAuth(String serverName);

    McpToolProvider.AuthStart authenticateServer(String serverName);

    void submitServerAuthCallback(String serverName, String callbackUrl);

    void setSdkServers(List<String> requestedNames);

    McpToolProvider.DynamicServerUpdate setDynamicServers(Map<String, McpServerConfig> requested);

    void syncPromptsToRegistry(Consumer<McpPromptInfo> sink);
}
