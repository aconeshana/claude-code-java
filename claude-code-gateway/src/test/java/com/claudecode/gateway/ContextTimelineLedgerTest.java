package com.claudecode.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import com.claudecode.core.message.AssistantContent;
import com.claudecode.core.message.AssistantMessage;
import com.claudecode.core.message.Message;
import com.claudecode.core.message.MessageOrigin;
import com.claudecode.core.message.TextBlock;
import com.claudecode.core.message.ToolResultBlock;
import com.claudecode.core.message.ToolUseBlock;
import com.claudecode.core.message.Usage;
import com.claudecode.core.serialization.JsonUtils;
import com.claudecode.core.message.MessageContent;
import com.claudecode.core.message.SDKMessage;
import com.claudecode.core.message.UserMessage;
import com.claudecode.runtime.sessionhost.SessionHostInfo;
import com.claudecode.runtime.sessionhost.SessionHostRegistry;
import com.claudecode.runtime.sessionhost.SessionHostSession;
import com.claudecode.runtime.sessionhost.SessionOpenRequest;
import com.claudecode.runtime.turn.SessionEventHub;
import com.claudecode.runtime.turn.SessionSink;
import com.claudecode.runtime.turn.TurnOutcome;
import com.claudecode.runtime.turn.UserInput;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/** Ledger lifecycle around the port and registry, without the HTTP layer. */
class ContextTimelineLedgerTest {

    private final SessionHostRegistry registry = new SessionHostRegistry(
        new SessionHostRegistry.Activator() {
            @Override public CompletableFuture<SessionHostSession> activate(SessionOpenRequest request) {
                throw new UnsupportedOperationException("not used by these tests");
            }
            @Override public List<SessionHostInfo> list() {
                return List.of();
            }
        });

    @Test
    void activatingAnotherTuiSessionForgetsThePreviousLedgerButKeepsHeadlessOnes() {
        MultiPort port = new MultiPort();
        port.rows.put("tui-a", List.of(user("a")));
        port.rows.put("tui-b", List.of(user("b")));
        port.rows.put("headless", List.of(user("h")));
        ContextTimelineLedger ledger = new ContextTimelineLedger(registry, port);

        ledger.attach(session("headless"));
        SessionHostSession a = session("tui-a");
        registry.activateLocal(a);
        ledger.activated(a);
        assertThat(ledger.timeline("tui-a")).isPresent();

        SessionHostSession b = session("tui-b");
        registry.activateLocal(b);
        ledger.activated(b);
        // tui-a is no longer live anywhere: its ledger is gone, not resurrected.
        port.rows.remove("tui-a");
        assertThat(ledger.timeline("tui-a")).isEmpty();
        assertThat(ledger.timeline("tui-b")).isPresent();
        assertThat(ledger.timeline("headless")).isPresent();
        ledger.close();
    }

    @Test
    void anEmptySnapshotOfAFoldedSessionIsSkippedAsACompactionMidpoint() {
        MultiPort port = new MultiPort();
        List<Message> rows = new ArrayList<>(List.of(user("one"), user("two")));
        port.rows.put("tui-a", rows);
        ContextTimelineLedger ledger = new ContextTimelineLedger(registry, port);
        SessionHostSession a = session("tui-a");
        registry.activateLocal(a);
        ledger.activated(a);
        assertThat(ledger.timeline("tui-a").orElseThrow().path("humanInputs").asInt()).isEqualTo(2);

        port.rows.put("tui-a", List.of());
        assertThat(ledger.timeline("tui-a").orElseThrow().path("humanInputs").asInt()).isEqualTo(2);
        assertThat(ledger.timeline("tui-a").orElseThrow().path("counts").path("prunes").asInt()).isZero();

        port.rows.put("tui-a", rows);
        assertThat(ledger.timeline("tui-a").orElseThrow().path("humanInputs").asInt()).isEqualTo(2);
        ledger.close();
    }

    @Test
    void hubEventsFoldRowsWithoutAskingForTheCountTokensBreakdown() {
        MultiPort port = new MultiPort();
        port.rows.put("tui-a", List.of(user("a")));
        ContextTimelineLedger ledger = new ContextTimelineLedger(registry, port);
        SessionHostSession a = session("tui-a");
        registry.activateLocal(a);
        ledger.activated(a);

        a.events().onTurnStart(UserInput.builder("a", "a").build());
        a.events().onTurnComplete(null);
        assertThat(port.breakdownCalls).isZero();

        assertThat(ledger.timeline("tui-a")).isPresent();
        assertThat(port.breakdownCalls).isEqualTo(1);
        ledger.close();
    }

    @Test
    void runningSubagentCountFollowsTheTaskRegistryUntilTheAgentSettles() {
        MultiPort port = new MultiPort();
        AtomicReference<GatewayBackgroundTasksPort.AgentState> state =
            new AtomicReference<>(GatewayBackgroundTasksPort.AgentState.RUNNING);
        ContextTimelineLedger ledger = new ContextTimelineLedger(
            registry, port, _ -> state.get(), _ -> false);
        port.rows.put("headless", List.of(
            user("research it"),
            new AssistantMessage(UUID.randomUUID().toString(),
                new AssistantContent("r1", List.of(new ToolUseBlock("call-1", "Agent",
                    JsonUtils.getMapper().createObjectNode())), Usage.EMPTY, "m", "tool_use", null),
                false, null, Instant.now()),
            new UserMessage(UUID.randomUUID().toString(),
                MessageContent.ofBlocks(List.of(new ToolResultBlock("call-1",
                    List.of(new TextBlock("launched")), false))),
                false, false,
                Map.of("isAsync", true, "status", "async_launched", "agentId", "agent-1"),
                MessageOrigin.TOOL_RESULT, null, Instant.now(), null, null)));
        ledger.attach(session("headless"));

        assertThat(ledger.runningSubagentCount("headless")).isEqualTo(1);
        assertThat(ledger.runningSubagentCount("unfollowed")).isZero();

        state.set(GatewayBackgroundTasksPort.AgentState.COMPLETED);
        assertThat(ledger.runningSubagentCount("headless")).isZero();
        ledger.close();
    }

    private static UserMessage user(String text) {
        return new UserMessage(UUID.randomUUID().toString(), MessageContent.ofText(text), false,
            false, null, null, null, Instant.now(), null, null);
    }

    private static SessionHostSession session(String id) {
        SessionEventHub hub = new SessionEventHub(new SessionSink() {
            @Override public void onTurnStart(UserInput input) {}
            @Override public void onMessage(SDKMessage message) {}
            @Override public void onError(Throwable error, boolean userCancel) {}
            @Override public void onTurnComplete(TurnOutcome outcome) {}
            @Override public void onIdle() {}
        }, _ -> {});
        return new SessionHostSession(new SessionHostInfo(id, "/work", id, 1, Instant.now(), "main"),
            hub, _ -> CompletableFuture.completedFuture(null));
    }

    private static final class MultiPort implements GatewaySessionContextPort {
        final Map<String, List<Message>> rows = new HashMap<>();
        int breakdownCalls;

        @Override public Optional<ContextBreakdown> breakdown(String sessionId) {
            breakdownCalls++;
            return Optional.empty();
        }

        @Override public Optional<List<Message>> messages(String sessionId) {
            return Optional.ofNullable(rows.get(sessionId));
        }

        @Override public List<LiveSession> liveSessions() {
            return rows.keySet().stream()
                .map(id -> new LiveSession(id, id, "/work", Instant.now())).toList();
        }
    }
}
