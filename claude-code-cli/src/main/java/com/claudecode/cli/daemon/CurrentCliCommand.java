package com.claudecode.cli.daemon;

import com.claudecode.cli.ClaudeCodeCli;

import java.io.File;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;

/** Reconstructs a command that launches this CLI in a fresh JVM. */
public final class CurrentCliCommand {

    private static final String NATIVE_IMAGE_MARKER = "org.graalvm.nativeimage.imagecode";

    private CurrentCliCommand() {}

    public static List<String> resolve() {
        if (System.getProperty(NATIVE_IMAGE_MARKER) != null) return nativeImageCommand();
        return jvmCommand();
    }

    private static List<String> nativeImageCommand() {
        return ProcessHandle.current().info().command()
            .filter(StringUtils::isNotBlank)
            .map(List::of)
            .orElseThrow(() -> new IllegalStateException(
                "cannot determine this executable's path; relaunching the CLI requires it"));
    }

    private static List<String> jvmCommand() {
        String java = javaExecutable();
        String sunCommand = StringUtils.trimToEmpty(System.getProperty("sun.java.command"));
        if (!sunCommand.isEmpty()) {
            String first = sunCommand.split("\\s+", 2)[0];
            if (Strings.CS.endsWith(first, ".jar")) return List.of(java, "-jar", first);
        }
        Optional<String> classpath = Optional.ofNullable(System.getProperty("java.class.path"))
            .filter(StringUtils::isNotBlank);
        if (classpath.isEmpty()) {
            throw new IllegalStateException(
                "cannot determine the classpath needed to relaunch the CLI");
        }
        return List.of(java, "-cp", classpath.get(), ClaudeCodeCli.class.getName());
    }

    private static String javaExecutable() {
        String home = System.getProperty("java.home");
        if (StringUtils.isBlank(home)) {
            throw new IllegalStateException("java.home is not set; cannot locate the java launcher");
        }
        return Path.of(home, "bin", File.separatorChar == '\\' ? "java.exe" : "java").toString();
    }
}