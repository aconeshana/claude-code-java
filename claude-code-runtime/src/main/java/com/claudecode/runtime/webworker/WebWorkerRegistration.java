package com.claudecode.runtime.webworker;

import com.claudecode.core.annotation.Explanation;
import com.fasterxml.jackson.annotation.JsonInclude;
import org.apache.commons.lang3.StringUtils;

/**
 * One Session Link endpoint, published for the standalone {@code claude web}
 * supervisor to discover.
 *
 * @param pid       the owning process; a supervisor treats a dead pid as a stale
 *                  entry, because a crashed process leaves its file behind
 * @param socket    absolute path of the Session Link Unix domain socket
 * @param token     the link authentication token
 * @param workDir   the process's working directory, for the supervisor's listing
 * @param version   the product version, so an older supervisor can refuse loudly
 *                  instead of mis-parsing a newer protocol
 * @param sessionId the headless session this endpoint serves, or null for an
 *                  interactive process's single process-wide endpoint
 */
@Explanation("Discovery record letting claude web attach to every running TUI process")
@JsonInclude(JsonInclude.Include.NON_NULL)
public record WebWorkerRegistration(
        long pid,
        String socket,
        String token,
        String workDir,
        String version,
        String sessionId) {

    /** A process-wide registration, the shape an interactive TUI publishes. */
    public WebWorkerRegistration(long pid, String socket, String token, String workDir,
                                 String version) {
        this(pid, socket, token, workDir, version, null);
    }

    /** Whether this registration serves one named session rather than the whole process. */
    public boolean perSession() {
        return StringUtils.isNotBlank(sessionId);
    }
}
