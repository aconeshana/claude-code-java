package com.claudecode.cli;

import com.claudecode.api.LlmClient;
import com.claudecode.core.engine.StreamingClient;
import com.claudecode.runtime.interaction.InteractionCoordinator;
import com.claudecode.runtime.query.DefaultQuerySessionFactory;
import com.claudecode.services.plugins.marketplace.InstalledPluginsStore;
import com.claudecode.services.plugins.marketplace.PluginDirectories;
import com.claudecode.services.plugins.marketplace.PluginSettingsStore;
import com.claudecode.services.plugins.runtime.PluginRuntimeLoader;
import com.claudecode.services.titles.TerminalSessionTitleGenerator;
import com.claudecode.tools.mcp.ManagedMcpRuntime;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Builds the headless session factory for {@code claude web} from the same toolchain the TUI
 * uses, scoped to the directory {@code claude web} was launched.
 *
 * <p>The bootstrap and toolchain report warnings and their own failures through a
 * {@link CliOutput}, which the caller supplies: binding one to a process-global stream is a
 * composition-root decision, and this factory is not that root.
 */
final class WebHeadlessSessions {

    private WebHeadlessSessions() {
    }

    /**
     * Wraps the shared {@link LlmClient} without overriding the stream-connect (TTFB) deadline:
     * large-context compaction and long turns routinely exceed 60s before the first response header
     * and must defer to {@code ApiTimeouts.apiTimeout()} (default 10m / {@code API_TIMEOUT_MS}).
     */
    static StreamingClient newHeadlessStreamingClient(LlmClient llmClient) {
        return new LlmClientAdapter(llmClient);
    }

    static CliHeadlessGatewaySessions create(ManagedMcpRuntime mcpRuntime, CliResourceScope resources,
            CliOutput errorOutput) {
        return create(mcpRuntime, resources, null, null, errorOutput);
    }

    static CliHeadlessGatewaySessions create(ManagedMcpRuntime mcpRuntime, CliResourceScope resources,
            InteractionCoordinator interactions, CliOutput errorOutput) {
        return create(mcpRuntime, resources, interactions, null, errorOutput);
    }

    static CliHeadlessGatewaySessions create(ManagedMcpRuntime mcpRuntime, CliResourceScope resources,
            InteractionCoordinator interactions, String thinkingDisplay, CliOutput errorOutput) {
        CliLaunchRequest request = new CliLaunchRequest(null, null, null, null, null, null, null);
        CliWorkspaceBootstrap.Workspace workspace = CliWorkspaceBootstrap.bootstrap(
            request, CliWorkspaceBootstrap.parseSettingSources(null), errorOutput);
        AtomicReference<CliPluginRuntimeView> pluginRuntimeRef = new AtomicReference<>();
        CliToolchainAssembler.Toolchain toolchain = CliToolchainAssembler.assemble(
            workspace, mcpRuntime, new AtomicReference<>(), pluginRuntimeRef,
            new DefaultQuerySessionFactory(), resources, errorOutput);
        CliToolchainAssembler.startMcpConnections(workspace, mcpRuntime, toolchain.toolRegistry());
        CliPluginRuntime pluginRuntime = createAndLoadPluginRuntime(
            workspace, toolchain, mcpRuntime, resources, errorOutput);
        pluginRuntimeRef.set(pluginRuntime);
        // Asked per session, not frozen at daemon launch: see currentDefaultModel.
        String projectRoot = workspace.cwd();
        TerminalSessionTitleGenerator titleGenerator = toolchain.llmClient() != null
            ? new TerminalSessionTitleGenerator(
                toolchain.llmClient(),
                CliWorkspaceBootstrap.currentDefaultModel(workspace.configLoader(), projectRoot))
            : null;
        CliHeadlessSessionFactory factory = new CliHeadlessSessionFactory(
            newHeadlessStreamingClient(toolchain.llmClient()),
            toolchain.toolRegistry(), new DefaultQuerySessionFactory(),
            toolchain.permissionGate(),
            () -> CliWorkspaceBootstrap.currentDefaultModel(workspace.configLoader(), projectRoot),
            toolchain.customModelCatalog(), toolchain.modelAvailability().showBuiltInModelFamilies(),
            interactions,
            toolchain.capabilityService(),
            toolchain.skillToolProvider().getSkillLoader(),
            titleGenerator,
            thinkingDisplay);
        CliLanProxyAdapter lanProxy = new CliLanProxyAdapter(
            toolchain.customModelCatalog(),
            toolchain.llmClient(),
            workspace.launch().model(),
            toolchain.modelAvailability().showBuiltInModelFamilies());

        return new CliHeadlessGatewaySessions(
            factory, CliHeadlessGatewaySessions.DEFAULT_WORKSPACE_SENTINEL,
            lanProxy, pluginRuntime, toolchain.customModelCatalog(), toolchain.taskBoard());
    }

    private static CliPluginRuntime createAndLoadPluginRuntime(
            CliWorkspaceBootstrap.Workspace workspace,
            CliToolchainAssembler.Toolchain toolchain,
            ManagedMcpRuntime mcpRuntime,
            CliResourceScope resources,
            CliOutput errorOutput) {
        try {
            PluginDirectories pluginDirs = PluginDirectories.standard();
            PluginRuntimeLoader loader = new PluginRuntimeLoader(
                pluginDirs,
                PluginSettingsStore.standard(workspace.cwd()),
                new InstalledPluginsStore(pluginDirs.installedPluginsFile()),
                toolchain.inlinePluginPaths(),
                toolchain.inlinePluginPathsWithoutMcp());
            CliPluginRuntime runtime = resources.own(new CliPluginRuntime(
                loader,
                workspace.cwd(),
                toolchain.skillToolProvider().getSkillLoader(),
                workspace.hookEngine(),
                mcpRuntime.clientRuntime(),
                toolchain.toolRegistry(),
                true));
            runtime.loadAndInject();
            return runtime;
        } catch (RuntimeException failure) {
            errorOutput.println("Warning: failed to load enabled plugins in web gateway: "
                + failure.getMessage());
            return null;
        }
    }
}
