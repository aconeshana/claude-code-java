# Terminal UI Boundaries & Protocols

The Lanterna TUI lives under `claude-code-ui/src/main/java/com/claudecode/ui/` and consumes runtime/application ports injected by `CliInteractiveRuntimeAssembler` without depending on `services`, `mcp`, `gateway`, or `session` implementations.

## Scene & Feature Composition

- `LanternaReplScreen` owns terminal/GUI-thread lifecycle and the `SlashHost` port, delegating widget/controller graph construction to `ReplComposer` (`ReplContext` → `ReplGraph`).
- The composed graph communicates back to the screen strictly through `ReplComposer.Host`.
- Domain slices under `lanterna/features/` implement `ReplFeature` to contribute inline overlays (`ReplSceneLayout` owns z-order mounting) and register typed capabilities on `ReplCommandUiBridge`. Slash commands bind to `ReplCommandUiBridge`, never directly to `LanternaReplScreen`.
- `ReplFeatureArchitectureTest` and `ReplSceneOrderSnapshotTest` enforce these boundaries and overlay mount order.

## Terminal Protocol Surface

| Capability | Owner |
|---|---|
| OSC 8 hyperlinks | `MarkdownRenderer`, `Ansi` |
| OSC 9;4 progress & OSC 21337 tab status | `TerminalController` |
| Terminal title updates | `TerminalController` |
| Clipboard copy (OSC 52 + native image/text) | `OSC52Helper`, `StatsScreenshot` |
| Bracketed paste & atomic image/text chips | `PromptPasteHandler`, `PromptPastedContentController`, `PromptChipEditor` |

## Documented Product Boundaries

- `UsagePane` renders local token/cost metrics; subscriber-specific OAuth quota and overage upsells do not apply to the API-key/custom-router auth model.
- `WorktreeExitDialog` handles exiting an active worktree session, whereas `/worktree` remains a hidden compatibility stub (`CommandFactoryIntegrityTest`).

See [`color-system.md`](color-system.md) for palette/quantization rules and [`diff-renderer.md`](diff-renderer.md) for ANSI vs structured Lanterna diff rendering.
