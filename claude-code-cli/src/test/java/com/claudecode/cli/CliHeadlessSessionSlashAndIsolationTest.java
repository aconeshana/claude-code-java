package com.claudecode.cli;

import static org.assertj.core.api.Assertions.assertThat;

import com.claudecode.core.engine.SessionCostState;
import com.claudecode.core.engine.StreamingClient;
import com.claudecode.core.message.Message;
import com.claudecode.core.message.SDKMessage;
import com.claudecode.core.message.Usage;
import com.claudecode.gateway.GatewayHeadlessSessions;
import com.claudecode.permissions.PermissionGate;
import com.claudecode.permissions.ToolPermissionContext;
import com.claudecode.runtime.query.DefaultQuerySessionFactory;
import com.claudecode.runtime.sessionhost.SessionHostCompactResult;
import com.claudecode.runtime.sessionhost.SessionHostSession;
import com.claudecode.runtime.sessionhost.SessionHostSubmission;
import com.claudecode.runtime.turn.SessionSink;
import com.claudecode.runtime.turn.TurnOutcome;
import com.claudecode.runtime.turn.UserInput;
import com.claudecode.tools.ToolRegistry;
import com.claudecode.tools.tasks.TaskRegistry;
import com.claudecode.tools.tasks.TaskStore;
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

/** Regression & contract tests ensuring headless Web sessions: */
class CliHeadlessSessionSlashAndIsolationTest {

    @TempDir
    Path projectDir;

    @BeforeEach
    void setUp() {
        TaskRegistry.setGlobalForTest(new TaskRegistry(TaskStore.inMemory()));
        SessionCostState.get().reset();
    }

    @AfterEach
    void tearDown() {
        TaskRegistry.resetGlobalForTest();
        SessionCostState.get().reset();
    }

    private static final class RecordingStreamingClient implements StreamingClient {
        final List<StreamRequest> requests = new CopyOnWriteArrayList<>();
        final AtomicInteger normalTurns = new AtomicInteger();

        @Override
        public Iterator<StreamingEvent> createStream(StreamRequest request) {
            requests.add(request);
            boolean isCompact = Strings.CS.contains(request.querySource(), "compact");
            String text = isCompact
                ? "<analysis>Analyzing turn</analysis><summary>Compacted summary of prior turn.</summary>"
                : "Assistant reply #" + normalTurns.incrementAndGet();
            Usage usage = new Usage(100_000, 50_000, 0, 0);
            return List.<StreamingEvent>of(
                new StreamingEvent.MessageStartEvent("msg-" + requests.size(), "claude-sonnet-4-6", List.of(), usage),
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

    @Test
    void twoHeadlessSessionsIsolateSessionCostStateAndRenderRealCostSummary() throws Exception {
        RecordingStreamingClient client = new RecordingStreamingClient();
        CliHeadlessSessionFactory factory = new CliHeadlessSessionFactory(
            client, new ToolRegistry(), new DefaultQuerySessionFactory(),
            new PermissionGate(ToolPermissionContext.of(projectDir)),
            "claude-sonnet-4-6", null, true);
        CliHeadlessGatewaySessions gateway = new CliHeadlessGatewaySessions(factory, projectDir.toString());

        SessionHostSession sessionA = gateway.open(
            new GatewayHeadlessSessions.OpenRequest("ws-cost-a", projectDir.toString())).session();
        SessionHostSession sessionB = gateway.open(
            new GatewayHeadlessSessions.OpenRequest("ws-cost-b", projectDir.toString())).session();

        // Session A executes a real model turn costing > $0.
        sessionA.submit(new SessionHostSubmission("Hello from A", "m-a1", List.of(), List.of()))
            .toCompletableFuture().get(10, TimeUnit.SECONDS);
        assertThat(client.requests).hasSize(1);

        // Global singleton must remain untouched by headless Session A.
        assertThat(SessionCostState.get().totalCostUsd()).isEqualTo(0.0);

        // Submitting /cost on Session B must NOT call the LLM and must report $0.0000 (not Session A's cost!).
        List<SDKMessage> messagesB = collectMessages(sessionB);
        sessionB.submit(new SessionHostSubmission("/cost", "m-b1", List.of(), List.of()))
            .toCompletableFuture().get(10, TimeUnit.SECONDS);
        assertThat(client.requests).hasSize(1);

        String costOutputB = messagesB.stream()
            .filter(SDKMessage.System.class::isInstance)
            .map(SDKMessage.System.class::cast)
            .map(s -> s.message().content())
            .filter(c -> Strings.CS.contains(c, "Total cost:"))
            .findFirst()
            .orElse("");
        assertThat(costOutputB)
            .as("Session B /cost should render CostCommand.sessionSummary() with isolated zero usage")
            .contains("Total cost:")
            .contains("$0.0000")
            .contains("0 input, 0 output");

        // Submitting /cost on Session A must report Session A's non-zero usage!
        List<SDKMessage> messagesA = collectMessages(sessionA);
        sessionA.submit(new SessionHostSubmission("/cost", "m-a2", List.of(), List.of()))
            .toCompletableFuture().get(10, TimeUnit.SECONDS);
        assertThat(client.requests).hasSize(1);

        String costOutputA = messagesA.stream()
            .filter(SDKMessage.System.class::isInstance)
            .map(SDKMessage.System.class::cast)
            .map(s -> s.message().content())
            .filter(c -> Strings.CS.contains(c, "Total cost:"))
            .findFirst()
            .orElse("");
        assertThat(costOutputA)
            .as("Session A /cost should include its 100k input / 50k output tokens")
            .contains("Total cost:")
            .doesNotContain("0 input, 0 output");
    }

    @Test
    void slashClearEmptiesConversationWithoutLeavingNoContentPlaceholder() throws Exception {
        RecordingStreamingClient client = new RecordingStreamingClient();
        CliHeadlessSessionFactory factory = new CliHeadlessSessionFactory(
            client, new ToolRegistry(), new DefaultQuerySessionFactory(),
            new PermissionGate(ToolPermissionContext.of(projectDir)),
            "claude-sonnet-4-6", null, true);
        CliHeadlessGatewaySessions gateway = new CliHeadlessGatewaySessions(factory, projectDir.toString());

        SessionHostSession session = gateway.open(
            new GatewayHeadlessSessions.OpenRequest("ws-clear", projectDir.toString())).session();

        session.submit(new SessionHostSubmission("Remember secret 42", "m-c1", List.of(), List.of()))
            .toCompletableFuture().get(10, TimeUnit.SECONDS);
        assertThat(gateway.liveMessages("ws-clear")).hasValueSatisfying(msgs -> assertThat(msgs).isNotEmpty());

        int callsBeforeClear = client.requests.size();
        session.submit(new SessionHostSubmission("/clear", "m-c2", List.of(), List.of()))
            .toCompletableFuture().get(10, TimeUnit.SECONDS);

        assertThat(client.requests).hasSize(callsBeforeClear);
        List<Message> afterClear = gateway.liveMessages("ws-clear").orElseThrow();
        assertThat(afterClear)
            .as("/clear must genuinely empty live conversation without leaving (no content) rows")
            .isEmpty();
    }

    @Test
    void slashCompactAndCompactControllerCompactHeadlessConversationWithoutRawPromptLeak() throws Exception {
        RecordingStreamingClient client = new RecordingStreamingClient();
        CliHeadlessSessionFactory factory = new CliHeadlessSessionFactory(
            client, new ToolRegistry(), new DefaultQuerySessionFactory(),
            new PermissionGate(ToolPermissionContext.of(projectDir)),
            "claude-sonnet-4-6", null, true);
        CliHeadlessGatewaySessions gateway = new CliHeadlessGatewaySessions(factory, projectDir.toString());

        SessionHostSession session = gateway.open(
            new GatewayHeadlessSessions.OpenRequest("ws-compact", projectDir.toString())).session();

        session.submit(new SessionHostSubmission("Initial turn before compaction", "m-k1", List.of(), List.of()))
            .toCompletableFuture().get(10, TimeUnit.SECONDS);
        assertThat(client.requests).hasSize(1);

        // SessionHostCompactController must be supported on headless sessions too.
        SessionHostCompactResult compactResult = session.compacts()
            .compact("Focus on decisions")
            .toCompletableFuture()
            .get(10, TimeUnit.SECONDS);
        assertThat(compactResult.message()).containsIgnoringCase("Compacted");

        // Submitting "/compact" via prompt bar must also run compaction, never sending raw "/compact" as a normal user turn.
        session.submit(new SessionHostSubmission("Second turn after first compact", "m-k2", List.of(), List.of()))
            .toCompletableFuture().get(10, TimeUnit.SECONDS);
        int reqsBeforeSlashCompact = client.requests.size();
        session.submit(new SessionHostSubmission("/compact", "m-k3", List.of(), List.of()))
            .toCompletableFuture().get(10, TimeUnit.SECONDS);

        assertThat(client.requests.size()).isGreaterThan(reqsBeforeSlashCompact);
        StreamingClient.StreamRequest lastReq = client.requests.getLast();
        assertThat(lastReq.querySource()).contains("compact");
    }
}
