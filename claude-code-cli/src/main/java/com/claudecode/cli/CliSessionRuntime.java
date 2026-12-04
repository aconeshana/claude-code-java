package com.claudecode.cli;

import com.claudecode.ui.lanterna.repl.LanternaProgressSink;
import java.util.concurrent.atomic.AtomicReference;

/** Strongly typed hand-off between CLI launch phases and the execution router. */
record CliSessionRuntime(
        CliLaunchRequest request,
        CliWorkspaceBootstrap.Workspace workspace,
        CliToolchainAssembler.Toolchain toolchain,
        CliEngineAssembler.EngineRuntime engine,
        CliSessionLifecycleView lifecycle,
        CliSessionRestoreCoordinator.Restoration restoration,
        CliOutput output,
        CliOutput errorOutput,
        AtomicReference<SdkControlBroker> sdkBrokerRef,
        LanternaProgressSink progressSink) {
}
