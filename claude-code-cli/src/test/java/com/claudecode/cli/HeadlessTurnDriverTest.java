package com.claudecode.cli;

import static org.assertj.core.api.Assertions.assertThat;

import com.claudecode.commands.CommandContext;
import com.claudecode.commands.CommandRegistry;
import com.claudecode.core.engine.AbortController;
import com.claudecode.core.engine.HookDispatcher;
import com.claudecode.core.engine.TranscriptSink;
import com.claudecode.core.message.AssistantMessage;
import com.claudecode.core.message.Message;
import com.claudecode.core.message.MessageContent;
import com.claudecode.core.message.MessageFactory;
import com.claudecode.core.message.SDKMessage;
import com.claudecode.core.message.SystemMessage;
import com.claudecode.core.message.TextBlock;
import com.claudecode.permissions.PermissionGate;
import com.claudecode.permissions.RuleSource;
import com.claudecode.permissions.ToolPermissionContext;
import com.claudecode.core.message.Usage;
import com.claudecode.runtime.query.QuerySession;
import com.claudecode.runtime.sessionhost.SessionHostSubmission;
import com.claudecode.runtime.turn.SessionEventHub;
import com.claudecode.runtime.turn.SessionSink;
import com.claudecode.runtime.turn.TurnOutcome;
import com.claudecode.runtime.turn.UserInput;
import com.claudecode.tools.skills.Skill;
import com.claudecode.tools.skills.SkillLoader;
import java.io.IOException;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.commons.lang3.Strings;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/** The turn facts a headless session reports when a web-composed turn ends. */
class HeadlessTurnDriverTest {

    private static final long TURN_MILLIS = 60;

    @Test
    @Timeout(10)
    void aCompletedTurnReportsItsWallClock() throws Exception {
        CompletableFuture<TurnOutcome> completed = new CompletableFuture<>();
        SessionEventHub events = new SessionEventHub(new SessionSink() {
            @Override public void onTurnStart(UserInput input) { }
            @Override public void onMessage(SDKMessage msg) { }
            @Override public void onError(Throwable error, boolean userCancel) {
                completed.completeExceptionally(error);
            }
            @Override public void onTurnComplete(TurnOutcome outcome) {
                completed.complete(outcome);
            }
            @Override public void onIdle() { }
        }, null);

        new HeadlessTurnDriver(engineTakingAWhile(), events, null)
            .submit(new SessionHostSubmission("hello", null, null, null));

        TurnOutcome outcome = completed.get(5, TimeUnit.SECONDS);
        assertThat(outcome.elapsedMs()).isGreaterThanOrEqualTo(TURN_MILLIS);
        assertThat(outcome.userCancel()).isFalse();
    }

    @Test
    @Timeout(10)
    void apiErrorIsPersistedToTranscriptWhenNoAssistantErrorWasRecorded() throws Exception {
        CompletableFuture<Throwable> reported = new CompletableFuture<>();
        SessionEventHub events = new SessionEventHub(new SessionSink() {
            @Override public void onTurnStart(UserInput input) { }
            @Override public void onMessage(SDKMessage msg) { }
            @Override public void onError(Throwable error, boolean userCancel) {
                reported.complete(error);
            }
            @Override public void onTurnComplete(TurnOutcome outcome) { }
            @Override public void onIdle() { }
        }, null);
        List<Message> recorded = new CopyOnWriteArrayList<>();
        TranscriptSink sink = (_, message) -> recorded.add(message);

        QuerySession engine = engineYielding(
            List.of(new SDKMessage.Error(new IOException("API streaming connection timed out after 60000ms"))),
            new AbortController());

        new HeadlessTurnDriver(engine, events, null, () -> "bypassPermissions", sink, "cron-session-1")
            .submit(new SessionHostSubmission("[定时任务] ping", null, null, null))
            .toCompletableFuture()
            .get(5, TimeUnit.SECONDS);

        assertThat(reported.get(5, TimeUnit.SECONDS).getMessage())
            .contains("timed out after 60000ms");
        assertThat(recorded).hasSize(1);
        assertThat(recorded.getFirst()).isInstanceOf(AssistantMessage.class);
        AssistantMessage apiError = (AssistantMessage) recorded.getFirst();
        assertThat(apiError.isApiErrorMessage()).isTrue();
        assertThat(((TextBlock) apiError.message().content().getFirst()).text())
            .contains("timed out after 60000ms");
    }

    @Test
    @Timeout(10)
    void userCancelledErrorDoesNotPersistApiErrorRow() throws Exception {
        CompletableFuture<Boolean> wasUserCancel = new CompletableFuture<>();
        SessionEventHub events = new SessionEventHub(new SessionSink() {
            @Override public void onTurnStart(UserInput input) { }
            @Override public void onMessage(SDKMessage msg) { }
            @Override public void onError(Throwable error, boolean userCancel) {
                wasUserCancel.complete(userCancel);
            }
            @Override public void onTurnComplete(TurnOutcome outcome) { }
            @Override public void onIdle() { }
        }, null);
        List<Message> recorded = new CopyOnWriteArrayList<>();
        TranscriptSink sink = (_, message) -> recorded.add(message);
        AbortController abort = new AbortController();
        abort.abort("user_cancelled");

        QuerySession engine = engineYielding(
            List.of(new SDKMessage.Error(new IOException("aborted"))),
            abort);

        new HeadlessTurnDriver(engine, events, null, () -> "default", sink, "session-abort")
            .submit(new SessionHostSubmission("stop", null, null, null))
            .toCompletableFuture()
            .get(5, TimeUnit.SECONDS);

        assertThat(wasUserCancel.get(5, TimeUnit.SECONDS)).isTrue();
        assertThat(recorded).isEmpty();
    }

    @Test
    @Timeout(10)
    void alreadyRecordedApiErrorIsNotDuplicatedOnSdkError() throws Exception {
        CompletableFuture<Throwable> reported = new CompletableFuture<>();
        SessionEventHub events = new SessionEventHub(new SessionSink() {
            @Override public void onTurnStart(UserInput input) { }
            @Override public void onMessage(SDKMessage msg) { }
            @Override public void onError(Throwable error, boolean userCancel) {
                reported.complete(error);
            }
            @Override public void onTurnComplete(TurnOutcome outcome) { }
            @Override public void onIdle() { }
        }, null);
        List<Message> recorded = new CopyOnWriteArrayList<>();
        TranscriptSink sink = (_, message) -> recorded.add(message);
        AssistantMessage existing = MessageFactory.createAssistantAPIErrorMessage("API error");

        QuerySession engine = engineYielding(
            List.of(new SDKMessage.Assistant(existing, null),
                new SDKMessage.Error(new IOException("duplicate"))),
            new AbortController());

        new HeadlessTurnDriver(engine, events, null, () -> "default", sink, "session-dedup")
            .submit(new SessionHostSubmission("hi", null, null, null))
            .toCompletableFuture()
            .get(5, TimeUnit.SECONDS);

        assertThat(reported.get(5, TimeUnit.SECONDS)).isNotNull();
        assertThat(recorded).isEmpty();
    }

    private static QuerySession engineYielding(List<SDKMessage> items, AbortController abort) {
        List<SDKMessage> copy = new ArrayList<>(items);
        QuerySession.Submission submission = proxy(QuerySession.Submission.class,
            "submitMessage", copy.iterator());
        QuerySession.Execution execution = proxy(QuerySession.Execution.class,
            "getAbortController", abort);
        return (QuerySession) Proxy.newProxyInstance(
            QuerySession.class.getClassLoader(),
            new Class<?>[] {QuerySession.class},
            (_, called, _) -> switch (called.getName()) {
                case "submission" -> submission;
                case "execution" -> execution;
                default -> throw new UnsupportedOperationException(called.getName());
            });
    }

    private static QuerySession engineTakingAWhile() {
        Iterator<SDKMessage> slowEmptyTurn = new Iterator<>() {
            private boolean waited;

            @Override public boolean hasNext() {
                if (!waited) {
                    waited = true;
                    try {
                        Thread.sleep(TURN_MILLIS);
                    } catch (InterruptedException _) {
                        Thread.currentThread().interrupt();
                    }
                }
                return false;
            }

            @Override public SDKMessage next() {
                throw new NoSuchElementException();
            }
        };
        QuerySession.Submission submission = proxy(QuerySession.Submission.class,
            "submitMessage", slowEmptyTurn);
        return proxy(QuerySession.class, "submission", submission);
    }

    private static <T> T proxy(Class<T> type, String method, Object answer) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type},
            (_, called, _) -> {
                if (called.getName().equals(method)) return answer;
                throw new UnsupportedOperationException(called.getName());
            }));
    }

    private static QuerySession engineRecordingPrompts(
            List<Object> prompts, List<String> querySources, CompletableFuture<Void> firstTurnGate) {
        QuerySession.Submission submission = (QuerySession.Submission) Proxy.newProxyInstance(
            QuerySession.Submission.class.getClassLoader(),
            new Class<?>[] {QuerySession.Submission.class},
            (_, called, args) -> {
                if (!Strings.CS.equals("submitMessage", called.getName())) {
                    throw new UnsupportedOperationException(called.getName());
                }
                prompts.add(args[0]);
                querySources.add(((com.claudecode.core.engine.SubmitOptions) args[1]).querySource());
                if (prompts.size() == 1 && firstTurnGate != null) firstTurnGate.get(5, TimeUnit.SECONDS);
                return List.<SDKMessage>of().iterator();
            });
        return proxy(QuerySession.class, "submission", submission);
    }

    private static final String NOTIFICATION =
        "<task-notification><task-id>a1</task-id><status>completed</status></task-notification>";

    private static SessionEventHub quietEvents() {
        return new SessionEventHub(new SessionSink() {
            @Override public void onTurnStart(UserInput input) { }
            @Override public void onMessage(SDKMessage msg) { }
            @Override public void onError(Throwable error, boolean userCancel) { }
            @Override public void onTurnComplete(TurnOutcome outcome) { }
            @Override public void onIdle() { }
        }, null);
    }

    @Test
    @Timeout(10)
    void aTaskNotificationQueuedWhileIdleWakesTheSessionWithANotificationTurn() throws Exception {
        List<Object> prompts = new CopyOnWriteArrayList<>();
        List<String> sources = new CopyOnWriteArrayList<>();
        HeadlessTurnDriver driver = new HeadlessTurnDriver(
            engineRecordingPrompts(prompts, sources, null), quietEvents(), null);
        com.claudecode.core.queue.MessageQueueManager queue =
            new com.claudecode.core.queue.MessageQueueManager();
        driver.bindNotificationWakeup(queue);

        queue.enqueuePendingNotification(
            com.claudecode.core.queue.QueuedCommand.notification(NOTIFICATION));

        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (prompts.isEmpty() && System.nanoTime() < deadline) Thread.sleep(10);
        assertThat(prompts).hasSize(1);
        assertThat((String) prompts.getFirst())
            .startsWith("[SYSTEM NOTIFICATION - NOT USER INPUT]\n")
            .endsWith(NOTIFICATION);
        assertThat(sources).containsExactly("task-notification");
        assertThat(queue.hasCommands()).isFalse();
    }

    @Test
    @Timeout(10)
    void aTaskNotificationQueuedDuringATurnWaitsUntilThatTurnEnds() throws Exception {
        List<Object> prompts = new CopyOnWriteArrayList<>();
        List<String> sources = new CopyOnWriteArrayList<>();
        CompletableFuture<Void> gate = new CompletableFuture<>();
        HeadlessTurnDriver driver = new HeadlessTurnDriver(
            engineRecordingPrompts(prompts, sources, gate), quietEvents(), null);
        com.claudecode.core.queue.MessageQueueManager queue =
            new com.claudecode.core.queue.MessageQueueManager();
        driver.bindNotificationWakeup(queue);

        driver.submit(new SessionHostSubmission("research it", null, null, null));
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (prompts.isEmpty() && System.nanoTime() < deadline) Thread.sleep(10);
        queue.enqueuePendingNotification(
            com.claudecode.core.queue.QueuedCommand.notification(NOTIFICATION));
        Thread.sleep(100);
        assertThat(prompts).hasSize(1);

        gate.complete(null);
        deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (prompts.size() < 2 && System.nanoTime() < deadline) Thread.sleep(10);
        assertThat(prompts).hasSize(2);
        assertThat(prompts.getFirst()).isEqualTo("research it");
        assertThat((String) prompts.get(1))
            .startsWith("[SYSTEM NOTIFICATION - NOT USER INPUT]\n")
            .endsWith(NOTIFICATION);
        assertThat(sources).containsExactly("user", "task-notification");
    }


    @Test
    @Timeout(10)
    void firstPromptUpdatesLiveSummaryImmediatelyAndThenWithGeneratedAiTitle() throws Exception {
        List<SDKMessage> emitted = new CopyOnWriteArrayList<>();
        SessionEventHub events = new SessionEventHub(new SessionSink() {
            @Override public void onTurnStart(UserInput input) { }
            @Override public void onMessage(SDKMessage msg) { emitted.add(msg); }
            @Override public void onError(Throwable error, boolean userCancel) { }
            @Override public void onTurnComplete(TurnOutcome outcome) { }
            @Override public void onIdle() { }
        }, null);
        List<String> recordedAiTitles = new CopyOnWriteArrayList<>();
        TranscriptSink sink = new TranscriptSink() {
            @Override public void record(String sid, Message message) { }
            @Override public void recordAiTitle(String sid, String title) {
                recordedAiTitles.add(sid + ":" + title);
            }
        };
        QuerySession engine = engineForTitleTest("sess-auto-title", sink);
        CompletableFuture<String> asyncTitle = new CompletableFuture<>();
        HeadlessSessionTitleCoordinator coordinator = new HeadlessSessionTitleCoordinator(
            engine, Map.of(), () -> null, _ -> asyncTitle);
        AtomicReference<String> liveSummary = new AtomicReference<>("");

        HeadlessTurnDriver driver = new HeadlessTurnDriver(
            engine, events, null, () -> "default", sink, "sess-auto-title",
            null, null, null, coordinator, liveSummary::set);

        driver.submit(new SessionHostSubmission("Investigate why webui sessions lack auto titles", null, null, null))
            .toCompletableFuture()
            .get(5, TimeUnit.SECONDS);

        // Immediate first-prompt fallback before LLM title resolves
        assertThat(liveSummary.get()).isEqualTo("Investigate why webui sessions lack auto titles");

        // Async AI title resolves and supersedes fallback
        asyncTitle.complete("WebUI Auto Session Naming");
        assertThat(liveSummary.get()).isEqualTo("WebUI Auto Session Naming");
        assertThat(recordedAiTitles).containsExactly("sess-auto-title:WebUI Auto Session Naming");
        assertThat(emitted).anySatisfy(msg -> {
            assertThat(msg).isInstanceOf(SDKMessage.System.class);
            SystemMessage sys = ((SDKMessage.System) msg).message();
            assertThat(sys.subtype()).isEqualTo("ai_title");
            assertThat(sys.content()).isEqualTo("WebUI Auto Session Naming");
        });
    }

    @Test
    @Timeout(10)
    void slashCommandDoesNotOverwriteLiveSummaryOrGenerateTitle() throws Exception {
        SessionEventHub events = new SessionEventHub(new SessionSink() {
            @Override public void onTurnStart(UserInput input) { }
            @Override public void onMessage(SDKMessage msg) { }
            @Override public void onError(Throwable error, boolean userCancel) { }
            @Override public void onTurnComplete(TurnOutcome outcome) { }
            @Override public void onIdle() { }
        }, null);
        TranscriptSink sink = (_, _) -> { };
        QuerySession engine = engineForTitleTest("sess-slash", sink);
        List<String> titleRequests = new CopyOnWriteArrayList<>();
        HeadlessSessionTitleCoordinator coordinator = new HeadlessSessionTitleCoordinator(
            engine, Map.of(), () -> null, desc -> {
                titleRequests.add(desc);
                return CompletableFuture.completedFuture("Should Not Run");
            });
        AtomicReference<String> liveSummary = new AtomicReference<>("");

        HeadlessTurnDriver driver = new HeadlessTurnDriver(
            engine, events, null, () -> "default", sink, "sess-slash",
            null, null, null, coordinator, liveSummary::set);

        driver.submit(new SessionHostSubmission("/compact", null, null, null))
            .toCompletableFuture()
            .get(5, TimeUnit.SECONDS);

        assertThat(liveSummary.get()).isEmpty();
        assertThat(titleRequests).isEmpty();
    }

    @Test
    @Timeout(10)
    void resumedSessionDoesNotOverwriteLiveSummaryWithFollowUpPrompt() throws Exception {
        SessionEventHub events = new SessionEventHub(new SessionSink() {
            @Override public void onTurnStart(UserInput input) { }
            @Override public void onMessage(SDKMessage msg) { }
            @Override public void onError(Throwable error, boolean userCancel) { }
            @Override public void onTurnComplete(TurnOutcome outcome) { }
            @Override public void onIdle() { }
        }, null);
        TranscriptSink sink = (_, _) -> { };
        Message priorUser = MessageFactory.createUserMessage("Original session topic");
        QuerySession engine = engineForTitleTest("sess-resumed", sink, List.of(priorUser));
        AtomicReference<String> liveSummary = new AtomicReference<>("");

        HeadlessTurnDriver driver = new HeadlessTurnDriver(
            engine, events, null, () -> "default", sink, "sess-resumed",
            null, null, null, null, liveSummary::set);

        driver.submit(new SessionHostSubmission("继续", null, null, null))
            .toCompletableFuture()
            .get(5, TimeUnit.SECONDS);

        assertThat(liveSummary.get())
            .as("resumed session must keep its catalog title instead of replacing it with '继续'")
            .isEmpty();
    }

    @Test
    @Timeout(10)
    void webTurnExpandsProjectDisableModelInvocationSlashSkill(@TempDir Path dir) throws Exception {
        Path skillDir = Files.createDirectories(dir.resolve(".claude/skills/deploy-secret"));
        Files.writeString(skillDir.resolve("SKILL.md"), """
            ---
            name: deploy-secret
            description: Secret deploy workflow
            disable-model-invocation: true
            ---
            DEPLOY_SECRET_BODY_42 target=$ARGUMENTS
            """);
        SkillLoader loader = new SkillLoader();
        loader.addSource(Skill.SkillSource.PROJECT, dir.resolve(".claude/skills"));
        CommandRegistry registry = new CommandRegistry();
        CliSkillCommandSync.sync(registry, loader, dir);

        AtomicReference<Object> submittedPrompt = new AtomicReference<>();
        AbortController abort = new AbortController();
        QuerySession.Submission submission = (QuerySession.Submission) Proxy.newProxyInstance(
            QuerySession.class.getClassLoader(),
            new Class<?>[] {QuerySession.Submission.class},
            (_, called, args) -> {
                if (Strings.CS.equals("submitMessage", called.getName())) {
                    submittedPrompt.set(args[0]);
                    return List.<SDKMessage>of().iterator();
                }
                throw new UnsupportedOperationException(called.getName());
            });
        QuerySession.Execution execution = proxy(QuerySession.Execution.class,
            "getAbortController", abort);
        QuerySession engine = (QuerySession) Proxy.newProxyInstance(
            QuerySession.class.getClassLoader(),
            new Class<?>[] {QuerySession.class},
            (_, called, _) -> switch (called.getName()) {
                case "submission" -> submission;
                case "execution" -> execution;
                default -> throw new UnsupportedOperationException(called.getName());
            });
        SessionEventHub events = new SessionEventHub(new SessionSink() {
            @Override public void onTurnStart(UserInput input) { }
            @Override public void onMessage(SDKMessage msg) { }
            @Override public void onError(Throwable error, boolean userCancel) { }
            @Override public void onTurnComplete(TurnOutcome outcome) { }
            @Override public void onIdle() { }
        }, null);

        HeadlessTurnDriver driver = new HeadlessTurnDriver(
            engine, events, null, () -> "default", null, "sess-web-skill",
            null, registry, CommandContext.minimal());

        driver.submit(new SessionHostSubmission("/deploy-secret staging", null, null, null))
            .toCompletableFuture()
            .get(5, TimeUnit.SECONDS);

        Object actual = submittedPrompt.get();
        String submittedText = switch (actual) {
            case String s -> s;
            case MessageContent mc when mc.text() != null -> mc.text();
            case MessageContent mc when mc.blocks() != null -> mc.blocks().stream()
                .filter(TextBlock.class::isInstance)
                .map(b -> ((TextBlock) b).text())
                .reduce("", (a, b) -> a + b);
            default -> String.valueOf(actual);
        };
        assertThat(submittedText)
            .as("WebUI HeadlessTurnDriver must expand /deploy-secret instead of forwarding raw literal")
            .contains("DEPLOY_SECRET_BODY_42 target=staging");
    }

    @Test
    @Timeout(10)
    void webTurnCleansUpRulesAndHooksBeforeTurnCompleteAndOnInstallFailure(@TempDir Path dir)
            throws Exception {
        Path skillDir = Files.createDirectories(dir.resolve(".claude/skills/deploy-hook"));
        Files.writeString(skillDir.resolve("SKILL.md"), """
            ---
            name: deploy-hook
            allowed-tools: [Bash(git status)]
            hooks:
              PreToolUse:
                - matcher: Bash
                  hooks:
                    - type: command
                      command: echo ok
            ---
            DEPLOY_BODY
            """);
        SkillLoader loader = new SkillLoader();
        loader.addSource(Skill.SkillSource.PROJECT, dir.resolve(".claude/skills"));
        CommandRegistry registry = new CommandRegistry();
        CliSkillCommandSync.sync(registry, loader, dir);

        AtomicInteger clearCount = new AtomicInteger();
        AtomicBoolean cleanAtComplete = new AtomicBoolean();
        AtomicBoolean cleanAtError = new AtomicBoolean();
        AtomicBoolean throwOnExpand = new AtomicBoolean();
        AtomicBoolean blockOnExpand = new AtomicBoolean();
        AtomicBoolean submitCalled = new AtomicBoolean();
        PermissionGate gate = new PermissionGate(ToolPermissionContext.of(dir));
        HookDispatcher hooks = (HookDispatcher) Proxy.newProxyInstance(
            HookDispatcher.class.getClassLoader(),
            new Class<?>[] {HookDispatcher.class},
            (_, called, _) -> switch (called.getName()) {
                case "clearInvocationHooks" -> {
                    clearCount.incrementAndGet();
                    yield null;
                }
                case "installInvocationHooks" -> null;
                case "dispatchUserPromptExpansionWithOutcome" -> {
                    if (throwOnExpand.get()) throw new IllegalStateException("boom");
                    if (blockOnExpand.get()) {
                        yield new HookDispatcher.HookOutcome(false, null, List.of("blocked"));
                    }
                    yield HookDispatcher.HookOutcome.PROCEED;
                }
                default -> throw new UnsupportedOperationException(called.getName());
            });
        QuerySession.Submission submission = (QuerySession.Submission) Proxy.newProxyInstance(
            QuerySession.class.getClassLoader(),
            new Class<?>[] {QuerySession.Submission.class},
            (_, called, _) -> {
                if (Strings.CS.equals("submitMessage", called.getName())) {
                    submitCalled.set(true);
                    return List.<SDKMessage>of().iterator();
                }
                throw new UnsupportedOperationException(called.getName());
            });
        AbortController abort = new AbortController();
        QuerySession.Execution execution = proxy(QuerySession.Execution.class,
            "getAbortController", abort);
        QuerySession engine = (QuerySession) Proxy.newProxyInstance(
            QuerySession.class.getClassLoader(),
            new Class<?>[] {QuerySession.class},
            (_, called, _) -> switch (called.getName()) {
                case "submission" -> submission;
                case "execution" -> execution;
                default -> throw new UnsupportedOperationException(called.getName());
            });
        SessionEventHub events = new SessionEventHub(new SessionSink() {
            @Override public void onTurnStart(UserInput input) { }
            @Override public void onMessage(SDKMessage msg) { }
            @Override public void onError(Throwable error, boolean userCancel) {
                cleanAtError.set(clearCount.get() > 0 && noCommandRules(gate));
            }
            @Override public void onTurnComplete(TurnOutcome outcome) {
                cleanAtComplete.set(clearCount.get() > 0 && noCommandRules(gate));
            }
            @Override public void onIdle() { }
        }, null);
        CommandContext ctx = CommandContext.builder(
                "claude-sonnet-5", List::of, () -> { }, _ -> { },
                () -> Usage.EMPTY, _ -> 0.0, dir.toString(), true)
            .hookDispatcher(hooks)
            .build();
        HeadlessTurnDriver driver = new HeadlessTurnDriver(
            engine, events, null, () -> "default", null, "sess-hook",
            null, registry, ctx, null, _ -> { }, gate);

        driver.submit(new SessionHostSubmission("/deploy-hook", null, null, null))
            .toCompletableFuture().get(5, TimeUnit.SECONDS);
        assertThat(cleanAtComplete.get())
            .as("rules and hooks must be cleared before onTurnComplete fires")
            .isTrue();
        assertThat(cleanAtError.get()).isFalse();

        // Install throws -> clearInvocationHooks must still run before onError.
        clearCount.set(0);
        cleanAtComplete.set(false);
        cleanAtError.set(false);
        submitCalled.set(false);
        throwOnExpand.set(true);
        driver.submit(new SessionHostSubmission("/deploy-hook", null, null, null))
            .toCompletableFuture().get(5, TimeUnit.SECONDS);
        assertThat(clearCount.get()).isGreaterThan(0);
        assertThat(cleanAtError.get()).isTrue();
        assertThat(cleanAtComplete.get()).isFalse();
        assertThat(submitCalled.get()).isFalse();

        // Install blocks -> submitMessage skipped, hooks cleared before onTurnComplete.
        clearCount.set(0);
        cleanAtComplete.set(false);
        cleanAtError.set(false);
        throwOnExpand.set(false);
        blockOnExpand.set(true);
        driver.submit(new SessionHostSubmission("/deploy-hook", null, null, null))
            .toCompletableFuture().get(5, TimeUnit.SECONDS);
        assertThat(clearCount.get()).isGreaterThan(0);
        assertThat(cleanAtComplete.get()).isTrue();
        assertThat(cleanAtError.get()).isFalse();
        assertThat(submitCalled.get()).isFalse();
    }

    private static boolean noCommandRules(PermissionGate gate) {
        return gate.currentContext().rules().stream()
            .noneMatch(r -> r.source() == RuleSource.COMMAND);
    }

    private static QuerySession engineForTitleTest(String sessionId, TranscriptSink sink) {
        return engineForTitleTest(sessionId, sink, List.of());
    }

    private static QuerySession engineForTitleTest(
            String sessionId, TranscriptSink sink, List<Message> priorMessages) {
        AbortController abort = new AbortController();
        QuerySession.Submission submission = proxy(QuerySession.Submission.class,
            "submitMessage", List.<SDKMessage>of().iterator());
        QuerySession.Conversation conversation = (QuerySession.Conversation) Proxy.newProxyInstance(
            QuerySession.class.getClassLoader(),
            new Class<?>[] {QuerySession.Conversation.class},
            (_, called, _) -> switch (called.getName()) {
                case "getSessionId" -> sessionId;
                case "getMessages" -> priorMessages;
                default -> throw new UnsupportedOperationException(called.getName());
            });
        QuerySession.Execution execution = (QuerySession.Execution) Proxy.newProxyInstance(
            QuerySession.class.getClassLoader(),
            new Class<?>[] {QuerySession.Execution.class},
            (_, called, _) -> switch (called.getName()) {
                case "getAbortController" -> abort;
                case "getTranscriptSink" -> sink;
                default -> throw new UnsupportedOperationException(called.getName());
            });
        return (QuerySession) Proxy.newProxyInstance(
            QuerySession.class.getClassLoader(),
            new Class<?>[] {QuerySession.class},
            (_, called, _) -> switch (called.getName()) {
                case "submission" -> submission;
                case "conversation" -> conversation;
                case "execution" -> execution;
                default -> throw new UnsupportedOperationException(called.getName());
            });
    }
}
