package com.claudecode.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.claudecode.core.engine.StreamingClient;
import com.claudecode.core.engine.ToolSearchGate;
import com.claudecode.core.engine.WebSearchGate;
import com.claudecode.core.model.ModelApiProtocol;
import com.claudecode.core.model.ModelNames;
import com.claudecode.core.model.PermissionModeKind;
import com.claudecode.runtime.capabilities.SessionCapabilityPort;
import com.claudecode.runtime.query.DefaultQuerySessionFactory;
import com.claudecode.runtime.query.QuerySession;
import com.claudecode.runtime.query.QuerySessionSpec;
import com.claudecode.tools.ToolRegistry;
import com.claudecode.tools.ToolSearchTool;
import com.claudecode.tools.skills.SkillLoader;
import com.claudecode.tools.web.WebSearchTool;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.apache.commons.lang3.Strings;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CliWebSearchCapabilitySnapshotTest {

    @TempDir
    Path tempDir;

    private String originalHome;
    private Path project;

    @BeforeEach
    void setUp() throws IOException {
        WebSearchGate.resetForTests();
        originalHome = System.getProperty("user.home");
        Path home = tempDir.resolve("home");
        project = tempDir.resolve("project");
        Files.createDirectories(home);
        Files.createDirectories(project);
        System.setProperty("user.home", home.toString());
    }

    @AfterEach
    void tearDown() {
        WebSearchGate.resetForTests();
        if (originalHome == null) {
            System.clearProperty("user.home");
        } else {
            System.setProperty("user.home", originalHome);
        }
    }

    @Test
    void snapshotFiltersBuiltInToolsUsingActiveModelOverride() {
        Map<String, ModelApiProtocol> protocols = Map.of(
            "gpt-4o-chat", ModelApiProtocol.OPENAI_CHAT,
            "gpt-5-codex", ModelApiProtocol.OPENAI_RESPONSES
        );
        WebSearchGate.configureProtocolResolver(protocols::get);

        ToolRegistry registry = new ToolRegistry();
        registry.register(new WebSearchTool());
        CliSessionCapabilityService service = new CliSessionCapabilityService(
            registry,
            new SkillLoader(),
            null,
            null,
            null,
            () -> "s1",
            () -> project,
            () -> "claude-sonnet-4-5",
            new CapabilityScopeMover(
                tempDir.resolve("home/.claude/skills"),
                tempDir.resolve("home/.claude.json")));

        List<String> chatTools = service.snapshot("s1", "gpt-4o-chat").tools().stream()
            .map(SessionCapabilityPort.BuiltInToolItem::name)
            .toList();
        List<String> responsesTools = service.snapshot("s1", "gpt-5-codex").tools().stream()
            .map(SessionCapabilityPort.BuiltInToolItem::name)
            .toList();

        assertFalse(chatTools.contains("WebSearch"),
            "Capabilities snapshot for OPENAI_CHAT model must omit WebSearch: " + chatTools);
        assertTrue(responsesTools.contains("WebSearch"),
            "Capabilities snapshot for OPENAI_RESPONSES model must include WebSearch: " + responsesTools);
    }

    @Test
    void resolveLiveRuntimeModelHonorsOpusPlanInPlanMode() {
        StreamingClient stubClient = new StreamingClient() {
            @Override
            public Iterator<StreamingEvent> createStream(StreamRequest request) {
                return List.<StreamingEvent>of().iterator();
            }

            @Override
            public String getModel() {
                return "opusplan";
            }
        };
        DefaultQuerySessionFactory factory = new DefaultQuerySessionFactory();
        QuerySessionSpec planSpec = QuerySessionSpec.builder()
            .llmClient(stubClient)
            .model("opusplan")
            .build();
        planSpec.setPermissionModeSupplier(() -> PermissionModeKind.PLAN);
        QuerySession planSession = factory.create(planSpec);

        QuerySessionSpec defaultSpec = QuerySessionSpec.builder()
            .llmClient(stubClient)
            .model("opusplan")
            .build();
        defaultSpec.setPermissionModeSupplier(() -> PermissionModeKind.DEFAULT);
        QuerySession defaultSession = factory.create(defaultSpec);

        assertEquals(ModelNames.defaultOpusModel(),
            CliEngineAssembler.resolveLiveRuntimeModel(planSession, "opusplan"),
            "opusplan in PLAN mode must resolve to defaultOpusModel()");
        assertEquals(ModelNames.defaultMainLoopModel(),
            CliEngineAssembler.resolveLiveRuntimeModel(defaultSession, "opusplan"),
            "opusplan in DEFAULT mode must resolve to defaultMainLoopModel()");
    }

    @Test
    void nonProgressiveInitialEagerBaselineMatchesModelAwareLiveToolNamesForNonAnthropicModels() {
        try {
            ToolSearchGate.configureResolvedBaseUrl("https://api.anthropic.com");
            ToolSearchGate.configureBaseUrlResolver(null);
            ToolSearchGate.configureProtocolResolver(model -> Strings.CS.equals("gpt-4o-chat", model)
                ? ModelApiProtocol.OPENAI_CHAT : ModelApiProtocol.ANTHROPIC);

            ToolRegistry registry = new ToolRegistry();
            registry.register(new ToolSearchTool(registry));
            registry.register(new WebSearchTool());

            Set<String> chatBaseline = registry.getFrozenInitialEagerToolNames("s1", "gpt-4o-chat");
            List<String> chatLive = registry.getLiveSessionToolNames("s1", "gpt-4o-chat");
            assertFalse(chatBaseline.contains("ToolSearch"),
                "Non-progressive baseline for OPENAI_CHAT model must omit ToolSearch: " + chatBaseline);
            assertFalse(chatLive.contains("ToolSearch"),
                "Live tool names for OPENAI_CHAT model must omit ToolSearch: " + chatLive);

            Set<String> claudeBaseline = registry.getFrozenInitialEagerToolNames("s1", "claude-sonnet-4-5");
            assertTrue(claudeBaseline.contains("ToolSearch"),
                "Non-progressive baseline for first-party Anthropic model must retain ToolSearch: " + claudeBaseline);

            // Round 21 #2: CliSessionCapabilityService.snapshot must pass resolvedModel to getFrozenInitialEagerToolNames.
            ToolSearchGate.configureResolvedBaseUrl("https://third-party-proxy.example.com");
            ToolSearchGate.configureBaseUrlResolver(model -> Strings.CS.equals("claude-sonnet-4-5", model)
                ? "https://api.anthropic.com" : null);
            CliSessionCapabilityService service = new CliSessionCapabilityService(
                registry,
                new SkillLoader(),
                null,
                null,
                null,
                () -> "s1",
                () -> project,
                () -> "claude-sonnet-4-5",
                new CapabilityScopeMover(
                    tempDir.resolve("home/.claude/skills"),
                    tempDir.resolve("home/.claude.json")));
            SessionCapabilityPort.BuiltInToolItem toolSearchItem = service.snapshot("s1", "claude-sonnet-4-5")
                .tools().stream()
                .filter(t -> Strings.CS.equals("ToolSearch", t.name()))
                .findFirst().orElseThrow();
            assertEquals("prefix_eager", toolSearchItem.deliveryMode(),
                "Non-progressive snapshot must classify model-enabled ToolSearch as prefix_eager: " + toolSearchItem);
        } finally {
            ToolSearchGate.configureProtocolResolver(null);
            ToolSearchGate.configureBaseUrlResolver(null);
            ToolSearchGate.configureResolvedBaseUrl(null);
        }
    }
}
