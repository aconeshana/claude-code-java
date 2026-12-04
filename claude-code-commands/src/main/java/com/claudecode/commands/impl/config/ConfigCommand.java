package com.claudecode.commands.impl.config;

import com.claudecode.commands.AnnotatedCommand;
import com.claudecode.commands.CommandContext;
import com.claudecode.commands.CommandResult;
import com.claudecode.commands.ConfigLiveSetters;
import com.claudecode.commands.metadata.SlashCommand;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Supplier;
import org.apache.commons.lang3.Strings;

/** /config — shows or modifies application-level settings. */
@SlashCommand(
    name = "config",
    description = "Open config panel",
    aliases = "settings"
)
public class ConfigCommand implements AnnotatedCommand {

    private enum Store { GLOBAL_JSON, SETTINGS_JSON }

    private sealed interface Setting
            permits BooleanSetting, StringSetting, EnumSetting, IntegerSetting {
        String key();
        Store store();
        String description();
    }

    private record BooleanSetting(
        String key, Store store, boolean defaultValue, String description
    ) implements Setting {}

    private record StringSetting(
        String key, Store store, String defaultValue, String description
    ) implements Setting {}

    private record EnumSetting(
        String key, Store store, String defaultValue, List<String> enumValues, String description
    ) implements Setting {}

    private record IntegerSetting(
        String key, Store store, int defaultValue, String description
    ) implements Setting {}

    private static final List<Setting> SETTINGS = List.of(
        new BooleanSetting("autoCompactEnabled", Store.GLOBAL_JSON, true,
            "Automatically compact the conversation when approaching the context limit"),
        // Kept addressable by key for `/config set` even while CLAUDE_CODE_DISABLE_REFUSAL_FALLBACK is set;
        // the visibility gate lives in the UI panel.
        new BooleanSetting("switchModelsOnFlag", Store.SETTINGS_JSON, true,
            "Switch models when a message is flagged"),
        new BooleanSetting("spinnerTipsEnabled", Store.SETTINGS_JSON, true,
            "Show rotating tips under the spinner while waiting"),
        new BooleanSetting("prefersReducedMotion", Store.SETTINGS_JSON, false,
            "Reduce or disable animations for accessibility"),
        new BooleanSetting("thinkingEnabled", Store.SETTINGS_JSON, true,
            "Always-on extended thinking mode"),
        new BooleanSetting("awaySummaryEnabled", Store.SETTINGS_JSON, true,
            "Show a session recap after returning from an extended idle period"),
        new BooleanSetting("fileCheckpointingEnabled", Store.GLOBAL_JSON, true,
            "Rewind code via checkpoints when using /rewind (takes effect on next session — read once at engine startup, see FileHistorySettings)"),
        new BooleanSetting("enableWorkflows", Store.SETTINGS_JSON, true,
            "Enable dynamic workflow orchestration"),
        new BooleanSetting("workflowKeywordTriggerEnabled", Store.SETTINGS_JSON, true,
            "Let the ultracode keyword opt a turn into workflow orchestration"),
        new BooleanSetting("verbose", Store.GLOBAL_JSON, false,
            "Verbose output — include full API response metadata"),
        new BooleanSetting("terminalProgressBarEnabled", Store.GLOBAL_JSON, true,
            "Report turn progress via terminal OSC 9;4 progress bar"),
        new BooleanSetting("showTurnDuration", Store.GLOBAL_JSON, true,
            "Show the turn duration message (e.g. \"Cooked for 1m 6s\")"),
        new EnumSetting("defaultPermissionMode", Store.SETTINGS_JSON, "default",
            // Excludes bypassPermissions because it requires a separate acceptance flow.
            List.of("default", "plan", "acceptEdits", "auto", "dontAsk"),
            "Default permission mode for new sessions"),
        new EnumSetting("worktreeBaseRef", Store.SETTINGS_JSON, "fresh",
            List.of("fresh", "head"), "Base ref used for new worktrees"),
        new BooleanSetting("useAutoModeDuringPlan", Store.SETTINGS_JSON, true,
            "Use auto-mode semantics while plan mode is active"),
        new BooleanSetting("respectGitignore", Store.SETTINGS_JSON, true,
            "Respect .gitignore in the @-file picker"),
        new BooleanSetting("copyFullResponse", Store.GLOBAL_JSON, false,
            "Skip the /copy response picker"),
        new BooleanSetting("defaultToAgentsView", Store.GLOBAL_JSON, false,
            "Open the agents view by default"),
        new BooleanSetting("leftArrowOpensAgents", Store.GLOBAL_JSON, true,
            "Let left arrow open the agents view from an empty prompt"),
        new EnumSetting("autoUpdatesChannel", Store.SETTINGS_JSON, "disabled",
            List.of("disabled", "latest", "stable"), "Release channel for auto-updates"),
        new EnumSetting("theme", Store.GLOBAL_JSON, "dark",
            List.of("auto", "dark", "light", "light-daltonized", "dark-daltonized", "light-ansi", "dark-ansi"),
            "UI color theme"),
        new EnumSetting("preferredNotifChannel", Store.GLOBAL_JSON, "auto",
            List.of("auto", "iterm2", "terminal_bell", "iterm2_with_bell", "kitty",
                "ghostty", "notifications_disabled"),
            "Preferred local notification channel"),
        // Output styles are discovered dynamically by getAllOutputStyles.
        new StringSetting("outputStyle", Store.SETTINGS_JSON, "default",
            "Preferred output style"),
        new StringSetting("language", Store.SETTINGS_JSON, "",
            "Preferred response and voice language"),
        // Java-side extension row (no official counterpart; the Lanterna
        // ConfigPanel intentionally keeps the 197 30-row inventory).
        new StringSetting("sideQueryModel", Store.SETTINGS_JSON, "",
            "Model for one-shot side queries (titles, recaps, summaries); empty uses the "
            + "default Haiku helper"),
        new EnumSetting("editorMode", Store.GLOBAL_JSON, "normal",
            List.of("normal", "vim"),
            "Editor mode"),
        new BooleanSetting("externalEditorContext", Store.GLOBAL_JSON, false,
            "Include the last response when opening the external editor"),
        new BooleanSetting("prStatusFooterEnabled", Store.GLOBAL_JSON, true,
            "Show pull-request status in the footer"),
        new BooleanSetting("autoConnectIde", Store.GLOBAL_JSON, false,
            "Automatically connect to an IDE from an external terminal"),
        new BooleanSetting("claudeInChromeDefaultEnabled", Store.GLOBAL_JSON, false,
            "Enable Claude in Chrome by default")
    );

    private static final List<Setting> EXTENSION_SETTINGS = List.of(
        new BooleanSetting("claudeHudEnabled", Store.SETTINGS_JSON, true,
            "Show the native claude-hud status display below the prompt"),
        new IntegerSetting("subagentMaxDepth", Store.SETTINGS_JSON, 2,
            "Maximum ordinary sub-agent nesting depth (1-5)"),
        new BooleanSetting("copyOnSelect", Store.GLOBAL_JSON, true,
            "Auto-copy to clipboard on mouse-up selection"),
        new StringSetting("sessionTitleModel", Store.SETTINGS_JSON, "",
            "Model for first-prompt terminal session titles; empty uses sideQueryModel"),
        new StringSetting("renameModel", Store.SETTINGS_JSON, "",
            "Model for /rename session-name generation; empty uses sideQueryModel"),
        new StringSetting("toolSummaryModel", Store.SETTINGS_JSON, "",
            "Model for one-line tool-use summaries; empty uses sideQueryModel"),
        new StringSetting("permissionExplainerModel", Store.SETTINGS_JSON, "",
            "Model for the permission-explainer side query; empty uses the main model"),
        new StringSetting("hookEvaluatorModel", Store.SETTINGS_JSON, "",
            "Model for hook stop-condition and prompt-hook evaluators; empty uses the main model"),
        new StringSetting("insightsModel", Store.SETTINGS_JSON, "",
            "Model for /insights facet analysis; empty uses ANTHROPIC_DEFAULT_OPUS_MODEL then the configured model")
    );

    private static final Map<String, Setting> BY_KEY = new LinkedHashMap<>();
    static {
        for (Setting s : SETTINGS) BY_KEY.put(s.key().toLowerCase(Locale.ROOT), s);
        for (Setting s : EXTENSION_SETTINGS) BY_KEY.put(s.key().toLowerCase(Locale.ROOT), s);
    }

    private static String storageKey(Setting s) {
        return s.key();
    }

    public ConfigCommand() {}

    /**
     * Setting keys in display order — exposed so the UI Settings panel
     * ({@code ConfigPanel}) can assert its view model stays aligned with this
     * command's canonical list (guard test), without leaking the private
     * {@code SETTINGS} rows or their persistence metadata.
     */
    public static List<String> settingKeys() {
        return SETTINGS.stream().map(Setting::key).toList();
    }

    /** Effective value used by the interactive ThemePicker syntax toggle. */
    public static boolean syntaxHighlightingDisabled(CommandContext context) {
        return context.application().settings().configuration()
            .syntaxHighlightingDisabled();
    }

    public static Map<String, String> currentValues(
            Supplier<ObjectNode> globalSnapshotSupplier,
            Supplier<ObjectNode> settingsSnapshotSupplier) {
        ObjectNode globalSnapshot = globalSnapshotSupplier.get();
        ObjectNode settingsSnapshot = settingsSnapshotSupplier.get();
        Map<String, String> values = new LinkedHashMap<>();
        for (Setting s : SETTINGS) {
            values.put(s.key(), currentValueDisplay(s, globalSnapshot, settingsSnapshot));
        }
        return values;
    }

    @Override
    public CommandResult execute(CommandContext context, String args) {

        if (context.presentation().configDialogLauncher() != null) {
            context.presentation().configDialogLauncher().run();
            return CommandResult.skip();
        }
        String action = args != null ? args.trim() : "";
        String lower = action.toLowerCase(Locale.ROOT);

        if (action.isEmpty() || Strings.CS.equals(lower, "show")) {
            return showConfig(context);
        }
        if (Strings.CS.equals(lower, "list")) {
            return listSettings();
        }
        if (Strings.CS.startsWith(lower, "get ")) {
            return getSetting(context, action.substring(4).trim());
        }
        if (Strings.CS.startsWith(lower, "set ")) {
            String[] parts = action.substring(4).trim().split("\\s+", 2);
            if (parts.length < 2) {
                return CommandResult.of("Usage: /config set <key> <value>");
            }
            return setSetting(context, parts[0], parts[1]);
        }
        return showHelp();
    }

    private CommandResult showConfig(CommandContext context) {
        StringBuilder sb = new StringBuilder("Configuration\n=============\n\n");
        Map<String, String> values = context.application().settings()
            .configuration().values(context.session().workingDirectory());
        for (Setting s : SETTINGS) {
            sb.append("  ").append(s.key()).append(" = ").append(values.get(s.key())).append('\n');
        }
        sb.append("\nUse /config list for descriptions.\n");
        sb.append("Use /config get <key> to view a specific value.\n");
        sb.append("Use /config set <key> <value> to modify a value.\n");
        return CommandResult.of(sb.toString());
    }

    private CommandResult listSettings() {
        StringBuilder sb = new StringBuilder("Available Configuration Keys\n=============================\n\n");
        for (Setting s : SETTINGS) {
            sb.append("  ").append(s.key());
            switch (s) {
                case EnumSetting e -> sb.append(" [").append(String.join("|", e.enumValues())).append(']');
                case BooleanSetting _ -> sb.append(" [boolean]");
                case StringSetting _ -> sb.append(" [string]");
                case IntegerSetting _ -> sb.append(" [1-5]");
            }
            sb.append('\n').append("    ").append(s.description()).append('\n');
        }
        return CommandResult.of(sb.toString());
    }

    private CommandResult getSetting(CommandContext context, String key) {
        Setting s = BY_KEY.get(key.toLowerCase(Locale.ROOT));
        if (s == null) {
            return CommandResult.of("Unknown config key: " + key + ". Use /config list for available keys.");
        }
        String value = context.application().settings().configuration()
            .values(context.session().workingDirectory()).get(s.key());
        return CommandResult.of(s.key() + " = " + value);
    }

    private CommandResult setSetting(CommandContext context, String key, String rawValue) {
        Setting s = BY_KEY.get(key.toLowerCase(Locale.ROOT));
        if (s == null) {
            return CommandResult.of("Unknown config key: " + key + ". Use /config list for available keys.");
        }
        return switch (s) {
            case BooleanSetting b -> setBoolean(context, b, rawValue);
            case EnumSetting e    -> setEnum(context, e, rawValue);
            case StringSetting st -> setString(context, st, rawValue);
            case IntegerSetting i -> setInteger(context, i, rawValue);
        };
    }

    /**
     * Host-only settings-panel commit seam. This bypasses the slash-command
     * entry point so ConfigPanel can persist a selected row without making
     * user-typed {@code /config set ...} an invented public subcommand.
     */
    public CommandResult applySetting(CommandContext context, String key, String rawValue) {
        return setSetting(context, key, rawValue);
    }

    private CommandResult setBoolean(CommandContext context, BooleanSetting s, String rawValue) {
        Boolean value = parseBoolean(rawValue);
        if (value == null) {
            return CommandResult.of("Invalid value for " + s.key() + ": expected true/false, got \"" + rawValue + "\"");
        }
        save(context, s.key(), String.valueOf(value));
        applyLiveBoolean(context, s, value);
        return CommandResult.of(s.key() + " = " + value);
    }

    private CommandResult setEnum(CommandContext context, EnumSetting s, String rawValue) {
        if (!s.enumValues().contains(rawValue)) {
            return CommandResult.of("Invalid value for " + s.key() + ": expected one of "
                + String.join(", ", s.enumValues()) + ", got \"" + rawValue + "\"");
        }
        save(context, s.key(), rawValue);
        if (Strings.CS.equals(s.key(), "theme") && context.session().configLiveSetters() != null
                && context.session().configLiveSetters().themeSetter() != null) {
            context.session().configLiveSetters().themeSetter().accept(rawValue);
        }
        return CommandResult.of(s.key() + " = " + rawValue);
    }

    private CommandResult setString(CommandContext context, StringSetting s, String rawValue) {
        save(context, s.key(), rawValue);
        return CommandResult.of(s.key() + " = " + rawValue);
    }

    private CommandResult setInteger(CommandContext context, IntegerSetting s, String rawValue) {
        final int value;
        try {
            value = Integer.parseInt(rawValue.trim());
        } catch (NumberFormatException _) {
            return CommandResult.of("Invalid value for " + s.key()
                + ": expected an integer from 1 to 5, got \"" + rawValue + "\"");
        }
        if (value < 1 || value > 5) {
            return CommandResult.of("Invalid value for " + s.key()
                + ": expected an integer from 1 to 5, got \"" + rawValue + "\"");
        }
        save(context, s.key(), String.valueOf(value));
        return CommandResult.of(s.key() + " = " + value);
    }

    private static void save(CommandContext context, String key, String value) {
        context.application().settings().configuration()
            .save(context.session().workingDirectory(), key, value);
    }

    private void applyLiveBoolean(CommandContext context, Setting s, boolean value) {
        ConfigLiveSetters live = context.session().configLiveSetters();
        switch (s.key()) {
            case "verbose" -> {
                if (live != null && live.verboseSetter() != null) live.verboseSetter().accept(value);
            }
            case "autoCompactEnabled" -> {
                if (live != null && live.autoCompactSetter() != null) live.autoCompactSetter().accept(value);
            }
            case "thinkingEnabled" -> {
                if (live != null && live.thinkingEnabledSetter() != null) live.thinkingEnabledSetter().accept(value);
            }
            case "prefersReducedMotion" -> {
                if (live != null && live.reducedMotionSetter() != null) live.reducedMotionSetter().accept(value);
            }
            case "claudeHudEnabled" -> {
                if (live != null && live.claudeHudSetter() != null) live.claudeHudSetter().accept(value);
            }
            default -> { /* no live-apply wiring for this key */ }
        }
    }

    private static String currentValueDisplay(
            Setting s, ObjectNode globalSnapshot, ObjectNode settingsSnapshot) {
        return switch (s.store()) {
            case GLOBAL_JSON -> switch (s) {
                case BooleanSetting b -> Boolean.toString(booleanValue(
                    globalSnapshot.get(storageKey(b)), b.defaultValue()));
                case EnumSetting e -> stringValue(
                    globalSnapshot.get(storageKey(e)), e.defaultValue());
                case StringSetting st -> stringValue(
                    globalSnapshot.get(storageKey(st)), st.defaultValue());
                case IntegerSetting i -> Integer.toString(integerValue(
                    globalSnapshot.get(storageKey(i)), i.defaultValue()));
            };
            case SETTINGS_JSON -> currentSettingsJsonValue(s, globalSnapshot, settingsSnapshot);
        };
    }

    private static String currentSettingsJsonValue(
            Setting s, ObjectNode globalSnapshot, ObjectNode settingsSnapshot) {
        return switch (s) {
            case BooleanSetting b when Strings.CS.equals("thinkingEnabled", b.key()) ->
                Boolean.toString(booleanValue(settingsSnapshot.get("alwaysThinkingEnabled"), b.defaultValue()));
            case BooleanSetting b when Strings.CS.equals("claudeHudEnabled", b.key()) -> {
                JsonNode configured = settingsSnapshot.get(b.key());
                yield Boolean.toString(configured != null && configured.isBoolean()
                    ? configured.asBoolean()
                    : booleanValue(globalSnapshot.get(b.key()), b.defaultValue()));
            }
            case EnumSetting e when Strings.CS.equals("defaultPermissionMode", e.key()) ->
                stringValue(nested(settingsSnapshot, "permissions", "defaultMode"), e.defaultValue());
            case EnumSetting e when Strings.CS.equals("worktreeBaseRef", e.key()) ->
                stringValue(nested(settingsSnapshot, "worktree", "baseRef"), e.defaultValue());
            case IntegerSetting i when Strings.CS.equals("subagentMaxDepth", i.key()) ->
                Integer.toString(validSubagentMaxDepth(settingsSnapshot.get(i.key()), i.defaultValue()));
            case BooleanSetting b ->
                Boolean.toString(booleanValue(settingsSnapshot.get(b.key()), b.defaultValue()));
            case EnumSetting e ->
                stringValue(settingsSnapshot.get(e.key()), e.defaultValue());
            case StringSetting st ->
                stringValue(settingsSnapshot.get(st.key()), st.defaultValue());
            case IntegerSetting i ->
                Integer.toString(integerValue(settingsSnapshot.get(i.key()), i.defaultValue()));
        };
    }

    private static int integerValue(JsonNode node, int defaultValue) {
        return node != null && node.isIntegralNumber() ? node.asInt() : defaultValue;
    }

    private static int validSubagentMaxDepth(JsonNode node, int defaultValue) {
        int value = integerValue(node, defaultValue);
        return value >= 1 && value <= 5 ? value : defaultValue;
    }

    private static boolean booleanValue(JsonNode node, boolean defaultValue) {
        return node != null && node.isBoolean() ? node.asBoolean() : defaultValue;
    }

    private static String stringValue(JsonNode node, String defaultValue) {
        return node != null && node.isTextual() ? node.asText() : defaultValue;
    }

    private static JsonNode nested(ObjectNode root, String parent, String key) {
        JsonNode node = root == null ? null : root.get(parent);
        return node != null && node.isObject() ? node.get(key) : null;
    }

    private static Boolean parseBoolean(String raw) {
        String v = raw.trim().toLowerCase(Locale.ROOT);
        if (Strings.CS.equals(v, "true") || Strings.CS.equals(v, "on") || Strings.CS.equals(v, "1")) return Boolean.TRUE;
        if (Strings.CS.equals(v, "false") || Strings.CS.equals(v, "off") || Strings.CS.equals(v, "0")) return Boolean.FALSE;
        return null;
    }

    private CommandResult showHelp() {
        return CommandResult.of("""
            Config Command
            ==============

            Commands:
              /config            - Show current configuration
              /config list       - List all available config keys with descriptions
              /config get <key>  - Get a specific config value
              /config set <key> <value> - Set a config value
            """);
    }

}
