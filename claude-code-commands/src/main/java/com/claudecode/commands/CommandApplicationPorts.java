package com.claudecode.commands;

import com.claudecode.commands.dream.DreamPort;
import com.claudecode.commands.insights.InsightsPort;
import com.claudecode.commands.plugins.PluginRuntimePort;
import com.claudecode.commands.permissions.PermissionCommandPort;
import com.claudecode.commands.recap.RecapPort;
import com.claudecode.commands.session.SessionCommandPort;
import com.claudecode.commands.tooling.ToolingCommandPorts;
import com.claudecode.runtime.capabilities.SessionCapabilityPort;
import com.claudecode.runtime.doctor.DoctorPort;
import com.claudecode.runtime.mcp.McpManagementPort;
import com.claudecode.runtime.settings.SettingsManagementPort;
import java.util.function.Supplier;

/** Application-runtime capabilities consumed by slash commands. */
public record CommandApplicationPorts(
    DoctorPort doctor,
    DreamPort dream,
    PluginRuntimePort plugins,
    Supplier<InsightsPort> insights,
    RecapPort recap,
    SettingsManagementPort settings,
    McpManagementPort mcp,
    PermissionCommandPort permissions,
    SessionCommandPort sessions,
    ToolingCommandPorts tooling,
    SessionCapabilityPort capabilities
) {
    public CommandApplicationPorts(
            DoctorPort doctor,
            DreamPort dream,
            PluginRuntimePort plugins,
            Supplier<InsightsPort> insights,
            RecapPort recap,
            SettingsManagementPort settings,
            McpManagementPort mcp,
            PermissionCommandPort permissions,
            SessionCommandPort sessions,
            ToolingCommandPorts tooling) {
        this(doctor, dream, plugins, insights, recap, settings, mcp, permissions, sessions,
            tooling, null);
    }

    public static CommandApplicationPorts empty() {
        return new CommandApplicationPorts(
            null, null, null, null, RecapPort.none(),
            SettingsManagementPort.none(),
            McpManagementPort.none(), PermissionCommandPort.none(), SessionCommandPort.none(),
            ToolingCommandPorts.none(), null);
    }
}
