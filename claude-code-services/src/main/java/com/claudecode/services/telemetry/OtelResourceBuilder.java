package com.claudecode.services.telemetry;

import com.claudecode.core.config.VersionInfo;
import com.claudecode.core.platform.Platform;
import com.claudecode.core.telemetry.OtelNames;
import com.claudecode.core.util.HashUtils;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.common.AttributesBuilder;
import io.opentelemetry.sdk.resources.Resource;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;

/**
 * Builds OpenTelemetry {@link Resource} and standard metric/event/span attributes matching
 * Claude Code 2.1.311 ({@code it()}, {@code Y6t()}, {@code Ct()}, {@code Be()}).
 */
final class OtelResourceBuilder {

    private static final Pattern GIT_CONFIG_ORIGIN_URL = Pattern.compile(
        "(?m)^\\s*url\\s*=\\s*(.+?)\\s*$");
    private static final Pattern GIT_SCP_REMOTE = Pattern.compile(
        "^(?:[^@]+@)?([^:/]+):(.+)$");
    private static final Pattern BITBUCKET_SSH_PORT = Pattern.compile(
        "^ssh://[^/?#]*:7999(?=[/?#]|$)", Pattern.CASE_INSENSITIVE);

    private OtelResourceBuilder() {}

    static Resource buildResource(OtelTelemetryConfig config) {
        AttributesBuilder attrs = Attributes.builder()
            .put(AttributeKey.stringKey(OtelNames.ATTR_SERVICE_NAME), config.serviceName())
            .put(AttributeKey.stringKey(OtelNames.ATTR_SERVICE_VERSION), VersionInfo.version())
            .put(AttributeKey.stringKey(OtelNames.ATTR_OS_TYPE), detectOsType())
            .put(AttributeKey.stringKey(OtelNames.ATTR_OS_VERSION), System.getProperty("os.version", "unknown"))
            .put(AttributeKey.stringKey(OtelNames.ATTR_HOST_ARCH), normalizeHostArch(System.getProperty("os.arch", "unknown")));

        config.resourceAttributes().forEach((k, v) -> attrs.put(AttributeKey.stringKey(k), v));
        return Resource.create(attrs.build());
    }

    /**
     * Builds the standard per-metric / per-event / per-span attributes matching 2.1.311 {@code Y6t()}.
     */
    static Map<String, Object> buildCommonAttributes(
            OtelTelemetryConfig config,
            Map<String, String> env,
            String userId,
            String sessionId,
            String entrypoint,
            Map<String, String> vcsAttributes) {
        Map<String, Object> attrs = new LinkedHashMap<>();
        OtelTelemetryConfig.MetricIncludeFlags flags = config.metricIncludeFlags();

        if (flags.includeResourceAttributes()) {
            attrs.putAll(config.resourceAttributes());
        }
        if (StringUtils.isNotBlank(userId)) {
            attrs.put(OtelNames.ATTR_USER_ID, userId);
        }
        if (flags.includeSessionId()) {
            if (StringUtils.isNotBlank(sessionId)) {
                attrs.put(OtelNames.ATTR_SESSION_ID, sessionId);
            }
            if (StringUtils.isNotBlank(config.remoteSessionId())) {
                attrs.put("ccr.session.id", config.remoteSessionId());
            }
        }
        if (flags.includeVersion()) {
            attrs.put(OtelNames.ATTR_APP_VERSION, VersionInfo.version());
        }
        if (flags.includeEntrypoint() && StringUtils.isNotBlank(entrypoint)) {
            attrs.put(OtelNames.ATTR_APP_ENTRYPOINT, entrypoint);
        }
        if (flags.includeRepository()) {
            for (String key : new String[] {
                OtelNames.ATTR_VCS_REPO_URL_FULL,
                OtelNames.ATTR_VCS_OWNER_NAME,
                OtelNames.ATTR_VCS_REPO_NAME,
                OtelNames.ATTR_VCS_PROVIDER_NAME
            }) {
                String val = config.resourceAttributes().get(key);
                if (val == null && vcsAttributes != null) {
                    val = vcsAttributes.get(key);
                }
                if (StringUtils.isNotBlank(val)) {
                    attrs.put(key, val);
                }
            }
        }
        if (env != null) {
            String orgId = env.get("CLAUDE_CODE_ORGANIZATION_UUID");
            if (StringUtils.isNotBlank(orgId)) {
                attrs.put(OtelNames.ATTR_ORGANIZATION_ID, orgId);
            }
            String email = env.get("CLAUDE_CODE_USER_EMAIL");
            if (StringUtils.isNotBlank(email)) {
                attrs.put(OtelNames.ATTR_USER_EMAIL, email);
            }
            String accountUuid = env.get("CLAUDE_CODE_ACCOUNT_UUID");
            if (flags.includeAccountUuid() && StringUtils.isNotBlank(accountUuid)) {
                attrs.put(OtelNames.ATTR_USER_ACCOUNT_UUID, accountUuid);
            }
            String terminal = detectTerminalType(env);
            if (StringUtils.isNotBlank(terminal)) {
                attrs.put(OtelNames.ATTR_TERMINAL_TYPE, terminal);
            }
        }
        return attrs;
    }

    /** Derives a deterministic, privacy-safe local {@code user.id} hash (matching 2.1.311 anonymous machine id). */
    static String deriveLocalUserId(Map<String, String> env) {
        String explicit = env != null ? env.get("CLAUDE_CODE_USER_ID") : null;
        if (StringUtils.isNotBlank(explicit)) {
            return explicit.trim();
        }
        String seed = System.getProperty("user.name", "user") + "@" + System.getProperty("user.home", "");
        return HashUtils.hashContent(seed);
    }

    static String detectOsType() {
        if (Platform.IS_DARWIN) {
            return "darwin";
        }
        if (Platform.IS_WINDOWS) {
            return "windows";
        }
        if (Platform.IS_LINUX) {
            return "linux";
        }
        return Platform.OS_NAME.toLowerCase(Locale.ROOT);
    }

    /** Normalizes JVM architecture names matching 2.1.311 {@code Ct()}. */
    static String normalizeHostArch(String arch) {
        if (StringUtils.isBlank(arch)) {
            return "unknown";
        }
        String lower = arch.trim().toLowerCase(Locale.ROOT);
        return switch (lower) {
            case "x86_64", "x64", "amd64" -> "amd64";
            case "aarch64", "arm64" -> "arm64";
            case "arm" -> "arm32";
            case "ppc", "ppc32" -> "ppc32";
            default -> lower;
        };
    }

    static String detectTerminalType(Map<String, String> env) {
        if (env == null) {
            return null;
        }
        String termProgram = env.get("TERM_PROGRAM");
        if (StringUtils.isNotBlank(termProgram)) {
            return termProgram;
        }
        String term = env.get("TERM");
        return StringUtils.isNotBlank(term) ? term : null;
    }

    /**
     * Reads {@code remote.origin.url} from the nearest {@code .git/config} and parses sanitized
     * {@code vcs.*} attributes matching 2.1.311 {@code Be()}. Credentials are always stripped.
     */
    static Map<String, String> detectVcsAttributes(Path workingDirectory) {
        if (workingDirectory == null) {
            return Map.of();
        }
        String remoteUrl = readOriginRemoteUrl(workingDirectory);
        if (StringUtils.isBlank(remoteUrl)) {
            return Map.of();
        }
        return parseVcsRemoteUrl(remoteUrl);
    }

    static Map<String, String> parseVcsRemoteUrl(String rawUrl) {
        if (StringUtils.isBlank(rawUrl)) {
            return Map.of();
        }
        String trimmed = rawUrl.trim();
        int queryIdx = indexOfAny(trimmed, '?', '#');
        if (queryIdx >= 0 && trimmed.indexOf('@', queryIdx) >= 0) {
            return Map.of();
        }
        String withoutQuery = queryIdx >= 0 ? trimmed.substring(0, queryIdx) : trimmed;
        while (Strings.CS.endsWith(withoutQuery, "/")) {
            withoutQuery = withoutQuery.substring(0, withoutQuery.length() - 1);
        }
        if (Strings.CS.endsWith(withoutQuery, ".git")) {
            withoutQuery = withoutQuery.substring(0, withoutQuery.length() - 4);
        }

        String host;
        String path;
        if (Strings.CS.contains(withoutQuery, "://")) {
            try {
                URI uri = URI.create(withoutQuery);
                host = uri.getHost();
                path = uri.getPath();
            } catch (IllegalArgumentException _) {
                return Map.of();
            }
        } else {
            Matcher m = GIT_SCP_REMOTE.matcher(withoutQuery);
            if (!m.matches()) {
                return Map.of();
            }
            host = m.group(1);
            path = "/" + m.group(2);
        }
        if (StringUtils.isBlank(host) || StringUtils.isBlank(path) || Strings.CS.contains(host, "@")) {
            return Map.of();
        }
        String lowerHost = host.toLowerCase(Locale.ROOT);
        String[] rawSegments = path.split("/");
        List<String> segments = new ArrayList<>();
        for (String seg : rawSegments) {
            if (!seg.isEmpty()) {
                if (Strings.CS.contains(seg, "@")) {
                    return Map.of();
                }
                segments.add(seg);
            }
        }
        if (segments.isEmpty()) {
            return Map.of();
        }
        String repoName = segments.getLast();
        String provider = detectVcsProvider(lowerHost);
        List<String> effectiveSegments = segments;
        int scmIdx = segments.size() - 3;
        boolean hasScm = provider == null && scmIdx >= 0 && Strings.CS.equals("scm", segments.get(scmIdx));
        if (hasScm) {
            effectiveSegments = new ArrayList<>(segments.subList(0, scmIdx));
            effectiveSegments.addAll(segments.subList(scmIdx + 1, segments.size()));
        }
        List<String> ownerSegments = effectiveSegments.subList(0, effectiveSegments.size() - 1);
        Map<String, String> out = new LinkedHashMap<>();
        if (provider == null && !ownerSegments.isEmpty() && (hasScm || BITBUCKET_SSH_PORT.matcher(trimmed).find())) {
            String project = ownerSegments.getLast();
            List<String> bbPath = new ArrayList<>(ownerSegments.subList(0, ownerSegments.size() - 1));
            bbPath.add("projects");
            bbPath.add(project);
            bbPath.add("repos");
            bbPath.add(repoName);
            out.put(OtelNames.ATTR_VCS_REPO_URL_FULL, "https://" + lowerHost + "/" + String.join("/", bbPath));
            out.put(OtelNames.ATTR_VCS_OWNER_NAME, project);
            out.put(OtelNames.ATTR_VCS_REPO_NAME, repoName);
            out.put(OtelNames.ATTR_VCS_PROVIDER_NAME, "bitbucket");
            return out;
        }
        out.put(OtelNames.ATTR_VCS_REPO_URL_FULL, "https://" + lowerHost + "/" + String.join("/", effectiveSegments));
        if (!ownerSegments.isEmpty()) {
            out.put(OtelNames.ATTR_VCS_OWNER_NAME, String.join("/", ownerSegments));
        }
        out.put(OtelNames.ATTR_VCS_REPO_NAME, repoName);
        if (provider != null) {
            out.put(OtelNames.ATTR_VCS_PROVIDER_NAME, provider);
        }
        return out;
    }

    private static String detectVcsProvider(String host) {
        if (Strings.CS.equals(host, "github.com") || Strings.CS.endsWith(host, ".github.com")) {
            return "github";
        }
        if (Strings.CS.equals(host, "gitlab.com") || Strings.CS.endsWith(host, ".gitlab.com")) {
            return "gitlab";
        }
        if (Strings.CS.equals(host, "bitbucket.org") || Strings.CS.endsWith(host, ".bitbucket.org")) {
            return "bitbucket";
        }
        if (Strings.CS.equals(host, "gitea.com")) {
            return "gitea";
        }
        return null;
    }

    private static String readOriginRemoteUrl(Path startDir) {
        Path cur = startDir.toAbsolutePath().normalize();
        for (int depth = 0; cur != null && depth < 16; depth++, cur = cur.getParent()) {
            Path gitEntry = cur.resolve(".git");
            Path configPath = null;
            if (Files.isDirectory(gitEntry)) {
                configPath = gitEntry.resolve("config");
            } else if (Files.isRegularFile(gitEntry)) {
                try {
                    String pointer = Files.readString(gitEntry, StandardCharsets.UTF_8).trim();
                    if (Strings.CS.startsWith(pointer, "gitdir:")) {
                        Path gitDir = cur.resolve(pointer.substring(7).trim()).normalize();
                        configPath = gitDir.resolve("config");
                        if (!Files.isRegularFile(configPath)) {
                            Path commonDirFile = gitDir.resolve("commondir");
                            if (Files.isRegularFile(commonDirFile)) {
                                String common = Files.readString(commonDirFile, StandardCharsets.UTF_8).trim();
                                configPath = gitDir.resolve(common).normalize().resolve("config");
                            }
                        }
                    }
                } catch (IOException _) {
                    return null;
                }
            }
            if (configPath != null && Files.isRegularFile(configPath)) {
                return extractOriginUrlFromConfig(configPath);
            }
        }
        return null;
    }

    private static String extractOriginUrlFromConfig(Path configPath) {
        try {
            String content = Files.readString(configPath, StandardCharsets.UTF_8);
            int sectionIdx = content.indexOf("[remote \"origin\"]");
            if (sectionIdx < 0) {
                return null;
            }
            int nextSection = content.indexOf("\n[", sectionIdx + 1);
            String section = nextSection >= 0
                ? content.substring(sectionIdx, nextSection)
                : content.substring(sectionIdx);
            Matcher matcher = GIT_CONFIG_ORIGIN_URL.matcher(section);
            return matcher.find() ? matcher.group(1).trim() : null;
        } catch (IOException _) {
            return null;
        }
    }

    private static int indexOfAny(String s, char a, char b) {
        int ia = s.indexOf(a);
        int ib = s.indexOf(b);
        if (ia < 0) {
            return ib;
        }
        if (ib < 0) {
            return ia;
        }
        return Math.min(ia, ib);
    }
}
