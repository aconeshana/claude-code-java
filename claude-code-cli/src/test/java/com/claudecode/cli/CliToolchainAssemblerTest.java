package com.claudecode.cli;

import org.apache.commons.lang3.Strings;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.claudecode.api.ApiConfig;
import com.claudecode.core.engine.HookDispatcher;
import com.claudecode.core.engine.SessionCapabilityFilter;
import com.claudecode.core.engine.SessionIdentity;
import com.claudecode.core.serialization.JsonUtils;
import com.claudecode.core.state.CwdState;
import com.claudecode.runtime.query.DefaultQuerySessionFactory;
import com.claudecode.tools.ToolRegistry;
import com.claudecode.tools.ToolTexts;
import com.claudecode.tools.mcp.McpToolProvider;
import com.claudecode.tools.skills.ShellVariableInjector;
import com.claudecode.tools.skills.Skill;
import com.claudecode.tools.skills.SkillLoader;
import com.claudecode.tools.skills.SkillTool;
import com.fasterxml.jackson.databind.JsonNode;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Guards client endpoint precedence at the CLI toolchain boundary. */
class CliToolchainAssemblerTest {

    private Path originalCwd;

    @BeforeEach
    void saveOriginalCwd() {
        originalCwd = CwdState.getOriginalCwd();
    }

    @AfterEach
    void restoreOriginalCwd() {
        if (originalCwd == null) CwdState.clearForTesting();
        else CwdState.setOriginalCwd(originalCwd);
    }

    @Test
    void environmentBaseUrlReachesClientsWhenCliOptionIsAbsent() {
        assertEquals("https://gateway.example.test",
            CliToolchainAssembler.selectBaseUrl(null, "https://gateway.example.test"));
        assertEquals("https://cli.example.test",
            CliToolchainAssembler.selectBaseUrl("https://cli.example.test", "https://gateway.example.test"));
    }

    @Test
    void guideFeedbackProviderClassificationMatchesReleasedFirstPartySemantics() {
        assertFalse(CliToolchainAssembler.isUsingThirdPartyServices(
            ApiConfig.ApiProvider.ANTHROPIC));
        assertTrue(CliToolchainAssembler.isUsingThirdPartyServices(
            ApiConfig.ApiProvider.BEDROCK));
        assertTrue(CliToolchainAssembler.isUsingThirdPartyServices(
            ApiConfig.ApiProvider.VERTEX));
    }

    @Test
    void subAgentSettingsUseSessionRootRatherThanAgentWorkingDirectory() {
        Path sessionRoot = Path.of("/tmp/session-root").toAbsolutePath();
        Path subAgentCwd = sessionRoot.resolve("nested-agent");
        CwdState.setOriginalCwd(sessionRoot);

        assertEquals(sessionRoot.toString(),
            CliToolchainAssembler.settingsRootForSubAgent(subAgentCwd));
    }

    @Test
    void customMainModelCanStillSupplyAnthropicFallbackCredentials() {
        ConfigLoader loader = loaderWithEnv(Map.of(
            "ANTHROPIC_AUTH_TOKEN", "bearer-fallback"));

        ConfigLoader.Credentials credentials = CliToolchainAssembler.resolveFallbackCredentials(
            loader, ApiConfig.ApiProvider.ANTHROPIC, "sk-ant-fallback");

        assertEquals("sk-ant-fallback", credentials.apiKey());
        assertEquals("bearer-fallback", credentials.authToken());
    }

    @Test
    void nonAnthropicProviderDoesNotConsumeAnthropicCredentials() {
        ConfigLoader.Credentials credentials = CliToolchainAssembler.resolveFallbackCredentials(
            loaderWithEnv(Map.of("ANTHROPIC_API_KEY", "unused")),
            ApiConfig.ApiProvider.BEDROCK, null);

        assertNull(credentials.apiKey());
        assertNull(credentials.authToken());
    }

    @Test
    void mcpOAuthNeverMasqueradesAsClaudeAccountAuthSuccess() throws Exception {
        String source = Files.readString(Path.of(
            "src/main/java/com/claudecode/cli/CliToolchainAssembler.java"));

        assertTrue(Strings.CS.contains(source,
            "MCP OAuth is intentionally not mapped to Claude-account auth_success hooks"));
        assertFalse(Strings.CS.contains(source, "\"auth_success\""),
            "auth_success may only be emitted by a future Claude-account OAuth boundary");
    }

    @Test
    void elicitationResultHookCanOverrideValidatedResponse() {
        JsonNode original = JsonUtils.getMapper().createObjectNode()
            .put("action", "accept")
            .set("content", JsonUtils.getMapper().createObjectNode().put("answer", "original"));
        JsonNode fields = JsonUtils.getMapper().createObjectNode()
            .put("hookEventName", "ElicitationResult")
            .put("action", "decline");
        HookDispatcher.HookOutcome outcome = new HookDispatcher.HookOutcome(
            true, null, List.of(), false, null, null, List.of(),
            List.of(new HookDispatcher.HookSpecificOutput("ElicitationResult", fields)));

        JsonNode result = CliToolchainAssembler.applyElicitationResultOutcome(original, outcome);

        assertEquals("decline", result.path("action").asText());
        assertEquals("original", result.path("content").path("answer").asText());
    }

    @Test
    void elicitationResultHookBlockAlwaysDeclines() {
        JsonNode original = JsonUtils.getMapper().createObjectNode().put("action", "accept");

        JsonNode result = CliToolchainAssembler.applyElicitationResultOutcome(
            original, HookDispatcher.HookOutcome.BLOCK);

        assertEquals("decline", result.path("action").asText());
        assertFalse(result.has("content"));
    }

    @Test
    void elicitationResultHookRejectsUnknownActionOverride() {
        JsonNode original = JsonUtils.getMapper().createObjectNode().put("action", "cancel");
        JsonNode fields = JsonUtils.getMapper().createObjectNode()
            .put("hookEventName", "ElicitationResult")
            .put("action", "execute");
        HookDispatcher.HookOutcome outcome = new HookDispatcher.HookOutcome(
            true, null, List.of(), false, null, null, List.of(),
            List.of(new HookDispatcher.HookSpecificOutput("ElicitationResult", fields)));

        JsonNode result = CliToolchainAssembler.applyElicitationResultOutcome(original, outcome);

        assertEquals("cancel", result.path("action").asText());
    }

    @Test
    void workflowToolFallsBackToFullDescriptionWhenSkillToolIsUnregistered() throws Exception {
        CliLaunchRequest request = new CliLaunchRequest(
            null, null, null, null,
            new CliLaunchRequest.PermissionOptions(false, false, null, List.of(), List.of("Skill"), null),
            null, null);
        CliOutput errOut = CliOutput.borrowed(new PrintWriter(new StringWriter()));
        try (McpToolProvider mcp = new McpToolProvider();
             CliResourceScope resources = new CliResourceScope()) {
            CliWorkspaceBootstrap.Workspace workspace = CliWorkspaceBootstrap.bootstrap(
                request, CliWorkspaceBootstrap.parseSettingSources(null), errOut);
            CliToolchainAssembler.Toolchain toolchain = CliToolchainAssembler.assemble(
                workspace, mcp, new AtomicReference<>(), new AtomicReference<>(),
                new DefaultQuerySessionFactory(), resources, errOut);

            assertTrue(toolchain.toolRegistry().get("Skill").isEmpty(),
                "Skill tool must be unregistered when disallowed via --disallowedTools");
            String workflowDesc = toolchain.toolRegistry().get("Workflow").orElseThrow().description();
            assertEquals(ToolTexts.description("Workflow"), workflowDesc,
                "WorkflowTool must fall back to full description when Skill tool is unregistered");
        }
    }

    @Test
    void workflowAuthoringSkillSupplierHonorsRegistrationCapabilityFilterAndSafeSkillLoad() {
        ToolRegistry registry = new ToolRegistry();
        SessionIdentity sessionId = SessionIdentity.of("sess-wf-cap");
        Skill authoringSkill = new Skill(
            "workflow-authoring", "Workflow authoring", List.of(), "",
            Path.of("/tmp/workflow-authoring"), Skill.SkillSource.BUNDLED, null, null, null, Map.of());
        AtomicBoolean skillEnabledInSession = new AtomicBoolean(true);
        SessionCapabilityFilter filter = new SessionCapabilityFilter() {
            @Override public boolean isBuiltInToolEnabled(String sid, String name) {
                return !Strings.CS.equals("Skill", name) || skillEnabledInSession.get();
            }
            @Override public boolean isMcpServerEnabled(String sid, String name) { return true; }
            @Override public boolean isMcpToolEnabled(String sid, String name) { return true; }
            @Override public boolean isSkillEnabled(String sid, String name) { return true; }
            @Override public Set<String> frozenInitialEagerTools(String sid, Supplier<Set<String>> s) { return Set.of(); }
        };

        BooleanSupplier supplier = CliToolchainAssembler.workflowAuthoringSkillAvailableSupplier(
            true, false, registry, filter, sessionId, () -> List.of(authoringSkill));
        // Skill tool not registered -> false
        assertFalse(supplier.getAsBoolean());

        // Register Skill tool -> true
        registry.register(new SkillTool(new SkillLoader(), new ShellVariableInjector(sessionId)));
        assertTrue(supplier.getAsBoolean());

        // Disable Skill tool via capability filter -> false
        skillEnabledInSession.set(false);
        assertFalse(supplier.getAsBoolean());

        // Re-enable Skill tool, but skill loader throws -> safely returns false
        skillEnabledInSession.set(true);
        BooleanSupplier failingSupplier = CliToolchainAssembler.workflowAuthoringSkillAvailableSupplier(
            true, false, registry, filter, sessionId, () -> { throw new IllegalStateException("boom"); });
        assertFalse(failingSupplier.getAsBoolean());
    }

    private static ConfigLoader loaderWithEnv(Map<String, String> env) {
        return new ConfigLoader() {
            @Override
            String getEnvironmentVariable(String name) {
                return env.get(name);
            }

            @Override
            String getStoredApiKey() {
                return null;
            }
        };
    }

}
