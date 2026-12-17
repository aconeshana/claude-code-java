package com.claudecode.cli;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import picocli.CommandLine;

/** The command line {@code claude web} accepts. */
class WebCliCommandOptionsTest {

    @Test
    void runsInTheForegroundByDefault() {
        WebCliCommand command = new WebCliCommand();
        new CommandLine(command).parseArgs();

        assertThat(command.detach).isFalse();
    }

    @Test
    void dashDDetaches() {
        WebCliCommand command = new WebCliCommand();
        new CommandLine(command).parseArgs("-d");

        assertThat(command.detach).isTrue();
    }

    @Test
    void longFormDetaches() {
        WebCliCommand command = new WebCliCommand();
        new CommandLine(command).parseArgs("--detach");

        assertThat(command.detach).isTrue();
    }

    @Test
    void registersRestartSubcommand() {
        CommandLine cli = new CommandLine(new WebCliCommand());

        assertThat(cli.getSubcommands()).containsKey("restart");
    }

    @Test
    void acceptsAndNormalizesThinkingDisplay() {
        WebCliCommand command = new WebCliCommand();
        new CommandLine(command).parseArgs("--thinking-display", "SUMMARIZED");

        assertThat(command.thinkingDisplayOption.value()).isEqualTo("summarized");
        assertThat(command.thinkingDisplayOption.forwardedArgs())
            .containsExactly("--thinking-display", "summarized");
    }

    @Test
    void rejectsAnUnknownThinkingDisplay() {
        assertThatThrownBy(() -> new CommandLine(new WebCliCommand())
                .parseArgs("--thinking-display", "hidden"))
            .isInstanceOf(CommandLine.ParameterException.class)
            .hasMessageContaining("must be one of");
    }

    @Test
    void restartAcceptsTheSameThinkingDisplayFlag() {
        WebCliRestartCommand command = new WebCliRestartCommand();
        new CommandLine(command).parseArgs("--thinking-display", "omitted");

        assertThat(command.thinkingDisplayOption.forwardedArgs())
            .containsExactly("--thinking-display", "omitted");
    }
}
