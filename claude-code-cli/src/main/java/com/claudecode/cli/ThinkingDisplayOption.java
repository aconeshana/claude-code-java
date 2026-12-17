package com.claudecode.cli;

import com.claudecode.core.engine.ThinkingDisplay;
import java.util.List;
import picocli.CommandLine;
import picocli.CommandLine.Option;

/**
 * The hidden {@code --thinking-display} flag shared by the root CLI and the
 * {@code claude web} family, so both accept the same parameter shape.
 *
 * <p>Mirrors 2.1.236/311's option (same description and choice list) and, like
 * the other enumerated CLI flags, normalizes the value before exposing it.
 */
final class ThinkingDisplayOption {

    static final String DESCRIPTION = "How thinking content appears in the response";

    static final class Converter implements CommandLine.ITypeConverter<String> {
        @Override
        public String convert(String value) {
            String normalized = ThinkingDisplay.normalize(value);
            if (normalized == null) {
                throw new CommandLine.TypeConversionException(
                    "It must be one of: " + ThinkingDisplay.SUMMARIZED + ", "
                        + ThinkingDisplay.OMITTED);
            }
            return normalized;
        }
    }

    @Option(names = "--thinking-display", hidden = true, description = DESCRIPTION,
            converter = Converter.class)
    private String value;

    String value() {
        return value;
    }

    /** Arguments that replay an explicit flag on a spawned child, or empty when unset. */
    List<String> forwardedArgs() {
        return value == null ? List.of() : List.of("--thinking-display", value);
    }
}
