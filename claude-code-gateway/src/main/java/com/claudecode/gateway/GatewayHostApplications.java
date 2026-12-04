package com.claudecode.gateway;

import com.claudecode.core.platform.Platform;
import com.claudecode.core.serialization.JsonUtils;
import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.apache.commons.lang3.StringUtils;

/**
 * Asks the host desktop which applications are registered for one file, in the
 * order the desktop itself prefers them.
 */
final class GatewayHostApplications {

    private static final String MAC_APPLICATIONS_SCRIPT = """
        ObjC.import('AppKit');
        function run(argv) {
          var workspace = $.NSWorkspace.sharedWorkspace;
          var file = $.NSURL.fileURLWithPath(argv[0]);
          var preferred = workspace.URLForApplicationToOpenURL(file);
          var preferredPath = preferred.isNil() ? null : ObjC.unwrap(preferred.path);
          var urls = workspace.URLsForApplicationsToOpenURL(file);
          var apps = [];
          for (var i = 0; i < urls.count; i++) {
            var url = urls.objectAtIndex(i);
            var path = ObjC.unwrap(url.path);
            var bundle = $.NSBundle.bundleWithURL(url);
            var bundleId = bundle.isNil() || bundle.bundleIdentifier.isNil() ? null : ObjC.unwrap(bundle.bundleIdentifier);
            var version = bundle.isNil() ? null : bundle.objectForInfoDictionaryKey('CFBundleShortVersionString');
            apps.push({
              id: path,
              name: ObjC.unwrap($.NSFileManager.defaultManager.displayNameAtPath(path)),
              default: path === preferredPath,
              bundle: bundleId,
              version: version === null || version.isNil() ? null : String(ObjC.unwrap(version))
            });
          }
          return JSON.stringify(apps);
        }""";

    private static final long QUERY_TIMEOUT_SECONDS = 10;

    private GatewayHostApplications() {}

    /**
     * The applications registered for {@code path} on this host, default first.
     *
     * @param path an absolute file path the workspace already verified
     * @return the applications; empty on a host with no association query, or
     *     when the query fails, which the control reads as "offer reveal only"
     */
    static List<GatewayWorkspaceFilePort.HostApplication> registered(Path path) {
        if (!Platform.IS_DARWIN) {
            return List.of();
        }
        String stdout = runScript(path);
        if (stdout == null) {
            return List.of();
        }
        try {
            JsonNode parsed = JsonUtils.getMapper().readTree(stdout);
            if (!parsed.isArray()) {
                return List.of();
            }
            return collapse(entries(parsed));
        } catch (IOException _) {
            return List.of();
        }
    }

    private static String runScript(Path path) {
        Process process = null;
        try {
            ProcessBuilder pb = new ProcessBuilder(
                "/usr/bin/osascript", "-l", "JavaScript", "-e", MAC_APPLICATIONS_SCRIPT,
                path.toString(), "handlers");
            pb.redirectErrorStream(false);
            process = pb.start();
            // The script's output is a JSON array of a few hundred bytes; read it
            // before waiting so a large list cannot fill the pipe and deadlock.
            String stdout = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            if (!process.waitFor(QUERY_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                return null;
            }
            return process.exitValue() == 0 ? stdout : null;
        } catch (IOException _) {
            return null;
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            return null;
        } finally {
            if (process != null && process.isAlive()) {
                process.destroyForcibly();
            }
        }
    }

    private static List<Entry> entries(JsonNode array) {
        List<Entry> result = new ArrayList<>();
        for (JsonNode node : array) {
            if (!node.isObject()) {
                continue;
            }
            String id = text(node, "id");
            String name = text(node, "name");
            if (StringUtils.isBlank(id) || StringUtils.isBlank(name)) {
                continue;
            }
            result.add(new Entry(id, name, node.path("default").asBoolean(false),
                text(node, "bundle"), text(node, "version")));
        }
        return result;
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.path(field);
        return value.isTextual() && !value.asText().isEmpty() ? value.asText() : null;
    }

    private static List<GatewayWorkspaceFilePort.HostApplication> collapse(List<Entry> entries) {
        // Group position is the first index an application appeared at, so the
        // desktop's preference order survives the collapse.
        Map<String, Integer> groupAt = new LinkedHashMap<>();
        List<Entry> ordered = new ArrayList<>();
        for (Entry entry : entries) {
            // An entry with no readable bundle identifier has nothing to group
            // by, so it always stays its own row.
            if (entry.bundle() == null) {
                ordered.add(entry);
                continue;
            }
            String key = entry.bundle() + "\u0000" + entry.name();
            Integer index = groupAt.get(key);
            if (index == null) {
                groupAt.put(key, ordered.size());
                ordered.add(entry);
                continue;
            }
            Entry held = ordered.get(index);
            if (held.defaultApplication()) {
                continue;
            }
            if (entry.defaultApplication() || compareVersions(entry.version(), held.version()) > 0) {
                ordered.set(index, entry);
            }
        }
        List<GatewayWorkspaceFilePort.HostApplication> applications = new ArrayList<>(ordered.size());
        for (Entry entry : ordered) {
            applications.add(new GatewayWorkspaceFilePort.HostApplication(
                entry.id(), entry.name(), null, entry.defaultApplication()));
        }
        return applications;
    }

    /**
     * Order two dotted version strings numerically.
     *
     * @return negative, zero, or positive; a missing version sorts lowest
     */
    private static int compareVersions(String left, String right) {
        if (left == null || right == null) {
            return left == right ? 0 : left == null ? -1 : 1;
        }
        String[] a = left.split("\\.", -1);
        String[] b = right.split("\\.", -1);
        for (int i = 0; i < Math.max(a.length, b.length); i++) {
            int difference = segment(a, i) - segment(b, i);
            if (difference != 0) {
                return difference;
            }
        }
        return 0;
    }

    private static int segment(String[] parts, int index) {
        if (index >= parts.length) {
            return 0;
        }
        try {
            return Integer.parseInt(parts[index].strip());
        } catch (NumberFormatException _) {
            return 0;
        }
    }

    /**
     * One handler as Launch Services reported it, before the duplicate collapse
     * strips the grouping metadata.
     *
     * @param id              the application bundle path, which {@code open -a} takes
     * @param name            the display name the menu row shows
     * @param defaultApplication whether the desktop marks this the default for the file
     * @param bundle          the bundle identifier, or null when unreadable
     * @param version         the short version string, or null when unreadable
     */
    private record Entry(String id, String name, boolean defaultApplication,
                         String bundle, String version) {}
}