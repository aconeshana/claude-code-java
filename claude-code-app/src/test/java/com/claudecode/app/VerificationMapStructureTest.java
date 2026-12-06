package com.claudecode.app;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.apache.commons.lang3.Strings;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * Pins the feature-entry contract of the {@code verify-poco} verification map
 * ({@code .claude/skills/verify-poco/features/README.md}): every feature file has an H1, one
 * paragraph, then exactly the four contract H2s in order, and the README index lists every
 * feature file exactly once.
 */
class VerificationMapStructureTest {

    private static final String FEATURES = ".claude/skills/verify-poco/features";
    /** The driving section's harness varies per file; an empty entry means "must start with the prefix". */
    private static final List<String> FIXED_HEADINGS = List.of(
        "Sub-features", "How to get to it (user POV)", "", "Gotchas");
    private static final String DRIVING_PREFIX = "Driving it with ";
    private static final Pattern H2 = Pattern.compile("(?m)^## (.+)$");
    private static final Pattern INDEX_LINK = Pattern.compile("(?m)^- \\[[^]]+]\\(\\./([^)]+\\.md)\\)");

    @Test
    void featureFilesFollowTheEntryContract() throws IOException {
        List<String> offenders = new ArrayList<>();
        for (Path feature : featureFiles()) {
            String name = feature.getFileName().toString();
            String text = Files.readString(feature);
            if (!Strings.CS.startsWith(text, "# ")) {
                offenders.add(name + ": must start with an H1 title");
            }
            List<String> headings = new ArrayList<>();
            Matcher h2 = H2.matcher(text);
            while (h2.find()) headings.add(h2.group(1).strip());
            if (headings.size() != FIXED_HEADINGS.size()) {
                offenders.add(name + ": expected 4 H2 sections, found " + headings);
                continue;
            }
            for (int i = 0; i < FIXED_HEADINGS.size(); i++) {
                String expected = FIXED_HEADINGS.get(i);
                String actual = headings.get(i);
                boolean ok = expected.isEmpty()
                    ? Strings.CS.startsWith(actual, DRIVING_PREFIX)
                    : Strings.CS.equals(actual, expected);
                if (!ok) {
                    offenders.add(name + ": H2 #" + (i + 1) + " is '" + actual + "', expected '"
                        + (expected.isEmpty() ? DRIVING_PREFIX + "<harness>" : expected) + "'");
                }
            }
            String driving = section(text, headings.get(2));
            if (!Strings.CS.startsWith(driving, "Preconditions:")) {
                offenders.add(name + ": '" + headings.get(2) + "' must start with 'Preconditions:'");
            }
            if (section(text, "Sub-features").isEmpty() || section(text, "Gotchas").isEmpty()) {
                offenders.add(name + ": Sub-features and Gotchas must not be empty");
            }
        }
        assertTrue(offenders.isEmpty(), () -> "verification map entries break the feature contract in "
            + FEATURES + "/README.md:\n" + String.join("\n", offenders));
    }

    @Test
    void readmeIndexListsEveryFeatureFileOnce() throws IOException {
        Path features = repositoryRoot().resolve(FEATURES);
        List<String> indexed = new ArrayList<>();
        Matcher link = INDEX_LINK.matcher(Files.readString(features.resolve("README.md")));
        while (link.find()) indexed.add(link.group(1));
        Set<String> onDisk = new TreeSet<>();
        for (Path feature : featureFiles()) onDisk.add(feature.getFileName().toString());

        Set<String> missing = new TreeSet<>(onDisk);
        indexed.forEach(missing::remove);
        Set<String> dangling = new TreeSet<>(indexed);
        dangling.removeAll(onDisk);
        List<String> duplicated = indexed.stream()
            .filter(entry -> indexed.indexOf(entry) != indexed.lastIndexOf(entry)).distinct().toList();
        assertTrue(missing.isEmpty() && dangling.isEmpty() && duplicated.isEmpty(),
            () -> "features/README.md index out of sync: unindexed=" + missing
                + " dangling=" + dangling + " duplicated=" + duplicated);
    }

    /** Body of the named H2 section, trimmed, up to the next H2. */
    private static String section(String text, String heading) {
        int start = text.indexOf("\n## " + heading + "\n");
        if (start < 0) return "";
        int bodyStart = start + heading.length() + 5;
        int end = text.indexOf("\n## ", bodyStart);
        return text.substring(bodyStart, end < 0 ? text.length() : end).strip();
    }

    private static List<Path> featureFiles() throws IOException {
        Path features = repositoryRoot().resolve(FEATURES);
        try (Stream<Path> files = Files.list(features)) {
            List<Path> found = files
                .filter(path -> Strings.CS.endsWith(path.toString(), ".md"))
                .filter(path -> !Strings.CS.equals(path.getFileName().toString(), "README.md"))
                .sorted()
                .toList();
            assertFalse(found.isEmpty(), () -> "no feature files under " + features);
            return found;
        }
    }

    private static Path repositoryRoot() {
        Path current = Path.of("").toAbsolutePath().normalize();
        while (current != null) {
            if (Files.isRegularFile(current.resolve("settings.gradle.kts"))
                && Files.isDirectory(current.resolve("claude-code-core"))) {
                return current;
            }
            current = current.getParent();
        }
        throw new IllegalStateException("cannot locate repository root");
    }
}
