package com.claudecode.commands.prompt;

import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Parses and expands shell interpolation embedded in markdown prompt text. */
public final class PromptShellExecution {

    private static final Pattern BLOCK_PATTERN =
        Pattern.compile("```!\\s*\\n?([\\s\\S]*?)\\n?```");
    private static final Pattern INLINE_PATTERN = Pattern.compile("!`([^`]+)`");

    private PromptShellExecution() {}

    @FunctionalInterface
    public interface Runner {
        String run(String command, String originalPattern);
    }

    public static boolean containsShellPattern(String text) {
        if (StringUtils.isEmpty(text)) return false;
        return BLOCK_PATTERN.matcher(text).find() || !inlineMatches(text, List.of()).isEmpty();
    }

    public static String expand(String text, Runner runner) {
        if (StringUtils.isEmpty(text)) return text == null ? "" : text;
        List<ShellMatch> blocks = new ArrayList<>();
        Matcher blockMatcher = BLOCK_PATTERN.matcher(text);
        while (blockMatcher.find()) {
            blocks.add(new ShellMatch(
                blockMatcher.start(), blockMatcher.end(),
                blockMatcher.group(), blockMatcher.group(1)));
        }
        List<ShellMatch> matches = new ArrayList<>(blocks);
        matches.addAll(inlineMatches(text, blocks));
        matches.sort(Comparator.comparingInt(ShellMatch::start));

        StringBuilder out = new StringBuilder(text.length());
        int cursor = 0;
        for (ShellMatch match : matches) {
            String command = match.command() == null ? "" : match.command().trim();
            if (command.isEmpty()) continue;
            String output = runner.run(command, match.pattern());
            out.append(text, cursor, match.start());
            if (output != null) out.append(output);
            cursor = match.end();
        }
        out.append(text, cursor, text.length());
        return out.toString();
    }

    private static List<ShellMatch> inlineMatches(String text, List<ShellMatch> blocks) {
        if (text == null || !Strings.CS.contains(text, "!`")) return List.of();
        List<ShellMatch> matches = new ArrayList<>();
        Matcher inline = INLINE_PATTERN.matcher(text);
        while (inline.find()) {
            int start = inline.start();
            int end = inline.end();
            if ((start == 0 || Character.isWhitespace(text.charAt(start - 1)))
                    && !overlaps(start, end, blocks)) {
                matches.add(new ShellMatch(start, end, inline.group(), inline.group(1)));
            }
        }
        return matches;
    }

    private static boolean overlaps(int start, int end, List<ShellMatch> blocks) {
        for (ShellMatch block : blocks) {
            if (start < block.end() && end > block.start()) return true;
        }
        return false;
    }

    private record ShellMatch(int start, int end, String pattern, String command) {}
}
