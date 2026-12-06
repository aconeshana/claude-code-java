package com.claudecode.ui.lanterna.repl;

import org.apache.commons.lang3.Strings;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/** Executable ownership rules for the Lanterna REPL feature boundary. */
class ReplFeatureArchitectureTest {

    private static final Path SCREEN = Path.of(
        "src/main/java/com/claudecode/ui/lanterna/repl/LanternaReplScreen.java");
    private static final Path UI_SETTINGS = Path.of(
        "src/main/java/com/claudecode/ui/settings/UiSettings.java");
    private static final Path POKEMON_FEATURE = Path.of(
        "src/main/java/com/claudecode/ui/lanterna/features/pokemon/PokemonFeature.java");
    private static final Path SESSION_HOST_PUBLISHER = Path.of(
        "src/main/java/com/claudecode/ui/lanterna/repl/SessionHostPublisher.java");
    private static final Path COMPOSER = Path.of(
        "src/main/java/com/claudecode/ui/lanterna/repl/ReplComposer.java");
    private static final Path LAYOUT = Path.of(
        "src/main/java/com/claudecode/ui/lanterna/repl/ReplSceneLayout.java");
    private static final Path FEATURES = Path.of(
        "src/main/java/com/claudecode/ui/lanterna/features");

    @Test
    void featuresNeverReachIntoASiblingFeature() throws IOException {
        Pattern featureRef = Pattern.compile("\\bcom\\.claudecode\\.ui\\.lanterna\\.features\\.([a-z]\\w*)\\.");
        List<String> offenders = new ArrayList<>();
        try (var paths = Files.walk(FEATURES)) {
            for (Path source : paths.filter(p -> Strings.CS.endsWith(p.toString(), ".java")).toList()) {
                Path relative = FEATURES.relativize(source);
                if (relative.getNameCount() < 2) continue;
                String owner = relative.getName(0).toString();
                List<String> lines = Files.readAllLines(source);
                for (int i = 0; i < lines.size(); i++) {
                    String line = lines.get(i).strip();
                    if (Strings.CS.startsWithAny(line, "package ", "*", "/*", "//")) continue;
                    Matcher matcher = featureRef.matcher(line);
                    while (matcher.find()) {
                        if (!Strings.CS.equals(owner, matcher.group(1))) {
                            offenders.add(relative + ":" + (i + 1) + " -> features." + matcher.group(1));
                        }
                    }
                }
            }
        }
        assertTrue(offenders.isEmpty(), () -> """
            a feature package must not import a sibling feature. Move what both need into the \
            features package root (next to ReplFeature) or a neutral package such as \
            com.claudecode.ui.settings, or route it through a ReplCommandUiBridge capability:
            """ + String.join("\n", offenders));
    }

    @Test
    void screenDependsOnFeatureFacadesInsteadOfConcreteFeatureViews() throws IOException {
        String source = Files.readString(SCREEN) + Files.readString(COMPOSER);

        for (String forbidden : List.of(
                "EffortSliderDialog", "ModelPickerDialog", "ThemePickerDialog",
                "SettingsTabContainer", "PermissionsPanel", "AgentsPanel",
                "AddDirDialog", "SandboxSettingsDialog", "ReplSettingsController",
                "MemorySelectorDialog", "HooksConfigMenuDialog", "MCPSettingsDialog",
                "BypassPermissionsModeDialog", "WorktreeExitDialog", "MessageSelectorDialog",
                // Phase 2: dialogs owned by ConversationToolsFeature / DiagnosticsFeature /
                // BackgroundTasksFeature / PluginsFeature / GoalFeature.
                "ExportDialog", "CopyPickerDialog", "DiffDialog", "HelpPanel", "TagRemovalDialog",
                "DoctorDialog", "SkillsDialog", "StatsDialog", "BackgroundTasksDialog",
                "WorkflowsDialog", "PluginSettingsPanel", "GoalDialog")) {
            assertFalse(Strings.CS.contains(source, forbidden),
                () -> "the composition root must not own a concrete feature view: " + forbidden);
        }
        assertTrue(Strings.CS.contains(Files.readString(COMPOSER),
                "application.commandUi().install(new ReplCommandUiBridge.Capabilities("),
            "the composer should install typed feature capabilities into the command UI bridge");
    }

    @Test
    void screenDelegatesCompositionToReplComposer() throws IOException {
        String source = Files.readString(SCREEN);

        assertTrue(Strings.CS.contains(source, "new ReplComposer(ctx, new ComposerHost(), scene).compose()"));
        for (String forbidden : List.of(
                "scene.mount(", "scene.register(", "scene.registerAll(", "scene.attach(", "scene.seal(",
                "new SessionController(", "new TurnEngine(", "new LanternaSessionSink(",
                "new ReplSubmissionCoordinator(", "new SlashCommandDispatcher(",
                "new ToolApprovalInteraction(", "new StatusLineController(", "new InputPanel(",
                "new MessagePanel(", "dispatcher.setInlineHeaderLookup(", "dispatcher.setToolTagLookup(")) {
            assertFalse(Strings.CS.contains(source, forbidden),
                () -> "scene construction and wiring belong to ReplComposer: " + forbidden);
        }
        // The Host port is the only way the graph reaches back into the screen; keep it narrow.
        String composer = Files.readString(COMPOSER);
        int start = composer.indexOf("interface Host {");
        int end = composer.indexOf("\n    }", start);
        assertTrue(start >= 0 && end > start);
        long hostMethods = composer.substring(start, end).lines()
            .filter(line -> Strings.CS.endsWith(line.strip(), ");")).count();
        assertTrue(hostMethods <= 12,
            "ReplComposer.Host grew to " + hostMethods + " methods; move behaviour into a feature instead");
        assertFalse(Strings.CS.contains(composer, "LanternaReplScreen"),
            "ReplComposer must depend on Host/ReplContext, never on the screen class");
    }

    @Test
    void sceneLayoutIsTheOnlyMountSite() throws IOException {
        String layout = Files.readString(LAYOUT);
        assertTrue(Strings.CS.contains(layout, "scene.mount("));
        assertFalse(Strings.CS.contains(Files.readString(COMPOSER), "scene.mount("),
            "z-order is declared once, in ReplSceneLayout");
    }

    @Test
    void screenIsNotTheCommandLauncherFacadeForExtractedFeatures() throws IOException {
        String source = Files.readString(SCREEN);

        for (String launcher : List.of(
                "openSandboxSettingsDialog", "openEffortDialog", "openModelPicker",
                "openThemeDialog", "openConfigDialog", "openStatusDialog",
                "openUsageDialog", "openPermissionsDialog", "openAgentsDialog",
                "openAddDirDialog",
                "openHelpPanel", "openDiffDialog", "openExportDialog", "openCopyPicker",
                "showContextVisualization", "openTagRemovalDialog", "openDoctorDialog",
                "openStatsDialog", "openSkillsDialog", "openHooksDialog", "openMcpDialog",
                "openTasksDialog", "openWorkflowsDialog", "openPluginPanel", "openGoalDialog",
                "handleCompactProgress", "openBtwDialog", "openPokemonHatchDialog",
                "setWelcomePokemon", "showWelcomePokemon", "resumeSession", "openMessageSelector")) {
            assertFalse(Strings.CS.contains(source, "\n    public void " + launcher + "("),
                () -> "command launchers should bind to feature capabilities, not LRS: " + launcher);
        }
    }

    @Test
    void featureFacadesImplementTheirBridgeCapability() throws IOException {
        for (var entry : List.of(
                List.of("features/conversation/ConversationToolsFeature.java", "ReplCommandUiBridge.Conversation"),
                List.of("features/diagnostics/DiagnosticsFeature.java", "ReplCommandUiBridge.Diagnostics"),
                List.of("features/tasks/BackgroundTasksFeature.java", "ReplCommandUiBridge.Tasks"),
                List.of("features/plugins/PluginsFeature.java", "ReplCommandUiBridge.Plugins"),
                List.of("features/goal/GoalFeature.java", "ReplCommandUiBridge.Goal"),
                List.of("features/pokemon/PokemonFeature.java", "ReplCommandUiBridge.Pokemon"),
                List.of("features/btw/BtwFeature.java", "ReplCommandUiBridge.Btw"),
                List.of("features/settings/HooksController.java", "ReplCommandUiBridge.Hooks"),
                List.of("features/settings/MCPController.java", "ReplCommandUiBridge.Mcp"),
                List.of("repl/SessionController.java", "ReplCommandUiBridge.Session"),
                List.of("repl/CompactProgressPresenter.java", "ReplCommandUiBridge.Compact"))) {
            String file = entry.getFirst();
            String capability = entry.getLast();
            String source = Files.readString(
                Path.of("src/main/java/com/claudecode/ui/lanterna/" + file));
            assertTrue(Strings.CS.contains(source, "implements " + capability)
                    || Strings.CS.contains(source, ", " + capability),
                () -> file + " must expose its launchers through " + capability);
        }
    }

    @Test
    void screenDelegatesTranscriptAndMessageActionsState() throws IOException {
        String source = Files.readString(SCREEN);

        assertTrue(Strings.CS.contains(source, "TranscriptController"));
        assertTrue(Strings.CS.contains(source, "MessageActionsController"));
        for (String forbidden : List.of(
                "TranscriptWindow", "activeTranscriptTaskId", "transcriptMode",
                "messageActionsMode",
                "private void toggleTranscriptMode(", "private void toggleTranscriptShowAll(",
                "private void toggleMessageActions(", "private void messageActionsPrev(",
                "private void messageActionsNext(", "private void messageActionsCopy(",
                "private void messageActionsEdit(")) {
            assertFalse(Strings.CS.contains(source, forbidden),
                () -> "LanternaReplScreen must delegate transcript/message-action ownership: " + forbidden);
        }
    }

    @Test
    void screenIsNotTheSessionCommandFacade() throws IOException {
        String source = Files.readString(SCREEN);

        for (String method : List.of(
                "clearConversation", "switchActiveSession", "resetSessionCost",
                "restoreSessionColor")) {
            assertFalse(Strings.CS.contains(source, "\n    public void " + method + "("),
                () -> "session lifecycle commands belong to SessionController: " + method);
        }
    }

    @Test
    void screenDelegatesSceneAndWindowMechanics() throws IOException {
        String source = Files.readString(SCREEN);

        assertTrue(Strings.CS.contains(source, "ReplScene"));
        assertFalse(Strings.CS.contains(source, "new Panel(new SmartLayout())"));
        assertFalse(Strings.CS.contains(source, "mainWindow = new BasicWindow()"));
        assertFalse(Strings.CS.contains(source, "private final OverlayHost"));
    }

    @Test
    void customModelEditorIsMountedAlongsideModelPicker() throws IOException {
        String source = Files.readString(LAYOUT);

        assertTrue(Strings.CS.contains(source,
            "preferences.modelView(),\n            preferences.customModelView(),"),
            "an overlay that is registered for input must also be mounted to render");
    }

    @Test
    void modelAndThinkingPreferencesUseUserSettingsTier() throws IOException {
        String source = Files.readString(SCREEN);

        assertTrue(Strings.CS.contains(source,
            "UiSettings.writeUserSettingAsync(\"model\", model)"));
        assertTrue(Strings.CS.contains(source,
            "setModel(String model)"));
        assertTrue(Strings.CS.contains(source,
            "executeStatusLineCommandImmediately();"),
            "a live /model change must immediately refresh the HUD/status line");
        assertTrue(Strings.CS.contains(source,
            "UiSettings.writeUserSettingAsync(\"alwaysThinkingEnabled\", enabled ? null : false)"),
            "enabling the default-on Thinking mode must remove the user override");
        assertFalse(Strings.CS.contains(source,
            "UiSettings.writeGlobal(\"model\", model)"));
    }

    @Test
    void pokemonPersistenceObservesAsyncWriteFailures() throws IOException {
        String source = Files.readString(POKEMON_FEATURE);
        int start = source.indexOf("UiSettings.writeGlobalAsync(\"welcomePokemon\"");
        int end = source.indexOf("Runnable applyExperience", start);
        assertTrue(start >= 0 && end > start);
        String persistence = source.substring(start, end);

        assertTrue(Strings.CS.contains(persistence, ".whenComplete("));
        assertTrue(Strings.CS.contains(persistence, "Failed to persist welcomePokemon"));
    }

    @Test
    void uiSettingsDoesNotBridgeClaudeMdExcludes() throws IOException {
        String source = Files.readString(UI_SETTINGS);

        assertFalse(Strings.CS.contains(source, "claudeMdExcludes"),
            "CLAUDE.md filtering belongs to the services memory scanner, not the UI port");
    }

    @Test
    void completedTurnImmediatelyChecksDueScheduledTasks() throws IOException {
        String source = Files.readString(COMPOSER);
        int idle = source.indexOf("runtime.loopWakeups().onTurnIdle();");
        int callbackEnd = source.indexOf("},\n            tokens -> pokemonRef[0].addExperience", idle);
        assertTrue(idle >= 0 && callbackEnd > idle);

        String idleCallback = source.substring(idle, callbackEnd);
        assertTrue(Strings.CS.contains(idleCallback, "cronScheduler.checkNow()"),
            "197 checks scheduled tasks as soon as loading returns to idle");
    }

    @Test
    void screenDelegatesTaskBoardOwnership() throws IOException {
        String source = Files.readString(SCREEN);

        assertTrue(Strings.CS.contains(source, "TaskBoardFeature"));
        for (String forbidden : List.of(
                "private void toggleTaskBoard(", "private void expandTaskBoard(",
                "private void applyTaskBoardSnapshot(")) {
            assertFalse(Strings.CS.contains(source, forbidden),
                () -> "task board lifecycle/projection ownership belongs to TaskBoardFeature: "
                    + forbidden);
        }
    }

    @Test
    void screenDelegatesBtwExchangeOwnership() throws IOException {
        String source = Files.readString(SCREEN);

        assertTrue(Strings.CS.contains(Files.readString(COMPOSER), "new BtwFeature("));
        for (String forbidden : List.of(
                "private void forkBtwExchange(", "private void spawnBtwForkAgent(",
                "private void branchBtwExchange(")) {
            assertFalse(Strings.CS.contains(source, forbidden),
                () -> "the /btw side-question exchange belongs to BtwFeature: " + forbidden);
        }
    }

    @Test
    void sessionHostModelChangeDoesNotPersistTheUserDefault() throws IOException {
        String source = Files.readString(SESSION_HOST_PUBLISHER);
        int start = source.indexOf("private SessionHostModelState setSessionModel(");
        int end = source.indexOf("private SessionHostEffortState currentSessionEffortState(", start);
        assertTrue(start >= 0 && end > start);
        String method = source.substring(start, end);

        assertTrue(Strings.CS.contains(method,
            "queryEngine.configuration().setModel(preference)"));
        assertTrue(Strings.CS.contains(method,
            "feedback.modelChanged(queryEngine.configuration().getConfig().model())"));
        assertFalse(method.matches("(?s).*\\n\\s*applyModelSelection\\(.*"),
            "Feishu/Session Host model.set must remain session-scoped");
        assertFalse(method.matches("(?s).*\\n\\s*saveModelSetting\\(.*"),
            "remote model changes must not rewrite ~/.claude/settings.json");
    }

    @Test
    void screenDelegatesSessionHostPublication() throws IOException {
        String source = Files.readString(SCREEN);

        assertTrue(Strings.CS.contains(source, "SessionHostPublisher"));
        for (String forbidden : List.of(
                "private void publishActiveSession(", "private SessionHostSession buildHostSession(",
                "private SessionHostModelState", "private SessionHostEffortState",
                "SessionHostRegistry", "RemoteSubmissionPrompt", "RemoteAttachmentStore")) {
            assertFalse(Strings.CS.contains(source, forbidden),
                () -> "Session Host publication and remote control belong to SessionHostPublisher: "
                    + forbidden);
        }
        assertFalse(Strings.CS.contains(Files.readString(SESSION_HOST_PUBLISHER),
            "com.googlecode.lanterna"),
            "SessionHostPublisher must stay free of Lanterna dependencies");
    }
}
