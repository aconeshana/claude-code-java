package com.claudecode.ui.lanterna.input;

import com.claudecode.core.io.PathUtils;
import com.claudecode.core.process.ExternalEditorDefaults;
import com.claudecode.core.process.SubprocessEnvironment;
import java.util.Locale;
import java.util.Map;
import org.apache.commons.lang3.StringUtils;

/** The editor the {@code ctrl+g} hand-off would launch, and the name to show for it. */
public final class ConfiguredEditor {

    /** {@code z1}'s fallback when nothing is configured. */
    public static final String UNKNOWN_EDITOR = "IDE";

    private static final Map<String, String> DISPLAY_NAMES = Map.ofEntries(
        Map.entry("code", "VS Code"),
        Map.entry("cursor", "Cursor"),
        Map.entry("windsurf", "Devin Desktop"),
        Map.entry("antigravity", "Antigravity"),
        Map.entry("vi", "Vim"),
        Map.entry("vim", "Vim"),
        Map.entry("nano", "nano"),
        Map.entry("notepad", "Notepad"),
        Map.entry("start /wait notepad", "Notepad"),
        Map.entry("emacs", "Emacs"),
        Map.entry("subl", "Sublime Text"),
        Map.entry("atom", "Atom"));

    private ConfiguredEditor() {}

    /** The configured editor command, or {@code null} when none can be resolved. */
    public static String command() {
        String editor = SubprocessEnvironment.get("VISUAL");
        if (StringUtils.isBlank(editor)) editor = SubprocessEnvironment.get("EDITOR");
        if (StringUtils.isBlank(editor)) editor = ExternalEditorDefaults.defaultCommand();
        return StringUtils.isBlank(editor) ? null : editor;
    }

    /**
     * {@code z1} — the whole command, then its first token's basename, are looked up in the display
     * table; anything unrecognized falls back to that basename capitalized.
     */
    public static String displayName(String command) {
        if (StringUtils.isBlank(command)) return UNKNOWN_EDITOR;
        String lowerCommand = command.trim().toLowerCase(Locale.ROOT);
        String known = DISPLAY_NAMES.get(lowerCommand);
        if (known != null) return known;

        String firstToken = StringUtils.substringBefore(command, " ");
        String lower = PathUtils.basename(firstToken).toLowerCase(Locale.ROOT);
        if (lower.isEmpty()) {
            return com.claudecode.core.text.StringUtils.capitalize(
                command.toLowerCase(Locale.ROOT));
        }
        return DISPLAY_NAMES.getOrDefault(
            lower, com.claudecode.core.text.StringUtils.capitalize(lower));
    }
}
