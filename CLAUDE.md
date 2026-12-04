# Claude Code Java — Development Guide

A terminal and web-enabled coding agent implemented in Java 25. It supports Anthropic endpoints as
well as user-defined Anthropic-compatible, OpenAI-compatible (`chat` / `responses`), and Google
Gemini (`gemini`) model endpoints, with an in-process HTTP+SSE Web UI gateway and optional LAN
multi-protocol model relay.

## Quick Reference

| Task | Command |
|------|---------|
| Build / Test | `./gradlew build` / `./gradlew test` |
| Single module | `./gradlew :claude-code-core:build` |
| Package JAR | `./gradlew :claude-code-app:shadowJar` (`java -jar claude-code-app/build/libs/poco-*.jar`) |
| Native quick image | `./gradlew :claude-code-app:nativeQuickCompile` |
| Native reflection audit | `./gradlew :claude-code-app:verifyNativeAgentMetadata` |
| Commit-time quality gates | `./gradlew --no-configuration-cache --no-parallel preCommitQuality` |
| Formal proofs & conformance | `(cd formal && lake build) && FORMAL_REQUIRE_VERIFIER=true ./gradlew :claude-code-runtime:test --tests "*QueryLoopConformanceTest" :claude-code-api:test --tests "*ProtocolMatrixAndGrammarConformanceTest"` |
| WebUI typecheck / test / build | `pnpm --dir webui exec tsc -b && pnpm --dir webui test && pnpm --dir webui build` |

## Module Map

```
claude-code-core     → stable model protocols, policies, value objects
claude-code-http     → shared OkHttp transport
claude-code-api      → provider configuration, routing, multi-protocol wire codec, and API clients
claude-code-permissions → allow/deny/ask system
claude-code-runtime  → QuerySession + headless session/turn orchestration + UI application ports
claude-code-gateway  → in-process HTTP+SSE third session endpoint (web UI, scheduled tasks, LAN model proxy)
claude-code-tools    → built-in + runtime-provided tool system (some tools are platform- or feature-gated)
claude-code-commands → slash command registry (commands, availability gates, and hidden stubs)
claude-code-mcp      → Model Context Protocol
claude-code-session  → JSONL session persistence
claude-code-services → hooks, compaction, memory, settings, and plugins
claude-code-ui       → Lanterna TUI
claude-code-lsp      → LSP integration
claude-code-cli      → Picocli entry point and composition root
claude-code-sdk      → out-of-process Agent SDK and in-process SDK MCP servers
claude-code-app      → assembly + packaging
```

`build-recipes` is a build-time OpenRewrite/Refaster helper project outside the runtime graph;
`webui/` is bundled via `:claude-code-app:buildWebui`. Executable module boundaries, tool/command
ownership, and API parity are enforced by `ModuleArchitectureTest`, `GuideOwnershipTest`,
`PermissionToolCatalogContractTest`, `CommandFactoryIntegrityTest`, `CacheTierAuditTest`, and
`GatewayOpenApiContractTest`.

## Code Standards

- **Java 25**: records for immutable data carriers, sealed interfaces for closed unions,
  pattern-matching switches, and virtual threads for blocking I/O.
- **Visibility**: package-private by default; `public` only for deliberate package or module APIs.
- **`@Explanation` annotation**: briefly explain declarations that intentionally differ from the
  original product. Do not use it for ordinary refactoring, language details, or unfinished work.
- **Compatibility**: read the public protocol documentation, current implementation, and contract
  tests before changing wire-sensitive behavior; never invent APIs or wire formats.

## Pre-Push CI Gates

1. **Java & Quality (`.github/workflows/java.yml`)**: `./gradlew test`, `preCommitQuality` (PMD, `-Xdoclint:reference`, dependency convergence, OpenRewrite), `:claude-code-app:verifyNativeAgentMetadata`, `:claude-code-app:nativeQuickCompile`, and live `web -d` / `web status` / `web stop` smoke.
2. **Formal Proofs (`.github/workflows/formal.yml`)**: `cd formal && lake build` (zero `sorry`) plus `QueryLoopConformanceTest` and `ProtocolMatrixAndGrammarConformanceTest` with `FORMAL_REQUIRE_VERIFIER=true`.
3. **WebUI (`.github/workflows/webui.yml`)**: `pnpm exec tsc -b`, `pnpm test`, and `pnpm build` in `webui/`.

## Configuration

- **Auth & Models**: `ANTHROPIC_AUTH_TOKEN` (gateway bearer); `$CLAUDE_CONFIG_DIR/model.json` for custom `anthropic` / `chat` / `responses` / `gemini` endpoints; `@CacheTier` `ONE_SHOT` model overrides via `sideQueryModel` (`sessionTitleModel`, `renameModel`, `toolSummaryModel`) and pinned `permissionExplainerModel`, `hookEvaluatorModel`, `insightsModel`.
- **Web Daemon, CC Connector & LAN Proxy**: fixed port `19845` (test override: `CLAUDE_WEB_PORT`), discovery at `$CLAUDE_CONFIG_DIR/web-gateway.json`, online endpoints at `web-workers/*.json`, projects at `web-projects.json`, cron store at `scheduled_tasks.json`, CC Connector managed via `/api/cc-connect/**`, and isolated stateless LAN model proxy keys (`sk-poco-*`) at `gateway.json`.
- **Settings & Transcripts**: `$CLAUDE_CONFIG_DIR` (default `~/.claude`, global config `.claude.json`); settings merged across user (`settings.json` / `cowork_settings.json`), project (`.claude/settings.json`), local (`.claude/settings.local.json`), OS managed drop-ins, and `--settings`; transcripts at `$CLAUDE_CONFIG_DIR/projects/<sanitized-cwd>/<sessionId>.jsonl`.

## Docs

- [Architecture & runtime topology](docs/architecture.md)
- [Build, native assets & startup smoke](docs/build-and-test.md)
- [Terminal UI boundaries](docs/ui-components.md) · [Color system](docs/color-system.md) · [Diff renderer](docs/diff-renderer.md)
- [HUD metrics specification](docs/hud-metrics-specification.md)
- [Memory system](docs/memory-system.md)
- [Session Host & IM integration](docs/session-host-im.md)
- [Web UI & gateway architecture](docs/web-gateway-architecture.md) · [Brand assets](docs/brand-assets.md)
- [Lean 4 formal verification](formal/README.md)
