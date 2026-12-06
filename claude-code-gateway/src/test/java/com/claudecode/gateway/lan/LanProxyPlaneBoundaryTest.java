package com.claudecode.gateway.lan;

import org.apache.commons.lang3.Strings;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * Guards the LAN proxy plane isolation from {@code docs/architecture.md}: requests from other
 * machines must never reach session hosts, workspace files, or local tools. The package may
 * reference only the internal packages listed here; widening the list is a security decision.
 */
class LanProxyPlaneBoundaryTest {

    private static final Path LAN_SOURCES = Path.of("src/main/java/com/claudecode/gateway/lan");
    private static final Pattern INTERNAL_REFERENCE = Pattern.compile(
        "\\bcom\\.claudecode\\.[a-z][A-Za-z0-9_.]*[A-Za-z0-9_]");
    private static final List<String> ALLOWED_PREFIXES = List.of(
        "com.claudecode.gateway.lan.",
        "com.claudecode.api.",
        "com.claudecode.core.annotation.",
        "com.claudecode.core.io.",
        "com.claudecode.core.message.",
        "com.claudecode.core.model.",
        "com.claudecode.core.platform.",
        "com.claudecode.core.serialization.");

    @Test
    void lanPlaneReferencesOnlyWireCodecsAndCoreValueTypes() throws IOException {
        assertTrue(Files.isDirectory(LAN_SOURCES), "missing " + LAN_SOURCES.toAbsolutePath());
        List<String> offenders;
        try (Stream<Path> paths = Files.walk(LAN_SOURCES)) {
            offenders = paths.filter(path -> Strings.CS.endsWith(path.toString(), ".java"))
                .flatMap(LanProxyPlaneBoundaryTest::forbiddenReferences)
                .toList();
        }
        assertTrue(offenders.isEmpty(), () -> "the LAN proxy plane must stay isolated from the"
            + " control plane, session hosts, files, and tools. Pass what it needs through"
            + " GatewayLanProxyPort (implemented in the CLI composition root) instead of"
            + " importing it:\n" + String.join("\n", offenders));
    }

    private static Stream<String> forbiddenReferences(Path source) {
        try {
            String fileName = source.getFileName().toString();
            return Files.readAllLines(source).stream()
                .map(String::strip)
                .filter(line -> !Strings.CS.startsWithAny(line, "package ", "*", "/*", "//"))
                .flatMap(line -> {
                    Matcher matcher = INTERNAL_REFERENCE.matcher(line);
                    return matcher.results().map(result -> result.group() + ".");
                })
                .filter(reference -> ALLOWED_PREFIXES.stream().noneMatch(reference::startsWith))
                .map(reference -> fileName + ": " + Strings.CS.removeEnd(reference, "."))
                .distinct();
        } catch (IOException exception) {
            throw new UncheckedIOException("Cannot inspect " + source, exception);
        }
    }
}
