package com.claudecode.app;

import static org.junit.jupiter.api.Assertions.assertTrue;

import org.apache.commons.lang3.Strings;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * Pins the ownership rules that the guides still describe in prose: concrete
 * tools and commands stay in their owning modules, and agent-facing docs cite
 * only symbols and paths that still exist.
 */
class GuideOwnershipTest {

    private static final Pattern EXTENDS_TOOL = Pattern.compile(
        "\\b(?:class|interface|enum|record)\\s+(\\w+)\\b[^{;]*\\bextends\\s+(?:Tool|AnnotatedTool)\\b");
    private static final Pattern IMPLEMENTS_COMMAND = Pattern.compile(
        "\\b(?:class|interface|enum|record)\\s+(\\w+)\\b[^{;]*\\bimplements\\s+Command\\b");
    private static final Pattern SETTINGS_MODULE = Pattern.compile(
        "^\\s*\"(claude-code-[a-z0-9-]+)\"", Pattern.MULTILINE);
    private static final Pattern RELATIVE_LINK = Pattern.compile("]\\((?!https?:|mailto:|#)([^)#\\s]+)");
    private static final Pattern CODE_SPAN = Pattern.compile("`([^`\\n]+)`");
    private static final Pattern FILE_LIKE = Pattern.compile(
        "/|\\.(?:java|kts?|tsx?|md|json|jsonl|txt|toml|css|lean|ya?ml|svg|png|ico|sock|env|properties)\\b");
    private static final Pattern CAMEL_TYPE = Pattern.compile("\\b[A-Z][a-z][a-z0-9]+(?:[A-Z][a-z0-9]*)+\\b");
    private static final Pattern TYPE_MEMBER = Pattern.compile("\\b([A-Z][A-Za-z0-9]+)[.#]([a-z][A-Za-z0-9]*)\\b");
    private static final Pattern MIRRORS_TS_LINE_COMMENT = Pattern.compile(
        "(?m)^\\s*//\\s*Mirrors?\\b[^\\n]*\\b(?:TS|TypeScript)\\b[^\\n]*$");
    /** Names that docs may cite without a declaration here: JDK and third-party types, wire and tool names. */
    private static final Set<String> EXTERNAL_DOC_NAMES = Set.of(
        "ScopedValue", "TextColor", "OpenAI", "AskUserQuestion", "SessionHost", "SessionLink");

    @Test
    void concreteToolsLiveInTheToolsModule() throws IOException {
        List<String> offenders = new ArrayList<>();
        Path root = repositoryRoot();
        for (String module : productModules(root)) {
            if (Strings.CS.equals(module, "claude-code-tools")) continue;
            Path source = root.resolve(module).resolve("src/main/java");
            if (!Files.isDirectory(source)) continue;
            try (Stream<Path> files = Files.walk(source)) {
                files.filter(path -> Strings.CS.endsWith(path.toString(), ".java")).forEach(path -> {
                    String text = read(path);
                    Matcher matcher = EXTENDS_TOOL.matcher(text);
                    while (matcher.find()) {
                        offenders.add(root.relativize(path) + " declares " + matcher.group(1));
                    }
                });
            }
        }
        assertTrue(offenders.isEmpty(), () -> "tool implementations belong in claude-code-tools:\n"
            + String.join("\n", offenders));
    }

    @Test
    void concreteCommandsLiveInTheCommandsModuleOrCliAdapter() throws IOException {
        List<String> offenders = new ArrayList<>();
        Path root = repositoryRoot();
        Set<String> allowed = Set.of("claude-code-commands", "claude-code-cli");
        for (String module : productModules(root)) {
            if (allowed.contains(module)) continue;
            Path source = root.resolve(module).resolve("src/main/java");
            if (!Files.isDirectory(source)) continue;
            try (Stream<Path> files = Files.walk(source)) {
                files.filter(path -> Strings.CS.endsWith(path.toString(), ".java")).forEach(path -> {
                    String text = read(path);
                    Matcher matcher = IMPLEMENTS_COMMAND.matcher(text);
                    while (matcher.find()) {
                        offenders.add(root.relativize(path) + " declares " + matcher.group(1));
                    }
                });
            }
        }
        assertTrue(offenders.isEmpty(), () -> "command implementations belong in claude-code-commands:\n"
            + String.join("\n", offenders));
    }

    @Test
    void webuiTailwindSheetRemainsScopedToVendoredDshContext() throws IOException {
        Path sheet = repositoryRoot().resolve("webui/vendor/dsh-context/styles/tailwind.css");
        String css = Files.readString(sheet);
        assertTrue(Strings.CS.contains(css, "source(none)")
                && Strings.CS.contains(css, "@source \"../client\""),
            "webui/vendor/dsh-context/styles/tailwind.css must disable auto-discovery and scope @source to ../client");
    }

    @Test
    void agentDocRelativeLinksResolveOnDisk() throws IOException {
        Path root = repositoryRoot();
        List<String> missing = new ArrayList<>();
        for (Path doc : agentDocs(root)) {
            Matcher matcher = RELATIVE_LINK.matcher(Files.readString(doc));
            while (matcher.find()) {
                if (!Files.exists(doc.getParent().resolve(matcher.group(1)))) {
                    missing.add(root.relativize(doc) + " -> " + matcher.group(1));
                }
            }
        }
        assertTrue(missing.isEmpty(), () -> "broken relative doc links:\n" + String.join("\n", missing));
    }

    /**
     * Every backticked {@code CamelCase} type and {@code Type.member} / {@code Type#member} named by an
     * agent-facing doc must still be declared in the repository, so renames break the build instead of
     * leaving stale prose behind.
     */
    @Test
    void agentDocsNameOnlyDeclaredSourceSymbols() throws IOException {
        Path root = repositoryRoot();
        SourceIndex index = SourceIndex.scan(root);
        List<String> stale = new ArrayList<>();
        for (Path doc : agentDocs(root)) {
            Matcher span = CODE_SPAN.matcher(Files.readString(doc));
            while (span.find()) {
                String code = span.group(1);
                if (FILE_LIKE.matcher(code).find()) continue;
                Matcher type = CAMEL_TYPE.matcher(code);
                while (type.find()) {
                    String name = type.group();
                    if (!EXTERNAL_DOC_NAMES.contains(name) && !index.declares(name)) {
                        stale.add(root.relativize(doc) + ": `" + code + "` names unknown type " + name);
                    }
                }
                Matcher member = TYPE_MEMBER.matcher(code);
                while (member.find()) {
                    if (!index.declaresMember(member.group(1), member.group(2))) {
                        stale.add(root.relativize(doc) + ": `" + code + "` names unknown member "
                            + member.group(1) + "." + member.group(2));
                    }
                }
            }
        }
        assertTrue(stale.isEmpty(), () -> "agent docs reference symbols that no longer exist:\n"
            + String.join("\n", stale));
    }

    @Test
    void productSourcesCarryNoPerMethodMirrorsTsLineComments() throws IOException {
        Path root = repositoryRoot();
        List<String> offenders = new ArrayList<>();
        for (String module : productModules(root)) {
            Path source = root.resolve(module).resolve("src/main/java");
            if (!Files.isDirectory(source)) continue;
            try (Stream<Path> files = Files.walk(source)) {
                files.filter(path -> Strings.CS.endsWith(path.toString(), ".java")).forEach(path -> {
                    Matcher matcher = MIRRORS_TS_LINE_COMMENT.matcher(read(path));
                    while (matcher.find()) {
                        offenders.add(root.relativize(path) + ": " + matcher.group().strip());
                    }
                });
            }
        }
        assertTrue(offenders.isEmpty(), () -> "TS provenance belongs in the class Javadoc, not per-method"
            + " `// Mirrors TS` line comments:\n" + String.join("\n", offenders));
    }

    private static List<Path> agentDocs(Path root) throws IOException {
        List<Path> docs = new ArrayList<>(List.of(root.resolve("CLAUDE.md"),
            root.resolve("webui/UPSTREAM.md")));
        try (Stream<Path> files = Files.list(root.resolve("docs"))) {
            files.filter(path -> Strings.CS.endsWith(path.toString(), ".md"))
                .filter(path -> !Strings.CS.startsWith(path.getFileName().toString(), "archive-"))
                .sorted()
                .forEach(docs::add);
        }
        for (String module : productModules(root)) {
            try (Stream<Path> files = Files.walk(root.resolve(module))) {
                files.filter(path -> Strings.CS.equals(path.getFileName().toString(), "README.md"))
                    .filter(path -> !Strings.CS.contains(root.relativize(path).toString(), "/build/"))
                    .sorted()
                    .forEach(docs::add);
            }
        }
        return docs.stream().filter(Files::isRegularFile).toList();
    }

    private record SourceIndex(Set<String> declared, Map<String, List<Path>> filesByStem) {

        private static final Pattern DECLARATION = Pattern.compile(
            "\\b(?:class|interface|record|enum|object|function|const|type|def|theorem|structure|inductive)"
                + "\\s+([A-Za-z_][A-Za-z0-9_]*)");
        private static final Pattern SOURCE_FILE = Pattern.compile(".+\\.(?:java|kt|kts|ts|tsx|lean)");

        static SourceIndex scan(Path root) throws IOException {
            Set<String> declared = new HashSet<>();
            Map<String, List<Path>> byStem = new HashMap<>();
            for (String dir : List.of("buildSrc", "build-recipes", "formal", "webui/src", "webui/vendor")) {
                collect(root.resolve(dir), declared, byStem);
            }
            for (String module : productModules(root)) {
                collect(root.resolve(module).resolve("src"), declared, byStem);
            }
            return new SourceIndex(declared, byStem);
        }

        private static void collect(Path dir, Set<String> declared, Map<String, List<Path>> byStem)
                throws IOException {
            if (!Files.isDirectory(dir)) return;
            try (Stream<Path> files = Files.walk(dir)) {
                files.filter(path -> SOURCE_FILE.matcher(path.getFileName().toString()).matches())
                    .filter(path -> !Strings.CS.contains(path.toString(), "/.lake/")
                        && !Strings.CS.contains(path.toString(), "/node_modules/"))
                    .forEach(path -> {
                        String stem = path.getFileName().toString().replaceFirst("\\..*$", "");
                        declared.add(stem);
                        byStem.computeIfAbsent(stem, _ -> new ArrayList<>()).add(path);
                        Matcher matcher = DECLARATION.matcher(read(path));
                        while (matcher.find()) declared.add(matcher.group(1));
                    });
            }
        }

        boolean declares(String name) {
            return declared.contains(name);
        }

        /**
         * Unknown owners are left to {@link #declares}; a known owner must contain the member, unless the
         * member is itself a top-level declaration (Lean namespaces such as {@code AgentLoop.step}).
         */
        boolean declaresMember(String owner, String member) {
            List<Path> owners = filesByStem.get(owner);
            if (owners == null || declared.contains(member)) return true;
            Pattern use = Pattern.compile("\\b" + Pattern.quote(member) + "\\b\\s*[(=;:,<]");
            return owners.stream().anyMatch(path -> use.matcher(read(path)).find());
        }
    }

    private static Set<String> productModules(Path root) throws IOException {
        return modulesIn(root.resolve("settings.gradle.kts"), SETTINGS_MODULE);
    }

    private static Set<String> modulesIn(Path file, Pattern pattern) throws IOException {
        return modulesInText(Files.readString(file), pattern);
    }

    private static Set<String> modulesInText(String text, Pattern pattern) {
        Set<String> modules = new LinkedHashSet<>();
        Matcher matcher = pattern.matcher(text);
        while (matcher.find()) modules.add(matcher.group(1));
        return modules;
    }

    private static String read(Path path) {
        try {
            return Files.readString(path);
        } catch (IOException e) {
            throw new IllegalStateException(path.toString(), e);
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
