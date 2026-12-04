package com.claudecode.ui.lanterna.transcript;

import com.claudecode.core.text.FormatUtils;
import com.claudecode.tools.bash.BashTool;
import com.claudecode.tools.powershell.PowerShellTool;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;

/**
 * Decides whether one shell tool call folds into the collapsed read/search group, and formats the
 * {@code ⎿} hint row that describes it.
 */
final class CollapsedShellCommand {

    private static final int MAX_PARSED_LENGTH = 10_000;

    private static final int HINT_MAX_CHARS = 300;

    private CollapsedShellCommand() {}

    /** 236's {@code gpe}: the two tools whose input is a shell command. */
    static boolean isShellTool(String toolName) {
        return Strings.CS.equals("Bash", toolName) || Strings.CS.equals("PowerShell", toolName);
    }

    /**
     * 236's {@code isSearchOrReadCommand} result. A command that satisfies none of the three still
     * folds into the group — as a shell command rather than as a read, search, or list.
     */
    record Kind(boolean search, boolean read, boolean list) {
        static final Kind NONE = new Kind(false, false, false);

        boolean readSearchLike() {
            return search || read || list;
        }
    }

    static Kind classify(String toolName, String command) {
        if (StringUtils.isBlank(command)) return Kind.NONE;
        if (Strings.CS.equals("PowerShell", toolName)) {
            // PowerShell has no list category, so its list-like cmdlets report as search + read.
            PowerShellTool.SearchReadClassification ps =
                PowerShellTool.classifySearchOrReadCommand(command);
            return new Kind(ps.isSearch(), ps.isRead(), false);
        }
        // Past V4e, 236 skips the parse and judges the command as a single unsegmented unit, which
        // is its head word — so hand the segmenter only that word rather than the whole string.
        String subject = command.length() > MAX_PARSED_LENGTH
            ? headToken(command) : stripFullLineComments(command);
        if (StringUtils.isBlank(subject)) return Kind.NONE;
        BashTool.SearchReadClassification bash = BashTool.classifySearchOrReadCommand(subject);
        return new Kind(bash.isSearch(), bash.isRead(), bash.isList());
    }

    private static String stripFullLineComments(String command) {
        if (command.indexOf('\n') < 0) return command;
        StringBuilder kept = new StringBuilder();
        for (String line : command.split("\n", -1)) {
            if (Strings.CS.startsWith(line.strip(), "#")) continue;
            if (!kept.isEmpty()) kept.append('\n');
            kept.append(line);
        }
        return kept.toString();
    }

    /**
     * 236's {@code koi(f) !== undefined ? XDa(koi(f)) : KDa(f)} — the hint the {@code isBash}
     * branch stores, or {@code null} when the command is blank.
     */
    static String displayHint(String command) {
        if (StringUtils.isBlank(command)) return null;
        String title = commentTitle(command);
        return truncateHint(title != null ? title : shellPreview(command));
    }

    /**
     * 236's {@code KDa} — the hint the {@code isList} and read branches store for a shell command.
     * Unlike {@link #displayHint} they do not consult {@code koi}, so a comment-only {@code ls}
     * still shows its {@code "$ "} form.
     */
    static String preview(String command) {
        return StringUtils.isBlank(command) ? null : truncateHint(shellPreview(command));
    }

    private static String shellPreview(String command) {
        StringBuilder preview = new StringBuilder("$ ");
        boolean first = true;
        for (String line : command.split("\n", -1)) {
            String flattened = FormatUtils.flattenToSingleLine(line);
            if (flattened.isEmpty()) continue;
            if (!first) preview.append('\n');
            preview.append(flattened);
            first = false;
        }
        return preview.toString();
    }

    private static String commentTitle(String command) {
        int newline = command.indexOf('\n');
        String head = (newline < 0 ? command : command.substring(0, newline)).strip();
        if (!Strings.CS.startsWith(head, "#") || Strings.CS.startsWith(head, "#!")) return null;
        if (newline >= 0 && hasNonCommentLine(command.substring(newline + 1))) return null;
        String title = head.replaceFirst("^#+\\s*", "");
        return title.isEmpty() || hasControlCharacter(title) ? null : title;
    }

    private static boolean hasNonCommentLine(String rest) {
        for (String line : rest.split("\n", -1)) {
            String trimmed = line.strip();
            if (trimmed.isEmpty() || Strings.CS.startsWith(trimmed, "#")) continue;
            return true;
        }
        return false;
    }

    private static boolean hasControlCharacter(String value) {
        return value.chars().anyMatch(ch -> ch < 32 || (ch >= 127 && ch <= 159));
    }

    private static String truncateHint(String hint) {
        return hint.length() <= HINT_MAX_CHARS
            ? hint : hint.substring(0, HINT_MAX_CHARS - 1) + "…";
    }

    private static String headToken(String segment) {
        String trimmed = segment.strip();
        if (trimmed.isEmpty()) return "";
        int end = 0;
        while (end < trimmed.length() && !Character.isWhitespace(trimmed.charAt(end))) end++;
        return trimmed.substring(0, end);
    }
}
