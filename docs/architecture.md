# Architecture

The canonical 16 modules are declared in [`settings.gradle.kts`](../settings.gradle.kts), exact dependency edges and `api` export exceptions are enforced by `ModuleArchitectureTest`, and tool/command module ownership is enforced by `GuideOwnershipTest`.

## Module Layering Roles

| Layer | Modules | Boundary Rule |
|-------|---------|---------------|
| Domain & runtime core | `core`, `permissions`, `runtime` | Pure contracts, policy, and `QuerySession` orchestration; zero dependency on UI, tools, or concrete services |
| Transports & external protocols | `http`, `api`, `session`, `mcp`, `lsp` | Wire codecs, persistence, and protocol clients; model-visible MCP/LSP tool wrappers live in `tools` |
| Feature adapters | `tools`, `services`, `commands` | Compose inner policies and protocol clients; never depended upon by inner modules |
| Endpoints, composition & packaging | `ui`, `gateway`, `cli`, `sdk`, `app` | `ui` (Lanterna) and `gateway` (HTTP+SSE + LAN proxy) consume narrow ports; `cli` is the composition root; `sdk` drives `cli` out-of-process (`runtimeOnly`); `app` packages JAR/native binaries |

## Process Topology & Plane Isolation

At runtime the system splits into **0..N independent TUI processes** and **one single-instance resident Web daemon** (`claude web` / `claude web -d`, fixed port `19845`):

| Process / Plane | Owns | Explicitly does NOT own |
|-----------------|------|-------------------------|
| **TUI Process** (`claude` / `poco`) | Project-scoped `QuerySession`, Lanterna UI, local tools/MCP/LSP, `InteractionCoordinator`, `SessionLinkServer` UDS/loopback endpoint + `web-workers/<pid>.json`, and `WebGatewayCollaborationBridge`. | HTTP/Web UI serving, `cc-connect` sidecar spawning, cron daemon, or LAN model proxy. |
| **Web Daemon — Control & Mirror Plane** (loopback + Launch Token) | `GatewayServer` (`/api/**`, `/webui/**`, `/api/events`), `RemoteWorkerPool` bridging online TUIs over Session Link, `CliHeadlessGatewaySessions`, `CliWebCronDaemon`, and `CliWebRuntimeControl`. | Direct terminal rendering or cross-project in-place mutation of a running TUI's `cwd`. |
| **Web Daemon — CC Connector Supervision** (`CliCcConnectManager`) | `~/.claude/cc-connect.toml` & Feishu setup (`/api/cc-connect/setup`), per-session `cc-connect` sidecar supervision/logs (`/api/cc-connect/{attach,detach,logs}`), and `cc_connect.changed` SSE events. | Coupling sidecar lifecycle to TUI startup. |
| **Web Daemon — LAN Model Proxy Plane** (`com.claudecode.gateway.lan`, `sk-poco-*`; isolation enforced by `LanProxyPlaneBoundaryTest`) | Stateless 4×4 cross-protocol LLM forwarding (`/v1/messages`, `/v1/chat/completions`, `/v1/responses`, `/v1beta/models/*`), CIDR/model allowlists, tier stand-ins, and telemetry. | Any access to `/api/**`, `/webui/**`, `SessionHostRegistry`, local files, or local tools (`403 Forbidden`). |

## Core Runtime Seams

- **Query & Turn Loop (`claude-code-runtime`)**: `QuerySession` (`DefaultQuerySessionFactory` wired only in `cli`) drives virtual-thread streaming, repeated `tool_use` turns, `@CacheTier`-classified side queries, `ScopedValue`-isolated `SessionCostState`, compaction, and presentation-neutral `InteractionCoordinator` prompts. Core state-machine transitions and termination are formally verified in `formal/`.
- **Dynamic Tool Assembly (`claude-code-tools` + `claude-code-cli`)**: Model-visible tools are assembled dynamically via `ToolBootstrap` and `CliToolchainAssembler` (never hardcode a fixed tool count; permission-engine coverage is verified by `PermissionToolCatalogContractTest`).
- **Hooks & Compaction (`claude-code-services`)**: `HookEngine` dispatches shell, HTTP, prompt, and agent hooks across `HookEvent` lifecycles in parallel on virtual threads; `CompactService` coordinates micro, automatic, manual, and context-limit recovery compaction.
