package com.claudecode.commands.bootstrap;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.claudecode.commands.Command;
import com.claudecode.commands.CommandRegistry;
import com.claudecode.commands.impl.info.StubCommand;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.apache.commons.lang3.StringUtils;
import org.junit.jupiter.api.Test;

/**
 * Verifies executable command-catalog invariants directly against
 * {@link CommandFactory#createDefault()} without maintaining a duplicate Markdown inventory.
 */
class CommandFactoryIntegrityTest {

    @Test
    void defaultCatalogHasUniqueNamesNonBlankDescriptionsAndHiddenStubs() {
        CommandRegistry registry = CommandFactory.createDefault();
        List<Command> commands = registry.snapshot().commands();
        assertFalse(commands.isEmpty(), "CommandFactory.createDefault() must register built-in commands");

        Set<String> seenKeys = new HashSet<>();
        int implementedCount = 0;
        int stubCount = 0;
        for (Command cmd : commands) {
            assertFalse(StringUtils.isBlank(cmd.name()), "command name must not be blank");
            assertFalse(StringUtils.isBlank(cmd.description()),
                () -> "command /" + cmd.name() + " must have a non-blank description");
            assertTrue(seenKeys.add(cmd.name()), () -> "duplicate command name: /" + cmd.name());
            for (String alias : cmd.aliases()) {
                assertTrue(seenKeys.add(alias), () -> "duplicate command alias: /" + alias);
            }
            if (cmd instanceof StubCommand) {
                stubCount++;
                assertTrue(cmd.isHidden(), () -> "StubCommand /" + cmd.name() + " must remain hidden");
            } else {
                implementedCount++;
            }
        }
        assertTrue(implementedCount > 0 && stubCount > 0,
            "Catalog should partition cleanly into implemented built-ins and hidden compatibility stubs");
    }
}
