package com.claudecode.cli;

import static org.assertj.core.api.Assertions.assertThat;

import com.claudecode.gateway.GatewayBackgroundTasksPort.AgentState;
import com.claudecode.tools.tasks.TaskRegistry;
import com.claudecode.tools.tasks.TaskStatus;
import com.claudecode.tools.tasks.TaskStore;
import com.claudecode.tools.tasks.TaskType;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** The registry facts the gateway uses to settle a background sub-agent's catalog row. */
class CliBackgroundTasksPortAgentStateTest {

    private final TaskStore store = TaskStore.inMemory();
    private final CliBackgroundTasksPort port = new CliBackgroundTasksPort(
        new TaskRegistry(store), _ -> Optional.empty(), () -> null);

    private void agentIn(String id, TaskStatus status) {
        store.createWithId(id, TaskType.LOCAL_AGENT, "research", null);
        store.updateStatus(id, TaskStatus.RUNNING);
        if (status != TaskStatus.RUNNING) store.updateStatus(id, status);
    }

    @Test
    void mapsEachTerminalRegistryStatusToAnAgentState() {
        agentIn("running", TaskStatus.RUNNING);
        agentIn("ok", TaskStatus.COMPLETED);
        agentIn("bad", TaskStatus.FAILED);
        agentIn("stopped", TaskStatus.KILLED);

        assertThat(port.agentState("running")).isEqualTo(AgentState.RUNNING);
        assertThat(port.agentState("ok")).isEqualTo(AgentState.COMPLETED);
        assertThat(port.agentState("bad")).isEqualTo(AgentState.FAILED);
        assertThat(port.agentState("stopped")).isEqualTo(AgentState.FAILED);
        assertThat(port.isAgentRunning("running")).isTrue();
        assertThat(port.isAgentRunning("ok")).isFalse();
    }

    @Test
    void anAgentTheRegistryNoLongerKnowsIsUnknown() {
        assertThat(port.agentState("evicted")).isEqualTo(AgentState.UNKNOWN);
        assertThat(port.agentState(null)).isEqualTo(AgentState.UNKNOWN);
    }
}
