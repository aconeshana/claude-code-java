package com.claudecode.commands.prompt;

import org.apache.commons.lang3.Strings;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class PromptShellExecutionTest {

    @Test
    void expandsBlockAndWhitespaceDelimitedInlineCommands() {
        List<String> calls = new ArrayList<>();
        String input = """
            before
            ```!
              printf block
            ```
            inline !`printf inline`
            do-not-expand`!`printf adjacent`
            """;

        String result = PromptShellExecution.expand(input, (command, _) -> {
            calls.add(command);
            return Strings.CS.endsWith(command, "block") ? "$block" : "$inline";
        });

        assertEquals(List.of("printf block", "printf inline"), calls);
        assertEquals("""
            before
            $block
            inline $inline
            do-not-expand`!`printf adjacent`
            """, result);
    }

    @Test
    void leavesEmptyShellPatternsUntouched() {
        String input = "before ```!\n \n``` after !` `";
        assertEquals(input, PromptShellExecution.expand(input,
            (_, _) -> { throw new AssertionError("must not execute"); }));
    }

    @Test
    void excludesInlinePatternsInsideFencedBlocksAndReplacesByOffset() {
        List<String> blockCalls = new ArrayList<>();
        String fenced = "```!\necho !`echo inner`\n```";
        String fencedResult = PromptShellExecution.expand(fenced, (command, _) -> {
            blockCalls.add(command);
            return "BLOCK_OUT";
        });
        assertEquals(List.of("echo !`echo inner`"), blockCalls,
            "inline pattern inside fenced block must not execute twice");
        assertEquals("BLOCK_OUT", fencedResult);

        List<String> offsetCalls = new ArrayList<>();
        String duplicate = "foo!`cmd` !`cmd`";
        String duplicateResult = PromptShellExecution.expand(duplicate, (command, _) -> {
            offsetCalls.add(command);
            return "REPLACED";
        });
        assertEquals(List.of("cmd"), offsetCalls);
        assertEquals("foo!`cmd` REPLACED", duplicateResult,
            "must replace matched span by offset rather than earlier skipped occurrence");
    }
}
