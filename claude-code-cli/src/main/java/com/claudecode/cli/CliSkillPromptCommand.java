package com.claudecode.cli;

import com.claudecode.commands.Command;
import com.claudecode.commands.CommandContext;
import com.claudecode.commands.CommandResult;
import com.claudecode.commands.metadata.CommandMetadata;
import com.claudecode.commands.metadata.CommandMetadataEncoder;
import com.claudecode.commands.permissions.PermissionCommandPort;
import com.claudecode.commands.prompt.PromptInvocation;
import com.claudecode.commands.prompt.PromptShellExecution;
import com.claudecode.commands.prompt.PromptShellExecutor;
import com.claudecode.core.message.MessageContent;
import com.claudecode.core.message.TextBlock;
import com.claudecode.core.prompt.ArgumentSubstitutor;
import com.claudecode.core.serialization.JsonUtils;
import com.claudecode.core.util.FrontmatterParser;
import com.claudecode.services.hooks.HooksSettings;
import com.claudecode.tools.skills.BundledSkillPromptRenderer;
import com.claudecode.tools.skills.Skill;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;

/** CommandRegistry projection of one user-invocable skill. */
final class CliSkillPromptCommand implements Command {

    private static final long MAX_SKILL_FILE_BYTES = 1_000_000L;
    private static final long MAX_TOTAL_AT_MENTION_BYTES = 1_000_000L;
    private static final Pattern AT_MENTION_PATTERN = Pattern.compile("(?<![\\w.])@([\\w./~-]+)");

    private final Skill skill;
    private final Path cwd;
    private final CommandMetadata metadata;

    CliSkillPromptCommand(Skill skill, Path cwd) {
        this(skill, cwd, skill.aliases());
    }

    CliSkillPromptCommand(Skill skill, Path cwd, List<String> sanitizedAliases) {
        this.skill = skill;
        this.cwd = cwd;
        String description = StringUtils.defaultString(skill.commandDescription());
        this.metadata = new CommandMetadata(
            skill.name().trim(), description, sanitizedAliases == null ? List.of() : sanitizedAliases);
    }

    @Override public CommandMetadata metadata() { return metadata; }

    @Override public String argumentHint() { return skill.argumentHint(); }

    @Override public String menuDescription() {
        return StringUtils.defaultString(skill.menuDescription());
    }

    @Override public List<String> argumentNames() { return skill.argumentNames(); }

    @Override public boolean supportsNonInteractive() { return true; }

    @Override public boolean isHidden() { return !skill.userInvocable(); }

    @Override public boolean isSkill() { return true; }

    @Override public String sourceLabel() {
        return skill.source() == null ? null : skill.source().name().toLowerCase(Locale.ROOT);
    }

    @Override
    public boolean isLongRunning() {
        return isDiskBackedSkill()
            && skill.content() != null
            && PromptShellExecution.containsShellPattern(skill.content());
    }

    @Override
    public CommandResult execute(CommandContext context, String args) {
        String rawArgs = args == null ? "" : args;
        LoadedSkill fresh = loadFreshSkill();
        String source = skill.source() == null
            ? "unknown" : skill.source().name().toLowerCase(Locale.ROOT);
        Path skillRoot = skillRoot(skill);
        Path liveCwd = resolveLiveCwd(context);

        String prompt;
        if (skill.source() == Skill.SkillSource.BUNDLED
                && BundledSkillPromptRenderer.handles(skill.name())) {
            // Bundled skills never run shell interpolation or @mention file inlining.
            prompt = BundledSkillPromptRenderer.render(
                skill.name(), fresh.content(), rawArgs.isEmpty() ? null : rawArgs, liveCwd);
        } else {
            RenderedPrompt rendered = renderTemplate(fresh, rawArgs, skillRoot, liveCwd, context);
            if (rendered.error() != null) {
                return rendered.error();
            }
            prompt = rendered.text();
        }

        HooksSettings hooks = parseHooks(fresh.frontmatter());
        PromptInvocation invocation = PromptInvocation.builder(List.of(new TextBlock(prompt)))
            .allowedTools(fresh.allowedTools())
            .model(fresh.model())
            .effort(fresh.effort())
            .disableModelInvocation(fresh.disableModelInvocation())
            .hooks(hooks.isEmpty() ? null : hooks)
            .source(source)
            .loadedFrom(source)
            .userFacingName(metadata.name())
            .hasUserSpecifiedDescription(true)
            .contentLength(prompt.length())
            .context(fresh.context())
            .skillRoot(skillRoot != null
                ? skillRoot
                : (isDiskBackedSkill() && skill.sourceFile() != null
                    ? skill.sourceFile().getParent() : null))
            .precedingUserMessages(List.of(MessageContent.ofText(
                CommandMetadataEncoder.encodeSlashCommandLoading(
                    metadata.name(), rawArgs.isEmpty() ? null : rawArgs))))
            .build();
        return CommandResult.forPrompt(invocation);
    }

    private RenderedPrompt renderTemplate(
            LoadedSkill fresh, String rawArgs, Path skillRoot, Path liveCwd,
            CommandContext context) {
        String template = StringUtils.defaultString(fresh.content());
        String tokenPrefix = "\u0000SKILL_SPAN_" + UUID.randomUUID() + "_";
        Map<String, String> protectedSpans = new LinkedHashMap<>();

        // 1. Expand only template-authored shell expressions before any @mention or argument
        //    substitution, isolating their outputs behind unpredictable sentinels so outputs,
        //    inlined files, paths, and user arguments can never trigger secondary expansion.
        if (isDiskBackedSkill() && PromptShellExecution.containsShellPattern(template)) {
            PromptShellExecutor executor = context == null
                ? null : context.session().promptShellExecutor();
            if (executor == null) {
                return RenderedPrompt.failure(CommandResult.error(
                    "Shell command execution is unavailable for /" + metadata.name()));
            }
            try {
                String shell = FrontmatterParser.parseShellFrontmatter(
                    fresh.frontmatter().get("shell"));
                template = PromptShellExecution.expand(template, (_, original) -> {
                    String out = executor.execute(
                        original, "/" + metadata.name(), fresh.allowedTools(), shell);
                    return stash(protectedSpans, tokenPrefix, out == null ? "" : out);
                });
            } catch (RuntimeException e) {
                String message = e.getMessage();
                return RenderedPrompt.failure(CommandResult.error(StringUtils.isBlank(message)
                    ? "Error while expanding shell command in /" + metadata.name() : message));
            }
        }

        // 2. Resolve only template-authored @mentions (user-typed @mentions are handled by
        //    AtMentionedFilesProvider), strictly contained within skillRoot or liveCwd.
        if (isDiskBackedSkill()) {
            template = resolveAtMentions(
                template, skillRoot, liveCwd, context, protectedSpans, tokenPrefix);
        }

        // 3. Stash ${CLAUDE_SKILL_DIR} and ${CLAUDE_SESSION_ID} before $ARGUMENTS so neither
        //    user arguments nor paths/session IDs can expand each other.
        String formattedRoot = null;
        if (skillRoot != null) {
            formattedRoot = File.separatorChar == '\\'
                ? skillRoot.toString().replace('\\', '/') : skillRoot.toString();
            if (Strings.CS.contains(template, "${CLAUDE_SKILL_DIR}")) {
                template = template.replace(
                    "${CLAUDE_SKILL_DIR}", stash(protectedSpans, tokenPrefix, formattedRoot));
            }
        }
        String sessionId = context != null && context.session().currentSessionId() != null
            ? context.session().currentSessionId().get() : null;
        if (sessionId != null && Strings.CS.contains(template, "${CLAUDE_SESSION_ID}")) {
            template = template.replace(
                "${CLAUDE_SESSION_ID}", stash(protectedSpans, tokenPrefix, sessionId));
        }

        // 4. Substitute user arguments, then restore protected spans and prepend Base directory.
        String expanded = ArgumentSubstitutor.substitute(
            template, rawArgs.isEmpty() ? null : rawArgs, fresh.argumentNames(), true);
        for (Map.Entry<String, String> entry : protectedSpans.entrySet()) {
            expanded = expanded.replace(entry.getKey(), entry.getValue());
        }
        if (formattedRoot != null) {
            expanded = "Base directory for this skill: " + formattedRoot + "\n\n" + expanded;
        }
        return RenderedPrompt.ok(expanded);
    }

    private static boolean isDiskBackedSource(Skill.SkillSource source) {
        if (source == null) return false;
        return switch (source) {
            case MANAGED, USER, PROJECT, PLUGIN -> true;
            case BUILTIN, BUNDLED, MCP -> false;
        };
    }

    private boolean isDiskBackedSkill() {
        return isDiskBackedSource(skill.source());
    }

    private Path resolveLiveCwd(CommandContext context) {
        String live = context == null ? null : context.session().workingDirectory();
        if (!StringUtils.isBlank(live)) {
            try {
                return Path.of(live);
            } catch (InvalidPathException _) {
                // Fall back to sync-time cwd.
            }
        }
        return cwd != null ? cwd : Path.of(System.getProperty("user.dir", "."));
    }

    private LoadedSkill loadFreshSkill() {
        Map<String, Object> fallbackFm = skill.frontmatter() == null
            ? Map.of() : skill.frontmatter();
        Path file = skill.sourceFile();
        if (!isDiskBackedSkill() || file == null || !Files.isRegularFile(file)) {
            return new LoadedSkill(skill.content(), skill.allowedTools(), skill.model(),
                skill.effort(), skill.context(), skill.argumentNames(),
                skill.disableModelInvocation(), fallbackFm);
        }
        try {
            if (Files.size(file) > MAX_SKILL_FILE_BYTES) {
                return new LoadedSkill(skill.content(), skill.allowedTools(), skill.model(),
                    skill.effort(), skill.context(), skill.argumentNames(),
                    skill.disableModelInvocation(), fallbackFm);
            }
            FrontmatterParser.ParseResult parsed =
                FrontmatterParser.shared().parse(Files.readString(file, StandardCharsets.UTF_8));
            Map<String, Object> fm = parsed.metadata();
            Object rawArgNames = fm.containsKey("argNames")
                ? fm.get("argNames") : fm.get("arguments");
            List<String> argNames = rawArgNames != null
                ? ArgumentSubstitutor.parseArgumentNames(rawArgNames) : List.of();
            boolean disabled = FrontmatterParser.parseBooleanFrontmatter(
                    fm.get("disableModelInvocation"))
                || FrontmatterParser.parseBooleanFrontmatter(fm.get("disable-model-invocation"));
            return new LoadedSkill(parsed.body(), parsed.allowedTools(), parsed.model(),
                parsed.effort(), parsed.context(), argNames, disabled, fm);
        } catch (IOException | RuntimeException _) {
            return new LoadedSkill(skill.content(), skill.allowedTools(), skill.model(),
                skill.effort(), skill.context(), skill.argumentNames(),
                skill.disableModelInvocation(), fallbackFm);
        }
    }

    private static String resolveAtMentions(
            String content, Path skillRoot, Path liveCwd, CommandContext context,
            Map<String, String> protectedSpans, String tokenPrefix) {
        if (content == null || !Strings.CS.contains(content, "@")) return content;
        Path realSkillRoot = canonicalOrNull(skillRoot);
        Path realCwd = canonicalOrNull(liveCwd);
        PermissionCommandPort permissions = context == null
            ? null : context.application().permissions();
        long remainingBytes = MAX_TOTAL_AT_MENTION_BYTES;

        Matcher matcher = AT_MENTION_PATTERN.matcher(content);
        StringBuilder out = new StringBuilder();
        while (matcher.find()) {
            String ref = matcher.group(1);
            ResolvedAtFile resolved = resolveContainedAtPath(
                ref, skillRoot, realSkillRoot, realCwd, liveCwd);
            if (resolved != null && !isReadDenied(permissions, resolved)) {
                try {
                    long size = Files.size(resolved.real());
                    if (size <= MAX_SKILL_FILE_BYTES && size <= remainingBytes) {
                        String fileContent = Files.readString(resolved.real(), StandardCharsets.UTF_8);
                        remainingBytes -= size;
                        String inlined = "\n<file path=\"" + ref + "\">\n"
                            + fileContent + "\n</file>\n";
                        String token = stash(protectedSpans, tokenPrefix, inlined);
                        matcher.appendReplacement(out, Matcher.quoteReplacement(token));
                        continue;
                    }
                } catch (IOException | RuntimeException _) {
                    // Leave unreadable references intact.
                }
            }
            matcher.appendReplacement(out, Matcher.quoteReplacement(matcher.group()));
        }
        matcher.appendTail(out);
        return out.toString();
    }

    private static boolean isReadDenied(PermissionCommandPort permissions, ResolvedAtFile resolved) {
        if (permissions == null) return false;
        for (Path candidate : resolved.checkPaths()) {
            if (permissions.isFileReadDenied(candidate)) return true;
        }
        return false;
    }

    private static ResolvedAtFile resolveContainedAtPath(
            String ref, Path skillRoot, Path realSkillRoot, Path realCwd, Path liveCwd) {
        if (StringUtils.isBlank(ref)
                || Strings.CS.startsWith(ref, "~/")
                || Strings.CS.startsWith(ref, "/")) {
            return null;
        }
        ResolvedAtFile inSkill = resolveUnderRoot(realSkillRoot, ref, skillRoot);
        if (inSkill != null) return inSkill;
        return resolveUnderRoot(realCwd, ref, liveCwd);
    }

    private static ResolvedAtFile resolveUnderRoot(Path realRoot, String ref, Path logicalRoot) {
        if (realRoot == null) return null;
        try {
            if (Path.of(ref).isAbsolute()) return null;
            Path candidate = realRoot.resolve(ref).normalize();
            if (!Files.isRegularFile(candidate)) return null;
            Path realCandidate = candidate.toRealPath();
            if (!realCandidate.startsWith(realRoot)) return null;
            Set<Path> checkPaths = new LinkedHashSet<>();
            checkPaths.add(realCandidate);
            checkPaths.add(candidate);
            if (logicalRoot != null) {
                Path normalizedRoot = logicalRoot.toAbsolutePath().normalize();
                checkPaths.add(normalizedRoot.resolve(ref).normalize());
                checkPaths.add(
                    normalizedRoot.resolve(realRoot.relativize(realCandidate)).normalize());
            }
            return new ResolvedAtFile(realCandidate, List.copyOf(checkPaths));
        } catch (IOException | SecurityException | InvalidPathException _) {
            return null;
        }
    }

    private static Path canonicalOrNull(Path path) {
        if (path == null) return null;
        try {
            return path.toRealPath();
        } catch (IOException | SecurityException _) {
            return null;
        }
    }

    private static String stash(Map<String, String> spans, String prefix, String value) {
        String token = prefix + spans.size() + "\u0000";
        spans.put(token, value);
        return token;
    }

    private static HooksSettings parseHooks(Map<String, Object> frontmatter) {
        if (frontmatter == null) return HooksSettings.EMPTY;
        Object raw = frontmatter.get("hooks");
        if (raw == null) return HooksSettings.EMPTY;
        try {
            if (raw instanceof String yaml) {
                return HooksSettings.fromYaml(yaml);
            }
            return HooksSettings.fromJson(JsonUtils.getMapper().valueToTree(raw));
        } catch (RuntimeException _) {
            return HooksSettings.EMPTY;
        }
    }

    private static Path skillRoot(Skill skill) {
        if (!isDiskBackedSource(skill.source())) return null;
        Path source = skill.sourceFile();
        if (source == null || source.getFileName() == null
                || !Strings.CI.equals("SKILL.md", source.getFileName().toString())) {
            return null;
        }
        Path parent = source.getParent();
        return parent == null ? null : parent.toAbsolutePath().normalize();
    }

    private record ResolvedAtFile(Path real, List<Path> checkPaths) {}

    private record RenderedPrompt(String text, CommandResult error) {
        private static RenderedPrompt ok(String text) {
            return new RenderedPrompt(text, null);
        }

        private static RenderedPrompt failure(CommandResult error) {
            return new RenderedPrompt(null, error);
        }
    }

    private record LoadedSkill(
        String content,
        List<String> allowedTools,
        String model,
        String effort,
        String context,
        List<String> argumentNames,
        boolean disableModelInvocation,
        Map<String, Object> frontmatter
    ) {}
}
