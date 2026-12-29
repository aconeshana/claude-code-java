<h1 align="center">claude-code-java</h1>
<h6 align="center"><sub><small>a modern Java 25 harness, still evolving</small></sub></h6>

<p align="center">
  <img src="https://img.shields.io/badge/Java-25+-ED8B00?style=flat-square&logo=openjdk&logoColor=white" alt="Java">
  <img src="https://img.shields.io/badge/Gradle-9.7-02303A?style=flat-square&logo=gradle&logoColor=white" alt="Gradle">
  <img src="https://img.shields.io/badge/License-PolyForm%20Noncommercial%201.0.0-blue?style=flat-square" alt="PolyForm Noncommercial License 1.0.0">
</p>

> A claude code harness agent implemented in modern Java 25.

> **🌐 Language:** [English](README.en.md) | [中文](README.md)

## Overview

Provides **baseline capability** close to the official 2.1.197 release — conversation,
tool invocation, permissions, session management, and a terminal experience — with
more new features **continuously being added**.

## What can go beyond?

> The areas where claude-code-java aims to exceed the official release in ease of use.

### 1. Built-in model routing

Built-in model routing configuration. Without heavyweight external proxies, it natively
supports `anthropic`, `chat`, `responses`, and `gemini` protocols, with one-click provider
model discovery and batch import in both TUI (`/model`) and the Web UI.

![Model routing demo](docs/acceptance-assets/add-custom-model.png)

### 2. Built-in Feishu (Lark) / CC Connector external collaboration

Provides **real-time three-surface collaboration across TUI, Web UI, and Feishu** — reusing
the live local session event layer directly with bidirectional turns and first-responder-wins
permission resolution.

- **Supervised by the standalone Web daemon**: `cc-connect` sidecars, setup wizard, health
  watchdog, and log streaming are managed centrally by `claude web` (`/api/cc-connect/**`).
- **Dual-surface control**: attach or detach online TUI or headless sessions from Web UI
  Settings / sidebar rows, or directly from the TUI `Collaboration` footer.

![Web UI external collaboration control plane and live sidecar logs](docs/acceptance-assets/cc-connect-webui-logs.png)

![Feishu connect architecture outlook](docs/screenshots/feishu-connect-architecture.png)
<p align="center"><sub>▲ Concept outlook diagram (via. gpt-image-2)</sub></p>

![Feishu connect unfocused state](docs/acceptance-assets/collaboration-off-focused.png)

![Feishu connect picker](docs/acceptance-assets/collaboration-picker.png)

![Feishu connect picker (Feishu Thread)](docs/acceptance-assets/collaboration-picker-feishu.png)

![Feishu Thread association](docs/acceptance-assets/collaboration-feishu-thread.png)

### 3. Built-in HUD

Real-time awareness of model usage and various monitoring data — so your context
anxiety is handled for you.

![Claude HUD monitor](docs/acceptance-assets/hud.png)

### 4. Pokemon system

Upgrade your buddy into a Pokemon system — **38 kinds of Pokémon to gacha**.

<video src="https://github.com/user-attachments/assets/10bcc7b6-8a26-48af-a406-6b5e87df5a12" controls style="max-width: 100%;"></video>

### 5. Built-in sudo password input

Commands that need sudo used to break the flow: since claude code cannot do interactive
input inside the TUI, the model was constantly forced to stop and wait for a human
bridge to keep the agent moving. The current version covers the most common case —
password input; more interactive scenarios may follow if they prove worthwhile.

<!-- Media slot 5: sudo password input dialog screenshot -->
![Built-in sudo password input](docs/acceptance-assets/builtin-pwd-input.png)

### 6. Inline Image Protocol support

Image preview support — the author hasn't quite figured out what it's good for yet...

<!-- Media slot 6: Inline Image Protocol image preview screenshot -->
![Inline Image Protocol support](docs/acceptance-assets/Inline-Image-Protocol-support.png)

### 7. Project menu and cross-project resume

The official resume picker is a **flat list of sessions within one project**, and it
**refuses cross-directory resumes** outright — picking another project only prints a
`cd … && claude --resume …` hint and leaves you to start a new process yourself.

We turned it into a left-docked **project drawer** (a Codex-desktop-style two-level
project → session tree): opened by the leftmost footer button, by click, or via `/resume`;
`↑/↓` walks rows, `→/←` expands and collapses, `Enter` resumes, `x` arms a two-stage
delete, and `Space` opens a wide scrollable transcript preview driven by the same
rendering pipeline the resume picker uses — so a skimmed session looks exactly like the
session it will become. The project index is backed by a **fingerprint-validated
persistent cache** (file count + newest mtime): unchanged directories are served from
cache, and a changed directory rescans only itself, so hundreds of sessions stay snappy.

More importantly, **cross-project resume is a real in-process switch**: `user.dir`, the
QuerySession working directory, and the project identity (which selects the transcript
directory, the settings tiers, the project-scoped `CLAUDE.md`, and the permission root)
are all repointed together, and the transcript recorder, permission root, git-status
snapshot, and settings watcher are rebuilt. The switch is two-phase — the prepare phase
runs on a virtual thread, validates the target directory, and only stages; the apply
phase commits on the UI thread — so **an aborted resume leaves the outgoing project
untouched**.

> Known limits (deliberately deferred, not papered over): project-scoped MCP servers keep
> the outgoing project's connections, LSP roots are not restarted, and plugin/skill
> discovery is not rescanned.

In the Web UI, project management further extends to **multi-folder workspaces**: each project can bind a primary directory plus multiple additional folders (compatible with local `.claude/settings.local.json` and team-shared settings), with live `CLAUDE.md` / `.claude/rules` token budget inspection alongside project Skills and MCP servers.

![Multi-folder project workspaces and rules token budget](docs/acceptance-assets/multi-folder-projects.png)

### 8. Standalone Web Daemon, Web UI, Context Insights & LAN Model Gateway

The Web gateway runs as a **single-instance local daemon** (`claude web` / `claude web -d` on
fixed port `19845`, plus `claude web status` / `restart` / `stop`). Running `/web` inside TUI
reuses or detaches the daemon automatically so TUI sessions can start and exit independently
without dropping browser tabs, and Web UI can also open standalone headless sessions, run
scheduled cron tasks, supervise CC Connector sidecars, and optionally expose a stateless 4×4
cross-protocol LAN model relay (`sk-poco-*`).
See [docs/web-gateway-architecture.md](docs/web-gateway-architecture.md) for full details.

#### Web UI Workbench, Live TUI Discovery & General Settings

The Web UI ships with a Hero home screen (live `TUI` discovery badges for active terminal sessions), a three-pane conversation workbench with syntax-highlighted tool cards and one-click right-dock preview / trajectory jump, per-turn remote TUI cache-hit & token breakdowns, and a runtime console (bilingual i18n, Light/Dark/System theme, live transcript density re-folding, Busy-Enter Queue/Steer behavior, persisted default permissions, idle keepalive, and zero-drop runtime restart):

![Web UI chat workbench and tool code cards](docs/acceptance-assets/webui-chat-and-sessions.png)

![Web UI Hero home with live TUI discovery badge](docs/acceptance-assets/webui-hero-tui-badge.png)

![Remote TUI turn usage and cache-hit breakdown popover](docs/acceptance-assets/remote-tui-usage-popover.png)

![Web UI General Settings and in-place runtime controls](docs/acceptance-assets/settings-general-runtime.png)

#### Context Insights Panel

The **Context** tab is the companion **Context Insights** panel, which lays out what is
actually *inside* the context window instead of showing you a single percentage:

- **Context Stats**: Turns / Steps / Human Inputs / Tool Calls / Cache Hit / Cost
- **Token Stats**: the System Prompt, Tool Schemas, and Output shares (donut chart)
- **Timing Stats**: the real time split across TTFT, LLM Gen, and Tool runs — see at a glance whether the clock is going to the model or the tools
- **Current Context**: current token usage broken down by section (System / Tools / User / Assistant / Tool Results / Injected / Skill)
- **Context Browser**: expandable per category — `System Prompt` / `Tool Schemas` / `User Messages` / `Injected Context` / `Skill Injections` / `Assistant Messages` / `Tool Results` — with per-item drill-down to the raw content, plus a "Live (Next Request) / vs previous turn" comparison
- **Context Trend**: context usage plotted as a trend across Turns / Steps, so you can see which section is driving the growth

![Context Insights panel](docs/acceptance-assets/context-insights-panel.png)

#### Stateless 4×4 Cross-Protocol LAN Model Gateway

When LAN sharing is enabled, the same daemon port (`19845`) exposes a stateless 4×4 protocol translation relay (`Anthropic` / `OpenAI Chat` / `OpenAI Responses` / `Gemini`), automatically filtering proxy TUN virtual interfaces, listing reachable LAN addresses, supporting Claude-family fallback mapping and macOS sleep prevention so other Windows / Linux machines on your LAN can safely reuse local models:

![LAN 4x4 cross-protocol model gateway settings](docs/acceptance-assets/lan-model-gateway.png)

### 9. Four-Protocol Execution Trajectory

Deep execution observability across `Anthropic`, `OpenAI Chat`, `OpenAI Responses`, and `Gemini`:

- **Parallel Tool Waterfall**: top-level Input / Model / Tool swimlanes that detect concurrent tool batches (e.g. `⚡ Parallel ×3`), quantifying wall-clock time saved and per-tool execution timings.
- **Four-Protocol Request Audit & Adaptive Fallback**: inspect effective protocol, endpoint, adaptive `chat → responses` fallback attempts, reasoning effort, and cache-read / reasoning / content token splits per request.
- **Subagent Trajectory Drill-Down**: click into any `Explore` or child subagent to inspect its full internal trajectory, throughput (`tok/s`), TTFT, and nested tool calls, with breadcrumb navigation back to the parent session.

![Parallel tool waterfall and concurrency savings](docs/acceptance-assets/trajectory-parallel-waterfall.png)

![Four-protocol request options audit and adaptive fallback](docs/acceptance-assets/trajectory-four-protocol.png)

![Subagent trajectory drill-down with throughput and timing breakdown](docs/acceptance-assets/trajectory-subagent-drilldown.png)

### 10. Progressive Capabilities Center (Zero-Cache-Invalidation Tool · MCP · Skill Control)

Adding dozens of MCP servers and Skills normally bloats context and invalidates prompt caches whenever tools change. Poco introduces a **cache-preserving progressive capability controller**:

- **Per-Tool Granular Toggles**: dynamically toggle built-in Tools, Skills, and **individual MCP tools** via incremental `<system-reminder>` injection (`deferred_tools_delta`) with zero prefix cache invalidation and live token-savings tracking.
- **Session Override vs. Persisted Defaults**: switch cleanly between per-session overrides and saved defaults across all four model protocols, inspect live tool input parameter schemas on the right, and audit context injection events below.

![Progressive Capabilities Center with per-MCP-tool toggles and schema inspector](docs/acceptance-assets/capabilities-progressive-mcp.png)

### 11. Plugin Marketplace Runtime & Zero-Invasion Provider Bridge

- **Unified Hot-Reloadable Plugin Runtime**: shares `~/.claude/plugins` with TUI `/plugin` and `claude plugin` CLI; browse marketplaces, install/update/uninstall by `user` or `project` scope, and hot-reload Skills, slash commands, subagents, and MCP servers in place.
- **Zero-Invasion Plugin Provider Bridge**: bridge dozens of community model providers (e.g., OpenCode / Magpie ecosystems) with OAuth sign-in via isolated plugin sidecars, which can dynamically mount their own management panels inside Web UI Settings.

![Plugin marketplace and hot-reloadable runtime manager](docs/acceptance-assets/plugins-marketplace.png)

![OpenCode community model provider bridge catalog](docs/acceptance-assets/opencode-provider-bridge.png)

### 12. Resident Scheduled Cron Center

Managed persistently by the `claude web` daemon (`CliWebCronDaemon`), scheduled tasks keep firing on time even when every browser tab and terminal window is closed: visually configure daily / weekday / weekly / hourly / custom cron schedules with per-task model selection, reasoning-effort slider, target project binding, fresh-session-per-run, auto-archive, and idle-sleep keepalive.

![Resident scheduled cron task creation modal](docs/acceptance-assets/cron-create-modal.png)

## Architecture & Engineering Contracts

The project uses a layered **Java 25 + Gradle 9.7** architecture (16 product modules + React/Vite `webui/` + Lean 4 `formal/` proofs), backed by single-source-of-truth executable tests rather than duplicated tables:

- **Module Boundaries & Build Commands**: edges enforced by `ModuleArchitectureTest`; commands in [`CLAUDE.md`](CLAUDE.md)
- **Runtime Process Topology**: [`docs/architecture.md`](docs/architecture.md) · [`docs/web-gateway-architecture.md`](docs/web-gateway-architecture.md)
- **Dependency Versions**: [`gradle/libs.versions.toml`](gradle/libs.versions.toml)

### Dual launch: JVM & native binary

Runs either as a **JVM fat JAR** (`java -jar poco.jar`) or a standalone **GraalVM native binary** (`poco`, `< 500ms` startup across `nativeQuickCompile` `-Ob`, `nativeCompile` `-O2`, and `nativeReleaseCompile` `-Os`). Helper scripts under `scripts/` are development-only benchmarks outside packaged artifacts.

## Quick start

> Tagging `v*` triggers CI to build and upload per-platform binaries (see
> [`.github/workflows/release.yml`](.github/workflows/release.yml)).
> Each tag maps to one release version; asset names stay stable (no version suffix),
> and `releases/latest` always points to the newest release.

### Download

Download the binary matching your platform from [Releases](../../releases):

| Platform | Asset |
|----------|-------|
| macOS (native) | `poco-darwin-arm64` (Apple Silicon) or `poco-darwin-amd64` (Intel) |
| Linux | `poco-linux-arm64` or `poco-linux-amd64` |
| Windows | `poco-windows-amd64.exe` |
| Any platform (JVM) | `poco.jar` (cross-platform, requires Java 25) |

> **Binary cross-platform limits**: native binaries are bound to their build platform
> and cannot be reused across OS/arch; Apple Silicon / Windows ARM must be built on a
> matching machine.

### Windows launch

Open PowerShell in the download folder and run the x64 executable. No Java installation is required.

```powershell
.\poco-windows-amd64.exe --version
.\poco-windows-amd64.exe --cwd 'D:\Work\Example Project'
```

Replace the example path with an existing project directory. If Windows reports a missing
`VCRUNTIME140.dll` or `VCRUNTIME140_1.dll`, install the
[Microsoft Visual C++ v14 Redistributable for x64](https://learn.microsoft.com/en-us/cpp/windows/latest-supported-vc-redist?view=msvc-170).

The Bash tool uses Git for Windows.
If Git is installed in a custom location outside PATH, set `$env:CLAUDE_CODE_GIT_BASH_PATH`
to the full path of `bash.exe` in the current PowerShell window.

When piping Unicode text from Windows PowerShell 5.1, run
`$OutputEncoding = [Text.UTF8Encoding]::new($false)` in that window first to preserve
the characters on their way to the executable.

### macOS launch

After downloading, add the executable bit before running (macOS/browsers don't preserve
it for raw downloads):

**Recommended — native binary** (zero deps, fastest startup):

```bash
chmod +x poco-darwin-arm64 && ./poco-darwin-arm64
```

**Alt — JVM** (any platform, requires Java 25 installed):

```bash
java -jar poco.jar
```

## License

Except for third-party components and resources otherwise noted, this project is
licensed by `acone` under the
[PolyForm Noncommercial License 1.0.0](LICENSE).

- Permitted for personal study, research, experimentation, hobby projects, and other
  non-commercial uses.
- Commercial use is not permitted without separate written authorization from the
  project rights holder.
- Commercial integration, commercial distribution, paid services, or other commercial
  uses require a commercial license; please contact the project maintainer.
- The exact scope of authorization is governed by the [LICENSE](LICENSE) text.

Because the license restricts commercial use, this project is **source-available
software**, not OSI-defined open source. Third-party code, binaries, and resources
included or distributed by the project continue to apply their own licenses,
copyright notices, and trademark rules, and are not re-licensed by this project.

## Acknowledgments

- [pokemon-colorscripts](https://gitlab.com/phoneybadger/pokemon-colorscripts)
  (MIT) — provides the Pokémon ANSI artwork for the welcome screen; the original
  [license text](claude-code-ui/src/main/resources/welcome/pokemon-colorscripts-LICENSE.txt)
  is preserved in this repo.
- [Lanterna](https://github.com/mabe02/lanterna) (LGPL-3.0) — the terminal TUI
  framework. **A heartfelt thank-you to this project**: we forked the official
  [Lanterna fork](https://github.com/aconeshana/lanterna) and fixed IXON flow control
  and added theme inheritance-chain fallback.
- [cc-connect](https://github.com/chenhg5/cc-connect) — Session Host & IM sidecar:
  we forked and maintain the
  [cc-connect fork](https://github.com/aconeshana/cc-connect).
- [claude-hud](https://github.com/jarrodwatts/claude-hud) (MIT) — reference for the
  built-in HUD's info layout and metric presentation.
- [DeepSeek Harness](https://github.com/deepseek-ai/deepseek-harness) (MIT) — the
  **visual baseline** for the built-in Web UI: chat bubbles, the `+` command menu,
  the turn-process fold rules, and the `AskUserQuestion` answer card, along with the
  `--dsw-*` design tokens, are vendored from upstream source to keep pixel-level
  parity. The per-file kept/cut ledger is in
  [`webui/UPSTREAM.md`](webui/UPSTREAM.md).
- [dsh-context](https://github.com/bowenliang123/dsh-context) (Apache-2.0) — the
  source of the **Context Insights panel** (the Context tab, the `/context` modal,
  the Context Dashboard, and the Chat→Context jump). Note this is a **separate
  upstream project, not deepseek-harness**; its original `LICENSE` and `NOTICE` are
  preserved in the vendored directory.
- [ripgrep](https://github.com/BurntSushi/ripgrep) (MIT / Unlicense) — the bundled
  high-speed text search tool.
- [Picocli](https://picocli.info/) (Apache-2.0) — CLI framework.
- [Eclipse LSP4J](https://github.com/eclipse-lsp4j/lsp4j)
  (EPL-2.0 / EDL-1.0) — LSP client and protocol types.

Pokémon names, characters, and related marks are the property of their respective owners.

---