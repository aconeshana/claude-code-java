package com.claudecode.runtime.webworker;

import com.claudecode.core.annotation.Explanation;
import com.claudecode.core.io.FileUtils;
import com.claudecode.core.process.ProcessUtils;
import com.claudecode.core.serialization.JsonUtils;
import com.claudecode.runtime.sessionlink.OwnerOnlyPermissions;
import com.claudecode.runtime.sessionlink.SessionLinkEndpoint;
import java.io.IOException;

import org.apache.commons.lang3.StringUtils;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The {@code ~/.claude/web-workers/} directory: one registration file per live Session Link
 * endpoint, written by the owning process itself and read by the standalone {@code claude web}
 * supervisor.
 */
@Explanation("Cross-process discovery of Session Link endpoints for the claude web supervisor")
public record WebWorkerDirectory(Path directory) {

    private static final Logger log = LoggerFactory.getLogger(WebWorkerDirectory.class);

    public WebWorkerDirectory(Path directory) {
        this.directory = directory.toAbsolutePath().normalize();
    }

    /** The directory this instance manages. */
    @Override
    public Path directory() {
        return directory;
    }

    /**
     * Publishes a registration for this endpoint and returns a handle that deletes the file on
     * close. A failure to publish is reported to the caller as an exception: the supervisor would
     * otherwise silently never see this process, and the user would be told {@code claude web}
     * shows nothing.
     */
    public Registration register(WebWorkerRegistration registration) throws IOException {
        Files.createDirectories(directory);
        restrictDirectory(directory);
        Path target = fileFor(registration);
        writeAtomically(target, registration);
        return new Registration(target);
    }

    /**
     * Every live registration, most recently modified first.
     *
     * <p>Stale entries are removed as a side effect: a pid that no longer exists
     * cannot own a socket that accepts connections, and leaving those files behind would make every
     * supervisor start do a growing amount of dead work.
     */
    public List<WebWorkerRegistration> scan() {
        if (!Files.isDirectory(directory)) {
            return List.of();
        }
        List<Path> files = new ArrayList<>();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(directory, "*.json")) {
            stream.forEach(files::add);
        } catch (IOException failure) {
            log.debug("Could not list web worker registrations in {}", directory, failure);
            return List.of();
        }
        List<WebWorkerRegistration> live = new ArrayList<>();
        for (Path file : files) {
            Optional<WebWorkerRegistration> parsed = read(file);
            if (parsed.isEmpty()) {
                deleteQuietly(file);
                continue;
            }
            WebWorkerRegistration registration = parsed.get();
            if (!ProcessUtils.isProcessRunning(registration.pid())) {
                deleteQuietly(file);
                continue;
            }
            live.add(registration);
        }
        live.sort(Comparator
            .comparingLong(WebWorkerRegistration::pid)
            .thenComparing(WebWorkerRegistration::sessionId,
                Comparator.nullsFirst(String::compareTo)));
        return List.copyOf(live);
    }

    private Path fileFor(WebWorkerRegistration registration) {
        if (!registration.perSession()) {
            return directory.resolve(registration.pid() + ".json");
        }
        return directory.resolve(
            registration.pid() + "-" + sanitize(registration.sessionId()) + ".json");
    }

    private static String sanitize(String sessionId) {
        StringBuilder safe = new StringBuilder(sessionId.length());
        for (int i = 0; i < sessionId.length(); i++) {
            char c = sessionId.charAt(i);
            boolean ordinary = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                || (c >= '0' && c <= '9') || c == '-' || c == '_' || c == '.';
            safe.append(ordinary ? c : '_');
        }
        return safe.toString();
    }

    private static Optional<WebWorkerRegistration> read(Path file) {
        try {
            WebWorkerRegistration registration =
                JsonUtils.readJson(file, WebWorkerRegistration.class);
            boolean usable = registration.pid() > 0
                && registration.socket() != null && !StringUtils.isBlank(registration.socket())
                && registration.token() != null && !StringUtils.isBlank(registration.token());
            if (!usable) {
                return Optional.empty();
            }
            SessionLinkEndpoint.parse(registration.socket());
            return Optional.of(registration);
        } catch (IOException | RuntimeException failure) {
            log.debug("Ignoring unreadable web worker registration {}", file, failure);
            return Optional.empty();
        }
    }

    private static void writeAtomically(Path target, WebWorkerRegistration registration)
        throws IOException {
        FileUtils.atomicReplace(target, temporary -> {
            JsonUtils.writeJson(temporary, registration, true);
            restrictFile(temporary);
        });
        restrictFile(target);
    }

    private static void restrictDirectory(Path path) {
        OwnerOnlyPermissions.restrictDirectory(path);
    }

    private static void restrictFile(Path path) {
        OwnerOnlyPermissions.restrictFile(path);
    }

    private static void deleteQuietly(Path file) {
        try {
            Files.deleteIfExists(file);
        } catch (IOException failure) {
            log.debug("Could not delete web worker registration {}", file, failure);
        }
    }

    /** An owned registration file, deleted on close. */
    public static final class Registration implements AutoCloseable {

        private final Path file;
        private boolean closed;

        private Registration(Path file) {
            this.file = file;
        }

        public Path file() {
            return file;
        }

        @Override
        public synchronized void close() {
            if (closed) {
                return;
            }
            closed = true;
            deleteQuietly(file);
        }
    }
}
