package com.claudecode.cli;

import static org.assertj.core.api.Assertions.assertThat;

import com.claudecode.commands.impl.context.GoalCommand;
import com.claudecode.core.engine.SessionCostState;
import com.claudecode.core.engine.StreamingClient;
import com.claudecode.core.message.AttachmentMessage;
import com.claudecode.core.message.GoalStatusAttachment;
import com.claudecode.core.message.Message;
import com.claudecode.core.message.SDKMessage;
import com.claudecode.core.message.Usage;
import com.claudecode.core.serialization.JsonUtils;
import com.claudecode.core.state.CwdState;
import com.claudecode.gateway.GatewayHeadlessSessions;
import com.claudecode.permissions.PermissionGate;
import com.claudecode.permissions.RuleSource;
import com.claudecode.permissions.ToolPermissionContext;
import com.claudecode.runtime.query.DefaultQuerySessionFactory;
import com.claudecode.runtime.sessionhost.SessionHostSession;
import com.claudecode.runtime.sessionhost.SessionHostSubmission;
import com.claudecode.runtime.turn.SessionSink;
import com.claudecode.runtime.turn.TurnOutcome;
import com.claudecode.runtime.turn.UserInput;
import com.claudecode.services.config.SettingsSources;
import com.claudecode.tools.ToolRegistry;
import com.claudecode.tools.tasks.TaskRegistry;
import com.claudecode.tools.tasks.TaskState;
import com.claudecode.tools.tasks.TaskStatus;
import com.claudecode.tools.tasks.TaskStore;
import com.claudecode.tools.tasks.TaskType;
import com.fasterxml.jackson.databind.JsonNode;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.commons.lang3.Strings;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 2.1.311 parity regression tests for /goal, StopConditionEvaluator, token accounting (P2-1),
 * and background_tasks wiring (P1-3, P1-4a, P2-3) in headless WebUI sessions.
 */
class CliHeadlessSessionGoalAndHookWiringTest {

    @TempDir
    Path projectDir;

    private Path previousCwd;

    @BeforeEach
    void setUp() {
        TaskRegistry.setGlobalForTest(new TaskRegistry(TaskStore.inMemory()));
        SessionCostState.get().reset();
        previousCwd = CwdState.getOriginalCwd();
        CwdState.setOriginalCwd(projectDir);
        SettingsSources.configureAllowedSettingSources(
            List.of(RuleSource.LOCAL_SETTINGS), projectDir.toString(), false);
    }

    @AfterEach
    void tearDown() {
        TaskRegistry.resetGlobalForTest();
        SessionCostState.get().reset();
        if (previousCwd == null) {
            CwdState.clearForTesting();
        } else {
            CwdState.setOriginalCwd(previousCwd);
        }
        SettingsSources.configureAllowedSettingSources(
            List.of(RuleSource.USER_SETTINGS, RuleSource.PROJECT_SETTINGS, RuleSource.LOCAL_SETTINGS),
            "/tmp",
            false);
    }

    private static final class GoalScriptedStreamingClient implements StreamingClient {
        final List<StreamRequest> requests = new CopyOnWriteArrayList<>();
        final AtomicInteger mainTurns = new AtomicInteger();
        final AtomicInteger evaluatorCalls = new AtomicInteger();

        @Override
        public Iterator<StreamingEvent> createStream(StreamRequest request) {
            requests.add(request);
            boolean isEvaluator = Strings.CS.equals("hook_prompt", request.querySource());
            String text;
            if (isEvaluator) {
                int evalIdx = evaluatorCalls.incrementAndGet();
                text = evalIdx == 1
                    ? "{\"ok\":false,\"reason\":\"web_ok.txt was not created yet\"}"
                    : "{\"ok\":true,\"reason\":\"web_ok.txt created and verified\"}";
            } else {
                int turnIdx = mainTurns.incrementAndGet();
                text = turnIdx == 1
                    ? "I acknowledge the goal, pausing early before creating web_ok.txt."
                    : "Created web_ok.txt and verified contents.";
            }
            Usage usage = new Usage(420, 80, 0, 0);
            return List.<StreamingEvent>of(
                new StreamingEvent.MessageStartEvent(
                    "msg-" + requests.size(), "claude-sonnet-4-6", List.of(), usage),
                new StreamingEvent.ContentBlockStartEvent(0, "text", null, ""),
                new StreamingEvent.ContentBlockDeltaEvent(0, "text_delta", text),
                new StreamingEvent.ContentBlockStopEvent(0),
                new StreamingEvent.MessageDeltaEvent("end_turn", usage),
                new StreamingEvent.MessageStopEvent()
            ).iterator();
        }

        @Override
        public String getModel() {
            return "claude-sonnet-4-6";
        }
    }

    private static List<SDKMessage> collectMessages(SessionHostSession session) {
        List<SDKMessage> observed = Collections.synchronizedList(new ArrayList<>());
        session.events().subscribe(new SessionSink() {
            @Override public void onTurnStart(UserInput input) {}
            @Override public void onMessage(SDKMessage msg) { observed.add(msg); }
            @Override public void onError(Throwable error, boolean userCancel) {}
            @Override public void onTurnComplete(TurnOutcome outcome) {}
            @Override public void onIdle() {}
        }, false);
        return observed;
    }

    /** P1-4a + P2-1: Fresh Web headless session executes /goal without false "hooks are restricted", enforces Stop evaluator, and reports real non-zero tokens. */
    @Test
    void freshHeadlessSessionEnforcesGoalEvaluatorAndReportsNonZeroTokens() throws Exception {
        GoalScriptedStreamingClient client = new GoalScriptedStreamingClient();
        CliHeadlessSessionFactory factory = new CliHeadlessSessionFactory(
            client, new ToolRegistry(), new DefaultQuerySessionFactory(),
            new PermissionGate(ToolPermissionContext.of(projectDir)),
            "claude-sonnet-4-6", null, true);
        CliHeadlessGatewaySessions gateway = new CliHeadlessGatewaySessions(factory, projectDir.toString());

        SessionHostSession session = gateway.open(
            new GatewayHeadlessSessions.OpenRequest("ws-goal-fresh", projectDir.toString())).session();
        List<SDKMessage> observed = collectMessages(session);

        session.submit(new SessionHostSubmission("/goal Must create web_ok.txt", "m-g1", List.of(), List.of()))
            .toCompletableFuture().get(10, TimeUnit.SECONDS);

        List<String> systemNotices = observed.stream()
            .filter(SDKMessage.System.class::isInstance)
            .map(SDKMessage.System.class::cast)
            .map(s -> s.message().content())
            .toList();

        assertThat(systemNotices)
            .as("Fresh Web session must NOT falsely report hooks are restricted")
            .noneMatch(s -> Strings.CS.contains(s, GoalCommand.HOOKS_ERROR));
        assertThat(client.mainTurns.get())
            .as("Evaluator block on turn 1 must force main loop to re-enter for turn 2")
            .isEqualTo(2);
        assertThat(client.evaluatorCalls.get())
            .as("StopConditionEvaluator must run after turn 1 (unmet) and turn 2 (met)")
            .isEqualTo(2);

        String achieved = systemNotices.stream()
            .filter(s -> Strings.CS.contains(s, "Goal achieved"))
            .findFirst()
            .orElse("");
        assertThat(achieved)
            .as("Goal achieved notice must be emitted and report real non-zero token usage (not 0 tokens)")
            .contains("Goal achieved")
            .doesNotContain("· 0 tokens)");
    }

    /** P1-4c: /goal clear aliases clear an active headless session goal cleanly. */
    @Test
    void headlessSessionGoalClearAliasesClearActiveGoal() throws Exception {
        StreamingClient unmetClient = new StreamingClient() {
            @Override
            public Iterator<StreamingEvent> createStream(StreamRequest request) {
                boolean isEval = Strings.CS.equals("hook_prompt", request.querySource());
                // Return invalid/empty on eval so goal stays active after 1 turn (fail-open skip), allowing us to test /goal clear!
                String text = isEval ? "" : "Working on it";
                Usage u = new Usage(10, 10, 0, 0);
                return List.<StreamingEvent>of(
                    new StreamingEvent.MessageStartEvent("m1", "claude-sonnet-4-6", List.of(), u),
                    new StreamingEvent.ContentBlockStartEvent(0, "text", null, ""),
                    new StreamingEvent.ContentBlockDeltaEvent(0, "text_delta", text),
                    new StreamingEvent.ContentBlockStopEvent(0),
                    new StreamingEvent.MessageDeltaEvent("end_turn", u),
                    new StreamingEvent.MessageStopEvent()
                ).iterator();
            }

            @Override
            public String getModel() {
                return "claude-sonnet-4-6";
            }
        };
        CliHeadlessSessionFactory factory = new CliHeadlessSessionFactory(
            unmetClient, new ToolRegistry(), new DefaultQuerySessionFactory(),
            new PermissionGate(ToolPermissionContext.of(projectDir)),
            "claude-sonnet-4-6", null, true);
        CliHeadlessGatewaySessions gateway = new CliHeadlessGatewaySessions(factory, projectDir.toString());
        SessionHostSession session = gateway.open(
            new GatewayHeadlessSessions.OpenRequest("ws-goal-clear", projectDir.toString())).session();
        List<SDKMessage> observed = collectMessages(session);

        session.submit(new SessionHostSubmission("/goal Keep working", "m-c1", List.of(), List.of()))
            .toCompletableFuture().get(10, TimeUnit.SECONDS);
        session.submit(new SessionHostSubmission("/goal clear", "m-c2", List.of(), List.of()))
            .toCompletableFuture().get(10, TimeUnit.SECONDS);
        session.submit(new SessionHostSubmission("/goal", "m-c3", List.of(), List.of()))
            .toCompletableFuture().get(10, TimeUnit.SECONDS);

        List<String> systemNotices = observed.stream()
            .filter(SDKMessage.System.class::isInstance)
            .map(SDKMessage.System.class::cast)
            .map(s -> s.message().content())
            .toList();
        assertThat(systemNotices).anyMatch(s -> Strings.CS.contains(s, "Goal cleared: Keep working"));
        assertThat(systemNotices).anyMatch(s -> Strings.CS.contains(s, "No goal set"));
    }

    /** P2-3: Headless session Stop hook stdin JSON carries live session background_tasks. */
    @Test
    void headlessSessionStopHookReceivesLiveBackgroundTasksInStdinJson() throws Exception {
        Path dumped = projectDir.resolve("stop-stdin.json");
        Files.createDirectories(projectDir.resolve(".claude"));
        Files.writeString(projectDir.resolve(".claude/settings.local.json"),
            "{\"hooks\":{\"Stop\":[{\"matcher\":\"\",\"hooks\":[{\"type\":\"command\",\"command\":\"cat > '"
                + dumped.toString().replace(File.separatorChar, '/') + "'\"}]}]}}");

        StreamingClient simpleClient = new StreamingClient() {
            @Override
            public Iterator<StreamingEvent> createStream(StreamRequest request) {
                Usage u = new Usage(10, 10, 0, 0);
                return List.<StreamingEvent>of(
                    new StreamingEvent.MessageStartEvent("m1", "claude-sonnet-4-6", List.of(), u),
                    new StreamingEvent.ContentBlockStartEvent(0, "text", null, ""),
                    new StreamingEvent.ContentBlockDeltaEvent(0, "text_delta", "Started background build."),
                    new StreamingEvent.ContentBlockStopEvent(0),
                    new StreamingEvent.MessageDeltaEvent("end_turn", u),
                    new StreamingEvent.MessageStopEvent()
                ).iterator();
            }

            @Override
            public String getModel() {
                return "claude-sonnet-4-6";
            }
        };

        CliHeadlessSessionFactory factory = new CliHeadlessSessionFactory(
            simpleClient, new ToolRegistry(), new DefaultQuerySessionFactory(),
            new PermissionGate(ToolPermissionContext.of(projectDir)),
            "claude-sonnet-4-6", null, true);
        CliHeadlessSessionFactory.Assembled assembled =
            factory.assemble("ws-bg-hook", projectDir.toString(), List.of());

        TaskState shellTask = TaskRegistry.global().store().create(TaskType.LOCAL_BASH, "sleep 30");
        TaskRegistry.global().store().updateStatus(shellTask.id(), TaskStatus.RUNNING);
        TaskRegistry.global().routeNotification(
            shellTask.id(), assembled.engine().conversation().getMessageQueue());

        assembled.host().submit(new SessionHostSubmission("Check status", "m-bg1", List.of(), List.of()))
            .toCompletableFuture().get(10, TimeUnit.SECONDS);

        assertThat(dumped).exists();
        JsonNode stdinJson = JsonUtils.getMapper().readTree(dumped.toFile());
        assertThat(stdinJson.path("background_tasks")).hasSize(1);
        assertThat(stdinJson.path("background_tasks").get(0).path("id").asText()).isEqualTo(shellTask.id());
        assertThat(stdinJson.path("background_tasks").get(0).path("type").asText()).isEqualTo("shell");
    }

    /** Multi-workspace daemon parity: explicit project settings enforce /goal restrictions and HTTP hook policy without mutating global CwdState. */
    @Test
    void headlessSessionAnchorsGoalRestrictionAndHttpPolicyAtProjectWithoutMutatingGlobalCwd(
            @TempDir Path daemonLaunchDir) throws Exception {
        // Daemon launched in daemonLaunchDir (no hook restrictions), while projectDir disables hooks.
        Files.createDirectories(daemonLaunchDir.resolve(".claude"));
        Files.writeString(daemonLaunchDir.resolve(".claude/settings.local.json"), "{}");

        Files.createDirectories(projectDir.resolve(".claude"));
        Files.writeString(projectDir.resolve(".claude/settings.local.json"),
            "{\"disableAllHooks\":true}");

        CwdState.setOriginalCwd(daemonLaunchDir);
        SettingsSources.configureAllowedSettingSources(
            List.of(RuleSource.LOCAL_SETTINGS), daemonLaunchDir.toString(), false);

        GoalScriptedStreamingClient client = new GoalScriptedStreamingClient();
        CliHeadlessSessionFactory factory = new CliHeadlessSessionFactory(
            client, new ToolRegistry(), new DefaultQuerySessionFactory(),
            new PermissionGate(ToolPermissionContext.of(projectDir)),
            "claude-sonnet-4-6", null, true);

        List<Message> priorTranscript = List.of(
            new AttachmentMessage("att-prior-goal",
                GoalStatusAttachment.sentinel(false, "Prior goal that must not restore when disabled")));
        CliHeadlessSessionFactory.Assembled assembled =
            factory.assemble("ws-restricted-project", projectDir.toString(), priorTranscript);

        assertThat(CwdState.getOriginalCwd())
            .as("Global CwdState must stay anchored at daemonLaunchDir")
            .isEqualTo(daemonLaunchDir);
        assertThat(assembled.engine().execution().getHookDispatcher().activeGoal())
            .as("Resumed transcript goal must not restore when target project sets disableAllHooks=true")
            .isEmpty();

        List<SDKMessage> observed = collectMessages(assembled.host());
        assembled.host().submit(new SessionHostSubmission(
                "/goal Should be blocked by project disableAllHooks", "m-r1", List.of(), List.of()))
            .toCompletableFuture().get(10, TimeUnit.SECONDS);

        List<String> systemNotices = observed.stream()
            .filter(SDKMessage.System.class::isInstance)
            .map(SDKMessage.System.class::cast)
            .map(s -> s.message().content())
            .toList();
        assertThat(systemNotices)
            .as("/goal must be rejected with HOOKS_ERROR when target project sets disableAllHooks=true")
            .anyMatch(s -> Strings.CS.contains(s, GoalCommand.HOOKS_ERROR));
        assertThat(client.mainTurns.get())
            .as("Rejected /goal must not invoke the model")
            .isZero();
    }
}
