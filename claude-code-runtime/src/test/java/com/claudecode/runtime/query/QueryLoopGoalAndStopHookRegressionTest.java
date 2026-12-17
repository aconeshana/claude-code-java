package com.claudecode.runtime.query;

import com.claudecode.core.attachment.FeatureFlagRegistry;
import com.claudecode.core.engine.HookDispatcher;
import com.claudecode.core.engine.MessageCompactor;
import com.claudecode.core.engine.StreamingClient;
import com.claudecode.core.engine.SubmitOptions;
import com.claudecode.core.message.AttachmentMessage;
import com.claudecode.core.message.GoalStatusAttachment;
import com.claudecode.core.message.Message;
import com.claudecode.core.message.MessageContent;
import com.claudecode.core.message.SDKMessage;
import com.claudecode.core.message.TextBlock;
import com.claudecode.core.message.Usage;
import com.claudecode.core.message.UserMessage;
import com.claudecode.core.process.SubprocessEnvironment;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.commons.lang3.Strings;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 2.1.311 parity regression tests for /goal and Stop hook state transitions in {@link QueryLoop}.
 */
class QueryLoopGoalAndStopHookRegressionTest {

    @AfterEach
    void clearEnvOverrides() {
        SubprocessEnvironment.clearSettings();
        SubprocessEnvironment.clearRuntimeOverrides();
    }

    private static List<StreamingClient.StreamingEvent> endTurnEvents(String text) {
        return List.of(
            new StreamingClient.StreamingEvent.MessageStartEvent(
                "msg-" + UUID.randomUUID(), "test-model", List.of(), new Usage(10, 0, 0, 0)),
            new StreamingClient.StreamingEvent.ContentBlockDeltaEvent(0, "text_delta", text),
            new StreamingClient.StreamingEvent.MessageDeltaEvent("end_turn", new Usage(0, 5, 0, 0)),
            new StreamingClient.StreamingEvent.MessageStopEvent()
        );
    }

    private static List<StreamingClient.StreamingEvent> maxTokensEvents() {
        return List.of(
            new StreamingClient.StreamingEvent.MessageStartEvent(
                "msg-max-" + UUID.randomUUID(), "test-model", List.of(), new Usage(10, 0, 0, 0)),
            new StreamingClient.StreamingEvent.ContentBlockDeltaEvent(0, "text_delta", "partial..."),
            new StreamingClient.StreamingEvent.MessageDeltaEvent("max_tokens", new Usage(0, 50, 0, 0)),
            new StreamingClient.StreamingEvent.MessageStopEvent()
        );
    }

    private static List<SDKMessage> drain(Iterator<SDKMessage> iter) {
        List<SDKMessage> out = new ArrayList<>();
        while (iter.hasNext()) {
            out.add(iter.next());
        }
        return out;
    }

    private static DefaultQuerySession newEngine(FeatureFlagRegistry flags) {
        QuerySessionSpec.Builder b = QuerySessionSpec.builder()
            .llmClient(new StreamingClient() {
                @Override
                public Iterator<StreamingClient.StreamingEvent> createStream(StreamRequest request) {
                    return endTurnEvents("unused").iterator();
                }

                @Override
                public String getModel() {
                    return "test-model";
                }
            })
            .model("test-model")
            .maxTokens(32_000);
        if (flags != null) {
            b.featureFlags(flags);
        }
        return new DefaultQuerySession(b.build());
    }

    private static QueryDeps sequenceDeps(List<List<StreamingClient.StreamingEvent>> turns,
                                          AtomicInteger callCount) {
        return new QueryDeps() {
            @Override
            public Iterator<StreamingClient.StreamingEvent> callModel(StreamingClient.StreamRequest request) {
                int idx = callCount.getAndIncrement();
                List<StreamingClient.StreamingEvent> ev = turns.get(Math.min(idx, turns.size() - 1));
                return ev.iterator();
            }

            @Override
            public MessageCompactor.MicrocompactResult microcompact(List<Message> messages) {
                return new MessageCompactor.MicrocompactResult(messages);
            }

            @Override
            public boolean shouldAutoCompact(List<Message> messages, String model, String querySource) {
                return false;
            }

            @Override
            public AutoCompactResult autocompact(List<Message> messages, String model, String querySource,
                                                 AutoCompactTrackingState tracking, String customInstructions,
                                                 long snipTokensFreed) {
                return new AutoCompactResult(null, null);
            }

            @Override
            public String uuid() {
                return UUID.randomUUID().toString();
            }
        };
    }

    private static class BaseHooks implements HookDispatcher {
        @Override public boolean dispatchPreToolUse(String toolName, JsonNode input, String toolUseId) { return true; }
        @Override public void dispatchPostToolUse(String toolName, JsonNode input, JsonNode output, String toolUseId) { }
        @Override public void dispatchUserPromptSubmit(String prompt) { }
        @Override public void dispatchSessionStart(String trigger) { }
        @Override public void dispatchStop(String reason) { }
    }

    /** P0-1a: max_output_tokens recovery & escalation must NOT wipe stopHookActive back to false. */
    @Test
    void maxOutputTokensRecoveryPreservesStopHookActive() {
        List<Boolean> observedStopHookActive = new ArrayList<>();
        HookDispatcher hooks = new BaseHooks() {
            @Override
            public HookOutcome dispatchStopWithOutcome(String reason, boolean stopHookActive) {
                observedStopHookActive.add(stopHookActive);
                if (!stopHookActive) {
                    return new HookOutcome(false, null, List.of("Check once when stop_hook_active is false"));
                }
                return HookOutcome.PROCEED;
            }
        };

        // Call 1: normal end_turn -> Stop hook blocks (stopHookActive becomes true)
        // Call 2: hits max_tokens -> MaxOutputTokensRecovery continues
        // Call 3: normal end_turn -> Stop hook MUST still see stopHookActive == true and exit!
        AtomicInteger calls = new AtomicInteger();
        QueryDeps deps = sequenceDeps(List.of(
            endTurnEvents("draft 1"),
            maxTokensEvents(),
            endTurnEvents("completed draft")
        ), calls);

        DefaultQuerySession engine = newEngine(null);
        engine.setHookDispatcher(hooks);
        List<Message> history = List.of(new UserMessage(UUID.randomUUID().toString(), MessageContent.ofText("Write code")));
        engine.getMutableMessages().addAll(history);

        drain(new QueryLoop(engine, QueryParams.builder()
            .messages(history).systemPrompt("sys").model("test-model")
            .querySource("user").deps(deps).build()));

        assertEquals(List.of(false, true), observedStopHookActive,
            "MaxOutputTokensRecovery must preserve stopHookActive=true so a well-behaved Stop hook does not block twice");
        assertEquals(3, calls.get());
    }

    /** P0-1b: StopHookReentry must reset maxOutputTokensRecoveryCount to 0 (2.1.311 ...jr spread). */
    @Test
    void stopHookReentryResetsMaxOutputTokensRecoveryCount() {
        AtomicInteger stopCalls = new AtomicInteger();
        HookDispatcher hooks = new BaseHooks() {
            @Override
            public HookOutcome dispatchStopWithOutcome(String reason, boolean stopHookActive) {
                if (stopCalls.incrementAndGet() == 1) {
                    return new HookOutcome(false, null, List.of("Now write part 2"));
                }
                return HookOutcome.PROCEED;
            }
        };

        // Turn 1 uses all 3 max_output_tokens recoveries before finishing:
        // Call 1..3: max_tokens (recoveryCount becomes 3)
        // Call 4: end_turn -> Stop hook blocks once -> MUST reset recoveryCount to 0!
        // Call 5: max_tokens -> MUST recover cleanly (attempt 1 of new turn) instead of exhausting!
        // Call 6: end_turn -> Stop hook proceeds -> success!
        AtomicInteger calls = new AtomicInteger();
        QueryDeps deps = sequenceDeps(List.of(
            maxTokensEvents(),
            maxTokensEvents(),
            maxTokensEvents(),
            endTurnEvents("part 1 done"),
            maxTokensEvents(),
            endTurnEvents("part 2 done")
        ), calls);

        DefaultQuerySession engine = newEngine(null);
        engine.setHookDispatcher(hooks);
        List<Message> history = List.of(new UserMessage(UUID.randomUUID().toString(), MessageContent.ofText("Write 2 parts")));
        engine.getMutableMessages().addAll(history);

        List<SDKMessage> output = drain(new QueryLoop(engine, QueryParams.builder()
            .messages(history).systemPrompt("sys").model("test-model")
            .querySource("user").deps(deps).build()));

        assertEquals(6, calls.get(), "Re-entered Stop hook turn must have a fresh maxOutputTokensRecoveryCount=0 budget");
        SDKMessage.Result res = (SDKMessage.Result) output.getLast();
        assertFalse(res.isError(), "Turn should recover and complete without max_output_tokens exhaustion error");
    }

    /** P0-2a: Non-tool continuations (e.g. MaxOutputTokensRecovery) must NOT reset stopHookBlockingCount. */
    @Test
    void nonToolContinuationsDoNotResetStopHookBlockingCount() {
        SubprocessEnvironment.updateSettings(Map.of("CLAUDE_CODE_STOP_HOOK_BLOCK_CAP", "2"));
        AtomicInteger stopDispatches = new AtomicInteger();
        HookDispatcher hooks = new BaseHooks() {
            @Override
            public HookOutcome dispatchStopWithOutcome(String reason, boolean stopHookActive) {
                stopDispatches.incrementAndGet();
                return new HookOutcome(false, null, List.of("Still not done"));
            }
        };

        // Block #1 -> max_tokens recovery -> end_turn -> Block #2 -> max_tokens recovery -> end_turn -> Block #3 MUST trip cap=2!
        AtomicInteger calls = new AtomicInteger();
        QueryDeps deps = sequenceDeps(List.of(
            endTurnEvents("try 1"),
            maxTokensEvents(),
            endTurnEvents("try 2"),
            maxTokensEvents(),
            endTurnEvents("try 3"),
            endTurnEvents("should never reach try 4")
        ), calls);

        DefaultQuerySession engine = newEngine(null);
        engine.setHookDispatcher(hooks);
        List<Message> history = List.of(new UserMessage(UUID.randomUUID().toString(), MessageContent.ofText("Go")));
        engine.getMutableMessages().addAll(history);

        drain(new QueryLoop(engine, QueryParams.builder()
            .messages(history).systemPrompt("sys").model("test-model")
            .querySource("user").deps(deps).build()));

        assertEquals(3, stopDispatches.get(),
            "MaxOutputTokensRecovery must not reset stopHookBlockingCount and defeat CLAUDE_CODE_STOP_HOOK_BLOCK_CAP=2");
    }

    /** P0-2b: Hitting CLAUDE_CODE_STOP_HOOK_BLOCK_CAP while /goal is active emits 'Goal paused'. */
    @Test
    void stopHookBlockCapWithActiveGoalEmitsGoalPausedNotice() {
        SubprocessEnvironment.updateSettings(Map.of("CLAUDE_CODE_STOP_HOOK_BLOCK_CAP", "1"));
        AtomicReference<HookDispatcher.ActiveGoal> goalRef = new AtomicReference<>(
            new HookDispatcher.ActiveGoal("All tests pass", 1, System.currentTimeMillis(), 0L, "Tests still failing"));
        HookDispatcher hooks = new BaseHooks() {
            @Override
            public Optional<ActiveGoal> activeGoal() {
                return Optional.ofNullable(goalRef.get());
            }

            @Override
            public HookOutcome dispatchStopWithOutcome(String reason, boolean stopHookActive) {
                return new HookOutcome(false, null, List.of("[All tests pass]: Tests still failing"));
            }
        };

        AtomicInteger calls = new AtomicInteger();
        QueryDeps deps = sequenceDeps(List.of(
            endTurnEvents("attempt 1"),
            endTurnEvents("attempt 2")
        ), calls);

        DefaultQuerySession engine = newEngine(null);
        engine.setHookDispatcher(hooks);
        List<Message> history = List.of(new UserMessage(UUID.randomUUID().toString(), MessageContent.ofText("Fix tests")));
        engine.getMutableMessages().addAll(history);

        List<SDKMessage> output = drain(new QueryLoop(engine, QueryParams.builder()
            .messages(history).systemPrompt("sys").model("test-model")
            .querySource("user").deps(deps).build()));

        boolean hasGoalPaused = output.stream()
            .filter(SDKMessage.System.class::isInstance)
            .map(m -> ((SDKMessage.System) m).message().content())
            .anyMatch(c -> Strings.CS.contains(c, "Goal paused"));
        assertTrue(hasGoalPaused,
            "Tripping STOP_HOOK_BLOCK_CAP while an activeGoal is present must emit a 'Goal paused' notice");
    }

    /** P0-3: StructuredOutput enforcement injects [structured-output-enforce] reminder at most once. */
    @Test
    void structuredOutputEnforcementBouncesAtMostOnceWithSentinel() throws Exception {
        SubprocessEnvironment.updateSettings(Map.of("CLAUDE_CODE_STOP_HOOK_BLOCK_CAP", "8"));
        JsonNode schema = new ObjectMapper().readTree("{\"type\":\"object\",\"properties\":{\"ok\":{\"type\":\"boolean\"}}}");
        SubmitOptions opts = SubmitOptions.withSchema("verifier", schema);

        AtomicInteger calls = new AtomicInteger();
        QueryDeps deps = sequenceDeps(List.of(
            endTurnEvents("Plain text without calling StructuredOutput tool"),
            endTurnEvents("Still plain text on retry"),
            endTurnEvents("Should never bounce a 2nd/3rd/8th time")
        ), calls);

        DefaultQuerySession engine = newEngine(null);
        List<Message> history = List.of(new UserMessage(UUID.randomUUID().toString(), MessageContent.ofText("Verify")));
        engine.getMutableMessages().addAll(history);

        drain(new QueryLoop(engine, QueryParams.builder()
            .messages(history).systemPrompt("sys").model("test-model")
            .querySource("user").deps(deps).build(), null, opts));

        assertEquals(2, calls.get(),
            "2.1.311 [structured-output-enforce] must remind the model at most once (2 calls total), not loop until STOP_HOOK_BLOCK_CAP");
        long sentinelCount = engine.getMutableMessages().stream()
            .filter(UserMessage.class::isInstance)
            .map(UserMessage.class::cast)
            .filter(UserMessage::isMeta)
            .map(m -> m.message().text() != null ? m.message().text()
                : m.message().blocks() == null ? "" : m.message().blocks().stream()
                    .filter(TextBlock.class::isInstance)
                    .map(b -> ((TextBlock) b).text())
                    .reduce("", String::concat))
            .filter(t -> Strings.CS.contains(t, "[structured-output-enforce]"))
            .count();
        assertEquals(1L, sentinelCount, "Expected exactly one [structured-output-enforce] meta message");
    }

    /** P0-7: Unrecoverable error (e.g. PromptTooLong) clears activeGoal, records sentinel, and warns user. */
    @Test
    void unrecoverableErrorClearsActiveGoalAndEmitsGoalClearedWarning() {
        AtomicReference<String> activeCondition = new AtomicReference<>("Complete 10 migration benchmarks");
        HookDispatcher hooks = new BaseHooks() {
            @Override
            public Optional<ActiveGoal> activeGoal() {
                String c = activeCondition.get();
                return c == null ? Optional.empty()
                    : Optional.of(new ActiveGoal(c, 1, System.currentTimeMillis(), 0L, null));
            }

            @Override
            public String clearGoal() {
                return activeCondition.getAndSet(null);
            }
        };

        QueryDeps failingDeps = new QueryDeps() {
            @Override
            public Iterator<StreamingClient.StreamingEvent> callModel(StreamingClient.StreamRequest request) {
                throw new RuntimeException("prompt is too long: 250000 tokens > 200000 maximum");
            }

            @Override
            public MessageCompactor.MicrocompactResult microcompact(List<Message> messages) {
                return new MessageCompactor.MicrocompactResult(messages);
            }

            @Override
            public boolean shouldAutoCompact(List<Message> messages, String model, String querySource) {
                return false;
            }

            @Override
            public AutoCompactResult autocompact(List<Message> messages, String model, String querySource,
                                                 AutoCompactTrackingState tracking, String customInstructions,
                                                 long snipTokensFreed) {
                return new AutoCompactResult(null, null);
            }

            @Override
            public String uuid() {
                return UUID.randomUUID().toString();
            }
        };

        DefaultQuerySession engine = newEngine(null);
        engine.setHookDispatcher(hooks);
        List<Message> history = List.of(new UserMessage(UUID.randomUUID().toString(), MessageContent.ofText("Run benchmarks")));
        engine.getMutableMessages().addAll(history);

        List<SDKMessage> output = drain(new QueryLoop(engine, QueryParams.builder()
            .messages(history).systemPrompt("sys").model("test-model")
            .querySource("user").deps(failingDeps).build()));

        assertTrue(hooks.activeGoal().isEmpty(),
            "Unrecoverable PromptTooLong error must clear activeGoal (2.1.311 Zl)");
        boolean hasClearedNotice = output.stream()
            .filter(SDKMessage.System.class::isInstance)
            .map(m -> ((SDKMessage.System) m).message().content())
            .anyMatch(c -> Strings.CS.contains(c, "Goal cleared after an unrecoverable error"));
        assertTrue(hasClearedNotice, "Expected 'Goal cleared after an unrecoverable error' system warning");
        boolean hasClearedSentinel = engine.getMessages().stream()
            .filter(AttachmentMessage.class::isInstance)
            .map(m -> ((AttachmentMessage) m).payload())
            .filter(GoalStatusAttachment.class::isInstance)
            .map(GoalStatusAttachment.class::cast)
            .anyMatch(g -> g.met() && g.hasSentinelMarker());
        assertTrue(hasClearedSentinel, "Expected cleared GoalStatusAttachment sentinel persisted in transcript");
    }

    /** P1-1b: Stop hook returning additionalContext (exit 0 JSON) continues conversation so model can act on it. */
    @Test
    void stopHookAdditionalContextContinuesConversationSoModelCanActOnIt() {
        AtomicInteger stopCalls = new AtomicInteger();
        HookDispatcher hooks = new BaseHooks() {
            @Override
            public HookOutcome dispatchStopWithOutcome(String reason, boolean stopHookActive) {
                if (stopCalls.incrementAndGet() == 1) {
                    return new HookOutcome(true, "Now output CONTINUATION_CONFIRMED", List.of());
                }
                return HookOutcome.PROCEED;
            }
        };

        AtomicInteger calls = new AtomicInteger();
        QueryDeps deps = sequenceDeps(List.of(
            endTurnEvents("Initial answer"),
            endTurnEvents("CONTINUATION_CONFIRMED")
        ), calls);

        DefaultQuerySession engine = newEngine(null);
        engine.setHookDispatcher(hooks);
        List<Message> history = List.of(new UserMessage(UUID.randomUUID().toString(), MessageContent.ofText("Start")));
        engine.getMutableMessages().addAll(history);

        drain(new QueryLoop(engine, QueryParams.builder()
            .messages(history).systemPrompt("sys").model("test-model")
            .querySource("user").deps(deps).build()));

        assertEquals(2, calls.get(),
            "Stop hook additionalContext must re-enter the loop so the model acts on the feedback (2.1.311 wF/yF)");
    }

    /** P0-4a: Sub-agent DefaultQuerySession (agentId != null) must never fire SessionStart("startup"). */
    @Test
    void subAgentSessionDoesNotFireSessionStartWhenHookDispatcherInstalled() {
        AtomicInteger sessionStartFires = new AtomicInteger();
        HookDispatcher hooks = new BaseHooks() {
            @Override
            public HookOutcome dispatchSessionStartWithOutcome(String trigger) {
                sessionStartFires.incrementAndGet();
                return HookOutcome.PROCEED;
            }
        };
        DefaultQuerySession subEngine = new DefaultQuerySession(QuerySessionSpec.builder()
            .llmClient(new StreamingClient() {
                @Override
                public Iterator<StreamingClient.StreamingEvent> createStream(StreamRequest request) {
                    return endTurnEvents("ok").iterator();
                }

                @Override
                public String getModel() {
                    return "test-model";
                }
            })
            .model("test-model")
            .agentId("hook-agent-12345")
            .build());
        subEngine.setHookDispatcher(hooks);
        assertEquals(0, sessionStartFires.get(),
            "Sub-agent sessions (including hook-agent verifiers) must never fire SessionStart('startup')");
    }
}
