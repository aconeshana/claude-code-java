package com.claudecode.commands.impl.session;

import com.claudecode.commands.AnnotatedCommand;
import com.claudecode.commands.CommandContext;
import com.claudecode.commands.CommandResult;
import com.claudecode.commands.metadata.SlashCommand;
import com.claudecode.commands.recap.RecapPort;
import com.claudecode.core.engine.AbortController;
import com.claudecode.core.message.Message;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

/** {@code /recap} — generate a one-line session recap. */
@SlashCommand(
    name = "recap",
    description = "Generate a one-line session recap now"
)
public class RecapCommand implements AnnotatedCommand {

    private final AtomicReference<AbortController> inFlight = new AtomicReference<>();

    @Override
    public boolean supportsNonInteractive() { return true; }

    /** Synthesis makes a model call — never run it on the GUI thread. */
    @Override
    public boolean isLongRunning() { return true; }

    @Override
    public boolean cancelInFlight() {
        AbortController abort = inFlight.get();
        if (abort == null) return false;
        abort.abort("user-cancel");
        return true;
    }

    @Override
    public CommandResult execute(CommandContext context, String args) {
        RecapPort port = context.application().recap();
        List<Message> messages = context.session().messagesSupplier().get();
        AbortController abort = new AbortController();
        inFlight.set(abort);
        RecapPort.Outcome outcome;
        try {
            outcome = port.synthesize(messages, abort);
        } finally {
            inFlight.compareAndSet(abort, null);
        }
        return switch (outcome.kind()) {
            case OK -> CommandResult.local(outcome.text());
            case NO_TURN -> CommandResult.local("Nothing to recap yet — send a message first.");
            case ABORTED -> CommandResult.local("Recap cancelled.");
            case FAILED -> CommandResult.local("Couldn't generate a recap. Run with --debug for details.");
        };
    }
}
