package com.claudecode.cli;

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.claudecode.services.plugins.runtime.PluginModelProviderSpec;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

/** Shutdown latency regression tests for {@link CliPluginProviderManager}. */
class CliPluginProviderManagerTest {

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void closeStopsMultipleSlowSigtermProvidersInParallelWithTightGrace(@TempDir Path tempDir) {
        // Sidecars that trap SIGTERM and sleep indefinitely must be terminated concurrently
        // with a tight grace window instead of serially waiting 2 seconds per provider.
        String trapScript = "import signal, time; signal.signal(signal.SIGTERM, lambda *_: None); time.sleep(30)";
        List<PluginModelProviderSpec> specs = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            specs.add(new PluginModelProviderSpec(
                "plugin-" + i + "@test",
                "plugin-" + i,
                "prov-" + i,
                "python3",
                List.of("-c", trapScript),
                Map.of(),
                tempDir,
                tempDir.resolve("data-" + i),
                "chat",
                null,
                "/health",
                "/v1/models",
                null));
        }

        CliPluginProviderManager manager = new CliPluginProviderManager(
            false, tempDir.resolve("plugin-providers.json"));
        manager.sync(specs);
        try {
            // Give the 3 Python processes a brief moment to install the SIGTERM handler.
            Thread.sleep(250);
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
        }

        long startNanos = System.nanoTime();
        manager.close();
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);

        assertTrue(elapsedMs < 1_500L,
            "CliPluginProviderManager.close() must stop providers concurrently with bounded grace "
                + "(3 SIGTERM-ignoring providers took " + elapsedMs + "ms)");
    }
}
