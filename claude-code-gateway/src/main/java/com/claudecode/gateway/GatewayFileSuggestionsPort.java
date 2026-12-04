package com.claudecode.gateway;

import java.util.List;

/** Consumer-owned boundary for the gateway's {@code @}-file completion surface. */
public interface GatewayFileSuggestionsPort {

    /**
     * One candidate row. {@code path} is workspace-relative for an ordinary
     * query (or absolute for a {@code ~/} / {@code /} rooted one);
     * {@code directory} is true when the row names a directory, so the client
     * can render a trailing slash and let the user descend another level.
     */
    record FileCandidate(String path, boolean directory) {}

    /** Candidates for one query, best-ranked first. */
    default List<FileCandidate> list(String query) { return List.of(); }
}