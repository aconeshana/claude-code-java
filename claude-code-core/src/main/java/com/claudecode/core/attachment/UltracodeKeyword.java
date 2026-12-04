package com.claudecode.core.attachment;

import static com.claudecode.core.text.StringUtils.isWordChar;

import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Detects a bare {@code ultracode} mention in a prompt — the keyword that opts a single turn
 * into multi-agent orchestration.
 */
public final class UltracodeKeyword {

    private UltracodeKeyword() {}

    private static final String KEYWORD = "ultracode";

    private static final Pattern WORD =
        Pattern.compile("\\b" + KEYWORD + "\\b", Pattern.CASE_INSENSITIVE);

    private static final Map<Character, Character> PAIRS = Map.of(
        '`', '`', '"', '"', '\'', '\'', '<', '>', '{', '}', '[', ']', '(', ')');

    /**
     * Whether {@code input} asks for orchestration by naming the keyword outside of any quoted
     * or bracketed span. Slash-command input never counts — {@code /effort ultracode} sets the
     * effort level and must not also fire the per-turn trigger.
     */
    public static boolean mentionedIn(String input) {
        if (StringUtils.isBlank(input)) return false;
        if (!Strings.CI.contains(input, KEYWORD)) return false;
        if (Strings.CS.startsWith(input, "/")) return false;

        List<int[]> quoted = quotedSpans(input);
        Matcher matcher = WORD.matcher(input);
        while (matcher.find()) {
            if (!isInside(quoted, matcher.start())) return true;
        }
        return false;
    }

    private static List<int[]> quotedSpans(String text) {
        List<int[]> spans = new ArrayList<>();
        char open = 0;
        int start = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '\n') {
                // Abandon an unterminated opener at the line break instead of letting it run on.
                open = 0;
                continue;
            }
            if (open != 0) {
                // A second "[" restarts the span, so "[[link]]" closes at the inner bracket.
                if (open == '[' && c == '[') {
                    start = i;
                    continue;
                }
                if (c != PAIRS.get(open)) continue;
                // An apostrophe followed by a letter is a contraction, not a closing quote.
                if (open == '\'' && isWordCharAt(text, i + 1)) continue;
                spans.add(new int[] {start, i + 1});
                open = 0;
            } else if (opens(text, i, c)) {
                open = c;
                start = i;
            }
        }
        return spans;
    }

    private static boolean opens(String text, int index, char c) {
        if (c == '<') return tagEnd(text, index) >= 0;
        // Only treat an apostrophe as an opening quote when it does not follow a word.
        if (c == '\'') return !isWordCharAt(text, index - 1);
        return PAIRS.containsKey(c);
    }

    private static final int MAX_TAG_SPAN = 48;

    private static int tagEnd(String text, int index) {
        int i = index + 1;
        if (i < text.length() && text.charAt(i) == '/') i++;
        if (i >= text.length() || !isNameStart(text.charAt(i))) return -1;
        do {
            i++;
        } while (i < text.length() && isNameChar(text.charAt(i)));
        if (i >= text.length()) return -1;
        char after = text.charAt(i);
        if (after != '>' && after != '/' && after != ' ' && after != '\t') return -1;
        int limit = Math.min(text.length(), index + MAX_TAG_SPAN);
        boolean quoted = false;
        boolean inWord = false;
        int words = 0;
        for (int j = i; j < limit; j++) {
            char c = text.charAt(j);
            if (c == '"' || c == '\'') quoted = !quoted;
            if (quoted) continue;
            if (c == '\n' || c == '<') return -1;
            if (c == ',' || c == ';' || c == '?' || c == '!') return -1;
            if (c == '>') return j;
            if (c == ' ' || c == '\t') {
                inWord = false;
                continue;
            }
            if (c == '=') {
                // An "=" binds the preceding word to its value, so the pair counts once.
                inWord = false;
                words--;
                continue;
            }
            if (!inWord) {
                inWord = true;
                if (++words > 1) return -1;
            }
        }
        return -1;
    }

    private static boolean isNameStart(char c) {
        return Character.isLetter(c) || c == '_' || c == ':';
    }

    private static boolean isNameChar(char c) {
        return Character.isLetterOrDigit(c) || c == '-' || c == '_' || c == ':' || c == '.';
    }

    private static boolean isWordCharAt(String text, int index) {
        return index >= 0 && index < text.length() && isWordChar(text.charAt(index));
    }

    private static boolean isInside(List<int[]> spans, int index) {
        for (int[] span : spans) {
            if (index >= span[0] && index < span[1]) return true;
        }
        return false;
    }
}
