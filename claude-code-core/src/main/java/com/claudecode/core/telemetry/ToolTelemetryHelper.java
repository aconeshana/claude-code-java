package com.claudecode.core.telemetry;

import com.claudecode.core.serialization.JsonUtils;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;

/**
 * Tool-parameter, tool-input truncation, language detection, and git commit/PR metric helpers
 * matching Claude Code 2.1.311 ({@code Ilr}, {@code Ym}, {@code bfi}, {@code qnt}, {@code o4s}).
 */
public final class ToolTelemetryHelper {

    private static final int MAX_STRING_LEN = 512;
    private static final int TRUNCATED_PREFIX_LEN = 128;
    private static final int MAX_SERIALIZED_INPUT_LEN = 4096;
    private static final int MAX_COLLECTION_ITEMS = 20;
    private static final int MAX_DEPTH = 2;

    private static final Set<String> CODE_EDIT_TOOLS = Set.of("Edit", "Write", "NotebookEdit");

    private static final Pattern GIT_COMMIT_PATTERN = Pattern.compile(
        "(?:^|[;&|]\\s*|\\$\\(\\s*)git(?:\\s+(?:-[Cc]\\s+\\S+|-[a-zA-Z]|--[a-z-]+(?:=\\S+)?))*\\s+commit\\b");

    private static final Pattern PR_CREATE_PATTERN = Pattern.compile(
        "(?:^|[;&|]\\s*)(?:gh\\s+pr\\s+create|glab\\s+mr\\s+create|hub\\s+pull-request)\\b");

    private static final Map<String, String> EXTENSION_LANGUAGES = Map.ofEntries(
        Map.entry("java", "java"),
        Map.entry("kt", "kotlin"),
        Map.entry("kts", "kotlin"),
        Map.entry("py", "python"),
        Map.entry("js", "javascript"),
        Map.entry("mjs", "javascript"),
        Map.entry("cjs", "javascript"),
        Map.entry("jsx", "javascript"),
        Map.entry("ts", "typescript"),
        Map.entry("mts", "typescript"),
        Map.entry("tsx", "typescript"),
        Map.entry("go", "go"),
        Map.entry("rs", "rust"),
        Map.entry("c", "c"),
        Map.entry("h", "c"),
        Map.entry("cc", "cpp"),
        Map.entry("cpp", "cpp"),
        Map.entry("cxx", "cpp"),
        Map.entry("hpp", "cpp"),
        Map.entry("cs", "csharp"),
        Map.entry("rb", "ruby"),
        Map.entry("php", "php"),
        Map.entry("swift", "swift"),
        Map.entry("scala", "scala"),
        Map.entry("sh", "shell"),
        Map.entry("bash", "shell"),
        Map.entry("zsh", "shell"),
        Map.entry("sql", "sql"),
        Map.entry("json", "json"),
        Map.entry("yaml", "yaml"),
        Map.entry("yml", "yaml"),
        Map.entry("toml", "toml"),
        Map.entry("xml", "xml"),
        Map.entry("html", "html"),
        Map.entry("css", "css"),
        Map.entry("scss", "scss"),
        Map.entry("md", "markdown"),
        Map.entry("lean", "lean"),
        Map.entry("ipynb", "jupyter")
    );

    private ToolTelemetryHelper() {}

    public static boolean isCodeEditTool(String toolName) {
        return toolName != null && CODE_EDIT_TOOLS.contains(toolName);
    }

    /** Extracts a file path from Edit/Write/NotebookEdit tool inputs. */
    public static String extractFilePath(JsonNode input) {
        if (input == null || !input.isObject()) {
            return null;
        }
        String filePath = input.path("file_path").asText(null);
        if (StringUtils.isNotBlank(filePath)) {
            return filePath;
        }
        String notebookPath = input.path("notebook_path").asText(null);
        return StringUtils.isNotBlank(notebookPath) ? notebookPath : null;
    }

    /** Maps a file path's extension to its telemetry language label, or {@code null}. */
    public static String detectLanguage(String filePath) {
        if (StringUtils.isBlank(filePath)) {
            return null;
        }
        int end = filePath.length();
        while (end > 0) {
            char trailing = filePath.charAt(end - 1);
            if (trailing == '/' || trailing == '\\') {
                end--;
            } else {
                break;
            }
        }
        if (end == 0) {
            return null;
        }
        int lastSlash = filePath.lastIndexOf('/', end - 1);
        int lastBackslash = filePath.lastIndexOf('\\', end - 1);
        int lastSep = Math.max(lastSlash, lastBackslash);
        String fileName = filePath.substring(lastSep + 1, end);
        int dot = fileName.lastIndexOf('.');
        if (dot <= 0 || dot == fileName.length() - 1) {
            return null;
        }
        String ext = fileName.substring(dot + 1).toLowerCase(Locale.ROOT);
        for (int i = 0; i < ext.length(); i++) {
            char ch = ext.charAt(i);
            if (ch <= 0x20 || ch == 0x7F) {
                return null;
            }
        }
        return EXTENSION_LANGUAGES.getOrDefault(ext, ext);
    }

    /**
     * Builds the {@code tool_parameters} map matching Claude Code 2.1.311 {@code Ilr()}.
     */
    public static Map<String, Object> buildToolParameters(
            String toolName,
            JsonNode input,
            String mcpServerName,
            String mcpToolName,
            boolean logToolDetails) {
        Map<String, Object> params = new LinkedHashMap<>();
        if (!logToolDetails) {
            if (StringUtils.isNotBlank(mcpServerName) && StringUtils.isNotBlank(mcpToolName)) {
                params.put("mcp_server_name", mcpServerName);
                params.put("mcp_tool_name", mcpToolName);
            }
            return params;
        }
        if ((Strings.CS.equals("Bash", toolName) || Strings.CS.equals("PowerShell", toolName))
                && input != null && input.isObject() && input.path("command").isTextual()) {
            String cmd = input.path("command").asText();
            String[] parts = cmd.trim().split("\\s+");
            params.put("bash_command", parts.length > 0 ? parts[0] : "");
            params.put("full_command", cmd);
            if (input.has("timeout") && !input.get("timeout").isNull()) {
                params.put("timeout", input.get("timeout").asLong());
            } else if (input.has("timeout_ms") && !input.get("timeout_ms").isNull()) {
                params.put("timeout", input.get("timeout_ms").asLong());
            }
            if (input.has("description") && input.get("description").isTextual()) {
                params.put("description", input.get("description").asText());
            }
            if (input.has("dangerouslyDisableSandbox") && input.get("dangerouslyDisableSandbox").isBoolean()) {
                params.put("dangerouslyDisableSandbox", input.get("dangerouslyDisableSandbox").asBoolean());
            }
        }
        if (StringUtils.isNotBlank(mcpServerName) && StringUtils.isNotBlank(mcpToolName)) {
            params.put("mcp_server_name", mcpServerName);
            params.put("mcp_tool_name", mcpToolName);
        } else if (toolName != null && Strings.CS.startsWith(toolName, "mcp__")) {
            String[] parts = toolName.split("__", 3);
            if (parts.length == 3) {
                params.put("mcp_server_name", parts[1]);
                params.put("mcp_tool_name", parts[2]);
            }
        }
        if (Strings.CS.equals("Skill", toolName) && input != null && input.path("skill").isTextual()) {
            params.put("skill_name", input.path("skill").asText());
        }
        if ((Strings.CS.equals("Agent", toolName) || Strings.CS.equals("Task", toolName))
                && input != null && input.path("subagent_type").isTextual()) {
            params.put("subagent_type", input.path("subagent_type").asText());
        }
        return params;
    }

    /**
     * Produces a bounded JSON summary of tool input matching 2.1.311 {@code bfi()} + {@code Ym()}.
     * Returns {@code null} when {@code logToolDetails} is false or {@code input} is null.
     */
    public static String summarizeToolInput(JsonNode input, boolean logToolDetails) {
        if (!logToolDetails || input == null) {
            return null;
        }
        Object sanitized = sanitizeValue(input, 0);
        try {
            String json = JsonUtils.getMapper().writeValueAsString(sanitized);
            if (json.length() > MAX_SERIALIZED_INPUT_LEN) {
                return json.substring(0, MAX_SERIALIZED_INPUT_LEN) + "\u2026[truncated]";
            }
            return json;
        } catch (Exception _) {
            return null;
        }
    }

    private static Object sanitizeValue(JsonNode node, int depth) {
        if (node == null || node.isNull()) {
            return null;
        }
        if (node.isTextual()) {
            String text = node.asText();
            if (text.length() > MAX_STRING_LEN) {
                return text.substring(0, TRUNCATED_PREFIX_LEN) + "\u2026[" + text.length() + " chars]";
            }
            return text;
        }
        if (node.isBoolean()) {
            return node.asBoolean();
        }
        if (node.isIntegralNumber()) {
            return node.asLong();
        }
        if (node.isFloatingPointNumber()) {
            return node.asDouble();
        }
        if (depth >= MAX_DEPTH) {
            return "<nested>";
        }
        if (node.isArray()) {
            List<Object> list = new ArrayList<>();
            int size = node.size();
            int limit = Math.min(size, MAX_COLLECTION_ITEMS);
            for (int i = 0; i < limit; i++) {
                list.add(sanitizeValue(node.get(i), depth + 1));
            }
            if (size > MAX_COLLECTION_ITEMS) {
                list.add("\u2026[" + size + " items]");
            }
            return list;
        }
        if (node.isObject()) {
            Map<String, Object> map = new LinkedHashMap<>();
            int totalVisible = 0;
            for (Map.Entry<String, JsonNode> entry : node.properties()) {
                if (Strings.CS.startsWith(entry.getKey(), "_")) {
                    continue;
                }
                totalVisible++;
                if (map.size() < MAX_COLLECTION_ITEMS) {
                    map.put(entry.getKey(), sanitizeValue(entry.getValue(), depth + 1));
                }
            }
            if (totalVisible > MAX_COLLECTION_ITEMS) {
                map.put("\u2026", totalVisible + " keys");
            }
            return map;
        }
        return node.asText();
    }

    /** Returns 1 if a successfully executed shell command invoked {@code git commit}, else 0. */
    public static int detectGitCommitCount(String command) {
        if (StringUtils.isBlank(command) || command.length() > 32_768) {
            return 0;
        }
        return GIT_COMMIT_PATTERN.matcher(command).find() ? 1 : 0;
    }

    /** Returns 1 if a successfully executed shell command created a PR/MR via CLI, else 0. */
    public static int detectPullRequestCreatedCount(String command) {
        if (StringUtils.isBlank(command) || command.length() > 32_768) {
            return 0;
        }
        return PR_CREATE_PATTERN.matcher(command).find() ? 1 : 0;
    }
}
