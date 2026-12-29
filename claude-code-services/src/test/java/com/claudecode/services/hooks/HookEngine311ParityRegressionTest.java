package com.claudecode.services.hooks;

import com.claudecode.api.ApiMessage;
import com.claudecode.api.CreateMessageRequest;
import com.claudecode.api.Delta;
import com.claudecode.api.LlmClient;
import com.claudecode.api.MessageDeltaData;
import com.claudecode.api.StreamEvent;
import com.claudecode.core.engine.HookDispatcher;
import com.claudecode.core.engine.SessionIdentity;
import com.claudecode.core.engine.SubAgentLifecycleListener;
import com.claudecode.core.message.AssistantContent;
import com.claudecode.core.message.AssistantMessage;
import com.claudecode.core.message.AttachmentMessage;
import com.claudecode.core.message.HookNonBlockingErrorAttachment;
import com.claudecode.core.message.Message;
import com.claudecode.core.message.MessageContent;
import com.claudecode.core.message.MessageFactory;
import com.claudecode.core.message.TextBlock;
import com.claudecode.core.message.ToolResultBlock;
import com.claudecode.core.message.ToolUseBlock;
import com.claudecode.core.message.Usage;
import com.claudecode.core.message.UserMessage;
import com.claudecode.core.process.SubprocessEnvironment;
import com.claudecode.core.serialization.JsonUtils;
import com.fasterxml.jackson.databind.JsonNode;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.commons.lang3.Strings;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 2.1.311 parity regression tests for HookEngine, StopConditionEvaluator, BashHookExecutor,
 * PromptHookExecutor, GoalTracker, HookRegistry, and HookInput.
 */
class HookEngine311ParityRegressionTest {

    @AfterEach
    void clearEnv() {
        SubprocessEnvironment.clearSettings();
        SubprocessEnvironment.clearRuntimeOverrides();
    }

    private static final class CapturingLlmClient implements LlmClient {
        private final String responseJson;
        final List<CreateMessageRequest> requests = new ArrayList<>();

        CapturingLlmClient(String responseJson) {
            this.responseJson = responseJson;
        }

        @Override
        public Iterator<StreamEvent> createMessageStream(CreateMessageRequest request) {
            requests.add(request);
            return List.<StreamEvent>of(
                new StreamEvent.MessageStart(ApiMessage.builder()
                    .id("msg-eval").model("eval-model").usage(Usage.EMPTY).build()),
                new StreamEvent.ContentBlockStart(0, new TextBlock("")),
                new StreamEvent.ContentBlockDelta(0, new Delta.TextDelta(responseJson)),
                new StreamEvent.ContentBlockStop(0),
                new StreamEvent.MessageDelta(new MessageDeltaData("end_turn", null), Usage.EMPTY),
                new StreamEvent.MessageStop()
            ).iterator();
        }

        @Override
        public ApiMessage createMessage(CreateMessageRequest request) {
            requests.add(request);
            return ApiMessage.stub("eval-model", responseJson);
        }

        @Override
        public String getModel() {
            return "eval-model";
        }
    }

    /** P0-4: hook-agent child scope must never execute SessionStart, SubagentStart, or SubagentStop hooks. */
    @Test
    void hookAgentScopeSkipsSessionStartSubagentStartAndSubagentStop(@TempDir Path dir) {
        Path marker = dir.resolve("fired.log");
        HookMatcher appendCmd = new HookMatcher(Optional.of(""),
            List.of(new BashCommandHook("echo FIRED >> '" + marker + "' && exit 2")));
        HooksSettings settings = new HooksSettings(Map.of(
            HookEvent.SESSION_START, List.of(appendCmd),
            HookEvent.SUBAGENT_START, List.of(appendCmd),
            HookEvent.SUBAGENT_STOP, List.of(appendCmd)
        ));
        HookEngine parent = new HookEngine(settings, dir.toString(), SessionIdentity.of("sess-p0-4"));

        HookDispatcher.HookOutcome subStart =
            parent.dispatchSubAgentStartWithOutcome("hook-agent-abc", "hook-agent");
        assertTrue(subStart.proceed());

        HookDispatcher child = parent.createSubAgentDispatcher(
            new SubAgentLifecycleListener.SubAgentHookContext(
                "hook-agent-abc", "hook-agent", dir.toString(), null,
                "default", "high", null, List::of, () -> "p1"));
        HookDispatcher.HookOutcome sessStart = child.dispatchSessionStartWithOutcome("startup");
        HookDispatcher.HookOutcome subStop = child.dispatchStopWithOutcome("success", false);

        assertTrue(sessStart.proceed());
        assertTrue(subStop.proceed(), "hook-agent SubagentStop must never block or recurse");
        assertFalse(marker.toFile().exists(), "No lifecycle hooks should have executed for hook-agent");
    }

    /** P0-5: Missing Stop/SubagentStop hook script exiting 2 (No such file / can't open) downgrades to non-blocking warning. */
    @Test
    void missingHookScriptExitCode2DowngradesToNonBlockingWarningOnStopAndSubagentStop(@TempDir Path dir) {
        HooksSettings settings = new HooksSettings(Map.of(
            HookEvent.STOP, List.of(new HookMatcher(Optional.of(""),
                List.of(new BashCommandHook("bash /nonexistent_311_dir/missing_stop_hook.sh; exit 2"))))
        ));
        HookEngine engine = new HookEngine(settings, dir.toString(), SessionIdentity.of("sess-p0-5"));

        HookDispatcher.HookOutcome outcome = engine.dispatchStopWithOutcome("success", false);

        assertTrue(outcome.proceed(),
            "2.1.311 e4n downgrades exit 2 'can't open file / No such file' on Stop to non-blocking warning");
        assertTrue(outcome.blockingErrors().isEmpty());
        List<Message> diag = engine.consumeHookMessages();
        assertFalse(diag.isEmpty(), "Should record a non-blocking hook error attachment for transcript diagnostics");
        AttachmentMessage att = assertInstanceOf(AttachmentMessage.class, diag.getFirst());
        assertInstanceOf(HookNonBlockingErrorAttachment.class, att.payload());
    }

    /** P0-6: SubagentStop prompt hook treats {"ok":false,"impossible":true} as terminal non-blocking. */
    @Test
    void subagentStopPromptHookTreatsImpossibleTrueAsTerminalNonBlocking(@TempDir Path dir) {
        CapturingLlmClient client = new CapturingLlmClient(
            "{\"ok\":false,\"impossible\":true,\"reason\":\"1+1=3 is mathematically impossible\"}");
        HookEngine engine = new HookEngine(HooksSettings.EMPTY, dir.toString(), SessionIdentity.of("sess-p0-6"));
        engine.llm().bindClient(client);
        engine.llm().setModel("claude-sonnet-4-6");

        HookInput subStopInput = HookInput.forSubagentStop(
            "a123", "", "general-purpose", false, "1+1=2",
            "sess-p0-6", dir.toString(), "default", "p1", "high");
        HookResult result = engine.executePromptHook(new PromptHook("Prove 1+1=3"), subStopInput, 30);

        assertInstanceOf(HookResult.ConditionImpossible.class, result,
            "2.1.311 Qwn treats impossible=true as terminal on both Stop and SubagentStop (V = r==='Stop'||r==='SubagentStop')");
    }

    /** P1-1: Exit-0 plain stdout on Stop does NOT leak into model additionalContext, whereas JSON additionalContext DOES. */
    @Test
    void stopHookExit0PlainStdoutDoesNotLeakWhileJsonAdditionalContextIsReturned(@TempDir Path dir) {
        HooksSettings plainSettings = new HooksSettings(Map.of(
            HookEvent.STOP, List.of(new HookMatcher(Optional.of(""),
                List.of(new BashCommandHook("echo INTERNAL_DEBUG_LOG_8822 && exit 0"))))
        ));
        HookEngine plainEngine = new HookEngine(plainSettings, dir.toString(), SessionIdentity.of("sess-p1-1a"));
        HookDispatcher.HookOutcome plainOutcome = plainEngine.dispatchStopWithOutcome("success", false);
        assertNull(plainOutcome.additionalContext(),
            "Exit-0 plain stdout on Stop must be transcript-only and never leak into model additionalContext");

        String jsonCmd = "printf '%s' '{\"hookSpecificOutput\":{\"hookEventName\":\"Stop\",\"additionalContext\":\"FOLLOWUP_REQUIRED\"}}'";
        HooksSettings jsonSettings = new HooksSettings(Map.of(
            HookEvent.STOP, List.of(new HookMatcher(Optional.of(""),
                List.of(new BashCommandHook(jsonCmd))))
        ));
        HookEngine jsonEngine = new HookEngine(jsonSettings, dir.toString(), SessionIdentity.of("sess-p1-1b"));
        HookDispatcher.HookOutcome jsonOutcome = jsonEngine.dispatchStopWithOutcome("success", false);
        assertEquals("FOLLOWUP_REQUIRED", jsonOutcome.additionalContext(),
            "JSON hookSpecificOutput.additionalContext on Stop must populate outcome.additionalContext");
    }

    /** P1-2 + Live glm-5.3 400 bug: StopConditionEvaluator normalizes parallel tool calls, omits tools & temperature, and includes See guard. */
    @Test
    void stopEvaluatorNormalizesParallelToolCallsOmitsToolsAndTemperatureAndIncludesSeeGuard(@TempDir Path dir) {
        CapturingLlmClient client = new CapturingLlmClient("{\"ok\":true,\"reason\":\"both tools ran\"}");
        HookEngine engine = new HookEngine(HooksSettings.EMPTY, dir.toString(), SessionIdentity.of("sess-p1-2"));
        engine.llm().bindClient(client);
        engine.llm().setModel("glm-5.3");
        engine.goalEvaluator().bind(
            () -> "",
            () -> JsonUtils.getMapper().createObjectNode(),
            () -> "high",
            () -> List.of(new CreateMessageRequest.ToolDefinition(
                "Bash", "Run bash", JsonUtils.getMapper().createObjectNode())));

        // Parallel tool calls streamed as TWO AssistantMessage chunks sharing the same API message ID "msg_parallel_1",
        // followed by two user tool_result messages — this exact transcript crashed live glm-5.3 with HTTP 400 when
        // RequestMessageNormalizer.normalizeForApi() was skipped!
        JsonNode emptyArgs = JsonUtils.getMapper().createObjectNode();
        AssistantMessage chunk1 = new AssistantMessage("u-a1", AssistantContent.of(
            "msg_parallel_1", List.of(new ToolUseBlock("call_1", "Grep", emptyArgs))));
        AssistantMessage chunk2 = new AssistantMessage("u-a2", AssistantContent.of(
            "msg_parallel_1", List.of(new ToolUseBlock("call_2", "Bash", emptyArgs))));
        UserMessage res1 = new UserMessage("u-r1", MessageContent.ofBlocks(
            List.of(new ToolResultBlock("call_1", List.of(new TextBlock("grep hit")), false))));
        UserMessage res2 = new UserMessage("u-r2", MessageContent.ofBlocks(
            List.of(new ToolResultBlock("call_2", List.of(new TextBlock("bash ok")), false))));
        AssistantMessage finalMsg = MessageFactory.createAssistantMessage("Step 1 finished");

        engine.context().bindMessages(() -> List.of(
            MessageFactory.createUserMessage("Run parallel checks"),
            chunk1, chunk2, res1, res2, finalMsg));
        engine.setGoal("Both step 1 and step 2 complete", 0L);

        engine.dispatchStopWithOutcome("success", false);

        assertEquals(1, client.requests.size());
        CreateMessageRequest req = client.requests.getFirst();
        assertTrue(req.tools() == null || req.tools().isEmpty(),
            "2.1.311 Qwn passes tools: [] to StopConditionEvaluator, never leaking session tools");
        assertNull(req.temperature(),
            "2.1.311 Qwn omits temperature so strict/reasoning gateways never reject parameter combinations");
        assertTrue(Strings.CS.contains(req.systemPrompt(), "\"ok\" decides what happens next"),
            "2.1.311 See prompt-injection guard paragraph must be present in StopConditionEvaluator system prompt");

        // Verify parallel tool_use chunks were merged into ONE assistant message before the merged tool_result user message!
        long assistantToolTurns = req.messages().stream()
            .filter(m -> Strings.CS.equals("assistant", m.role())
                && Strings.CS.contains(m.content().toString(), "call_1"))
            .peek(m -> assertTrue(Strings.CS.contains(m.content().toString(), "call_2"),
                "normalizeForApi must merge parallel tool_use blocks sharing msg_parallel_1 into one assistant message"))
            .count();
        assertEquals(1L, assistantToolTurns);
    }

    /** P1-3: Deferred /goal evaluation injects a Goal check-in blocking nudge once the check-in interval elapses. */
    @Test
    void backgroundWorkDeferralInjectsGoalCheckinAfterElapsedInterval(@TempDir Path dir) throws Exception {
        SubprocessEnvironment.updateSettings(Map.of("CLAUDE_CODE_GOAL_CHECKIN_MS", "20"));
        CapturingLlmClient client = new CapturingLlmClient("{\"ok\":true,\"reason\":\"done\"}");
        HookEngine engine = new HookEngine(HooksSettings.EMPTY, dir.toString(), SessionIdentity.of("sess-p1-3"));
        engine.llm().bindClient(client);
        engine.llm().setModel("claude-sonnet-4-6");
        engine.goals().setBackgroundTasksRunningSupplier(() -> true);
        engine.setGoal("Wait for background build artifact", 0L);

        // First Stop while background work just started: defers silently without evaluator call.
        HookDispatcher.HookOutcome first = engine.dispatchStopWithOutcome("success", false);
        assertTrue(first.proceed());
        assertTrue(client.requests.isEmpty());

        // After CLAUDE_CODE_GOAL_CHECKIN_MS elapses while background work is still running:
        // Stop dispatch must inject a Goal check-in nudge so the agent checks on background task progress!
        Thread.sleep(35);
        HookDispatcher.HookOutcome second = engine.dispatchStopWithOutcome("success", false);
        assertFalse(second.proceed(), "Elapsed deferral window must inject a Goal check-in nudge");
        assertTrue(second.blockingErrors().stream().anyMatch(s -> Strings.CS.contains(s, "Goal check-in:")),
            "Expected 'Goal check-in:' feedback, got: " + second.blockingErrors());
    }

    /** P1-5: Skill frontmatter Stop hook persists across turns (clearInvocationHooks) and coexists with /goal. */
    @Test
    void skillFrontmatterStopHookPersistsAcrossTurnsAndCoexistsWithGoal(@TempDir Path dir) {
        AtomicInteger skillFires = new AtomicInteger();
        HooksSettings skillHooks = new HooksSettings(Map.of(
            HookEvent.STOP, List.of(new HookMatcher(Optional.of(""),
                List.of(new CallbackHook("skill-stop", (_, _) -> {
                    skillFires.incrementAndGet();
                    return null;
                }, Optional.empty())))),
            HookEvent.USER_PROMPT_SUBMIT, List.of(new HookMatcher(Optional.of(""),
                List.of(new CallbackHook("turn-ups", (_, _) -> null, Optional.empty()))))
        ));
        CapturingLlmClient client = new CapturingLlmClient("{\"ok\":true,\"reason\":\"goal met\"}");
        HookEngine engine = new HookEngine(HooksSettings.EMPTY, dir.toString(), SessionIdentity.of("sess-p1-5"));
        engine.llm().bindClient(client);
        engine.llm().setModel("claude-sonnet-4-6");
        engine.context().bindMessages(() -> List.of(
            MessageFactory.createUserMessage("hi"),
            MessageFactory.createAssistantMessage("done")));

        // Turn 1: Skill installed, Stop fires, end-of-turn clearInvocationHooks runs.
        engine.installInvocationHooks(skillHooks, dir);
        engine.dispatchStopWithOutcome("success", false);
        engine.clearInvocationHooks();
        assertEquals(1, skillFires.get());

        // Turn 2: /goal is set and evaluated -> BOTH Skill Stop hook AND /goal must run, and /goal completion
        // must NOT wipe the Skill Stop hook!
        engine.setGoal("Ship release", 0L);
        engine.dispatchStopWithOutcome("success", false);
        assertEquals(2, skillFires.get(),
            "Session-scoped Skill Stop hook must survive clearInvocationHooks() and coexist with /goal (2.1.311 dKe)");
        assertTrue(engine.activeGoal().isEmpty(), "Goal should have completed and removed only its own prompt hook");

        // Turn 3: After /goal cleared, Skill Stop hook STILL fires until session clear!
        engine.dispatchStopWithOutcome("success", false);
        assertEquals(3, skillFires.get(),
            "Completing or clearing /goal must not remove Skill Stop hooks");
    }

    /** P2-2: Repeated blocking feedback for >500-char /goal condition truncates the condition prefix to 500 chars. */
    @Test
    void repeatedGoalBlocksTruncateLongConditionPast500Chars(@TempDir Path dir) {
        String longCondition = "VERIFY_ALL_SUBSYSTEMS_" + "X".repeat(1200);
        CapturingLlmClient client = new CapturingLlmClient("{\"ok\":false,\"reason\":\"still missing step 2\"}");
        HookEngine engine = new HookEngine(HooksSettings.EMPTY, dir.toString(), SessionIdentity.of("sess-p2-2"));
        engine.llm().bindClient(client);
        engine.llm().setModel("claude-sonnet-4-6");
        List<Message> transcript = new ArrayList<>();
        transcript.add(MessageFactory.createUserMessage("start"));
        transcript.add(MessageFactory.createAssistantMessage("working"));
        engine.context().bindMessages(() -> transcript);
        engine.setGoal(longCondition, 0L);

        // First block: transcript already gets the first feedback appended, then second block runs:
        HookDispatcher.HookOutcome first = engine.dispatchStopWithOutcome("success", false);
        transcript.add(MessageFactory.createUserMessage("Stop hook feedback:\n" + first.blockingErrors().getFirst()));
        HookDispatcher.HookOutcome second = engine.dispatchStopWithOutcome("success", false);

        String secondErr = second.blockingErrors().getFirst();
        assertTrue(secondErr.length() < 600,
            "2.1.311 truncates >500-char condition on repeated Stop blocks, but got length " + secondErr.length());
    }

    /** P2-3: HookInput for Stop and SubagentStop carries live session background_tasks instead of hardcoded []. */
    @Test
    void stopAndSubagentStopHookInputsIncludeLiveBackgroundTasks(@TempDir Path dir) throws Exception {
        Path dumped = dir.resolve("stdin.json");
        HooksSettings settings = new HooksSettings(Map.of(
            HookEvent.STOP, List.of(new HookMatcher(Optional.of(""),
                List.of(new BashCommandHook("cat > '" + dumped + "'"))))
        ));
        HookEngine engine = new HookEngine(settings, dir.toString(), SessionIdentity.of("sess-p2-3"));
        engine.context().bindBackgroundTasks(() -> List.of(Map.of(
            "id", "b_test_123",
            "type", "shell",
            "status", "running",
            "description", "sleep 30",
            "command", "sleep 30"
        )));

        engine.dispatchStopWithOutcome("success", false);

        JsonNode json = JsonUtils.getMapper().readTree(dumped.toFile());
        assertEquals(1, json.path("background_tasks").size(),
            "Stop hook stdin JSON must populate background_tasks from bound session supplier");
        assertEquals("b_test_123", json.path("background_tasks").get(0).path("id").asText());
        assertEquals("shell", json.path("background_tasks").get(0).path("type").asText());
    }
}
