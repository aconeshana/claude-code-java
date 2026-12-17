package com.claudecode.tools.agent;

import com.claudecode.core.engine.HookDispatcher;
import com.claudecode.core.engine.SessionIdentity;
import com.claudecode.core.engine.StreamingClient;
import com.claudecode.core.engine.SubAgentLifecycleListener;
import com.claudecode.core.message.Usage;
import com.claudecode.core.queue.MessageQueueManager;
import com.claudecode.runtime.query.DefaultQuerySessionFactory;
import com.claudecode.tools.tasks.TaskRegistry;
import com.claudecode.tools.tasks.TaskState;
import com.claudecode.tools.tasks.TaskStatus;
import com.claudecode.tools.tasks.TaskStore;
import com.claudecode.tools.tasks.TaskType;
import com.fasterxml.jackson.databind.JsonNode;
import java.nio.file.Path;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.commons.lang3.Strings;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HookAgentIsolationAndBackgroundTasksTest {

    private static StreamingClient oneTurnClient() {
        return new StreamingClient() {
            @Override
            public Iterator<StreamingEvent> createStream(StreamRequest request) {
                return List.<StreamingEvent>of(
                    new StreamingEvent.MessageStartEvent("m1", "test-model", List.of(), Usage.EMPTY),
                    new StreamingEvent.ContentBlockDeltaEvent(0, "text_delta", "ok"),
                    new StreamingEvent.MessageDeltaEvent("end_turn", Usage.EMPTY),
                    new StreamingEvent.MessageStopEvent()
                ).iterator();
            }

            @Override
            public String getModel() {
                return "test-model";
            }
        };
    }

    /** P0-4: hook-agent verifiers must use hook-agent-* IDs and never fire SubagentStart or SubagentStop. */
    @Test
    void hookAgentVerifierGetsHookAgentPrefixAndSkipsSubagentStartAndStopHooks(@TempDir Path tempHome) {
        AtomicInteger subagentStartCalls = new AtomicInteger();
        AtomicInteger subagentStopDispatches = new AtomicInteger();
        AtomicReference<String> observedEngineAgentId = new AtomicReference<>();

        SubAgentLifecycleListener listener = new SubAgentLifecycleListener() {
            @Override
            public HookDispatcher.HookOutcome onSubAgentStart(String agentId, String agentType) {
                subagentStartCalls.incrementAndGet();
                return HookDispatcher.HookOutcome.PROCEED;
            }

            @Override
            public HookDispatcher createSubAgentHookDispatcher(SubAgentHookContext context) {
                return new HookDispatcher() {
                    @Override public boolean dispatchPreToolUse(String name, JsonNode input, String id) { return true; }
                    @Override public void dispatchPostToolUse(String name, JsonNode input, JsonNode output, String id) {}
                    @Override public void dispatchUserPromptSubmit(String prompt) {}
                    @Override public void dispatchSessionStart(String trigger) {}
                    @Override public void dispatchStop(String reason) {}
                    @Override
                    public HookOutcome dispatchStopWithOutcome(String reason, boolean stopHookActive) {
                        subagentStopDispatches.incrementAndGet();
                        return new HookOutcome(false, null, List.of("recursive block!"));
                    }
                };
            }

            @Override
            public void onSubAgentComplete(String agentId) {}
        };

        DefaultSubAgentFactory factory = new DefaultSubAgentFactory(
            oneTurnClient(), null, tempHome.toString(), null,
            SessionIdentity.of("sess-hook-agent"), listener, tempHome, null);
        factory.setQuerySessionFactory(spec -> {
            observedEngineAgentId.set(spec.agentId());
            return new DefaultQuerySessionFactory().create(spec);
        });

        SubAgentResult res = factory.runSubAgent(SubAgentRequest.builder()
            .prompt("Verify condition")
            .subagentType("hook-agent")
            .model("test-model")
            .build());

        assertFalse(res.isError());
        assertNotNull(observedEngineAgentId.get());
        assertTrue(Strings.CS.startsWith(observedEngineAgentId.get(), "hook-agent-"),
            "2.1.311 requires hook-agent-* prefix for AgentHook verifiers, got: " + observedEngineAgentId.get());
        assertEquals(0, subagentStartCalls.get(),
            "hook-agent verifier must not fire SubagentStart hooks");
        assertEquals(0, subagentStopDispatches.get(),
            "hook-agent verifier must not fire SubagentStop hooks (prevents infinite recursion)");
    }

    /** P1-3: listInFlightSessionWork must exclude WEB_SESSION, DREAM, main-session, and foreign session queues. */
    @Test
    void listInFlightSessionWorkExcludesWebSessionsDreamsAndForeignSessions() {
        TaskRegistry registry = new TaskRegistry(TaskStore.inMemory());
        MessageQueueManager sessionA = new MessageQueueManager();
        MessageQueueManager sessionB = new MessageQueueManager();

        TaskState webTask = registry.store().create(TaskType.WEB_SESSION, "web session /work");
        registry.store().updateStatus(webTask.id(), TaskStatus.RUNNING);

        TaskState dreamTask = registry.store().create(TaskType.DREAM, "auto dream");
        registry.store().updateStatus(dreamTask.id(), TaskStatus.RUNNING);

        TaskState bashA = registry.store().create(TaskType.LOCAL_BASH, "sleep 30");
        registry.store().updateStatus(bashA.id(), TaskStatus.RUNNING);
        registry.routeNotification(bashA.id(), sessionA);

        TaskState bashB = registry.store().create(TaskType.LOCAL_BASH, "other session sleep");
        registry.store().updateStatus(bashB.id(), TaskStatus.RUNNING);
        registry.routeNotification(bashB.id(), sessionB);

        // Unscoped query (e.g. TUI without per-task routing) still excludes WEB_SESSION and DREAM!
        List<TaskState> globalInFlight = registry.listInFlightSessionWork(null);
        assertTrue(globalInFlight.stream().noneMatch(t -> t.type() == TaskType.WEB_SESSION),
            "WEB_SESSION must never count as in-flight background work that defers /goal");
        assertTrue(globalInFlight.stream().noneMatch(t -> t.type() == TaskType.DREAM),
            "DREAM must never count as in-flight background work that defers /goal");

        // Session-scoped query for sessionA sees ONLY bashA, never bashB or webTask!
        List<TaskState> sessionAWork = registry.listInFlightSessionWork(sessionA);
        assertEquals(List.of(bashA.id()), sessionAWork.stream().map(TaskState::id).toList(),
            "Session A must only defer /goal on its own in-flight work, not foreign sessions");
    }

    /** P2-3: snapshotBackgroundTasksForHook formats active tasks using 2.1.311 IA schema. */
    @Test
    void snapshotBackgroundTasksForHookFormats21311Schema() {
        TaskRegistry registry = new TaskRegistry(TaskStore.inMemory());
        TaskState shell = registry.store().create(TaskType.LOCAL_BASH, "Run integration suite");
        registry.store().updateStatus(shell.id(), TaskStatus.RUNNING);

        TaskState agent = registry.store().create(TaskType.LOCAL_AGENT, "Audit codebase");
        registry.store().updateAgentType(agent.id(), "Explore");
        registry.store().updateStatus(agent.id(), TaskStatus.RUNNING);

        TaskState web = registry.store().create(TaskType.WEB_SESSION, "web /work");
        registry.store().updateStatus(web.id(), TaskStatus.RUNNING);

        List<Map<String, Object>> snap = registry.snapshotBackgroundTasksForHook(null);
        assertEquals(2, snap.size(), "Expected shell and subagent tasks (excluding WEB_SESSION)");

        Map<String, Object> shellEntry = snap.stream()
            .filter(m -> shell.id().equals(m.get("id")))
            .findFirst().orElseThrow();
        assertEquals("shell", shellEntry.get("type"));
        assertEquals("running", shellEntry.get("status"));
        assertEquals("Run integration suite", shellEntry.get("description"));

        Map<String, Object> agentEntry = snap.stream()
            .filter(m -> agent.id().equals(m.get("id")))
            .findFirst().orElseThrow();
        assertEquals("subagent", agentEntry.get("type"));
        assertEquals("running", agentEntry.get("status"));
        assertEquals("Explore", agentEntry.get("agent_type"));
    }
}
