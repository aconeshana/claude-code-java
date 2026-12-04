package com.claudecode.permissions;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;

/** Resolves the command word that a Bash "don't ask again" rule is written for. */
final class BashCommandPrefix {

    private static final Pattern ASSIGNMENT = Pattern.compile("^[A-Za-z_][A-Za-z0-9_]*\\+?=");

    private static final Pattern COMMAND_WORD =
        Pattern.compile("^[A-Za-z0-9_./][A-Za-z0-9_./+@-]*$");

    private static final Set<String> CONTROL_KEYWORDS = Set.of(
        "for", "while", "until", "select", "case", "esac", "if", "then", "elif", "else",
        "fi", "do", "done", "function", "in", "coproc", "time", "{", "}", "!", "[[");

    private static final Pattern SEGMENT_SEPARATOR = Pattern.compile("&&|\\|\\||[;|&]");

    private BashCommandPrefix() {}

    /**
     * The resolved command word, plus whether it is the entire command. A command that is
     * nothing but its own word gets an exact rule; anything with arguments gets a prefix.
     */
    record Resolved(String word, boolean wholeCommand) {}

    static Optional<Resolved> resolve(String command) {
        if (StringUtils.isBlank(command)) return Optional.empty();
        // Substitution decides at run time what actually executes, so a rule keyed on the
        // literal text would be allowing something nobody can read off the dialog.
        if (Strings.CS.containsAny(command, "$(", "${", "`")) return Optional.empty();
        // A newline means a script, not a command list, and the word that matters may sit
        // inside a block this class cannot see into.
        if (command.indexOf('\n') >= 0 || command.indexOf('\r') >= 0) return Optional.empty();

        String stripped = stripRedirections(command);
        if (stripped.isEmpty()) return Optional.empty();

        String segment = SEGMENT_SEPARATOR.split(stripped, 2)[0].strip();
        if (segment.isEmpty()) return Optional.empty();

        List<String> words = List.of(segment.split("\\s+"));
        String word = null;
        for (String candidate : words) {
            if (ASSIGNMENT.matcher(candidate).find()) continue;
            word = candidate;
            break;
        }
        if (word == null) return Optional.empty();
        if (CONTROL_KEYWORDS.contains(word)) return Optional.empty();
        if (!COMMAND_WORD.matcher(word).matches()) return Optional.empty();
        // An interpreter prefix allows arbitrary code under a rule that reads like one
        // command. PermissionGate already owns that judgement for rules in settings.
        if (PermissionGate.isDangerousBashRule("Bash", word + ":*")) return Optional.empty();

        return Optional.of(new Resolved(word, Strings.CS.equals(stripped, word)));
    }

    private static String stripRedirections(String command) {
        return command.replaceAll("\\s+[>]{1,2}\\s*\\S+", "")
                      .replaceAll("\\s+[<]{1,2}\\s*\\S+", "")
                      .strip();
    }
}
