package com.claudecode.app;

import ch.qos.logback.core.PropertyDefinerBase;

/**
 * Supplies the launching JVM's process id to {@code logback.xml} as the {@code ccPid}
 * configuration property, so every line written to the shared
 * {@code claude-code-java.log} in the system temp directory can be attributed to one CLI process.
 */
public final class ProcessIdPropertyDefiner extends PropertyDefinerBase {

    @Override
    public String getPropertyValue() {
        return String.valueOf(ProcessHandle.current().pid());
    }
}
