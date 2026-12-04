package com.claudecode.core.process;

import com.claudecode.core.platform.Platform;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

/** Starts a shell command in a session of its own, so it has no controlling terminal. */
public final class DetachedSession {

    private static final List<String> SETSID_COMMANDS = List.of("/usr/bin/setsid", "/bin/setsid");
    private static final String SYSTEM_PERL = "/usr/bin/perl";

    private static final List<String> PERL_STARTUP_VARIABLES =
        List.of("PERL5LIB", "PERLLIB", "PERL5OPT");
    static final String PARKED_PREFIX = "CLAUDE_CODE_DETACHED_";

    private static final String PERL_LAUNCHER = """
        for my $k (qw(%s)) { my $p = "%s$k"; $ENV{$k} = delete $ENV{$p} if exists $ENV{$p} }
        require POSIX; POSIX::setsid();
        exec { $ARGV[0] } @ARGV or do { print STDERR "$ARGV[0]: $!", $/; exit 127 };
        """.formatted(String.join(" ", PERL_STARTUP_VARIABLES), PARKED_PREFIX);

    private static final String SETSID_WAIT = "-w";

    sealed interface Launcher {
        record Setsid(String path) implements Launcher {}
        record Perl(String path) implements Launcher {}
        record None() implements Launcher {}
    }

    private static final Launcher LAUNCHER = launcher(Platform.CURRENT, Files::isExecutable);

    private DetachedSession() {}

    /**
     * Prefixes {@code builder}'s command with the session launcher and returns the builder for
     * chaining. Call it last, once the environment is final: the Perl launcher rewrites the
     * variables Perl itself would read.
     */
    public static ProcessBuilder apply(ProcessBuilder builder) {
        return apply(builder, LAUNCHER);
    }

    static ProcessBuilder apply(ProcessBuilder builder, Launcher launcher) {
        List<String> command = new ArrayList<>();
        switch (launcher) {
            case Launcher.Setsid(String path) -> command.addAll(List.of(path, SETSID_WAIT));
            case Launcher.Perl(String path) -> {
                command.addAll(List.of(path, "-e", PERL_LAUNCHER, "--"));
                parkPerlStartupVariables(builder.environment());
            }
            case Launcher.None() -> {
                return builder;
            }
        }
        command.addAll(builder.command());
        return builder.command(command);
    }

    static Launcher launcher(Platform platform, Predicate<Path> executable) {
        if (platform != Platform.DARWIN && platform != Platform.LINUX) return new Launcher.None();
        if (platform == Platform.LINUX) {
            for (String candidate : SETSID_COMMANDS) {
                if (executable.test(Path.of(candidate))) return new Launcher.Setsid(candidate);
            }
        }
        return executable.test(Path.of(SYSTEM_PERL))
            ? new Launcher.Perl(SYSTEM_PERL) : new Launcher.None();
    }

    private static void parkPerlStartupVariables(Map<String, String> environment) {
        for (String name : PERL_STARTUP_VARIABLES) {
            String value = environment.remove(name);
            if (value != null) environment.put(PARKED_PREFIX + name, value);
        }
    }
}
