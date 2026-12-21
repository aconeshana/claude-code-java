# Vendored Upstream Assets

`webui/` vendors visual primitives, CSS modules, and design tokens from [deepseek-ai/deepseek-harness](https://github.com/deepseek-ai/deepseek-harness) (MIT) and [bowenliang123/dsh-context](https://github.com/bowenliang123/dsh-context) (Apache-2.0) to maintain pixel-level UI parity while adapting over our HTTP REST+SSE gateway (`openapi.yaml`) instead of upstream's Cordis/Typert RPC.

- **Base pin (`deepseek-harness`)**: `5dda764ed3aa172535a7967b06ff95d9cbfe536a`
- **Targeted pins (`deepseek-harness`)**: `fcc0ad462172` (changed-files review, directory picker, resource/store/layout primitives), `ce7073d` (`dsh-running-status` + `TextShimmer` tokens), `0e8bfc1b9df3` (`ui-subagent` header lineage catalog), `4b399c39a6d1479cd84ca591b4d7c88e24d38a96` (`ui-trajectory`, `ui-input-trigger` / `dsh-composer-menu`)
- **Context Insights (`bowenliang123/dsh-context`)**: `vendor/dsh-context/` (retains upstream `LICENSE` and `NOTICE`)

## Vendored trees

| Path here | Upstream path | Scope & Gateway Binding |
|-----------|---------------|-------------------------|
| `vendor/theme/styles/` | `packages/client/ui-theme/src/styles/` | Verbatim `--dsw-*` design tokens (`body[data-ds-dark-theme]`) |
| `vendor/ui-primitives/` | `packages/client/ui-primitives/src/` | Cordis-free UI primitives (`Menu`, `Dialog`, `HoverCard`, `PathLabel`, icons) |
| `vendor/dsh-composer-menu/` | `packages/client/ui-input-trigger/` + `ui-commands/` | Composer `+` and `/` command/file trigger menu over `GET /api/commands` & `GET /api/file-suggestions` |
| `vendor/dsh-stats-pills/` | `packages/client/ui-chat/` | Composer session-stat pills and turn-tail usage/duration pills |
| `vendor/dsh-turn-process/` | `packages/client/ui-chat/src/client/` | Turn-process fold rules and per-turn tail anchor |
| `vendor/dsh-step-process/` | `packages/client/ui-chat/src/client/` | `StepProcessGroup` collapsible thinking/tool step container with capped scroll |
| `vendor/dsh-running-status/` | `packages/client/ui-chat/src/client/chat/` | Shimmering running-turn status + elapsed clock (`GET /api/spinner-verbs`, pin `ce7073d`) |
| `vendor/dsh-user-questions/` | `packages/client/ui-user-questions/` | `AskUserQuestion` single/multi-select & free-text card (`POST /api/permissions/respond`) |
| `vendor/ui-deliverables/` | `packages/client/ui-deliverables/src/` | Changed-files card, hover preview, review tab, and diff viewer (`GET /api/changes.{summary,diff}`, pin `fcc0ad462172`) |
| `vendor/ui-directory-picker-browse/` | `packages/client/ui-directory-picker-browse/src/client/` | Miller-column workspace browser + New Folder dialog (`GET/POST /api/directories`, pin `fcc0ad462172`) |
| `vendor/resources/` | `packages/client/resources/src/client/` | `dsh-resource://` registry, refcounted streams, and `useResource` (pin `fcc0ad462172`) |
| `vendor/ui-layout/` | `packages/client/ui-layout/src/client/` | Column geometry (`computeColumns`) and sidebar/rightbar stores (pin `fcc0ad462172`) |
| `vendor/store/` | `packages/client/store/src/` | `createSnapshotStore` / `defineStore` reactive store engine (pin `fcc0ad462172`) |
| `vendor/workspace-path/` | `packages/util/workspace-path/src/` | `dsh-resource://file/…` URI grammar and path display helpers (pin `fcc0ad462172`) |
| `vendor/chat-styles/` | `packages/client/ui-{chat,conversation,approval,layout,sidebar,settings-general,permission-presets,schedule}/` | Verbatim `.module.css` sheets paired with local gateway-wired `.tsx` views |
| `vendor/dsh-context/` | `bowenliang123/dsh-context` `src/{shared,client}/*` | Context Insights tab, `/context` modal, Context Dashboard (`GET /api/session/context/{timeline,detail,content,overview}`) |
| `vendor/ui-subagent/` | `packages/client/ui-subagent/src/client/` | Header subagent lineage menu flattened onto in-session `Task`/`Agent` sidechains (`GET /api/sessions/{id}/agents/*`) |
| `vendor/ui-trajectory/` | `packages/client/ui-trajectory/src/client/` | Trajectory (`运行轨迹`) waterfall & inspector (`GET /api/sessions/{id}/trajectory`, pin `4b399c39a6`) |
| `vendor/dsh-context-meter/` | `packages/client/ui-conversation/src/client/` | Composer context-occupancy ring and breakdown popover |
| `vendor/dsh-model-select/` | `packages/client/ui-model-select/src/client/` | Composer model & reasoning-effort selector (`GET/POST /api/session/context`) |
| `vendor/ui-dockkit/` | `packages/client/ui-dockkit/src/client/` | Right-column multi-tab dock shell and fullscreen controller (`RightPanel.tsx`) |
| `vendor/ui-open-in-app/` | `packages/client/ui-open-in-app/src/client/` | Split-button "Open in application" control (`GET/POST /api/workspace-open`) |

## Protocol & Architecture Adaptation Boundaries

Every directory under `webui/vendor/` is enforced against the table above by `src/__tests__/staticAndVendorInvariants.test.ts`. Durable cross-layer contracts:

1. **Vendor-first, Ground Truth pin discipline**:
   - `webui/vendor/` holds runtime-imported upstream dependencies (CSS modules, `--dsw-*` tokens, Cordis-free primitives/engines, and Props-decoupled UI shells), anchored to exact upstream commits in `vendor-lock.json` (`vendorParityGate.test.ts` L1–L4).
   - **Upgrade pins instead of splitting fake local CSS**: Paired `Foo.tsx` and `Foo.module.css` files must pin the exact same upstream commit (`vendorParityGate` L4). When an upstream component needs newer upstream styles, upgrade the lock pin and sync the stylesheet verbatim rather than rolling back CSS and copying upstream rules into `src/styles/*.local.module.css`.
   - **Clean local boundary**: `src/styles/*.local.module.css` is strictly reserved for minimal menu-surface/overflow adapter shims and genuinely local features absent from upstream (e.g. `SudoCard`, `cc-connect`, parallel trajectory rails). All gateway/TUI/cc-connect/model/sidechain protocol adaptation lives in `src/views/`, `src/adapters/`, and `src/store/`, and core user paths are locked end-to-end by `src/__tests__/mainShellCoreFlows.test.tsx`.
   - Always vendor upstream primitives/CSS modules before wiring gateway adapters; never substitute raw `<select>` or blocking `window.alert/confirm/prompt` dialogs (`staticAndVendorInvariants.test.ts`), and never invent UI features absent from upstream without explicit approval.
2. **Turn-pipeline slash commands**: Picking a `/` command inserts `/name ` into the composer draft; submitting sends it through `POST /v1/messages`, where `QueryLoop` / `HeadlessTurnDriver` dispatches `CommandRegistry` server-side rather than calling a separate command RPC.
3. **`@path` mention escaping**: Unlike upstream's quoted `@"my file"`, `formatMention` backslash-escapes spaces (`@my\ file.ts`) to match Java's `AtMentionedFilesProvider` grammar (`atReference.test.ts` + `AtMentionedFilesProviderTest`).
4. **Workspace resource URIs**: `dsh-resource://file/…` resolves strictly within the active session's workspace root via `GET /api/workspace-{tree,file}` and `GET /api/changes.{summary,diff}`.
5. **Isolated Tailwind for `dsh-context`**: `vendor/dsh-context/styles/tailwind.css` sets `@tailwind utilities source(none)` and `@source "../client"` with no preflight (`GuideOwnershipTest`), and `/api/session/context/{timeline,detail,content,overview}` intentionally preserve `dsh-context`'s camelCase JSON schema.
6. **In-session subagents**: Upstream subagents are child sessions; here subagents are in-session `Task`/`Agent` sidechains (`sidechains/<agentId>.jsonl`), so `vendor/ui-subagent/` flattens child-session trees onto `/api/sessions/{id}/agents/{agentId}/{transcript,prompt,stop,trajectory}`. The sidebar row status (`SessionNodeItem` / `sessionStatus`) therefore reads `CatalogSession.running_subagent_count` from `GET /api/sessions` (omitted when zero, like `running`) for upstream's `runningSubagentCount`, because the gateway has no child-session tree to count.

## Local Modifications & Refresh

- Upstream DeepSeek brand art (`FishLogo.tsx`, `BrandWordmark.tsx`) was removed from `vendor/ui-primitives/` in favor of `src/views/brand/*`.
- `src/global.css` defines `--dsw-alias-separator-primary: var(--dsw-alias-label-caption)` to satisfy `StatsPills.module.css`'s upstream-undefined token, and `--dsw-alias-menu-icon` (from upstream `4b399c39` `design-platform.css`) for `ComposerMenu.module.css`.
- `src/global.css` defines `--dsw-font-family-mono: var(--dsw-font-markdown-code-font-family)` for `dsh-context`'s `modal.css`, which consumes it without any upstream definition.
- `vendor/theme/styles/design-platform.css` predates several upstream alias families; `--dsw-specific-guide-hero` and `--dsw-specific-sidebar-right-flash` (consumed by `vendor/chat-styles/GuideBody.module.css` and `SidebarRight.module.css`) were copied in verbatim from upstream.
- Locally added code in `vendor/dsh-model-select/ModelSelect.tsx` and `vendor/chat-styles/ToolRow.module.css` referenced tokens that exist nowhere (`--dsw-alias-bg-subtle`, `--dsw-alias-border-def`, `--dsw-font-sm-13`); they now use `--dsw-alias-interactive-bg-{hover,active}`, `--dsw-alias-border-l2`, and `--dsw-font-xs-13`.
- Every `var(--dsw-*)` must resolve to `vendor/theme/styles/*.css`, `src/global.css`, or a declaration in the same file (`staticAndVendorInvariants.test.ts`).
- **Composer toolbar structure**: `src/views/InputBar.tsx` mounts the permission chip's `.modes` block **inside** `.tools`, as upstream `packages/client/ui-conversation/src/client/skeleton/InputBar.tsx` does. The vendored `.row` is `flex-wrap: wrap` + `justify-content: space-between`; a sibling `.modes` loses its left anchor under the first wrapped line (the right dock opening narrows the column until `.trailing` wraps) and drifts to the card's right edge. Deviation: this app's inline shortcut legend (`composer.hint`, "Enter 发送 · Shift+Enter 换行", dropped here) has no upstream counterpart — upstream describes Enter in Settings and keeps the running hint on the placeholder — and its ~180px was exactly what forced that wrap.
- Minimal overflow/height-containment rules (0 extra classes, >=80% L3 containment) were added to `vendor/ui-primitives/{Modal,Toast,Tooltip,HoverCard,RiskConfirmation,WebBlock,user-text,markdown/MarkdownText}.module.css` and `.submenuScroll` wrapper in `vendor/ui-primitives/Menu.tsx` (styled via `src/styles/Menu.local.module.css`) to prevent huge-text layout breakage; re-apply or keep on upstream refresh (`hugeTextOverflowGate.test.ts`).
- Refresh vendored files from pinned commits (`curl -sfL "https://raw.githubusercontent.com/deepseek-ai/deepseek-harness/<commit>/<upstream-path>" -o <local-path>`), re-apply local shims above, and verify `pnpm exec tsc -b && pnpm test && pnpm build`.
