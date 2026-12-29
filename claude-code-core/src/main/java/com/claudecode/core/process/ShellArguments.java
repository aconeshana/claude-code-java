package com.claudecode.core.process;

import com.claudecode.core.platform.Platform;
import org.apache.commons.lang3.Strings;

import java.util.List;

/** Passes a script as one argument without consuming the child's standard input. */
public final class ShellArguments {
    private ShellArguments() {}

    public static List<String> bash(String command) {
        return shell(ExecutableFinder.bashExecutable(), command, Platform.CURRENT);
    }

    public static List<String> shell(String executable, String command, Platform platform) {
        boolean msys = Strings.CI.endsWith(executable, "bash.exe") || Strings.CI.equals(executable, "bash");
        return List.of(executable, "-c", scriptArgument(command, platform, msys));
    }

    /**
     * The default Windows ProcessBuilder quotes a whitespace-containing argument
     * but passes interior quotes straight through to the CRT. A quote preceded
     * by n backslashes needs 2n+1 backslashes on the command line. In strict
     * mode the JDK performs that escaping itself, except for a pre-quoted arg.
     */
    private static String scriptArgument(String script, Platform platform, boolean msys) {
        if (platform != Platform.WIN32) return script;
        boolean strict = Strings.CI.equals("false", System.getProperty("jdk.lang.Process.allowAmbiguousCommands"));
        StringBuilder result = new StringBuilder(script.length());
        if (strict && Strings.CS.startsWith(script, "\"") && Strings.CS.endsWith(script, "\"")) {
            result.append(' ');
        }
        for (int i = 0; i < script.length(); i++) {
            int start = i;
            while (i < script.length() && script.charAt(i) == '\\') i++;
            int slashes = i - start;
            result.append(script, start, i);
            if (i == script.length()) break; // ProcessBuilder handles trailing backslashes.
            char current = script.charAt(i);
            if (current == '"') {
                if (!strict) result.repeat('\\', slashes + 1);
            } else if (msys && slashes > 1) {
                // MSYS also folds backslash pairs away from quotes.
                result.repeat('\\', slashes);
            }
            result.append(current);
        }
        return result.toString();
    }

    /** WinPS 5.1 uses the OEM code page for redirected streams and ASCII for native pipelines. */
    public static List<String> powerShell(String executable, String command, Platform platform) {
        String script = platform == Platform.WIN32
            ? "$OutputEncoding = [Console]::InputEncoding = [Console]::OutputEncoding = "
                + "[Text.UTF8Encoding]::new($false);\n"
                + command
            : command;
        return List.of(executable, "-NoLogo", "-NoProfile", "-NonInteractive", "-Command",
            scriptArgument(script, platform, false));
    }
}
