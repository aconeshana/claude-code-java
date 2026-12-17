package com.claudecode.cli;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.claudecode.core.effort.EffortHelpers;
import com.claudecode.core.engine.StreamingClient;
import com.claudecode.core.message.Usage;
import com.claudecode.gateway.GatewayHeadlessSessions;
import com.claudecode.permissions.PermissionGate;
import com.claudecode.permissions.RuleSource;
import com.claudecode.permissions.ToolPermissionContext;
import com.claudecode.runtime.query.DefaultQuerySessionFactory;
import com.claudecode.runtime.sessionhost.SessionHostEffortState;
import com.claudecode.runtime.sessionhost.SessionHostSubmission;
import com.claudecode.tools.ToolRegistry;
import com.claudecode.tools.skills.InvokedSkillRegistry;
import com.claudecode.tools.skills.Skill;
import com.claudecode.tools.skills.SkillLoader;
import com.claudecode.tools.tasks.TaskRegistry;
import com.claudecode.tools.tasks.TaskStore;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import org.apache.commons.lang3.Strings;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The effort projection the gateway and webui read from a headless session. */
class CliHeadlessSessionEffortTest {

    private static final String MODEL = "claude-sonnet-5";

    @TempDir
    Path project;

    @BeforeEach
    void isolateGlobalRegistry() {
        TaskRegistry.setGlobalForTest(new TaskRegistry(TaskStore.inMemory()));
    }

    @AfterEach
    void restoreGlobalRegistry() {
        TaskRegistry.resetGlobalForTest();
    }

    private static final class EmptyStreamingClient implements StreamingClient {
        @Override
        public Iterator<StreamingClient.StreamingEvent> createStream(
                StreamingClient.StreamRequest request) {
            return new Iterator<>() {
                @Override public boolean hasNext() { return false; }
                @Override public StreamingClient.StreamingEvent next() {
                    throw new NoSuchElementException();
                }
            };
        }

        @Override
        public String getModel() {
            return MODEL;
        }
    }

    private SessionHostEffortState openEffortState() {
        return openSession().session().efforts().get();
    }

    private GatewayHeadlessSessions.Opened openSession() {
        CliHeadlessSessionFactory factory = new CliHeadlessSessionFactory(
            new EmptyStreamingClient(), new ToolRegistry(), new DefaultQuerySessionFactory(),
            new PermissionGate(ToolPermissionContext.of(project)),
            MODEL, null, true);
        CliHeadlessGatewaySessions sessions =
            new CliHeadlessGatewaySessions(factory, project.toString());
        return sessions.open(
            new GatewayHeadlessSessions.OpenRequest("effort-session", project.toString()));
    }

    @Test
    void headlessSessionsAskForSummarizedThinkingLikeTheWebUiNeeds() {
        // WebUI sessions are always assembled through this factory. Without an
        // explicit display the API default on Opus 4.7+/Sonnet 5 is "omitted",
        // which is what made Opus thinking rows render blank next to glm's text.
        CliHeadlessSessionFactory factory = new CliHeadlessSessionFactory(
            new EmptyStreamingClient(), new ToolRegistry(), new DefaultQuerySessionFactory(),
            new PermissionGate(ToolPermissionContext.of(project)),
            MODEL, null, true);

        CliHeadlessSessionFactory.Assembled assembled =
            factory.assemble("thinking-display-session", project.toString(), List.of());

        assertThat(assembled.engine().configuration().getConfig().thinkingDisplay())
            .as("the WebUI renders thinking rows, so it must ask for readable summaries")
            .isEqualTo("summarized");
    }

    @Test
    void explicitThinkingDisplayOverridesTheWebDefault() {
        CliHeadlessSessionFactory factory = new CliHeadlessSessionFactory(
            new EmptyStreamingClient(), new ToolRegistry(), new DefaultQuerySessionFactory(),
            new PermissionGate(ToolPermissionContext.of(project)),
            () -> MODEL, null, true, null, null, null, null, "omitted");

        CliHeadlessSessionFactory.Assembled assembled =
            factory.assemble("thinking-display-override", project.toString(), List.of());

        assertThat(assembled.engine().configuration().getConfig().thinkingDisplay())
            .isEqualTo("omitted");
    }

    private static boolean workflowsEnabled() {
        return CliEngineAssembler.workflowsEnabled();
    }

    @Test
    void ordinaryLevelsAreOfferedAlongsideAuto() {
        SessionHostEffortState state = openEffortState();
        assertThat(state.efforts()).startsWith("auto");
        assertThat(state.efforts()).contains("low", "medium", "high", "xhigh");
        // Nothing configured yet: the wire-facing value is the model default, never blank.
        assertThat(state.current()).isEqualTo("auto");
        assertThat(state.effective()).isNotBlank();
    }

    @Test
    void ultracodeIsOfferedWhenWorkflowsBackIt() {
        assumeTrue(workflowsEnabled(), "dynamic workflows are disabled in this environment");
        assertThat(openEffortState().efforts()).contains(EffortHelpers.ULTRACODE);
    }

    @Test
    void ultracodeIsHiddenWhenWorkflowsAreOff() {
        assumeTrue(!workflowsEnabled(), "dynamic workflows are enabled in this environment");
        assertThat(openEffortState().efforts()).doesNotContain(EffortHelpers.ULTRACODE);
    }

    @Test
    void ultracodeIsSettableAndShownAsItselfButFoldsToXhighOnTheWire() {
        assumeTrue(workflowsEnabled(), "dynamic workflows are disabled in this environment");
        GatewayHeadlessSessions.Opened opened = openSession();

        SessionHostEffortState state =
            opened.session().efforts().set(EffortHelpers.ULTRACODE);

        // Accepted rather than rejected with "effort is not available for this session".
        assertThat(state.current()).isEqualTo(EffortHelpers.ULTRACODE);
        // ...and still offered afterwards, so the webui control keeps rendering the slot.
        assertThat(state.efforts()).contains(EffortHelpers.ULTRACODE);
        // The wire-facing level stays folded: ultracode never reaches the API.
        assertThat(state.effective()).isEqualTo("xhigh");
        assertThat(EffortHelpers.resolveAppliedEffort(MODEL, EffortHelpers.ULTRACODE))
            .isEqualTo("xhigh");
    }

    @Test
    void theProjectionMatchesTheOneTheTuiRenders() {
        GatewayHeadlessSessions.Opened opened = openSession();
        opened.session().efforts().set("xhigh");
        SessionHostEffortState state = opened.session().efforts().get();

        EffortHelpers.EffortProjection expected =
            EffortHelpers.projectEffort(MODEL, "xhigh", workflowsEnabled(), null);
        assertThat(state.effective()).isEqualTo(expected.effective());
        // "auto" is the host's own clear-the-override row; the rest is the shared projection.
        assertThat(state.efforts()).containsExactlyElementsOf(
            Stream.concat(
                Stream.of("auto"), expected.choices().stream()).toList());
    }

    @Test
    void anUnknownLevelIsStillRejected() {
        GatewayHeadlessSessions.Opened opened = openSession();
        assertThatThrownBy(() -> opened.session().efforts().set("turbo"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("not available");
    }

    @Test
    void autoClearsTheOverride() {
        GatewayHeadlessSessions.Opened opened = openSession();
        opened.session().efforts().set("low");
        assertThat(opened.session().efforts().get().current()).isEqualTo("low");

        SessionHostEffortState cleared = opened.session().efforts().set("auto");
        assertThat(cleared.current()).isEqualTo("auto");
    }

    @Test
    void headlessSessionIsolatesProjectSkillsPerWorkspaceAndInstallsAllowedTools() throws Exception {
        Path wsA = Files.createDirectories(project.resolve("ws-a"));
        Path wsB = Files.createDirectories(project.resolve("ws-b"));
        String skillName = "deploy-" + UUID.randomUUID();
        Files.createDirectories(wsA.resolve(".claude/skills/" + skillName));
        Files.writeString(wsA.resolve(".claude/skills/" + skillName + "/SKILL.md"), """
            ---
            name: %s
            disable-model-invocation: true
            ---
            DEPLOY_FROM_WORKSPACE_A
            """.formatted(skillName));
        Files.createDirectories(wsA.resolve(".claude/skills/only-a"));
        Files.writeString(wsA.resolve(".claude/skills/only-a/SKILL.md"), """
            ---
            name: only-a
            disable-model-invocation: true
            ---
            ONLY_IN_WORKSPACE_A
            """);
        Files.createDirectories(wsB.resolve(".claude/skills/" + skillName));
        Files.writeString(wsB.resolve(".claude/skills/" + skillName + "/SKILL.md"), """
            ---
            name: %s
            disable-model-invocation: true
            allowed-tools: [Bash(git status)]
            ---
            DEPLOY_FROM_WORKSPACE_B
            """.formatted(skillName));

        SkillLoader sharedLoader = new SkillLoader();
        sharedLoader.addSource(Skill.SkillSource.PROJECT, wsA.resolve(".claude/skills"));
        sharedLoader.addSource(Skill.SkillSource.PROJECT, wsB.resolve(".claude/skills"));

        PermissionGate rootGate = new PermissionGate(ToolPermissionContext.of(wsA));
        AtomicReference<PermissionGate> sessionGateRef = new AtomicReference<>();
        ToolRegistry toolRegistry = new ToolRegistry() {
            @Override
            public void setSessionPermissionGate(String sessionId, PermissionGate gate) {
                super.setSessionPermissionGate(sessionId, gate);
                sessionGateRef.set(gate);
            }
        };
        AtomicReference<String> capturedUserText = new AtomicReference<>("");
        AtomicBoolean sawCommandRuleDuringTurn = new AtomicBoolean(false);
        StreamingClient capturingClient = new StreamingClient() {
            @Override
            public Iterator<StreamingEvent> createStream(StreamRequest request) {
                StringBuilder sb = new StringBuilder();
                for (var msg : request.messages()) {
                    if (Strings.CS.equals("user", msg.role()) && msg.content() != null) {
                        sb.append(msg.content()).append('\n');
                    }
                }
                capturedUserText.set(sb.toString());
                PermissionGate activeGate = sessionGateRef.get();
                ToolPermissionContext ctx = activeGate != null ? activeGate.currentContext() : null;
                if (ctx != null && ctx.rules().stream()
                        .anyMatch(r -> r.source() == RuleSource.COMMAND)) {
                    sawCommandRuleDuringTurn.set(true);
                }
                return List.<StreamingEvent>of(
                    new StreamingEvent.MessageStartEvent("m1", MODEL, List.of(), Usage.EMPTY),
                    new StreamingEvent.ContentBlockDeltaEvent(0, "text_delta", "OK"),
                    new StreamingEvent.MessageDeltaEvent("end_turn", Usage.EMPTY)
                ).iterator();
            }

            @Override public String getModel() { return MODEL; }
        };

        CliHeadlessSessionFactory factory = new CliHeadlessSessionFactory(
            capturingClient, toolRegistry, new DefaultQuerySessionFactory(),
            rootGate, MODEL, null, true, null, null, sharedLoader);
        CliHeadlessGatewaySessions sessions =
            new CliHeadlessGatewaySessions(factory, wsA.toString());

        GatewayHeadlessSessions.Opened openedB = sessions.open(
            new GatewayHeadlessSessions.OpenRequest("sess-b", wsB.toString()));
        openedB.session().submit(new SessionHostSubmission("/" + skillName, null, null, null))
            .toCompletableFuture().get(10, TimeUnit.SECONDS);

        assertThat(capturedUserText.get())
            .contains("DEPLOY_FROM_WORKSPACE_B")
            .doesNotContain("DEPLOY_FROM_WORKSPACE_A");
        assertThat(sawCommandRuleDuringTurn.get())
            .as("allowed-tools from /deploy must be installed into PermissionGate during the turn")
            .isTrue();
        assertThat(sessionGateRef.get().currentContext().rules().stream()
                .noneMatch(r -> r.source() == RuleSource.COMMAND))
            .as("command-scoped allowed-tools must be cleaned up after the turn")
            .isTrue();

        assertThat(InvokedSkillRegistry.global().entriesFor(null).stream()
                .noneMatch(e -> Strings.CS.equals(skillName, e.name())))
            .as("headless session must not record invoked skills into InvokedSkillRegistry.global()")
            .isTrue();

        capturedUserText.set("");
        openedB.session().submit(new SessionHostSubmission("/only-a", null, null, null))
            .toCompletableFuture().get(10, TimeUnit.SECONDS);
        assertThat(capturedUserText.get())
            .as("Workspace A skill must not leak into Workspace B session")
            .contains("/only-a")
            .doesNotContain("ONLY_IN_WORKSPACE_A");
    }
}
