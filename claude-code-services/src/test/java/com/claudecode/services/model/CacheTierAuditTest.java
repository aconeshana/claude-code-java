package com.claudecode.services.model;

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.claudecode.core.annotation.CacheTier;
import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import org.apache.commons.lang3.Strings;
import org.junit.jupiter.api.Test;

/**
 * Enforces {@link CacheTier} as an executable architectural check:
 * every service in {@code claude-code-services} that issues a non-main-loop LLM
 * request (via {@link SideQuery} or direct {@code CreateMessageRequest.builder()}
 * cache-control overrides) must declare its billing tier with {@link CacheTier}
 * on the class or request-building method rather than relying on prose comments.
 */
class CacheTierAuditTest {

    private static final Pattern NON_MAIN_LOOP_LLM_SITE = Pattern.compile(
        "\\b(?:new\\s+SideQuery\\.Request\\s*\\(|sideQuery\\.query\\w*\\s*\\(|\\.promptCachingEnabled\\s*\\(|\\.skipCacheWrite\\s*\\()");

    private static final Pattern COMMENTS = Pattern.compile("(?s)/\\*.*?\\*/|//[^\\r\\n]*");

    private static final Set<String> INFRASTRUCTURE_EXEMPTIONS = Set.of(
        "com.claudecode.services.model.SideQuery");

    @Test
    void everyServiceSideQueryCallerDeclaresExplicitCacheTierAnnotation() throws IOException {
        Path servicesSrc = locateServicesSourceRoot();
        List<String> missing = new ArrayList<>();
        try (var paths = Files.walk(servicesSrc)) {
            for (Path source : paths.filter(Files::isRegularFile)
                    .filter(p -> Strings.CS.endsWith(p.toString(), ".java"))
                    .toList()) {
                String raw = Files.readString(source);
                String stripped = COMMENTS.matcher(raw).replaceAll("");
                if (!NON_MAIN_LOOP_LLM_SITE.matcher(stripped).find()) {
                    continue;
                }
                String fqn = resolveClassName(servicesSrc, source);
                if (INFRASTRUCTURE_EXEMPTIONS.contains(fqn)) {
                    continue;
                }
                Class<?> clazz;
                try {
                    clazz = Class.forName(fqn);
                } catch (ClassNotFoundException _) {
                    missing.add(fqn + " (unresolvable on test classpath)");
                    continue;
                }
                if (!hasCacheTierOnClassOrMethod(clazz)) {
                    missing.add(fqn);
                }
            }
        }
        assertTrue(missing.isEmpty(), () -> """
            Non-main-loop LLM callers in claude-code-services must declare @CacheTier(...) \
            on the class or request-building method (instead of // tier: ... prose comments):

            %s""".formatted(String.join("\n", missing)));
    }

    private static boolean hasCacheTierOnClassOrMethod(Class<?> clazz) {
        if (clazz.getAnnotation(CacheTier.class) != null) {
            return true;
        }
        for (Method method : clazz.getDeclaredMethods()) {
            if (method.getAnnotation(CacheTier.class) != null) {
                return true;
            }
        }
        for (Class<?> nested : clazz.getDeclaredClasses()) {
            if (hasCacheTierOnClassOrMethod(nested)) {
                return true;
            }
        }
        return false;
    }

    private static String resolveClassName(Path root, Path source) {
        String rel = root.relativize(source).toString().replace('\\', '/');
        return Strings.CS.removeEnd(rel, ".java").replace('/', '.');
    }

    private static Path locateServicesSourceRoot() {
        Path current = Path.of("").toAbsolutePath().normalize();
        while (current != null) {
            Path candidate = current.resolve("claude-code-services/src/main/java");
            if (Files.isDirectory(candidate)) {
                return candidate;
            }
            current = current.getParent();
        }
        throw new IllegalStateException("Cannot locate claude-code-services/src/main/java");
    }
}
