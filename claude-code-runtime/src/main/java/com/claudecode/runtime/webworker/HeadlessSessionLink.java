package com.claudecode.runtime.webworker;

import com.claudecode.core.annotation.Explanation;
import com.claudecode.core.config.VersionInfo;
import com.claudecode.runtime.interaction.InteractionCoordinator;
import com.claudecode.runtime.sessionhost.SessionCollaborationController;
import com.claudecode.runtime.sessionhost.SessionHostInfo;
import com.claudecode.runtime.sessionhost.SessionHostRegistry;
import com.claudecode.runtime.sessionhost.SessionHostSession;
import com.claudecode.runtime.sessionhost.SessionOpenRequest;
import com.claudecode.runtime.sessionlink.SessionLinkEndpoint;
import com.claudecode.runtime.sessionlink.SessionLinkServer;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** One headless session's own Session Link endpoint. */
@Explanation("Per-session Session Link endpoint so headless sessions are IM-attachable like TUIs")
public final class HeadlessSessionLink implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(HeadlessSessionLink.class);
    private static final SecureRandom RANDOM = new SecureRandom();

    private final Path socketDirectory;
    private final SessionHostRegistry registry;
    private final SessionLinkServer server;
    private final WebWorkerDirectory.Registration registration;
    private final String sessionId;

    private HeadlessSessionLink(
            String sessionId,
            Path socketDirectory,
            SessionHostRegistry registry,
            SessionLinkServer server,
            WebWorkerDirectory.Registration registration) {
        this.sessionId = sessionId;
        this.socketDirectory = socketDirectory;
        this.registry = registry;
        this.server = server;
        this.registration = registration;
    }

    /**
     * Starts an endpoint for {@code session} under {@code socketParent}, and
     * publishes it for the supervisor.
     *
     * @param socketDirectory a private directory to hold the socket; the caller
     *     owns its lifetime
     * @param workerDirectory the directory the discovery record is written to
     * @return the running endpoint, or empty when it could not be started
     */
    public static Optional<HeadlessSessionLink> start(
            SessionHostSession session,
            InteractionCoordinator interactions,
            Path socketDirectory,
            Path workerDirectory,
            String workDir) {
        String sessionId = session.info().id();
        SessionHostSession linkSession = nonBlockingSubmitSession(session);
        try {
            SessionHostRegistry registry = new SessionHostRegistry(
                new SingleSessionActivator(linkSession));

            registry.activateLocal(linkSession);

            String token = newAuthToken();
            Path socket = socketDirectory.resolve("link.sock");
            SessionLinkServer server = new SessionLinkServer(
                SessionLinkServer.Config.adaptive(socket, token), registry, interactions,
                new SessionCollaborationController(registry));
            server.start();
            SessionLinkEndpoint bound = server.boundEndpoint();
            WebWorkerDirectory.Registration published =
                new WebWorkerDirectory(workerDirectory).register(new WebWorkerRegistration(
                    ProcessHandle.current().pid(), bound.toRegistrationString(), token, workDir,
                    VersionInfo.version(), sessionId));
            log.info("Headless session {} published a Session Link endpoint at {}",
                sessionId, bound.toSidecarUri());
            return Optional.of(new HeadlessSessionLink(
                sessionId, socketDirectory, registry, server, published));
        } catch (IOException | RuntimeException failure) {
            log.warn("Could not publish headless session {} for IM collaboration: {}",
                sessionId, failure.toString());
            deleteQuietly(socketDirectory);
            return Optional.empty();
        }
    }

    private static SessionHostSession nonBlockingSubmitSession(SessionHostSession session) {
        return new SessionHostSession(
            session.info(),
            session.events(),
            submission -> {
                session.submit(submission);
                return CompletableFuture.completedFuture(null);
            },
            session.models(),
            session.efforts(),
            session.compacts(),
            session.permissions(),
            session.cancels(),
            session.rewinds());
    }

    /** The session this endpoint serves. */
    public String sessionId() {
        return sessionId;
    }

    /**
     * Ends the endpoint and withdraws its registration.
     *
     * <p>The supervisor notices either way — the file is gone, so the row goes
     * too — but deleting it here is what makes a Web UI close look like an
     * ordinary process exit rather than a crash to be waited out.
     */
    @Override
    public void close() {
        registration.close();
        try {
            server.close();
        } catch (RuntimeException failure) {
            log.debug("Could not close headless link for {}: {}", sessionId, failure.toString());
        }
        registry.endLocal("headless_session_closed");
        deleteQuietly(socketDirectory);
    }

    private static void deleteQuietly(Path directory) {
        if (directory == null) return;
        try (var entries = Files.list(directory)) {
            for (Path entry : entries.toList()) {
                Files.deleteIfExists(entry);
            }
        } catch (IOException _) {
            // Best effort: the directory is private and the pid may be gone.
        }
        try {
            Files.deleteIfExists(directory);
        } catch (IOException _) {
            // Best effort, as above.
        }
    }

    private static String newAuthToken() {
        byte[] value = new byte[32];
        RANDOM.nextBytes(value);
        return HexFormat.of().formatHex(value);
    }

    private record SingleSessionActivator(SessionHostSession session)
            implements SessionHostRegistry.Activator {

        @Override
        public CompletionStage<SessionHostSession> activate(SessionOpenRequest request) {
            if (StringUtils.isNotBlank(request.requestedSessionId())
                    && !request.requestedSessionId().equals(session.info().id())) {
                return CompletableFuture.failedFuture(new IllegalArgumentException(
                    "this endpoint serves only session " + session.info().id()));
            }
            return CompletableFuture.completedFuture(session);
        }

        @Override
        public List<SessionHostInfo> list() {
            return List.of(session.info());
        }
    }
}