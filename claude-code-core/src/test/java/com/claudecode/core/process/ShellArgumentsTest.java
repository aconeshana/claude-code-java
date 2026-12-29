package com.claudecode.core.process;

import com.claudecode.core.platform.Platform;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ShellArgumentsTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(10);

    @Test
    void unixPassesTheScriptUnchanged() {
        String script = "echo \"a b\"; printf '%s' 'a\\\\b'";
        assertEquals(List.of("bash", "-c", script), ShellArguments.shell("bash", script, Platform.LINUX));
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    void gitBashReceivesQuotesUnicodeBackslashesAndStdin() {
        String json = "{\"key\":\"a b\", \"path\":\"C:\\\\Temp\", \"quote\":\"\\\"\"}";
        String script = "read -r line; printf '%s\\n' \"中文 $line\" '" + json + "'";
        ProcessResult result = ProcessRunner.runWithInput(ShellArguments.bash(script), null, TIMEOUT, "输入\n");
        assertTrue(result.succeeded(), result.stderr());
        assertEquals(List.of("中文 输入", json), result.stdoutLines());
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    void windowsPowerShellPreservesUtf8AndLiteralUncPaths() {
        String path = "\\\\server\\共享 目录";
        var argv = ShellArguments.powerShell("powershell.exe",
            "Write-Output \"" + path + "\"; [Console]::ReadLine(); $OutputEncoding.WebName", Platform.WIN32);
        ProcessResult result = ProcessRunner.runWithInput(argv, null, TIMEOUT, "你好\n");
        assertTrue(result.succeeded(), result.stderr());
        assertEquals(List.of(path, "你好", "utf-8"), result.stdoutLines());
    }
}
