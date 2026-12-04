package com.claudecode.runtime.webworker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.claudecode.core.message.SDKMessage;
import com.claudecode.core.serialization.JsonUtils;
import com.claudecode.runtime.interaction.InteractionCoordinator;
import com.claudecode.runtime.sessionhost.SessionHostInfo;
import com.claudecode.runtime.sessionhost.SessionHostModelController;
import com.claudecode.runtime.sessionhost.SessionHostSession;
import com.claudecode.runtime.sessionhost.SessionHostSubmission;
import com.claudecode.runtime.sessionlink.SessionLinkClient;
import com.claudecode.runtime.sessionlink.SessionLinkEndpoint;
import com.claudecode.runtime.turn.SessionEventHub;
import com.claudecode.runtime.turn.SessionSink;
import com.claudecode.runtime.turn.TurnOutcome;
import com.claudecode.runtime.turn.UserInput;
import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.apache.commons.lang3.StringUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Covers the one thing that makes a Web-UI-opened session appear in the CC
 * Connector target list: a headless session publishing a Session Link endpoint
 * a supervisor can discover and subscribe to.
 *
 * <p>The assertions go through the real discovery and the real client rather
 * than the endpoint's own fields. A test that only checked "start() returned a
 * link" would pass even if the registration were unreadable or the session were
 * unattachable, which are exactly the failure modes that motivated the feature.
 */
class HeadlessSessionLinkTest {

    @TempDir Path tempDir;

    @Test
    void publishesADiscoverableEndpointForTheSessionItServes() throws Exception {
        Path workerDir = tempDir.resolve("web-workers");
        String token;
        try (var _ = start("session-headless", workerDir)) {
            List<WebWorkerRegistration> found = new WebWorkerDirectory(workerDir).scan();
            assertEquals(1, found.size());
            WebWorkerRegistration registration = found.getFirst();
            assertEquals("session-headless", registration.sessionId());
            assertEquals(ProcessHandle.current().pid(), registration.pid());
            assertNotNull(registration.socket());
            token = registration.token();
            assertFalse(StringUtils.isBlank(token));
        }
        // The endpoint withdraws its registration with itself.
        assertTrue(new WebWorkerDirectory(workerDir).scan().isEmpty());
    }

    /**
     * The whole point: a supervisor that discovers this registration can attach
     * to the session it names. {@code session.subscribe} is what the Web
     * daemon's worker pool actually calls, and it refuses any session that is
     * not the registry's current activation — so this asserts the property that
     * a TUI's endpoint cannot provide for a headless session.
     */
    @Test
    void aSupervisorCanSubscribeToThePublishedSession() throws Exception {
        Path workerDir = tempDir.resolve("web-workers");
        try (var _ = start("session-attach", workerDir)) {
            WebWorkerRegistration registration =
                new WebWorkerDirectory(workerDir).scan().getFirst();
            SessionLinkEndpoint endpoint =
                SessionLinkEndpoint.parse(registration.socket());

            try (SessionLinkClient client =
                     new SessionLinkClient(endpoint, registration.token(), _ -> {})) {
                client.connect();
                JsonNode subscribed = client
                    .request("session.subscribe", "session-attach", JsonUtils.getMapper()
                        .createObjectNode())
                    .get(10, TimeUnit.SECONDS).payload();
                assertEquals("session-attach", subscribed.path("session_id").asText());
            }
        }
    }

    /**
     * A subscribed supervisor can drive the session: IM input must reach the
     * session's own submitter, not merely attach to something that looks live.
     * This is the behaviour that makes the session a real target rather than a
     * listed-but-inert row.
     */
    @Test
    void aTurnSubmittedOverTheLinkReachesTheSession() throws Exception {
        Path workerDir = tempDir.resolve("web-workers");
        List<SessionHostSubmission> submissions = new ArrayList<>();
        try (var _ = start("session-driven", workerDir, submissions)) {
            WebWorkerRegistration registration =
                new WebWorkerDirectory(workerDir).scan().getFirst();
            SessionLinkEndpoint endpoint =
                SessionLinkEndpoint.parse(registration.socket());

            try (SessionLinkClient client =
                     new SessionLinkClient(endpoint, registration.token(), _ -> {})) {
                client.connect();
                // A turn is only accepted on an attached connection, which is how
                // the supervisor works too: subscribe first, then drive it.
                client.request("session.subscribe", "session-driven",
                    JsonUtils.getMapper().createObjectNode()).get(10, TimeUnit.SECONDS);
                var payload = JsonUtils.getMapper().createObjectNode()
                    .put("prompt", "hello from IM").put("message_id", "m-1");
                client.request("turn.submit", "session-driven", payload)
                    .get(10, TimeUnit.SECONDS);
            }
            assertEquals(1, submissions.size());
            assertEquals("hello from IM", submissions.getFirst().prompt());
        }
    }

    /**
     * Regression test for Feishu {@code turn.submit: context deadline exceeded}:
     * headless {@code HeadlessTurnDriver.submit()} returns a future that only completes
     * when the entire LLM turn finishes (often > 30s). {@code HeadlessSessionLink} must
     * acknowledge {@code turn.submit} immediately upon acceptance instead of blocking
     * the Session Link RPC until the turn completes.
     */
    @Test
    void turnSubmitReturnsImmediatelyEvenWhenTurnTakesLong() throws Exception {
        Path workerDir = tempDir.resolve("web-workers");
        CompletableFuture<Void> longRunningTurn = new CompletableFuture<>();
        List<SessionHostSubmission> submissions = new ArrayList<>();
        SessionSink primary = new SessionSink() {
            @Override public void onTurnStart(UserInput input) {}
            @Override public void onMessage(SDKMessage msg) {}
            @Override public void onError(Throwable error, boolean userCancel) {}
            @Override public void onTurnComplete(TurnOutcome outcome) {}
            @Override public void onIdle() {}
        };
        SessionHostSession slowSession = new SessionHostSession(
            new SessionHostInfo("session-slow", "/project", "", 0, null, ""),
            new SessionEventHub(primary, _ -> {}),
            submission -> {
                submissions.add(submission);
                return longRunningTurn;
            },
            SessionHostModelController.unsupported());
        Path socketDir = Files.createTempDirectory("headless-link-slow-");
        try (var _ = HeadlessSessionLink.start(
                slowSession, new InteractionCoordinator(() -> "session-slow"),
                socketDir, workerDir, "/project").orElseThrow()) {
            WebWorkerRegistration registration =
                new WebWorkerDirectory(workerDir).scan().getFirst();
            SessionLinkEndpoint endpoint = SessionLinkEndpoint.parse(registration.socket());
            try (SessionLinkClient client =
                     new SessionLinkClient(endpoint, registration.token(), _ -> {})) {
                client.connect();
                client.request("session.subscribe", "session-slow",
                    JsonUtils.getMapper().createObjectNode()).get(5, TimeUnit.SECONDS);
                var payload = JsonUtils.getMapper().createObjectNode()
                    .put("prompt", "slow turn from Feishu").put("message_id", "m-slow");
                // Must return immediately (< 1s) even though longRunningTurn never completes.
                client.request("turn.submit", "session-slow", payload)
                    .get(1, TimeUnit.SECONDS);
            }
            assertEquals(1, submissions.size());
            assertEquals("slow turn from Feishu", submissions.getFirst().prompt());
            assertFalse(longRunningTurn.isDone(), "turn itself should still be running in background");
        }
    }

    /** A session is listed as its endpoint's whole ownership claim, and nothing else is. */
    @Test
    void listsExactlyTheSessionItServes() throws Exception {
        Path workerDir = tempDir.resolve("web-workers");
        try (var _ = start("session-listed", workerDir)) {
            WebWorkerRegistration registration =
                new WebWorkerDirectory(workerDir).scan().getFirst();
            SessionLinkEndpoint endpoint =
                SessionLinkEndpoint.parse(registration.socket());

            try (SessionLinkClient client =
                     new SessionLinkClient(endpoint, registration.token(), _ -> {})) {
                client.connect();
                JsonNode listed = client
                    .request("session.list", null, JsonUtils.getMapper().createObjectNode())
                    .get(10, TimeUnit.SECONDS).payload();
                JsonNode sessions = listed.path("sessions");
                assertEquals(1, sessions.size());
                assertEquals("session-listed", sessions.get(0).path("id").asText());
            }
        }
    }

    /**
     * A subscription asked for a different session must be refused. Letting it
     * through would attach IM to a session this endpoint does not own, which is
     * how one session's messages end up in another's thread.
     */
    @Test
    void refusesToServeASessionItDoesNotOwn() throws Exception {
        Path workerDir = tempDir.resolve("web-workers");
        try (var _ = start("session-mine", workerDir)) {
            WebWorkerRegistration registration =
                new WebWorkerDirectory(workerDir).scan().getFirst();
            SessionLinkEndpoint endpoint =
                SessionLinkEndpoint.parse(registration.socket());

            try (SessionLinkClient client =
                     new SessionLinkClient(endpoint, registration.token(), _ -> {})) {
                client.connect();
                CompletableFuture<?> other = client
                    .request("session.subscribe", "session-somebody-elses",
                        JsonUtils.getMapper().createObjectNode());
                assertTrue(other.isCompletedExceptionally()
                    || !await(other));
            }
        }
    }

    /**
     * Two headless sessions in one process must not collide: the registration
     * file is keyed by pid alone for a process-wide endpoint, so a per-session
     * one that reused that key would silently overwrite the TUI's entry and
     * leave one of the two sessions undiscoverable.
     */
    @Test
    void twoSessionsInOneProcessAreBothDiscoverable() throws Exception {
        Path workerDir = tempDir.resolve("web-workers");
        try (var _ = start("session-one", workerDir);
             var _ = start("session-two", workerDir)) {
            List<WebWorkerRegistration> found = new WebWorkerDirectory(workerDir).scan();
            assertEquals(2, found.size());
            assertEquals(List.of("session-one", "session-two"),
                found.stream().map(WebWorkerRegistration::sessionId).toList());
            // Distinct sockets, so neither session is reachable through the other.
            assertEquals(2, found.stream().map(WebWorkerRegistration::socket).distinct().count());
        }
    }

    /** A process-wide registration is still keyed by pid alone, and is not per-session. */
    @Test
    void aProcessWideRegistrationKeepsTheBarePidKey() {
        WebWorkerRegistration processWide = new WebWorkerRegistration(
            4242L, "unix:///tmp/example.sock", "0123456789abcdef0123456789abcdef",
            "/project", "9.9.9");
        assertFalse(processWide.perSession());
        assertNull(processWide.sessionId());
    }

    private static HeadlessSessionLink start(String sessionId, Path workerDir) throws IOException {
        return start(sessionId, workerDir, new ArrayList<>());
    }

    private static HeadlessSessionLink start(
            String sessionId, Path workerDir, List<SessionHostSubmission> submissions)
            throws IOException {
        Path socketDir = Files.createTempDirectory("headless-link-test-");
        InteractionCoordinator interactions = new InteractionCoordinator(() -> sessionId);
        Optional<HeadlessSessionLink> started = HeadlessSessionLink.start(
            session(sessionId, submissions), interactions, socketDir, workerDir, "/project");
        assertTrue(started.isPresent(), "the endpoint should have started");
        return started.get();
    }

    private static boolean await(CompletableFuture<?> future) throws Exception {
        try {
            future.get(3, TimeUnit.SECONDS);
            return true;
        } catch (Exception _) {
            return false;
        }
    }

    private static SessionHostSession session(String id, List<SessionHostSubmission> submissions) {
        SessionSink primary = new SessionSink() {
            @Override public void onTurnStart(UserInput input) {}
            @Override public void onMessage(SDKMessage msg) {}
            @Override public void onError(Throwable error, boolean userCancel) {}
            @Override public void onTurnComplete(TurnOutcome outcome) {}
            @Override public void onIdle() {}
        };
        return new SessionHostSession(
            new SessionHostInfo(id, "/project", "", 0, null, ""),
            new SessionEventHub(primary, _ -> {}),
            submission -> {
                submissions.add(submission);
                return CompletableFuture.completedFuture(null);
            },
            SessionHostModelController.unsupported());
    }
}