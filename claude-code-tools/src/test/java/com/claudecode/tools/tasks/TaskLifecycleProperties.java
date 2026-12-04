package com.claudecode.tools.tasks;

import org.apache.commons.lang3.Strings;

import net.jqwik.api.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * CP-6: Task lifecycle correctness property-based tests.
 * Validates: Requirements 29.2
 */
class TaskLifecycleProperties {

    @Provide
    Arbitrary<TaskType> taskTypes() {
        return Arbitraries.of(TaskType.values());
    }

    @Provide
    Arbitrary<String> descriptions() {
        return Arbitraries.strings().alpha().ofMinLength(1).ofMaxLength(50);
    }

    @Property(tries = 100)
    void generatedIdAlwaysHasCorrectPrefix(@ForAll("taskTypes") TaskType type) {
        String id = TaskIdGenerator.generate(type);
        assertTrue(Strings.CS.startsWith(id, type.prefix()),
            "ID " + id + " should start with prefix " + type.prefix());
    }

    @Property(tries = 100)
    void generatedIdAlwaysHasCorrectLength(@ForAll("taskTypes") TaskType type) {
        String id = TaskIdGenerator.generate(type);
        assertEquals(9, id.length());
    }

    @Property(tries = 100)
    void typeCanBeExtractedFromGeneratedId(@ForAll("taskTypes") TaskType type) {
        String id = TaskIdGenerator.generate(type);
        assertEquals(type, TaskIdGenerator.extractType(id));
    }

    @Property(tries = 50)
    void newTasksAlwaysStartPending(
            @ForAll("taskTypes") TaskType type,
            @ForAll("descriptions") String desc) {
        TaskState task = TaskState.create(type, desc);
        assertEquals(TaskStatus.PENDING, task.status());
        assertTrue(task.endTime().isEmpty());
    }

    @Property(tries = 50)
    void terminalStatesHaveNoOutgoingTransitions(
            @ForAll("taskTypes") TaskType type) {
        for (TaskStatus terminal : new TaskStatus[]{TaskStatus.COMPLETED, TaskStatus.FAILED, TaskStatus.KILLED}) {
            for (TaskStatus target : TaskStatus.values()) {
                assertFalse(TaskStateMachine.isValidTransition(terminal, target),
                    terminal + " should not transition to " + target);
            }
        }
    }

    @Property(tries = 50)
    void completingTaskSetsEndTime(
            @ForAll("taskTypes") TaskType type,
            @ForAll("descriptions") String desc) {
        TaskState task = TaskState.create(type, desc);
        TaskState running = task.withStatus(TaskStatus.RUNNING);
        TaskState completed = running.withStatus(TaskStatus.COMPLETED);
        assertTrue(completed.endTime().isPresent());
    }

    @Property(tries = 20)
    void taskStoreIdsAreUnique(@ForAll("taskTypes") TaskType type) {
        TaskStore store = TaskStore.inMemory();
        TaskState t1 = store.create(type, "task 1");
        TaskState t2 = store.create(type, "task 2");
        assertNotEquals(t1.id(), t2.id());
    }
}
