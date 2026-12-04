package com.claudecode.gateway;

import com.claudecode.runtime.tasks.TaskBoardPort;
import java.util.Optional;

/**
 * Consumer-owned boundary for reading one session's current to-do list — the
 * transport the webui to-do dock cold-loads through, alongside the live
 * {@code task_board} mirror frame.
 */
@FunctionalInterface
public interface GatewayTaskBoardPort {

    /**
     * The addressed session's current board snapshot.
     *
     * @param sessionId the session to read, or {@code null} for the active one
     * @return the snapshot, or empty when no board is bound to that session
     */
    Optional<TaskBoardPort.Snapshot> snapshot(String sessionId);
}