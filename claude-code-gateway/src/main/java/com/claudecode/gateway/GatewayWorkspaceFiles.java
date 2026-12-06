package com.claudecode.gateway;

import com.claudecode.core.platform.Platform;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.apache.commons.lang3.StringUtils;
import com.claudecode.core.process.ExecutableFinder;

/**
 * Reads one file out of one workspace root, in the shape the file-preview tab
 * renders.
 */
public final class GatewayWorkspaceFiles {

    /** The size budget for one previewed file. */
    public static final long MAX_TEXT_BYTES = 1024L * 1024L;
    /** Maximum entries returned for a single directory listing. */
    public static final int MAX_LIST_ENTRIES = 500;

    private GatewayWorkspaceFiles() {}

    /**
     * Lists immediate children of {@code dir} (or workspace root when blank) inside {@code root}.
     * Containment is enforced after following symbolic links.
     */
    public static Optional<GatewayWorkspaceFilePort.DirectoryListing> list(Path root, String dir) {
        try {
            Path realRoot = root.toRealPath();
            String trimmed = StringUtils.trimToEmpty(dir);
            Path target = trimmed.isEmpty()
                ? realRoot
                : realRoot.resolve(trimmed).normalize().toRealPath();
            if (!target.startsWith(realRoot) || !Files.isDirectory(target)) {
                return Optional.empty();
            }
            List<GatewayWorkspaceFilePort.DirectoryEntry> entries = new ArrayList<>();
            try (Stream<Path> stream = Files.list(target)) {
                List<Path> children = stream.toList();
                for (Path child : children) {
                    if (entries.size() >= MAX_LIST_ENTRIES) break;
                    Path fileName = child.getFileName();
                    if (fileName == null) continue;
                    String name = fileName.toString();
                    boolean isDir = Files.isDirectory(child);
                    long size = 0L;
                    if (!isDir) {
                        try {
                            size = Files.size(child);
                        } catch (IOException _) {
                            // Unreadable entry keeps default 0L size.
                        }
                    }
                    String rel = realRoot.relativize(child).toString().replace('\\', '/');
                    entries.add(new GatewayWorkspaceFilePort.DirectoryEntry(name, rel, isDir, size));
                }
            }
            entries.sort(Comparator
                .comparing(GatewayWorkspaceFilePort.DirectoryEntry::directory).reversed()
                .thenComparing(GatewayWorkspaceFilePort.DirectoryEntry::name, String.CASE_INSENSITIVE_ORDER));
            String relDir = realRoot.equals(target)
                ? ""
                : realRoot.relativize(target).toString().replace('\\', '/');
            return Optional.of(new GatewayWorkspaceFilePort.DirectoryListing(relDir, entries));
        } catch (IOException | InvalidPathException _) {
            return Optional.empty();
        }
    }

    /**
     * Reads {@code path} inside {@code root}, or empty when it cannot be
     * served.
     *
     * @param root the workspace root the path must resolve inside
     * @param path the requested path, absolute or relative to {@code root}
     * @return the file, or empty when it cannot be served
     */
    public static Optional<GatewayWorkspaceFilePort.TextFile> read(Path root, String path) {
        if (StringUtils.isBlank(path)) {
            return Optional.empty();
        }
        try {
            Path realRoot = root.toRealPath();
            Path target = realRoot.resolve(path).normalize().toRealPath();
            if (!target.startsWith(realRoot) || !Files.isRegularFile(target)) {
                return Optional.empty();
            }
            return Optional.of(content(path, target));
        } catch (IOException | InvalidPathException _) {
            return Optional.empty();
        }
    }

    /**
     * Opens or reveals {@code path} using the host desktop launcher.
     *
     * <p>{@code root} serves one purpose here: resolving a relative path. It is
     * not a boundary. An absolute path is taken as written, whether or not it
     * lies under the workspace, because handing a file to the desktop grants the
     * caller nothing it does not already have — see
     * {@link GatewayWorkspaceFilePort#openInHost}.
     */
    public static GatewayWorkspaceFilePort.OpenOutcome openInHost(Path root, String path, boolean reveal) {
        return openInHost(root, path, reveal, null);
    }

    /**
     * Opens or reveals {@code path}, optionally through one explicitly chosen
     * application.
     *
     * @param application the host application id to open with, or {@code null}
     *     for the OS default
     */
    public static GatewayWorkspaceFilePort.OpenOutcome openInHost(
            Path root, String path, boolean reveal, String application) {
        Path target = resolveForOpen(root, path);
        if (target == null) {
            return GatewayWorkspaceFilePort.OpenOutcome.UNRESOLVED_PATH;
        }
        ProcessBuilder pb;
        if (Platform.IS_DARWIN) {
            // `-a` names the application, `-R` reveals; both accept the target
            // last. `-R` wins when both are asked for, matching the OS tool.
            if (reveal) {
                pb = new ProcessBuilder("/usr/bin/open", "-R", target.toString());
            } else if (StringUtils.isNotBlank(application)) {
                pb = new ProcessBuilder("/usr/bin/open", "-a", application, target.toString());
            } else {
                pb = new ProcessBuilder("/usr/bin/open", target.toString());
            }
        } else if (Platform.IS_WINDOWS) {
            pb = reveal
                ? new ProcessBuilder(ExecutableFinder.pathOrName("explorer.exe"), "/select," + target)
                : new ProcessBuilder(ExecutableFinder.pathOrName("cmd.exe"), "/c", "start", "", target.toString());
        } else {
            Path toOpen = reveal && Files.isRegularFile(target) && target.getParent() != null
                ? target.getParent()
                : target;
            pb = new ProcessBuilder(ExecutableFinder.pathOrName("xdg-open"), toOpen.toString());
        }
        pb.redirectErrorStream(true);
        try {
            Process proc = pb.start();
            if (StringUtils.isNotBlank(application)) {
                try {
                    if (proc.waitFor(1500, TimeUnit.MILLISECONDS)
                            && proc.exitValue() != 0) {
                        return GatewayWorkspaceFilePort.OpenOutcome.LAUNCH_FAILED;
                    }
                } catch (InterruptedException _) {
                    Thread.currentThread().interrupt();
                }
            }
            return GatewayWorkspaceFilePort.OpenOutcome.OPENED;
        } catch (IOException _) {
            // The path is the host's to open; only the launcher itself failed.
            return GatewayWorkspaceFilePort.OpenOutcome.LAUNCH_FAILED;
        }
    }

    private static Path resolveForOpen(Path root, String path) {
        if (root == null || StringUtils.isBlank(path)) {
            return null;
        }
        try {
            Path realRoot = root.toAbsolutePath().normalize().toRealPath();
            Path candidate = Path.of(path);
            Path target = candidate.isAbsolute() ? candidate : realRoot.resolve(candidate);
            Path real = target.normalize().toRealPath();
            if (!real.startsWith(realRoot)) {
                return null;
            }
            return Files.isRegularFile(real) ? real : null;
        } catch (IOException | InvalidPathException _) {
            return null;
        }
    }

    /**
     * The applications the host desktop associates with {@code path}, in the
     * order it prefers them.
     *
     * <p>Resolves the same way {@link #openInHost} does, boundary excepted: a
     * card may offer an application for any file the desktop could open. A host
     * with no association query — every non-macOS one — answers empty, which the
     * control renders as a reveal-only action.
     */
    public static List<GatewayWorkspaceFilePort.HostApplication> hostApplications(Path root, String path) {
        Path target = resolveForOpen(root, path);
        return target == null ? List.of() : GatewayHostApplications.registered(target);
    }

    private static GatewayWorkspaceFilePort.TextFile content(String path, Path target)
            throws IOException {
        byte[] bytes = readBounded(target);
        if (bytes.length > MAX_TEXT_BYTES) {
            return new GatewayWorkspaceFilePort.TextFile(
                path, GatewayWorkspaceFilePort.TextFile.Kind.OVERSIZED, "");
        }
        String text = decodeText(bytes);
        if (text == null) {
            return new GatewayWorkspaceFilePort.TextFile(
                path, GatewayWorkspaceFilePort.TextFile.Kind.BINARY, "");
        }
        return new GatewayWorkspaceFilePort.TextFile(
            path, GatewayWorkspaceFilePort.TextFile.Kind.TEXT, text);
    }

    private static byte[] readBounded(Path target) throws IOException {
        try (InputStream in = Files.newInputStream(target)) {
            return in.readNBytes((int) MAX_TEXT_BYTES + 1);
        }
    }

    private static String decodeText(byte[] bytes) {
        for (byte b : bytes) {
            if (b == 0) {
                return null;
            }
        }
        try {
            return StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString();
        } catch (CharacterCodingException _) {
            return null;
        }
    }
}