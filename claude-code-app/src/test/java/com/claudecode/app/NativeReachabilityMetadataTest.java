package com.claudecode.app;

import org.apache.commons.lang3.Strings;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.JsonSerializer;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import com.fasterxml.jackson.databind.annotation.JsonSerialize;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.lang.annotation.Annotation;
import java.lang.reflect.AnnotatedElement;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.RecordComponent;
import java.lang.reflect.Type;
import java.lang.reflect.WildcardType;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/**
 * Executable guard against drift between the committed GraalVM reachability
 * metadata and the Jackson type closure the native image must reflect over.
 */
class NativeReachabilityMetadataTest {

    private static final List<String> ROOTS = List.of(
        "com.claudecode.core.message.Message",
        "com.claudecode.api.CreateMessageRequest",
        "com.claudecode.api.ApiMessage",
        "com.claudecode.api.Delta",
        "com.claudecode.api.MessageDeltaData",
        "com.claudecode.core.diff.FileChangeResult",
        "com.claudecode.core.diff.StructuredPatchHunk",
        "com.claudecode.runtime.plugins.PluginMarketplacePort$MarketplaceManifest",
        "com.claudecode.services.plugins.marketplace.MarketplaceSource",
        "com.claudecode.services.plugins.marketplace.PluginManifest",
        "com.claudecode.services.insights.SessionFacets",
        "com.claudecode.tools.plan.PlanCatalogStore$Catalog",

        "com.claudecode.cli.WebGatewayRecord",
        "com.claudecode.runtime.webworker.WebWorkerRegistration",
        // On-disk entities for the to-do list / background-task persistence,
        // restored via TaskPersistence on launch and written by TaskStore.save().
        "com.claudecode.tools.tasks.Task",
        "com.claudecode.tools.tasks.TaskState",
        // ObjectMapper.readValue targets across custom models, plugins, insights,
        // session caches, and bundled resources.
        "com.claudecode.api.CustomModelJsonStore$CatalogDocument",
        "com.claudecode.services.insights.SessionMeta",
        "com.claudecode.services.plugins.marketplace.FlaggedPluginStore$FileData",
        "com.claudecode.services.plugins.marketplace.InstalledPlugins",
        "com.claudecode.services.plugins.marketplace.KnownMarketplaces",
        "com.claudecode.services.plugins.marketplace.MarketplaceManifest",
        "com.claudecode.services.plugins.runtime.McpbBundleLoader$CacheMetadata",
        "com.claudecode.session.ProjectIndexSnapshot",
        "com.claudecode.session.stats.StatsCacheStore$PersistedStatsCache",
        "com.claudecode.tools.bundled.BundledResourceCatalog$Manifest");

    private static final String METADATA_PATH =
        "claude-code-app/src/main/resources/META-INF/native-image"
            + "/com.claudecode/claude-code-app/reachability-metadata.json";

    private static final String GENERATED_OWNED_METADATA_PATH =
        "claude-code-app/build/generated/owned-native-metadata/META-INF/native-image"
            + "/com.claudecode/claude-code-app-owned/reachability-metadata.json";

    private static final Pattern JACKSON_BINDING_ANNOTATION = Pattern.compile(
        "@(?:JsonValue|JsonCreator|JsonSubTypes|JsonTypeInfo|JsonSerialize|JsonDeserialize)\\b");

    private static final Pattern DIRECT_REFLECTION_CALL = Pattern.compile(
        "\\b(?:Class\\.forName|Proxy\\.newProxyInstance|ServiceLoader\\.load)\\s*\\(");

    private static final Pattern COMMENTS = Pattern.compile("(?s)/\\*.*?\\*/|//[^\\r\\n]*");

    private static final Set<String> AUDITED_DIRECT_REFLECTION_FILES = Set.of(
        "claude-code-ui/src/main/java/com/claudecode/ui/lanterna/repl/LanternaReplScreen.java",
        "claude-code-ui/src/main/java/com/claudecode/ui/lanterna/repl/ReplExitController.java");

    @Test
    void everyJacksonReachableTypeAllowsReflectiveConstruction() throws IOException {
        Set<String> registered = typesWithBlanketReflectionAccess();
        List<String> offenders = new ArrayList<>();
        for (Class<?> type : jacksonClosure().types()) {
            if (!registered.contains(type.getName())) {
                offenders.add(type.getName());
            }
        }
        assertTrue(offenders.isEmpty(), () -> """
            reachability metadata is missing blanket reflection registration \
            (allDeclaredConstructors + allPublicMethods) for Jackson-reachable \
            types; the native image will fail at runtime with \
            MissingReflectionRegistrationError.

            Add an entry to %s for each type below:
              {"type": "<name>", "allDeclaredFields": true, \
            "allPublicMethods": true, "allDeclaredConstructors": true}

            %s""".formatted(METADATA_PATH, String.join("\n", offenders)));
    }

    @Test
    void everyCollectionElementTypeAllowsReflectiveArrayCreation() throws IOException {
        Set<String> registered = registeredTypeNames();
        List<String> offenders = new ArrayList<>();
        for (Class<?> element : jacksonClosure().elements()) {
            String arrayType = element.getName() + "[]";
            if (!registered.contains(arrayType)) {
                offenders.add(arrayType);
            }
        }
        assertTrue(offenders.isEmpty(), () -> """
            reachability metadata is missing the array class of a Jackson \
            collection element; the native image will fail at runtime with \
            MissingReflectionRegistrationError the first time Jackson resolves \
            the enclosing member.

            Add an entry to %s for each type below:
              {"type": "<name>"}

            %s""".formatted(METADATA_PATH, String.join("\n", offenders)));
    }

    @Test
    void everyDeserializationTargetIsReachableFromARoot() throws IOException {
        Set<Class<?>> closure = jacksonClosure().types();
        List<String> unreachable = new ArrayList<>();
        List<String> unresolved = new ArrayList<>();
        for (DeserializationSite site : deserializationSites()) {
            Class<?> target = site.target();
            if (target == null) {
                unresolved.add(site.describe());
            } else if (Strings.CS.startsWith(target.getName(), "com.claudecode.")
                    && !closure.contains(target)) {
                unreachable.add(site.describe());
            }
        }
        assertTrue(unresolved.isEmpty(), () -> """
            could not resolve the target type of these deserialization call sites, \
            so their native reachability is unverified. Resolve them or extend the \
            scan in %s; leaving them unread would be the same blind spot as a \
            hand-maintained root list.

            %s""".formatted(NativeReachabilityMetadataTest.class.getSimpleName(),
                String.join("\n", unresolved)));
        assertTrue(unreachable.isEmpty(), () -> """
            these types are deserialized in production but cannot be reached from \
            the Jackson closure in %s, so their native reflection metadata is never \
            checked. Add each to ROOTS (and register it), or the native image will \
            fail at runtime with MissingReflectionRegistrationError.

            %s""".formatted("ROOTS", String.join("\n", unreachable)));
    }

    @Test
    void generatedOwnedMetadataCoversKeyJacksonTypes() throws IOException {
        Path generated = repositoryRoot().resolve(GENERATED_OWNED_METADATA_PATH);
        assertTrue(Files.isRegularFile(generated),
            () -> "Build-generated owned metadata is missing: " + generated);
        Set<String> generatedFull = typesWithBlanketReflectionAccess(List.of(generated));
        assertTrue(generatedFull.contains("com.claudecode.services.plugins.marketplace.PluginScope"),
            "Build-generated owned metadata must automatically register PluginScope with full reflection");
        assertTrue(generatedFull.contains("com.claudecode.services.plugins.marketplace.InstalledPlugins"),
            "Build-generated owned metadata must automatically register InstalledPlugins");
    }

    @Test
    void generatedOwnedMetadataCoversGatewayAndSessionHostBoundaryDtosAndTypeReferences() throws IOException {
        Path generated = repositoryRoot().resolve(GENERATED_OWNED_METADATA_PATH);
        assertTrue(Files.isRegularFile(generated),
            () -> "Build-generated owned metadata is missing: " + generated);
        Set<String> generatedFull = typesWithBlanketReflectionAccess(List.of(generated));

        List<String> requiredBoundaryDtos = List.of(
            "com.claudecode.gateway.GatewayFileDiffPort$FileDiff",
            "com.claudecode.gateway.GatewayFileDiffPort$ChangesSummary",
            "com.claudecode.gateway.GatewayCcConnectPort$Snapshot",
            "com.claudecode.gateway.GatewayCommandsPort$CommandEntry",
            "com.claudecode.runtime.capabilities.SessionCapabilityPort$CapabilitiesSnapshot",
            "com.claudecode.runtime.sessionhost.SessionHostEffortState",
            "com.claudecode.runtime.sessionhost.SessionHostModelState",
            "com.claudecode.runtime.sessionhost.SessionHostPermissionState",
            "com.claudecode.runtime.sessionhost.SessionHostRewindController$Preview");
        List<String> missingBoundary = requiredBoundaryDtos.stream()
            .filter(type -> !generatedFull.contains(type))
            .toList();
        assertTrue(missingBoundary.isEmpty(), () -> """
            Build-generated owned metadata is missing serialize-only / boundary DTO records \
            returned across Gateway*Port, SessionCapabilityPort, and SessionHost*:

            %s""".formatted(String.join("\n", missingBoundary)));

        Pattern typeRefPattern = Pattern.compile("new\\s+TypeReference<([^>;]+)>\\s*\\(\\s*\\)");
        Pattern tokenPattern = Pattern.compile("\\b([A-Z][A-Za-z0-9_$.]*)\\b");
        List<String> missingTypeRefs = new ArrayList<>();
        Path root = repositoryRoot();
        for (Path module : moduleSourceRoots(root)) {
            try (var paths = Files.walk(module)) {
                for (Path source : paths.filter(Files::isRegularFile)
                        .filter(p -> Strings.CS.endsWith(p.toString(), ".java"))
                        .toList()) {
                    String body = Files.readString(source);
                    Matcher refMatcher = typeRefPattern.matcher(body);
                    while (refMatcher.find()) {
                        String genericArgs = refMatcher.group(1);
                        Matcher tokMatcher = tokenPattern.matcher(genericArgs);
                        while (tokMatcher.find()) {
                            String candidate = tokMatcher.group(1);
                            Class<?> resolved = resolveType(source, body, candidate);
                            if (resolved != null
                                    && Strings.CS.startsWith(resolved.getName(), "com.claudecode.")
                                    && !generatedFull.contains(resolved.getName())) {
                                missingTypeRefs.add(resolved.getName() + " (" + root.relativize(source) + ")");
                            }
                        }
                    }
                }
            }
        }
        assertTrue(missingTypeRefs.isEmpty(), () -> """
            Owned types referenced inside new TypeReference<...>() are missing from \
            generated reachability metadata:

            %s""".formatted(String.join("\n", missingTypeRefs)));
    }

    @Test
    void everyJacksonAnnotatedSourceTypeAllowsFullReflection() throws IOException {
        Set<String> registered = typesWithBlanketReflectionAccess();
        List<String> offenders = new ArrayList<>();
        Path root = repositoryRoot();
        for (Path module : moduleSourceRoots(root)) {
            try (var paths = Files.walk(module)) {
                for (Path source : paths.filter(Files::isRegularFile)
                        .filter(path -> Strings.CS.endsWith(path.toString(), ".java"))
                        .toList()) {
                    String body = Files.readString(source);
                    if (!JACKSON_BINDING_ANNOTATION.matcher(body).find()) {
                        continue;
                    }
                    Class<?> topLevel = resolveTopLevelClass(source, body);
                    if (topLevel == null) {
                        continue;
                    }
                    collectAnnotatedClasses(topLevel, registered, offenders);
                }
            }
        }
        assertTrue(offenders.isEmpty(), () -> """
            Jackson-annotated types are missing blanket reflection registration \
            (allDeclaredConstructors + allPublicMethods):

            %s""".formatted(String.join("\n", offenders)));
    }

    /**
     * Jackson instantiates the class named in an annotation attribute ({@code @JsonNaming},
     * {@code valueFilter}, {@code contentUsing}, ...) through its no-arg constructor. GraalVM does
     * not discover those references, so each one needs an explicit constructor registration.
     */
    @Test
    void everyClassNamedInAJacksonAnnotationAllowsReflectiveConstruction() throws IOException {
        Set<String> constructible = typesWithReflectiveConstructor();
        Set<String> offenders = new TreeSet<>();
        Path root = repositoryRoot();
        for (Path module : moduleSourceRoots(root)) {
            try (var paths = Files.walk(module)) {
                for (Path source : paths.filter(Files::isRegularFile)
                        .filter(path -> Strings.CS.endsWith(path.toString(), ".java"))
                        .toList()) {
                    String body = Files.readString(source);
                    if (!Strings.CS.contains(body, "com.fasterxml.jackson.")) continue;
                    Class<?> topLevel = resolveTopLevelClass(source, body);
                    if (topLevel != null) collectAnnotationClassLiterals(topLevel, constructible, offenders);
                }
            }
        }
        assertTrue(offenders.isEmpty(), () -> """
            classes named in Jackson annotation attributes are instantiated reflectively, and \
            GraalVM does not follow annotation values, so the native image fails at runtime with \
            "has no default (no arg) constructor". Register a no-arg constructor in %s:
              {"type": "<name>", "methods": [{"name": "<init>", "parameterTypes": []}]}
            or switch to a mechanism that needs no reflection (Optional + NON_ABSENT).

            %s""".formatted(METADATA_PATH, String.join("\n", offenders)));
    }

    private static void collectAnnotationClassLiterals(
            Class<?> type, Set<String> constructible, Set<String> offenders) {
        List<AnnotatedElement> elements = new ArrayList<>();
        elements.add(type);
        elements.addAll(List.of(type.getDeclaredFields()));
        elements.addAll(List.of(type.getDeclaredMethods()));
        for (var ctor : type.getDeclaredConstructors()) {
            elements.add(ctor);
            elements.addAll(List.of(ctor.getParameters()));
        }
        if (type.isRecord()) elements.addAll(List.of(type.getRecordComponents()));
        for (var element : elements) {
            for (var annotation : element.getAnnotations()) {
                for (Class<?> literal : nonDefaultClassValues(annotation)) {
                    if (!constructible.contains(literal.getName())) {
                        offenders.add(literal.getName() + " (@" + annotation.annotationType().getSimpleName()
                            + " on " + type.getName() + ")");
                    }
                }
            }
        }
        for (Class<?> nested : type.getDeclaredClasses()) {
            collectAnnotationClassLiterals(nested, constructible, offenders);
        }
    }

    private static List<Class<?>> nonDefaultClassValues(Annotation annotation) {
        Class<?> annotationType = annotation.annotationType();
        // @JsonSubTypes carries nested annotations and is covered by the closure walk above.
        if (!Strings.CS.startsWith(annotationType.getName(), "com.fasterxml.jackson.")
                || annotationType == JsonSubTypes.class) {
            return List.of();
        }
        List<Class<?>> literals = new ArrayList<>();
        for (var attribute : annotationType.getDeclaredMethods()) {
            Class<?> returns = attribute.getReturnType();
            if (returns != Class.class && returns != Class[].class) continue;
            Object value;
            try {
                value = attribute.invoke(annotation);
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException(attribute.toString(), e);
            }
            // Defaults are Jackson's own sentinels (None, NoClass, Void), never instantiated.
            if (Objects.deepEquals(value, attribute.getDefaultValue())) continue;
            if (value instanceof Class<?> single) {
                literals.add(single);
            } else {
                literals.addAll(List.of((Class<?>[]) value));
            }
        }
        return literals;
    }

    private static Set<String> typesWithReflectiveConstructor() throws IOException {
        Set<String> registered = new LinkedHashSet<>();
        for (JsonNode entry : reflectionEntries(metadataFiles())) {
            JsonNode type = entry.get("type");
            if (type == null || !type.isTextual()) continue;
            boolean noArgInit = false;
            for (JsonNode method : entry.path("methods")) {
                noArgInit |= Strings.CS.equals("<init>", method.path("name").asText())
                    && method.path("parameterTypes").isEmpty();
            }
            if (noArgInit || entry.path("allDeclaredConstructors").asBoolean(false)) {
                registered.add(type.asText());
            }
        }
        return registered;
    }

    @Test
    void everyDirectReflectionCallSiteIsAudited() throws IOException {
        List<String> offenders = new ArrayList<>();
        Path root = repositoryRoot();
        for (Path module : moduleSourceRoots(root)) {
            try (var paths = Files.walk(module)) {
                for (Path source : paths.filter(Files::isRegularFile)
                        .filter(path -> Strings.CS.endsWith(path.toString(), ".java"))
                        .toList()) {
                    String relative = root.relativize(source).toString().replace('\\', '/');
                    if (AUDITED_DIRECT_REFLECTION_FILES.contains(relative)) {
                        continue;
                    }
                    String stripped = COMMENTS.matcher(Files.readString(source)).replaceAll("");
                    if (DIRECT_REFLECTION_CALL.matcher(stripped).find()) {
                        offenders.add(relative);
                    }
                }
            }
        }
        assertTrue(offenders.isEmpty(), () -> """
            New direct reflection API call sites (Class.forName / Proxy.newProxyInstance / \
            ServiceLoader.load) require native-image metadata review before shipping. Audit \
            their reachability metadata and add to AUDITED_DIRECT_REFLECTION_FILES:

            %s""".formatted(String.join("\n", offenders)));
    }

    private static Class<?> resolveTopLevelClass(Path source, String body) {
        String pkg = Pattern.compile("(?m)^package\\s+([\\w.]+);")
            .matcher(body).results().findFirst()
            .map(match -> match.group(1)).orElse(null);
        if (pkg == null) return null;
        String simple = Strings.CS.removeEnd(source.getFileName().toString(), ".java");
        try {
            return Class.forName(pkg + "." + simple);
        } catch (ClassNotFoundException _) {
            return null;
        }
    }

    private static void collectAnnotatedClasses(
            Class<?> candidate, Set<String> registered, List<String> offenders) {
        if (hasJacksonBindingAnnotation(candidate) && !registered.contains(candidate.getName())) {
            offenders.add(candidate.getName());
        }
        for (Class<?> nested : candidate.getDeclaredClasses()) {
            collectAnnotatedClasses(nested, registered, offenders);
        }
    }

    private static boolean hasJacksonBindingAnnotation(Class<?> type) {
        for (var ann : type.getAnnotations()) {
            if (isBindingAnnotation(ann.annotationType().getName())) return true;
        }
        for (var method : type.getDeclaredMethods()) {
            for (var ann : method.getAnnotations()) {
                if (isBindingAnnotation(ann.annotationType().getName())) return true;
            }
        }
        for (var ctor : type.getDeclaredConstructors()) {
            for (var ann : ctor.getAnnotations()) {
                if (isBindingAnnotation(ann.annotationType().getName())) return true;
            }
        }
        return false;
    }

    private static boolean isBindingAnnotation(String name) {
        return Strings.CS.equalsAny(name,
            "com.fasterxml.jackson.annotation.JsonValue",
            "com.fasterxml.jackson.annotation.JsonCreator",
            "com.fasterxml.jackson.annotation.JsonSubTypes",
            "com.fasterxml.jackson.annotation.JsonTypeInfo",
            "com.fasterxml.jackson.databind.annotation.JsonSerialize",
            "com.fasterxml.jackson.databind.annotation.JsonDeserialize");
    }

    private record DeserializationSite(Path source, int line, String rawType, Class<?> target) {
        String describe() {
            String where = repositoryRoot().relativize(source.toAbsolutePath()) + ":" + line;
            return target == null ? where + " -> " + rawType : target.getName() + " (" + where + ")";
        }
    }

    private static final Pattern DESERIALIZE_CALL = Pattern.compile(
        "\\b(?:readJson|fromJson|readJsonList|treeToValue|readValue|convertValue)\\s*\\([^;]*?,\\s*([A-Za-z_$][\\w.$]*)\\.class\\s*\\)");

    private static List<DeserializationSite> deserializationSites() throws IOException {
        List<DeserializationSite> sites = new ArrayList<>();
        Path root = repositoryRoot();
        for (Path module : moduleSourceRoots(root)) {
            try (var paths = Files.walk(module)) {
                for (Path source : paths.filter(Files::isRegularFile)
                        .filter(path -> Strings.CS.endsWith(path.toString(), ".java"))
                        .toList()) {
                    collectSites(source, sites);
                }
            }
        }
        return sites;
    }

    private static void collectSites(Path source, List<DeserializationSite> sites) throws IOException {
        String body = Files.readString(source);
        Matcher matcher = DESERIALIZE_CALL.matcher(body);
        while (matcher.find()) {
            String raw = matcher.group(1);
            int line = lineNumberAt(body, matcher.start());
            sites.add(new DeserializationSite(source, line, raw, resolveType(source, body, raw)));
        }
    }

    private static int lineNumberAt(String text, int offset) {
        int line = 1;
        for (int i = 0; i < offset; i++) {
            if (text.charAt(i) == '\n') line++;
        }
        return line;
    }

    private static Class<?> resolveType(Path source, String body, String raw) {
        try {
            if (Strings.CS.contains(raw, ".")) {
                try {
                    return Class.forName(raw);
                } catch (ClassNotFoundException _) {
                    // Could be Outer.Inner imported or in the same package.
                }
            }
            if (Strings.CS.equals("Object", raw)) {
                return Object.class;
            }
            String pkg = Pattern.compile("(?m)^package\\s+([\\w.]+);")
                .matcher(body).results().findFirst()
                .map(match -> match.group(1)).orElse(null);
            String fileClass = Strings.CS.removeEnd(source.getFileName().toString(), ".java");
            if (pkg != null) {
                // Nested type declared inside the current source file (e.g. CatalogDocument inside CustomModelJsonStore).
                try {
                    return Class.forName(pkg + "." + fileClass + "$" + raw.replace('.', '$'));
                } catch (ClassNotFoundException _) {
                    // Fall through to same-package lookup.
                }
                try {
                    return Class.forName(pkg + "." + raw.replace('.', '$'));
                } catch (ClassNotFoundException _) {
                    // Fall through to the import scan.
                }
            }
            String head = Strings.CS.contains(raw, ".") ? raw.substring(0, raw.indexOf('.')) : raw;
            String tail = Strings.CS.contains(raw, ".") ? "$" + raw.substring(raw.indexOf('.') + 1).replace('.', '$') : "";
            var importPattern = Pattern.compile(
                "(?m)^import\\s+(?:static\\s+)?[\\w.]*\\b" + Pattern.quote(head) + ";");
            var imported = importPattern.matcher(body).results().findFirst();
            if (imported.isPresent()) {
                String fqn = imported.get().group().replaceFirst("^import\\s+(?:static\\s+)?", "")
                    .replace(";", "").trim();
                return Class.forName(fqn + tail);
            }
            return null;
        } catch (ClassNotFoundException _) {
            return null;
        }
    }

    private static List<Path> moduleSourceRoots(Path root) throws IOException {
        List<Path> roots = new ArrayList<>();
        try (var modules = Files.list(root)) {
            for (Path module : modules.filter(Files::isDirectory).toList()) {
                Path sources = module.resolve("src/main/java");
                if (Files.isDirectory(sources)) roots.add(sources);
            }
        }
        return roots;
    }

    private static Set<String> typesWithBlanketReflectionAccess() throws IOException {
        return typesWithBlanketReflectionAccess(metadataFiles());
    }

    private static Set<String> typesWithBlanketReflectionAccess(List<Path> files) throws IOException {
        Set<String> registered = new LinkedHashSet<>();
        for (JsonNode entry : reflectionEntries(files)) {
            JsonNode type = entry.get("type");
            if (type != null && type.isTextual()
                && entry.path("allDeclaredConstructors").asBoolean(false)
                && entry.path("allPublicMethods").asBoolean(false)) {
                registered.add(type.asText());
            }
        }
        return registered;
    }

    private static Set<String> registeredTypeNames() throws IOException {
        Set<String> registered = new LinkedHashSet<>();
        for (JsonNode entry : reflectionEntries(metadataFiles())) {
            JsonNode type = entry.get("type");
            if (type != null && type.isTextual()) {
                registered.add(type.asText());
            }
        }
        return registered;
    }

    private static List<Path> metadataFiles() {
        Path root = repositoryRoot();
        List<Path> files = new ArrayList<>();
        files.add(root.resolve(METADATA_PATH));
        Path generated = root.resolve(GENERATED_OWNED_METADATA_PATH);
        if (Files.isRegularFile(generated)) {
            files.add(generated);
        }
        return files;
    }

    private static List<JsonNode> reflectionEntries(List<Path> files) throws IOException {
        ObjectMapper mapper = new ObjectMapper();
        List<JsonNode> entries = new ArrayList<>();
        for (Path file : files) {
            try (var reader = Files.newBufferedReader(file)) {
                JsonNode root = mapper.readTree(reader);
                for (JsonNode entry : root.path("reflection")) {
                    entries.add(entry);
                }
            }
        }
        return entries;
    }

    private record Closure(Set<Class<?>> types, Set<Class<?>> elements) {
        static Closure empty() {
            return new Closure(new LinkedHashSet<>(), new LinkedHashSet<>());
        }

        /**
 * The same closure narrowed to our own types; JDK and third-party leaves are theirs to register.
 */
        Closure owned() {
            return new Closure(owned(types), owned(elements));
        }

        private static Set<Class<?>> owned(Set<Class<?>> all) {
            Set<Class<?>> kept = new LinkedHashSet<>();
            for (Class<?> type : all) {
                if (Strings.CS.startsWith(type.getName(), "com.claudecode.")) {
                    kept.add(type);
                }
            }
            return kept;
        }
    }

    private static Closure jacksonClosure() {
        Closure closure = Closure.empty();
        for (String root : ROOTS) {
            try {
                visit(Class.forName(root), closure);
            } catch (ClassNotFoundException e) {
                throw new IllegalStateException("closure root not on the test classpath: " + root, e);
            }
        }
        return closure.owned();
    }

    private static void visit(Class<?> type, Closure closure) {
        if (type == null || type.isPrimitive() || !closure.types().add(type)) {
            return;
        }
        String name = type.getName();
        // Recurse through our own types and through collection/map element types;
        // anything else (JDK leaves, third-party) contributes no further members.
        if (!Strings.CS.startsWithAny(name, "com.claudecode.", "java.util.")) {
            return;
        }
        JsonSubTypes subTypes = type.getAnnotation(JsonSubTypes.class);
        if (subTypes != null) {
            for (JsonSubTypes.Type subType : subTypes.value()) {
                visit(subType.value(), closure);
            }
        }
        JsonSerialize serialize = type.getAnnotation(JsonSerialize.class);
        if (serialize != null && serialize.using() != JsonSerializer.None.class) {
            visit(serialize.using(), closure);
        }
        JsonDeserialize deserialize = type.getAnnotation(JsonDeserialize.class);
        if (deserialize != null && deserialize.using() != JsonDeserializer.None.class) {
            visit(deserialize.using(), closure);
        }
        Class<?>[] permitted = type.getPermittedSubclasses();
        if (permitted != null) {
            for (Class<?> subclass : permitted) {
                visit(subclass, closure);
            }
        }
        if (type.isRecord()) {
            for (RecordComponent component : type.getRecordComponents()) {
                if (!isIgnored(type, component)) {
                    visitType(component.getGenericType(), closure);
                }
            }
        } else {
            for (Field field : type.getDeclaredFields()) {
                if (!Modifier.isStatic(field.getModifiers())
                    && field.getAnnotation(JsonIgnore.class) == null) {
                    visitType(field.getGenericType(), closure);
                }
            }
        }
    }

    private static void visitType(Type type, Closure closure) {
        switch (type) {
            case Class<?> raw when raw.isArray() -> {
                recordElement(raw.getComponentType(), closure);
                visitType(raw.getComponentType(), closure);
            }
            case Class<?> raw -> visit(raw, closure);
            case ParameterizedType parameterized -> {
                visitType(parameterized.getRawType(), closure);
                boolean container = parameterized.getRawType() instanceof Class<?> raw
                    && (Collection.class.isAssignableFrom(raw) || Map.class.isAssignableFrom(raw));
                for (Type argument : parameterized.getActualTypeArguments()) {
                    if (container) {
                        recordElement(argument, closure);
                    }
                    visitType(argument, closure);
                }
            }
            case WildcardType wildcard -> {
                for (Type bound : wildcard.getUpperBounds()) {
                    visitType(bound, closure);
                }
            }
            default -> { /* type variables carry no additional binding target */ }
        }
    }

    private static void recordElement(Type type, Closure closure) {
        switch (type) {
            case Class<?> raw when !raw.isPrimitive() -> closure.elements().add(raw);
            case ParameterizedType parameterized -> recordElement(parameterized.getRawType(), closure);
            case WildcardType wildcard -> {
                for (Type bound : wildcard.getUpperBounds()) {
                    recordElement(bound, closure);
                }
            }
            default -> { /* primitives and type variables need no array class */ }
        }
    }

    private static boolean isIgnored(Class<?> owner, RecordComponent component) {
        if (component.getAnnotation(JsonIgnore.class) != null) {
            return true;
        }
        if (component.getAccessor() != null
            && component.getAccessor().getAnnotation(JsonIgnore.class) != null) {
            return true;
        }
        try {
            return owner.getDeclaredField(component.getName()).getAnnotation(JsonIgnore.class) != null;
        } catch (NoSuchFieldException _) {
            return false;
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
        throw new IllegalStateException(
            "cannot locate repository root from " + Path.of("").toAbsolutePath());
    }
}
