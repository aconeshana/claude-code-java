# Vendored upstream assets

This directory vendors visual assets from [deepseek-ai/deepseek-harness](https://github.com/deepseek-ai/deepseek-harness)
(MIT licensed) so the webui keeps pixel-level parity with the upstream chat
interface while owning its own protocol adapter (our gateway REST+SSE, not
cordis/Typert RPC).

- Upstream commit: `5dda764ed3aa172535a7967b06ff95d9cbfe536a` (master, 2026-09-08)
- Second pin: `fcc0ad462172` (master HEAD, 2026-11-04) — **the changed-files
  review system only** (`vendor/ui-deliverables/`, `vendor/resources/`,
  `vendor/ui-layout/`, `vendor/store/`, `vendor/workspace-path/`, and the
  HoverCard/PathLabel/product-icon additions under `vendor/ui-primitives/`).
  The `5dda764` base still governs every other tree here. See "The
  changed-files review pin" below.

## Vendored trees

| Path here | Upstream path | Notes |
|-----------|---------------|-------|
| `vendor/theme/styles/` | `packages/client/ui-theme/src/styles/` | All 6 CSS files copied verbatim (`--dsw-*` design tokens, light/dark via `body[data-ds-dark-theme]`) |
| `vendor/ui-primitives/` | `packages/client/ui-primitives/src/` | Full package source; already cordis-free upstream (runtime deps are public npm packages only) |
| `vendor/dsh-composer-menu/` | `packages/client/ui-input-trigger/` + `ui-commands/` | The composer "+" menu — see the section below |
| `vendor/dsh-stats-pills/` | `packages/client/ui-chat/` | The composer session-stat pills + the turn-tail usage/time pills — see the section below |
| `vendor/dsh-turn-process/` | `packages/client/ui-chat/src/client/` (`contract/turn-process.ts`, `contract/assistant-content.ts`, `conversation-nodes/turn-process.ts`, `conversation-nodes/turn-process-presentation.ts`, `conversation-nodes/turn-tail.ts`) | The turn-process fold rules + the per-turn tail anchor — see the section below |
| `vendor/dsh-step-process/` | `packages/client/ui-chat/src/client/` (`chat/ChatGroupSeat.tsx`, `chat/ChatGroupSeat.module.css`, `chat/step-process.ts`, `chat/use-process-scroll.ts`, `chat/use-scroll-follow.ts`, `contract/process-groups.ts`, `conversation-nodes/process-activity.ts`, `locale.ts` `message.stepProcess.*`) | Step-level process grouping (`StepProcessGroup`): collapses consecutive thinking & tool-call steps into one live/settled summary header with capped internal scrolling (`max-height: min(400px, 50vh)`) and top/bottom fade masks in compact mode, adapted to plain props over `MessageState[]` |
| `vendor/dsh-running-status/` | `packages/client/ui-chat/src/client/chat/` (`RunningStatus.tsx`, `message-chrome.ts`, `accessibility.module.css`) | The running-turn indicator (shimmer + live elapsed clock, worded with the TUI spinner verbs; whale icon dropped), **at commit `ce7073d`** — see the section below |
| `vendor/dsh-user-questions/` | `packages/client/ui-user-questions/` | The `AskUserQuestion` answer card (pager, single/multi-select, custom free text) — see the section below |
| `vendor/ui-deliverables/` | `packages/client/ui-deliverables/src/client/` + `src/changes.ts` (at the **second pin**, `fcc0ad462172`) | The changed-files review system: conversation-area card, hover preview, review tab, and the diff viewer. **Replaced** the earlier `ProducedFiles` chip row and `ChangesModal` portal outright — both are deleted, not retained as fallbacks. See "The changed-files review pin" below |
| `vendor/ui-directory-picker-browse/` | `packages/client/ui-directory-picker-browse/src/client/` (`DirectoryBrowser.tsx`, `DirectoryBrowser.module.css`, zh/en locale copy, at `fcc0ad462172`) | The in-app Miller-column workspace directory browser + "New folder" dialog, backed by `GET/POST /api/directories` (`GatewayDirectoryPickerHandler`). Component and CSS are verbatim upstream; only the `@primitives` and `Translate` imports are adapted. |
| `vendor/resources/` | `packages/client/resources/src/client/` (second pin) | The `dsh-resource://` address model — registry, `protocolOf`, refcounted frame streams, `useResource` |
| `vendor/ui-layout/` | `packages/client/ui-layout/src/client/` (second pin) | Column geometry (`computeColumns`) + the sidebar/rightbar stores |
| `vendor/store/` | `packages/client/store/src/` (second pin) | The snapshot-store engine (`createSnapshotStore`/`defineStore`) the three trees above are built on |
| `vendor/workspace-path/` | `packages/util/workspace-path/src/` (second pin) | The `dsh-resource://file/…` address grammar and the path/display helpers |
| `vendor/chat-styles/` | scattered `.module.css` from `ui-chat` / `ui-conversation` / `ui-approval` / `ui-layout` / `ui-sidebar` / `ui-settings-general` / `ui-permission-presets` / `ui-schedule` | Styles only — the paired `.tsx` files are deeply cordis-coupled upstream, so the components are re-written locally against the same class names |
| `vendor/dsh-context/` | **different upstream**: [bowenliang123/dsh-context](https://github.com/bowenliang123/dsh-context) `src/shared/*` + `src/client/*` (Apache-2.0, own `LICENSE`/`NOTICE` in the directory) | The Context tab / `/context` modal / Context Dashboard / Chat→Context jump — see the section below |
| `vendor/ui-subagent/` | `packages/client/ui-subagent/src/client/` (`SubagentHeaderLineage.tsx`, `SubagentHeaderLineage.module.css`, `locales.ts`) | The header subagent catalog: descendant-count trigger + subagent menu. Upstream browses **child sessions**; this product's subagents are in-session `Task`/`Agent` calls, so the tree is flattened and the child-session machinery is cut — see the section below |
| `vendor/ui-trajectory/` | `packages/client/ui-trajectory/src/client/` (at `4b399c39a6d1479cd84ca591b4d7c88e24d38a96`) | The Trajectory (`运行轨迹`) tab: sticky toolbar, 3-lane Chrome-Network timeline, virtualized turn/step ledger, and split-pane record/request inspector, adapted over `GET /api/sessions/{id}/trajectory` & `GET /api/sessions/{id}/agents/{agentId}/trajectory` with two user-approved extensions: multi-sublane parallel tool call packing + fork-join concurrency waterfall, and bounded (`depth <= 2`) subagent trajectory drill-down |

### `vendor/dsh-composer-menu/` — the composer "+" menu

Upstream's composer "+" button and a typed `/` open one menu (ui-commands'
README): an Add section (File, Goal, Plan, Feedback) and a Commands section
(Compact, Permission, Model, Export) in usage order, fed by ui-input-trigger's
menu pipeline over ui-commands' host command catalog. This app's "+" button
previously opened a raw file picker — the wrong control entirely. The menu is
now vendored from upstream's real source with these deliberate cuts:

| File here | Upstream source | Notes |
|-----------|----------------|-------|
| `menuCore.ts` | `ui-input-trigger/src/core/menu.ts` | The pure reducer, kept nearly verbatim: stale-while-revalidate refinement, the shared pointer/keyboard highlight (last input wins), wrap-around move, auto-close on all-empty. Cut: the multi-source roster seeding (this app has one command source — the roster's one group is seeded inline by `InputBar.tsx`'s `openMenu`) and `exactMatch` (its only consumer is the `/`-token adjudication this composer does not have). |
| `ComposerMenu.tsx` | `ui-input-trigger/src/client/MenuView.tsx` | The rendering, kept nearly verbatim: combobox pattern (focus never leaves the composer — rows are mousedown-handled, highlight rides `aria-activedescendant`), outside-close rule (a press outside menu AND card dismisses; presses on the textarea/button row keep it open), skeleton rows while pending, section titles, the title→alias→right-aligned-description row. Cut: the breadcrumb header and the drill seat (Tab keycap + chevron) — both serve `@`-reference directory descent this menu has no equivalent for — and the `useSyncExternalStore` plumbing over the cordis service (state arrives as one plain prop). The outside-close anchor lookup uses `.ccj-composer-card` (the class `InputBar.tsx` adds to the vendored card) instead of upstream's `[data-composer-card]` attribute. |
| `ComposerMenu.module.css` | `ui-input-trigger/src/client/MenuView.module.css` | Verbatim except the same drill/breadcrumb blocks cut from the TSX. All consumed `--dsw-*` tokens exist in the already-vendored `theme/styles/design-platform.css`. |
| `sectionRows.ts` | `ui-commands/src/client/presentation.ts` (`sectionRows`) | Upstream pins each section's rows to a fixed usage-order list (`add: [file, goal, plan, feedback]`, `commands: [compact, permission, model, export]`) and closes the Commands section with unlisted catalog rows. This app's catalog is the gateway's full `/api/commands` listing (every non-hidden registry command, skills included) with no fixed usage order, so: the Add section carries the one client-side addition (the File row) and every catalog row lands in the Commands section in registry order — the same merge shape dsh gets from host commands + client contributions. Upstream's `builtinRowFace` localized-title/icon table is not ported: our catalog rows carry their registry descriptions directly and the only labels are the File row and the section headings, both local. |

Product-scope deviations (documented, not gaps):

- **A pick inserts `/name ` as plain text; there is no argument-claim machine.**
  Upstream's `leadingInput` commands keep the claimed token in the draft and
  route the submit through `command.execute` RPC with argument hints and
  localized claim tokens. This gateway has no command-RPC route — a submitted
  `/name args` line goes through the turn pipeline, which dispatches slash
  commands server-side (`CommandRegistry.dispatchNonInteractive` on the
  headless session path). The menu therefore only inserts the token; Enter
  submits it like any typed slash line.
- **The `hint`/`argument_hint` field is carried but not rendered as ghost
  text.** Upstream renders a claim's hint as CSS generated content after the
  draft; that ghost-text mechanism is part of the claim machine above.
- **Typed `/` trigger and fuzzy query filtering (ported).** Typing `/` at the
  start of the draft opens the same `ComposerMenu` shell via
  `SlashTriggerPlugin` + `src/views/slashCommand.ts` over the shared
  `src/store/commands.ts` (`GET /api/commands`) store. An empty `/` query shows
  all commands under the Commands section; typing further filters and ranks
  every row client-side with vendored `rankByName` (`@primitives`), auto-closing
  when no candidate matches. Picking a row via click, `Enter`, or `Tab`
  replaces the active `/query` token with `/name `. The "+" button continues to
  open the full Add (File) + Commands pick list.

### `@`-file references (typed trigger, 2026-11-02)

The composer's `@` completion — upstream's `ui-reference` source over the
`ui-input-trigger` detect pipeline, which this app previously lacked entirely.
Typing `@` opens a files menu; picking a row inserts an `@path` mention the
backend reads at submit time. This also restores the two blocks the composer
menu's first pass cut as "serving `@`-reference directory descent this menu
has no equivalent for": the drill verb is back (Tab on a directory row), and
with it a files-only group under the same vendored shell.

**The port is a real port, not a trim.** Upstream's detect layer is
cordis-coupled (per-hit candidate fetch with generation gating over a service
store); this app's equivalent is small and hand-written against the same
semantics: `src/views/atReference.ts` (grammar), `src/views/AtTriggerPlugin.tsx`
(the Lexical update listener that reports the caret's active token),
`src/store/fileSuggestions.ts` (one request per query, superseded answers
dropped by generation), and the `fileMenu` state in `InputBar.tsx` driving the
already-vendored `ComposerMenu`.

**Wire contract — client and backend are one grammar.** The mention form is
*our* provider's, not dsh's. dsh quotes a spaced path (`@"my file"`); this
app's `AtMentionedFilesProvider` matches `(?:^|\s)@((?:[^\s\\]|\\ )+)`,
so `formatMention` escapes spaces (`@my\ file.ts`). Inserting dsh's form
would produce a token the provider cannot resolve, and the mention would reach
the model as literal text with no attachment. The two sides are pinned by
`webui/src/views/atReference.test.ts` (which transcribes the provider pattern
and asserts the round trip) and `AtMentionedFilesProviderTest`, which feeds
the client's exact `formatMention` output through the real provider.

**Backend surface: `GET /api/file-suggestions?q=`** (`GatewayFileSuggestionsHandler`
over `GatewayFileSuggestionsPort`, wired in the CLI composition root). Rows are
`{path, directory}` — **paths only**. Selecting a candidate never reads or
attaches file contents, matching dsh's host file-reference contract ("the
browser cannot fall back to its own filesystem", and a pick "never reads or
attaches"); the read happens at submit time in `AtMentionedFilesProvider`.
Enumeration and ranking are shared, not duplicated: `claude-code-tools`'
`WorkspaceFileSearch` owns the fallback chain (git ls-files → nested-repo
aggregation → `rg --files` → bounded walk) and the `subsequenceScore` ranking,
and the TUI's `FileSuggestionService` now delegates its scoring there, so the
typeahead and the web menu cannot drift.

Two recorded deviations:

- **Drilled rows carry the full path, not the bare entry name.** Upstream's
  drilled listing names no parent because its breadcrumb header supplies the
  context. This port renders no breadcrumb (the header half was not restored),
  so a bare `brand/` would insert a mention resolving against the workspace
  root instead of the walked directory. Rows therefore carry the typed
  directory prefix verbatim (`webui/src/views/brand/`), which is also what
  makes the drill work by plain typing.
- **No breadcrumb header.** The drill works (Tab descends, and the path in the
  draft is its own crumb), but upstream's crumb row above the viewport is not
  restored. Adding it later is additive — it needs a header slot in the
  vendored `ComposerMenu` and a `header()`-equivalent source hook.

### `vendor/dsh-model-select/` — the composer's model seat

Upstream's composer model seat (`conversation.input.model`, the trigger left
of the send button) shows the current model + reasoning effort and opens a
two-level dropdown (figma 496:26454): a root pane of Model/Effort cells,
each drilling into its own list. Vendored from
`ui-model-selection/src/ModelSelect.tsx` with these deliberate cuts:

| File here | Upstream source | Notes |
|-----------|----------------|-------|
| `ModelSelect.tsx` | `ui-model-selection/src/ModelSelect.tsx` | Kept nearly verbatim: the trigger chrome (13/20/500 label + caption-tone effort + chevron, `min(360px,45cqw)` cap, container-query icon fallback), the two-level pane drill with Escape backing out one level first, the portaled right-aligned fixed placement (measure-before-paint, viewport clamp, scroll/resize tracking), the trailing-check selection marker, and the focus model (trigger → items, ArrowUp/Down wrap, blur-out close). Cut: the per-session cordis `ModelDirectory` store (`useSyncExternalStore` + shared directory with generation gating — the selection and catalogue arrive as plain props from `/api/session/context` via `store/sessionContext.ts`), the provider-grouped catalogue rendering (our gateway serves one flat list — built-in families plus custom models — so the grouped `section`/`group` headers collapse to the plain list), the catalog load lifecycle (`.status`/loading rows — the gateway answer is synchronous, no lazy generations), the per-group failure warnings (`.warning` + Retry — no partial group loads exist here), and the rejection `Toast` (a rejected selection surfaces as an in-menu `.error` strip instead; this app renders no composer-anchored toast). |
| `ModelSelect.module.css` | `ui-model-selection/src/ModelSelect.module.css` | Verbatim except the blocks the cut TSX no longer addresses: `.status`/`.warning`/`.retry`, the group blocks (`.group + .group`, `.groupTitle`). All consumed `--dsw-*` tokens resolve across `theme/styles/design-platform.css` + `gradient-shadow-text.css` + `scrollbar.css`. |

Product-scope deviations (documented, not gaps):

- **Flat catalogue, not provider-grouped.** `/api/session/context` serves
  `models: [{name,label,description,default}]` — the TUI `/model` picker's
  catalogue projected through the live `SessionHostModelController` (built-in
  families, the `default` reset row, custom models, allowlist-filtered). No
  provider ids exist in that shape, so the model pane renders one flat list.
- **Effort semantics differ from upstream's per-model metadata.** Upstream
  reads each model's adapter-advertised `reasoning.efforts` with a
  `providerDefault` sentinel; our gateway exposes the session's live effort
  controller (`auto` clears the override, `low/medium/high` per model — the
  same list the TUI effort picker serves). The readout matches upstream's
  resolution rule: the server-resolved `effective` level drives the trigger
  (`Sonnet · high`, never a `Default` stand-in while a level resolves);
  the `providerDefault` label appears only for the `auto` row itself and
  when no level resolves (e.g. an unknown custom endpoint whose service
  default governs). The Effort cell only renders when the session's model
  advertises levels, matching upstream.
- **A running turn keeps its model.** Same as upstream: the POST applies to
  the next prompt assembly; the running step is untouched. The trigger
  stays clickable mid-turn (upstream disables on `busy` selecting state
  only).

### `vendor/dsh-permission-select/PermissionModeSelect.tsx` — composer permission-mode chip

The TUI's Shift+Tab cycle (`PermissionModeCycle.java`) has no webui
counterpart; the composer's `.modes` slot held only a static hint string.

Upstream: `packages/client/ui-permission-presets/src/client/PermissionSelect.tsx`
+ `PermissionSelect.module.css` — the composer-chip sibling of
`PermissionRow.tsx` (the Settings-panel row already vendored for
`SettingsPanel.tsx`, see "Product-scope deviations" below). Both files were
fetched verbatim via
`gh api repos/deepseek-ai/deepseek-harness/contents/<path> --jq '.content' | base64 -d`,
along with `packages/client/ui-conversation/src/client/skeleton/InputBar.tsx`
(+ `.module.css`) and `packages/client/ui-primitives/src/Menu.tsx` +
`src/icons/index.tsx`, after **two** prior revisions were caught shipping
plausible-but-unverified code:

1. The first revision skipped straight to a from-scratch component modeled
   on `dsh-model-select/ModelSelect.tsx`'s bespoke `createPortal` positioning
   without fetching `PermissionSelect.tsx` at all.
2. The second revision claimed to have corrected this onto the shared `Menu`
   primitive, but the claim itself was still inference dressed as fact — it
   had not actually fetched `PermissionSelect.tsx`'s content, and shipped
   `align="end"` (wrong: real upstream passes no `align` prop and inherits
   `Menu`'s own `align='start'` default — confirmed by grepping the real
   `Menu.tsx`) and mounted the trigger in `InputBar.tsx`'s `.trailing` group
   next to `ModelSelect` (wrong: real upstream's `InputBar.tsx` renders
   `conversation.input.permission` inside `.tools`'s `.modes` sub-container,
   immediately after the `+`/attach button, well before `.trailing`'s
   model-select + send group). Both mistakes produced a right-aligned menu
   positioned near the model selector — the user caught this with two
   screenshots showing the real upstream's left-aligned menu anchored next
   to the `+`/attach cluster at the bottom-left.

Corrected against the actually-fetched source:

- **Position**: `PermissionModeSelect` now mounts inside `InputBar.tsx`'s
  `.modes` container (`src/views/InputBar.tsx`), matching upstream's
  `renderSlot('conversation.input.permission', ...)` placement right after
  the `+` button.
- **Alignment**: the `<Menu>` call no longer passes `align` — it inherits
  `Menu.tsx`'s real default (`align = 'start'`, confirmed at
  `vendor/ui-primitives/Menu.tsx:84`), so the dropdown opens left-aligned to
  the trigger, matching the real upstream and the user's reference screenshot.
- **Trigger CSS metrics** (`PermissionModeSelect.module.css`) now copy the
  real `PermissionSelect.module.css` field-for-field: `display: inline-flex`
  (not `flex`), `max-width: 220px` (fixed, not a `min()` clamp),
  `.triggerIcon svg { width: 14px; height: 14px }` (the shared 16px glyph
  shrinks one step on the trigger only — dropdown rows keep 16px), and the
  narrow-composer label-collapse is qualified `.trigger:has(.triggerIcon)
  .triggerLabel` (only a trigger that actually carries a glyph drops its
  label at the `@container (max-width: 460px)` cut — an earlier revision
  collapsed unconditionally).
- **Icons.** The prior "no shield-glyph SVG set exists in `@primitives`" claim
  was itself unverified and turned out to be false: real upstream's
  `permissionGlyphs` compose a shared `SHIELD_OUTLINE_PATH`/
  `SHIELD_OUTLINE_STROKE` contour that IS exported from the primitives
  package (`ui-primitives/src/icons/index.tsx`). Both constants plus
  `IconShieldOutline16` are now vendored verbatim into
  `vendor/ui-primitives/icons/index.tsx`. `PermissionModeSelect.tsx` builds
  its own five glyphs on this shared contour, reusing upstream's exact inner
  paths where the assistant's `PermissionMode` states line up semantically:
  PLAN (deny writes / allow reads) reuses upstream's read-only check mark;
  ACCEPT_EDITS (auto-accept edits) reuses upstream's workspace-write pencil
  glyph; BYPASS_PERMISSIONS (skip every check) reuses upstream's
  danger-full-access exclamation mark. DEFAULT gets the bare shield contour
  (`IconShieldOutline16`, no upstream "ask every time" preset to borrow a mark
  from); DONT_ASK renders no icon, mirroring upstream's own pattern of
  leaving its second risky preset (`auto`) icon-less.
- **Preset catalog** is still not ported as a dynamic catalog — Menu items
  carry the assistant's five externally-selectable modes
  (`SdkControlBroker`'s valid-external-mode allow-list excludes `auto`, the
  internal classifier's own state), not a host-configurable
  `usePermissionCatalog` list. This is a legitimate cut: the assistant's
  `PermissionMode` is a fixed compile-time enum
  (`claude-code-permissions/.../PermissionMode.java`), not a host-supplied
  catalog, so there is no catalog/badge system to carry.
- **Risk confirmation** is `RiskConfirmation` (`@primitives`, already
  vendored), the same primitive `Sidebar.tsx`'s delete-session flow uses.
  Selecting `bypassPermissions`/`dontAsk` (`PermissionMode.ColorKey.ERROR` —
  the TUI's own risky-mode marker) opens the confirmation instead of calling
  select directly — structurally the same gate real upstream applies before
  its own `danger-full-access`/`auto` presets; cancelling leaves the mode
  unchanged.
- **Color-token substitution** (layered on top of the borrowed shield
  geometry — upstream's own icons carry no color axis, shape alone
  distinguishes its three presets). The TUI colors modes via
  `LanternaTheme.colorFor(PermissionMode)`: `PLAN_MODE`→teal,
  `AUTO_ACCEPT`→purple, `ERROR`→red, `WARNING`→amber. `design-platform.css`
  defines no teal or purple tokens, so `PermissionModeSelect.tsx`'s
  `colorFor()` substitutes the closest available semantic token instead of
  inventing a raw color: `PLAN_MODE`→`--dsw-alias-state-business-primary`
  (brand blue), `AUTO_ACCEPT`→`--dsw-alias-state-success-primary` (green —
  fits "accept" semantically), `ERROR`→`--dsw-alias-state-error-primary` and
  `WARNING`→`--dsw-alias-state-warn-primary` (exact TUI parity). Verified via
  `grep -n "alias-state-business-primary\|alias-state-success-primary\|alias-state-error-primary\|alias-state-warn-primary" vendor/theme/styles/design-platform.css`.
- Tokens on the trigger chrome itself (`--dsw-alias-label-secondary`,
  `--dsw-alias-interactive-bg-hover`, `--dsw-alias-border-l3`,
  `--dsw-alias-label-dimmed`, `--dsw-alias-label-caption`) verified the same
  way against `vendor/theme/styles/design-platform.css`.
- Backend surface: `GET`/`POST /api/session/permission-mode`
  (`GatewayPermissionModeHandler`), addressed the same way as
  `/api/session/context` (empty `session_id` = active TUI session, a known
  headless id = that session). Copy: `src/i18n/dictionaries/permissionMode.ts`
  (own namespace — not a translation of any dsh dictionary).

**Primary-control stop form (ported 2026-11-03).** Upstream's
`ui-conversation/src/client/skeleton/InputBar.tsx` gives the composer's
primary circle two forms: Stop while a turn is running, Send otherwise.
`src/views/InputBar.tsx`'s `resolvesToStop` is the same decision
(upstream's `primaryStops`) exported as a pure function so it is testable
without mounting the Lexical composer, and pinned by
`src/views/inputBarPrimary.test.ts`:

- Stop wins **only on an empty composer** (`busy && stopAvailable &&
  !hasContent`). A click over an actionable draft reaches submit even while
  running, so a queued/steered send is never swallowed by a stop the user did
  not aim at.
- `stopAvailable` is `onStop != null` — a surface that wires no cancellation
  callback never renders a stop affordance whose click does nothing.
- Glyph: `IconStopFill16` (already vendored in
  `vendor/ui-primitives/icons/index.tsx:529`); the aria-label flips
  send→stop with the form.

Backend surface: `POST /api/session/cancel` (`GatewaySessionCancelHandler` →
`GatewaySessionCancelPort`), addressed like the other session endpoints
(blank `session_id` = active TUI session, a known headless id = that
session; an id no live session answers to is a 404). The cancellation is the
same `user-cancel` interrupt the TUI's Ctrl+C drives — the TUI path binds it
through `SessionHostPublisher`'s `SessionHostCancelController`
(`queryEngine.submission().interrupt()`), the headless path through
`CliHeadlessSessionFactory` (`engine.submission().interrupt()`) — so the
transcript records a remote stop exactly like a local one. A session kind
that exposes no cancellation throws, which the endpoint maps to an unknown
target rather than a failed cancellation.

### `vendor/dsh-stats-pills/` — session-stat pills & turn-tail pills

Two pill groups from ui-chat: the composer-dock **StatsPills** (session
totals — a gauge pill opening the time-and-speed dialog, a database pill
opening the token-usage dialog) and the message-tail **TurnUsagePanel /
TurnTimePanel** (per-turn — the usage pill's buckets and the time pill's
wall clock, each opening its own details dialog). Upstream mounts the
second group in `TurnTailNodeView`'s `usageAction` slot; this app mounts
both from its own message/composer components against the same class
names and the same dialog seat.

| File here | Upstream source | Notes |
|-----------|----------------|-------|
| `stat-dialog.ts` | `ui-chat/src/client/chat/stat-dialog.ts` | Nearly verbatim (already cordis-free): the shared trigger-anchored dialog seat (measure-before-paint, viewport clamp with the 12px margin, 8px trigger gap, outside-pointer/Escape close). Only the `@primitives` import is local. |
| `token-format.ts` | `ui-chat/src/client/chat/token-format.ts` | Nearly verbatim: `formatTokens` (517 / 12.2K / 517K / 1.2M), `formatExactTokens` (thousands-separated), `formatCacheHitPercent` (rounds to the given decimals, `99.99% + 1 decimal` stays `99.9%` — no carry into 100%). Upstream's `ChatViewSlotProps` locale-seat type is renamed to the local `Translate`. |
| `message-chrome.ts` | `ui-chat/src/client/chat/message-chrome.ts` | `formatTokensPerSecond` (as before) plus the clock share lifted verbatim in the icon-row round: `startOfLocalDay`/`msUntilNextLocalMidnight` and `formatMessageClock` (same-day `HH:mm`, `clock.md`/`clock.ymd` date prefix beyond). The run-duration/latency helpers stay with `message-chrome-runtime.ts`. |
| `message-chrome-runtime.ts` | same file | New file holding just `formatRunDuration` (the wall-time label the turn-time pill shows), trimmed out of the same upstream source. |
| `use-calendar-day.ts` | `ui-chat/src/client/chat/use-calendar-day.ts` | Vendored verbatim: the component-local calendar-day tick that re-fires the clock label at local midnight without framework hooks. |
| `MessageIconActions.tsx` | `ui-chat/src/client/chat/MessageIconActions.tsx` | The shared copy/clock icon row, adapted: the branch action is cut (no fork-the-conversation feature here — upstream seats the row as copy → branch → usage pills → clock; here it is copy → usage pills → clock). The copy gesture keeps upstream's epoch-gated retry guards (copyEpoch/copyPending/one-second check swap) and the `Tooltip` seat; the `time`/`clock='start'|'end'` sides and the composed `className` keep their meaning. Seated under every user bubble (leading clock) and as the settled turn tail (trailing clock, `-6px` left from the vendored `TurnTailNodeView.module.css`). |
| `statsPillsModel.ts` | new | The StatsPills render-gate/label derivations factored out of the upstream JSX so the gate matrix (`steps===0 && !hasTokens` renders nothing, four-zero times render static spans, `showTime`/`showUsage` splits) is unit-testable without a render harness. The rules mirror upstream exactly; the inputs are the gateway's raw wire integers. |
| `StatsPills.tsx` | `ui-chat/src/client/chat/StatsPills.tsx` | Adapted: the cordis projection seats (`useChat`/`useProjection` over the sessionStats and tokenUsage projections) collapse into one plain `metrics` prop fed by `/api/session/context`, and the client window fold (`deriveStats`/`WindowStats`) is not ported — the durable backend fold replaces it. Everything else kept nearly verbatim: the memo wrapper, the exclusive `openPill` state, the TimePill/UsagePill JSX, portal + `useStatDialog`, `aria-haspopup="dialog"`, `MEASURE_STYLE`, `data-composer-stats`, the steps-zero gate, the static-span gate for non-interactive pills. |
| `TurnUsagePanel.tsx` | `ui-chat/src/client/chat/TurnUsagePanel.tsx` | Adapted: `usage` is the gateway's `TurnUsage` wire type (snake_case buckets, always-present) instead of upstream's attempt-lifecycle `TurnTokenUsage` (optional buckets). The model-route row renders from the gateway's `model` field (the turn's last-reported model id, wired through the turn.completed frame's usage body); upstream's provider/model routes collapse to that one id — this gateway has no per-attempt provider attribution. The reasoning-tokens row stays cut — no data source exists. The TPS/TTFT dialog rows stay prop-driven: the turn tail feeds `tokensPerSecond` (output tokens over the turn wall clock) and `ttftMs` (the frame's `ttft_ms`), both absent when the facts are missing (upstream's facts-absent-rows-omitted semantics). |
| `statsPillsModel.test.ts` | new | Gate matrix, label composition, and dialog-row derivation tests, including the compact-token ladder the Java-side `SessionMetricsFormatTest` pins with the same fixture rows (cross-language formula pinning). |

CSS (in `vendor/chat-styles/`, see the table there): `StatsPills.module.css`
(already vendored verbatim, now actually consumed), `stat-dialog.module.css`
(the dialog surface skin, verbatim), `TurnUsagePanel.module.css` (verbatim),
`MessageIconActions.module.css` (already vendored verbatim — the copy/clock
icon-row chrome — consumed since the icon-row round), and
`TurnTailNodeView.module.css` (verbatim — just the turn-tail column and its
`-6px` actions offset). All consumed `--dsw-*` tokens resolve in the vendored
theme styles except `--dsw-alias-separator-primary` — see the shim entry in
Local modifications.

Product-scope deviations (documented, not gaps):

- **Durable backend fold, not the client window fold.** Upstream derives
  session totals client-side (`deriveStats`/`turn-metrics.ts` over the
  visible window's attempt state). This app serves the engine's durable
  `SessionMetricsSnapshot` fold from `/api/session/context` — the same
  fold the TUI status line renders, restored from the persisted metrics
  event log for historical sessions — because
  docs/hud-metrics-specification.md §6 forbids reconstructing
  whole-session metrics from visible messages and forbids serving a
  partial coverage as a total. An incomplete fold serves `metrics: null`
  and the pills render nothing.
- **Per-turn data is a turn-boundary fold delta, not an attempt state
  machine.** Upstream's `deriveTurnTokenUsage` (token-meter/turn-usage.ts)
  accumulates per-attempt usage facts client-side. This app's gateway
  diffs the durable fold at the turn boundaries (`turn.completed`'s
  `turn_usage` = fold(after endTurn) − fold(at turn start)), so every
  step's usage is counted exactly once even though the wire stream
  replays the turn's usage per block; the snapshot path carries each
  assistant row's own usage buckets. Turn ordering is the stable join key
  across both paths.
- **Per-turn TTFT/TPS rows are omitted.** The runtime has no per-turn
  timing tracker readout (only whole-session TTFT averages/TPS in the
  fold); the dialog rows stay absent rather than showing a
  session-average figure on a per-turn dialog. To add them, runtime needs
  a per-turn timing source — a separate work item.
- **One plain `metrics` prop replaces the two cordis projection seats.**
  The render gates and formatting are upstream-verbatim; only the data
  plumbing differs.
- **The icon row's clock facts cross the wire as epoch ms.** Upstream's
  clock reads the host session event time (the snapshot node's `time`). This
  app's gateway stamps the snapshot's user/assistant rows and the
  `turn.started`/`turn.completed` frames with the durable transcript
  timestamp (`Message#timestamp` / wall clock on the live path); absent
  timestamps render no clock label, not a placeholder (facts-absent
  semantics).
- **Raw integers cross the wire; the formulas live here.** Locale-owned
  formatting (compact tokens, cache-hit percent, tok/s, durations) stays
  in the vendored formatters; the Java side pins the same fixture rows in
  `SessionMetricsFormatTest` so the two languages cannot drift.



Upstream's context-occupancy ring left of the send button with its
click-open panel, from
`ui-conversation/src/client/skeleton/ContextMeter.tsx`. Vendored with these
deliberate cuts:

| File here | Upstream source | Notes |
|-----------|----------------|-------|
| `ContextMeter.tsx` | `ui-conversation/src/client/skeleton/ContextMeter.tsx` | Kept nearly verbatim: the 14px ring (RADIUS 5.5, strokeDasharray by percent, rotate(-90)), the 28px circular trigger with Tooltip (this app's vendored `Tooltip` primitive, same `side`/`delayMs`/`disabled` contract), the outside-pointerdown/Escape close pattern, the unavailable-panel close effect, the click-open panel (menu surface, 264px, r12, `~used / window` figures with tabular nums), and the composition breakdown (system/tools/messages colored segments proportioned over the provider-exact percent, the swatch legend rows, the zero-width-part drop). Cut: the `useProjection` plumbing (`contextPressure`/`contextBreakdown` over the cordis token-meter service — both samples arrive as plain props from `/api/session/context`) and the locale-seat `t()` (label strings arrive as the `ariaLabel`/`headline`/`segmentLabels` props). |
| `contextOccupancy.ts` | `ui-conversation/src/client/context-occupancy.ts` | Kept nearly verbatim (the bounded percent + null-until-known resolution). The projection type collapses to `ContextPressureSample {usedTokens?, contextWindow?}` — upstream's `projectedTokens ?? pressureTokens` duality (heuristic reprice over the provider anchor) has no equivalent here because the gateway serves one provider-anchored number (see the deviation below). |
| `ContextMeter.module.css` | `ui-conversation/src/client/skeleton/ContextMeter.module.css` | Verbatim, including the per-segment color blocks (`.colorSystem`/`.colorTools`/`.colorMessages`, `.swatch`, `.rows`, `.row` — the breakdown panel addresses them). All consumed `--dsw-*` tokens resolve across the vendored theme styles (`design-platform.css` + `gradient-shadow-text.css` for `--dsw-elevation-prominent`). |

Product-scope deviations (documented, not gaps):

- **The breakdown is analyzer-sourced, not a client heuristic.** Upstream
  proportions the system/tools/messages split from `dsh-token-meter`'s
  client-side heuristic reprice over the provider anchor. Our gateway serves
  the split from the TUI `/context` analyzer's category accounting
  (`ContextUsageAnalyzer.analyze` — system prompt, memory files, custom
  agents, skills, tool definitions, messages), mapped onto dsh's three
  segments in the CLI adapter and carried as `breakdown` in
  `GET /api/session/context`; reserved categories (autocompact buffer, free
  space) are buffers, not composition, and never enter the split. The
  overall ring/percent stays the claude-hud provider-anchored accounting —
  the finalized usage anchor's input-token sum (`input + cache_creation +
  cache_read`, Codex-adjusted for GPT ids) over the model-resolved context
  window (`ModelContextWindows`: 200k default, 1M for `[1m]`/opus-5, 372k
  for GPT 5.6) — computed in `GatewaySessionContextHandler.usageOver`, the
  same `TokenEstimator` path the status line uses. Without a wired analyzer
  the field is absent and the panel renders the single-reading form
  upstream renders when the breakdown is undefined: one full-width segment,
  no legend rows. The `~` prefix stays — these are the same
  estimator-sourced numbers the status line reports, and upstream's panel
  keeps its `~` for exactly that reason.
- **`used_tokens` is absent until the first finalized API response.** The
  endpoint always serves `context_window`, but the token counts only once a
  finalized usage anchor exists; until then the meter renders nothing
  (upstream renders nothing until both pressure fields are known — same
  null-until-known rule through `contextOccupancy`).

### `vendor/chat-styles/` — settings & schedule additions

| File here | Upstream package | Upstream file |
|-----------|-------------------|----------------|
| `SettingsRoot.module.css` | `ui-settings-general` | `src/client/SettingsRoot.module.css` — the real Settings dialog shell (800px, two-column nav rail): `overlay`/`mask`/`panel`/`nav`/`navTitle`/`navList`/`navCell`/`content`/`header`/`actions`/`close`/`options`. `SettingsPanel.tsx` renders this shell directly instead of wrapping the generic `vendor/ui-primitives/Modal.tsx` (a 380px confirm-dialog primitive — a different, unrelated upstream component that an earlier revision wrongly used, which is why the panel did not visually resemble dsh's Settings dialog). The schedule surface renders inside this shell as the dialog's "定时任务" nav section (`ScheduleSection`, since 2026-09-13; its earlier revision stood as a separate overlay). |
| `GeneralSection.module.css` | `ui-settings-general` | `src/client/GeneralSection.module.css` — the plain flex-column section wrapper each settings section is rendered in |
| `PermissionRow.module.css` | `ui-permission-presets` | `src/client/PermissionRow.module.css` — the reusable settings-row visual pattern (`row`/`rowText`/`title`/`desc`/`selector`/`chevron`), reused in `SettingsPanel.tsx` for every field row via a local `SettingsRow` wrapper and a `MenuSelect` helper (the `Menu` primitive + `.selector`/`.chevron`) that replaces native `<select>` elements |
| `ScheduleCatalogAction.module.css` | `ui-schedule` | `src/client/ScheduleCatalogAction.module.css` — the task-row visual pattern (`row`/`status`/`statusDot`/`prompt`/`metadata`), reused in `SchedulePanel.tsx`'s task list. The `.menu`/`.trigger`/`.count`/`.triggerOpen` classes in this file belong to upstream's read-only header-popover trigger and are not used here. |
| `SidebarRoot.module.css` | `ui-sidebar` | `src/client/SidebarRoot.module.css` — the sidebar column frame `Sidebar.tsx` renders inside (`root`/`scroll`). `.newSession` (the 38px/12px-radius bar) and `.regionArea` (the seat that hosts the session browser, canceling the shell's edge inset so the nested scrollbar sits flush) **are** ported — `POST /api/sessions/open` already mints a session with no `session_id` (openapi.yaml), so this was a real backend-supported feature an earlier revision had wrongly dropped by omission, not a genuine gap. The rail-collapse classes (`root.collapsed`, `logoRow`, `brand`, collapse keyframes) were similarly dropped by omission in that same earlier pass despite already being vendored verbatim in this file — collapse is now ported; see the "sidebar collapse" section below. Its `.footArea` structure ("additive actions stack above Settings") is why `Sidebar.tsx` puts its settings trigger in the foot's `.settingsArea` seat; the `.footerActions` seat above it stays empty (upstream registers no default `sidebar.footer.action` occupant, and the schedule surface moved into the settings dialog on 2026-09-13 — see the Schedule seat deviation below). |
| `AppearanceRow.module.css` | `ui-theme` | `src/client/AppearanceRow.module.css` — the three-cube theme selector (`group`/`title`/`cubeRow`/`themeCube`/`selected`), rendered by a local `AppearanceRow` component in `SettingsPanel.tsx`'s general section and wired to `store/theme.ts` |
| `FontSizeRow.module.css` | `ui-theme` | `src/client/FontSizeRow.module.css` — the font-size stepper pill (`row`/`control`/`stepper`/`value`/`arrows`/`arrow`), rendered by a local `FontSizeRow` component in `SettingsPanel.tsx`'s general section and wired to `store/theme.ts`. `EnterBehaviorRow.module.css`/`TranscriptViewRow.module.css` are **not** vendored separately — both rows are pixel-identical to the already-vendored `PermissionRow.module.css` row/selector pattern and reuse `SettingsPanel.tsx`'s existing `SettingsRow`/`MenuSelect` helpers. |

### `vendor/chat-styles/ApprovalPanel.module.css` — local additions for the sudo prompt

The approval card is vendored verbatim for the tool-approval case. The sudo
password prompt (`views/SudoCard.tsx`, 2026-11-10) reuses its shell — the warn
strip, card, body and action row — because it is the same "the agent is
blocked, answer in the composer" shape, but upstream has no sudo card to copy:
dsh has no equivalent interaction. Four classes are therefore **local
additions, not vendored**:

| Class | Why it exists |
|-------|---------------|
| `secretRow` | The password field's row: a bordered, focus-ringed box matching the composer input's radius and border tokens |
| `secretInput` | The masked input itself — transparent background, no outline of its own (the row draws the ring), monospace |
| `reveal` | The show/hide eye toggle, sized to the input's line height |
| `hint` | The one-line note under the field ("密码只发送给系统 sudo") in the tertiary label colour |

Deviations from the approval card: no allow/deny pair — a sudo ask resolves to
`submit` (with the password) or `cancel`, neither of which is a decision about
a tool's input.

### `vendor/chat-styles/` — session sidebar (`Sidebar.tsx`/`SessionRows.tsx`)

| File here | Upstream package | Upstream file |
|-----------|-------------------|----------------|
| `WorkspaceBrowser.module.css` | `ui-workspace` | `src/client/WorkspaceBrowser.module.css` — the session-list seat: its own `.root` wrapper (declares `--dsh-session-list-edge-inset`, canceling `SidebarRoot.module.css`'s `.regionArea` negative margin so the nested scrollbar sits flush), `.sectionHeader`/`.sectionLabel`/`.headerActions`, `.listArea`/`.treeBody`/`.list`/`.fade`, and the grouped-project row shell (`.groupSection`, `.sessionOverflowButton`). `.sectionHeader` uses `justify-content: flex-end`; upstream's dropped `.searchSlot` (`flex: 1; max-width: 28px; margin-left: auto`) is what pushes `.sectionLabel` left / `.headerActions` right, so a local `Sidebar.module.css` `.headerActions { margin-left: auto }` reproduces just that split without the search UI itself. The flat "In one list" view and its view-options menu are not ported (no backend surface — see `session sidebar` scope note in `Sidebar.tsx`'s class Javadoc). **Overflow-control semantics** (fixed 2026-09-13): upstream's `sessionOverflowButton` is a LOCAL fold toggle over `expandedSessionGroups` — expanded renders every group row and flips the button to `sessions.collapse` ("Show less"), `aria-expanded` carries the state, and the header's collapse ALSO drops the group from `expandedSessionGroups`. An earlier revision had wrongly wired the button to `growPerPage` alone (refetch with a larger `?per_project=` page) with a rows/hiddenCount derivation that contradicted itself (`expanded && hiddenCount === 0` gating against `session_count`-based hiddenCount), so clicking "Show {n} more sessions" never unfolded the group. The port now mirrors the local toggle (`expandedGroups` + `toggled()`), with one recorded deviation: upstream's client holds every account row, while this port's rows are a gateway page, so expanding ALSO grows the page one step while `session_count > sessions.length` (the paged-out remainder counts in the button's `n`). |

### Sidebar collapse (rail mode, ported 2026-09-18)

`SidebarRoot.module.css`'s rail-collapse classes (`.collapsed`, `.logoRow`, `.brand*`,
`.railIn`/`.fading`/`.wide` keyframes, `.quietBars`) were vendored verbatim from the
start but never consumed — `webui/UPSTREAM.md` previously (wrongly) recorded this as an
out-of-scope decision rather than an omission. `Sidebar.tsx` now ports
`ui-sidebar/src/client/SidebarRoot.tsx`'s state machine against those existing classes:

- **Collapse is a slide + crossfade, not a morph** (kept verbatim): expanded content
  freezes at its current width (`lastWideWidth` ref) and fades out in place over 150ms
  (`.fading`) while `AppFrame`'s grid track (`AppFrame.module.css`'s already-vendored
  `transition: grid-template-columns`) slides/clips it; the rail layout (`.collapsed`)
  only applies once the fade settles (`COLLAPSE_SETTLE_MS`), so nothing reflows
  mid-slide. `everWide` gates `.railIn` so a cold collapsed render is static, not
  crossfaded.
- **Scrollbar pointer-linger** (kept verbatim): the column tracks `pointermove` against
  its own `getBoundingClientRect()` (not `pointerleave`, since the Settings panel renders
  as a fixed-position descendant) and keeps the thumb drawn for `SCROLLBAR_LINGER_MS`
  (2000ms) after the pointer truly leaves the column's box.
- **State home**: `store/sidebarCollapse.ts`, a `localStorage`-persisted boolean
  (`webui-sidebar-collapsed`), mirroring the existing `store/theme.ts` /
  `store/transcriptView.ts` pattern — upstream holds this in a cross-slot `ui-layout`
  service (also shared with drag-resize and a right sidebar this app has neither of),
  which has no equivalent here.
- **`AppFrame.tsx`** grows a `collapsed` prop and switches the sidebar grid track between
  `SIDEBAR_WIDTH` (260px) and a 56px rail width, matching `SidebarRoot.module.css`'s rail
  geometry; the already-vendored `.frame` transition animates the slide.
- **`ContextDashboardButton`** (`views/context/ContextDashboard.tsx`) and the Settings
  trigger row already carried unused rail styling from earlier passes
  (`lc-ov-entry-rail`; `SettingsRoot.module.css`'s `.trigger.rail`/`.triggerRow.railRow`)
  — both now receive the real `wide` flag instead of always rendering wide.

**Sidebar brand row, ported from `SidebarRoot.tsx`'s `logoRow`.** Both halves are
in place against the vendored classes: expanded, `.brand`/`.brandIdentity`/
`.brandMark`/`.brandName` form the compound "brand mark + name" button that doubles
as a New Session shortcut; collapsed, the toggle rests on the brand mark and swaps
to the panel icon on hover (`.collapsed .toggle:hover .panelIcon` /
`.collapsed .toggle:hover .railMark`). The structure, the classes and the 24px mark
size are upstream's.

The **art** is not, and deliberately so. Upstream fills the mark and the name
through `sidebar.brand.mark` / `sidebar.brand.name` slots, falling back to a
local-build badge (`.fallbackBrandName` / `.localBuildBrand` / `.buildVersion`)
when nothing registers. The slot plumbing is cut per the vendoring rules, so this
port mounts its own art directly — `src/views/brand/CodeOrbMark.tsx` and
`src/views/brand/PocoWordmark.tsx` — rather than upstream's whale and `deepseek`
wordmark, which were deleted (`Local modifications` #1). The local-build fallback
is therefore unreachable here and its classes go unused; they stay in the vendored
CSS untouched. `PocoWordmark` does keep upstream's `HARNESS` badge verbatim —
rounded rect, seven letter paths, inverted-label fill — translated left because
"poco" is four letters where `deepseek` was eight; its provenance is recorded in
that file's doc comment.

Product-scope deviations (documented, not gaps):

- **The session browser unmounts entirely while collapsed**, rather than degrading to
  upstream's rail icon column (`ui-workspace`'s own `!wide` rendering — a search icon and
  grouping affordances this port's session tree has no equivalent of, consistent with the
  already-recorded "no search/view-options" cuts above). `regionArea` itself stays
  mounted (so the foot never moves); only its content is conditional on `wide`.

**Session row "..." menu (Rename / Fork / Archive), ported from `ui-workspace`'s
`Rows.tsx` `sessionMenuItems`.** `SessionNodeItem` in `SessionRows.tsx` opens a
`vendor/ui-primitives/Menu.tsx` from a new `IconEllipsisOutline16` trigger,
placed before the existing close-headless icon button (upstream's own row-
action ordering). **Rename** renames the session in place via a
`Modal`+`Input` dialog (`Sidebar.tsx`), prefilled with `displayTitle(session)`
— an unchanged title round-trips as a legal no-op. **Fork** forks the session
at its last completed turn with no confirmation dialog, matching upstream.
**Archive** hides the session from every catalog view (TUI `/resume` panel
and the webui sidebar both read the same `ProjectCatalog.aggregate()`
dedup pipeline) via a one-way `"archived"` JSONL event appended to the
session's own transcript — no confirmation, matching upstream. Per an
explicit product decision, **this pass does not build an unarchive/view-
archived-sessions surface**; archiving is one-way until a future pass adds
one. **Delete is a product-scope deviation with no upstream counterpart**:
this project already had `SessionManager.deleteSessionPermanently` (TUI
`/resume` picker) with no webui surface, so the row menu adds a fourth,
project-specific "删除" entry that permanently deletes the session's
transcript from disk. Its confirmation reuses the already-vendored
`RiskConfirmation.tsx` (checkbox-gated "我已知晓" acknowledgement) rather than
the TUI picker's simpler yes/no confirm — a deliberate choice to give the
irreversible webui action the stronger of the two confirmation patterns
already vendored in this codebase. Backend: `GatewaySessionActionsPort`
(`claude-code-gateway`) with `POST /api/sessions/{id}/rename|fork|archive`
and `DELETE /api/sessions/{id}`, backed by
`SessionOperationsService.renameSession`/`forkSession` (already existed) and
new `archiveSession`/`deleteSession` methods.

**Session row pending-interaction status, restored from `ui-workspace`'s
`Rows.tsx` `sessionStatuses` (2026-09-20).** An earlier pass recorded
"pending-interaction statuses" as dropped by subtraction; that was an omission,
not a scope cut — this gateway does produce pending interactions, they just had
no sidebar surface, so an approval raised in one session was invisible from any
other. `sessionStatus()` in `SessionRows.tsx` now follows upstream's ordering,
where a pending interaction is the **primary** status and outranks
running/completed: `approval` → `{ state: 'warning', label:
t('status.waitingApproval') }` and `question` → `{ state: 'warning', label:
t('status.waitingAnswer') }`, with both label strings copied verbatim from
`ui-workspace/src/client/locales.ts` into `i18n/dictionaries/workspace.ts`
(`等待审批`/`Waiting for approval`, `等待回答`/`Waiting for answer`). This
consumes the already-vendored `ui-primitives/StateDot.tsx`'s `'warning'` state
and the existing 16px `css.slot`, so no vendored file changed and no new DOM
grammar was invented.

Two recorded deviations:

- **The pending data source differs.** Upstream reads `node.pendingInteraction`
  off the session node itself; this gateway's `CatalogSession` carries no such
  field, so the status comes from the mirror stream's `PermissionAsk.session_id`
  via `store/approvals.ts`'s `pendingInteractions()` and arrives as a
  `SessionNodeItem` prop. A session waiting on the user lights up whether or not
  it is live, so hiding the dot would strand the ask.
- **`plan-review` is still missing.** Upstream's third pending kind has no wire
  equivalent here; `PendingInteraction` is the two-value union `'approval' |
  'question'`. Upstream's `runningSubagentCount` secondary status and the
  visually-hidden status labels remain dropped as before.

The matching client-side rule is that the card itself is **never** shown
outside its own session: `App.tsx` reads `pendingAskFor(asks, selectedId)`,
which has no fallback to another session's ask. An earlier `?? asks[0]`
fallback rendered session B's approval under session A's composer, so opening
a fresh session hijacked an authorization the user never triggered there.

**Session row running/completed status (2026-11-02).** The status dot used to
be driven by the wrong fact. `sessionStatus()` read `session.active` (the
**TUI's current** session — `registry.isCurrent`) and `session.headless_open`
(an open headless session) and mapped both to `done`. Neither says a turn is in
flight, so *every open session was permanently green* and a finished session
was indistinguishable from a running one. Upstream has two distinct facts, now
both ported:

`packages/client/ui-workspace/src/client/tree.ts`'s `SessionNode`:
```ts
running: boolean    // a turn is in flight right now
completed: boolean  // "Finished running while not selected and not yet opened"
```
derived from `ui-session/src/client/index.ts`'s `completionUnread`, set on a
running→false transition unless `isMain(sessionId)` (`retainedBy.mainView > 0`)
and cleared when the main view retains the session. Upstream's `Rows.tsx`
renders `node.running → 'ongoing'` (blue chase), then `node.completed → 'done'`
(green), else `'idle'`, with `showStatus = primaryStatus.state !== 'idle'` —
idle draws nothing and leaves the 16px slot blank.

Ported verbatim: the **precedence** (pending interaction → running → completed
→ idle), the two state/label pairs (`status.running`, `status.completed` — both
keys already existed in `i18n/dictionaries/workspace.ts`), the idle-draws-nothing
rule, and the `isMain` analogue (the stop transition raises the reminder only
for a session that is **not** the selected one — looking at the session you
already had open is not news).

`running` comes from the wire: `GatewayServer.sessionsBody` now stamps
`running: true` (omit-when-false, like `active`) from `MirrorHub#runningSince`
— the same synchronous fact that already feeds the messages snapshot's
`running_since`, a `turnStartClocks` entry that exists only while the turn
runs. Being a same-module lookup this needed no new port. Its authority is
bounded exactly like `active`/`headless_open`: `turnStartClocks` is filled only
for hub-followed sessions, so an untouched on-disk session correctly reports
"not running".

Three recorded deviations:

1. **`completed` is a client-only in-memory fact.** Upstream's
   `completionUnread` is a browser `Set`, and it has to be: it needs a
   running→false **transition** plus knowledge of whether *this* client has
   looked since. A stateless `sessionsBody` pull sees only an instant, so a
   server-side field would carry the wrong meaning ("finished at some point"
   rather than "finished and unread"). `store/sessions.ts`'s `activity` map
   folds it from mirror frames. **Consequence, and upstream has it too:**
   reloading the page loses every unread reminder.
2. **The TUI's session keeps a grey dot while idle.** Upstream strictly draws
   nothing for idle, and that rule is kept for every other row. But upstream
   has no TUI — its sidebar *is* the product — whereas here the TUI's session
   would otherwise be indistinguishable from any old row. `showSessionStatus`
   therefore returns true for `session.active`, rendering the `idle`
   (`label-tertiary`) dot. This is the one place `active` still touches the dot;
   it keeps its two real consumers (`Sidebar.tsx`'s open-vs-resume choice and
   `selectActiveOrFirst`).
3. **Subagent statuses are not ported.** Upstream's `runningSubagentCount`
   drives a multi-dot rendering; this gateway's catalog rows carry no such
   fact. Recorded as not ported rather than silently dropped.

Interaction with the 10-second catalog poll (`refresh()`): the poll replaces
`projects` wholesale but may only **seed** `running` for a session this client
has never observed (a page opened mid-turn). It never lowers a stream-reported
`running` — reading the snapshot's silence as "stopped" would flicker the dot
off every ten seconds — and never clears a `completed` reminder.

### `vendor/chat-styles/` — reasoning row & tool-call row

| File here | Upstream package | Upstream file |
|-----------|-------------------|----------------|
| `StatsPills.module.css` | `ui-chat` | `src/client/chat/StatsPills.module.css` — vendored verbatim in an earlier pass, consumed since the stats-pills round (see `vendor/dsh-stats-pills/`) |
| `stat-dialog.module.css` | `ui-chat` | `src/client/chat/stat-dialog.module.css` — the shared stat-dialog surface skin (panel/title/titleRule/details), verbatim; all consumed `--dsw-*` tokens resolve in the vendored theme styles |
| `TurnUsagePanel.module.css` | `ui-chat` | `src/client/chat/TurnUsagePanel.module.css` — the turn-tail pill chrome (root/trigger/label), verbatim; consumed by `vendor/dsh-stats-pills/TurnUsagePanel.tsx` |
| `MessageIconActions.module.css` | `ui-chat` | `src/client/chat/MessageIconActions.module.css` — the shared copy/clock icon-row chrome (actions row, `timeStart`/`timeEnd` clock sides, the 28px `.action` buttons, hover-reveal `data-actions-reveal` gate), vendored verbatim in an earlier pass; consumed since the icon-row round by `vendor/dsh-stats-pills/MessageIconActions.tsx` |
| `TurnTailNodeView.module.css` | `ui-chat` | `src/client/chat/TurnTailNodeView.module.css` — the turn-tail column and its `.actions { margin-left: -6px }` offset, verbatim; only the `.actions` class is consumed. Upstream seats the row from a separate per-turn `turn-tail` node; here the row renders inline on the turn's anchor assistant row (see the tail-anchor entry in the turn-process section below). |
| `TurnProcessNodeView.module.css` | `ui-chat` | `src/client/chat/TurnProcessNodeView.module.css` — the turn-level process-disclosure control (root/label/chevron, the 0.5px l2 divider, the 8px closed-gap margin, the -90°→0° chevron rotation), vendored verbatim; consumed since the turn-process fold round (2026-09-13) by `src/views/TurnProcessControl.tsx`, ported from `TurnProcessNodeView.tsx` (see the turn-process fold deviation below). |
| `ReasoningRow.module.css` | `ui-conversation` | `src/client/ReasoningRow.module.css` — already vendored verbatim in an earlier pass but never fully wired: `MessageItem.tsx` used to merge every `thinking` segment of a message into one string and wrap it in a single ad hoc `DisclosureRow` (hand-rolled `◦` icon, a title that toggled between "正在思考…"/"已深度思考"). The real upstream `ReasoningRow.tsx` renders **one row per thinking segment**, with a fixed title, the real `IconThinkOutline14` icon, and a collapsed summary derived from `firstLine`/`latestLine` (the latter only for the streaming segment) with `**` markdown markers stripped. `src/views/ReasoningRow.tsx` is a new small local component doing exactly that, and `MessageItem.tsx`'s `AssistantItem` now maps `message.thinkingBlocks` (already a per-segment `readonly string[]` in `store/conversations.ts`) to independent `<ReasoningRow>` instances instead of the merged single block. |
| `ToolRow.module.css` | `ui-tool` | `packages/client/ui-tool/src/client/tool/components/ToolRow.module.css` — newly vendored this round. `ToolCallRow.tsx` previously imported `TurnProcessNodeView.module.css`, which on inspection of upstream source is the style for a **turn-level** fold/unfold summary button (e.g. "3 次工具调用 · 2 条消息"), not a per-tool-call row — a wrong-source mistake from an earlier pass, not a deliberate scope cut. `TurnProcessNodeView.module.css` is left in the vendor directory (a future turn-level fold feature could still use it) but is no longer imported by `ToolCallRow.tsx`. `ToolCallRow.tsx` is rewritten against the real `ToolRow.tsx`: state-derived leading icon (`StateDot` replaces the icon on error, matching `leadingFor()`), summary-priority chain (error's first line > a bash call's own `description` argument > the existing command/path/pattern/query fallback chain, renamed `argsSummary()`), and an expanded body dispatched through `.bodyWrap`/`.ioCard`/`.ioSection`/`.ioLabel`/`.ioText`/`.ioDivider`/`.terminalBody`/`.diffBody`/`.readBody` in place of the old inline `style={{...}}` attributes. |

**Bash call summary now uses the `description` tool argument.** dsh's real
Bash-row collapsed summary is not the command or the result — it is the
Bash tool call's own optional `description` argument (a short human-readable
line such as "列出当前目录文件", from `terminal-card-model.ts`'s
`shellCall()`). This project's `BashTool.buildSchema()`
(`claude-code-tools/.../bash/BashTool.java:1219`) already declares this
exact optional `description` field with wording matching Claude Code's own
official Bash tool guidance — it was simply never read by the frontend. This
is a genuinely-supported backend field being wired up, not new backend work.

**Cut points (deliberate, not gaps):**
- **No exit-code/signal status pill on the terminal card.** dsh derives it by
  regex-parsing a trailing `\n[exit code: N]$` / `\n[killed by signal: X]$`
  marker out of the raw result text (`parseExitStatus()` in
  `terminal-card-model.ts` — even upstream does not get this from a
  structured field). This project's `BashTool`/`PowerShellTool` only append
  a differently-formatted `"\nExit code: N"` marker when the command has
  already been classified as a failure (`CommandSemantics.bash(...).isError()`)
  — successful runs get no marker at all, and some non-zero-exit commands
  (e.g. `grep`/`find`/`test`) are not classified as errors either. Parsing
  this partial signal would produce an inconsistent pill that is sometimes
  present and sometimes silently absent for equivalent command outcomes, so
  `TerminalBlock` is only given `running={call.status === 'pending'}` — no
  `exitCode`/`signal` props — relying on `call.status` (pending/executed/
  failed) as the one reliable state source instead.
- **Turn-level fold/unfold row (restored 2026-09-13, rules vendored
  2026-09-18).** An earlier revision recorded "no turn-level fold" as a
  structural consequence of this app's one-row-per-message model. The fold now
  exists, and since this round its **rules are vendored rather than
  re-derived**: `vendor/dsh-turn-process/turnProcessRules.ts` merges upstream's
  `contract/turn-process.ts`, `contract/assistant-content.ts`,
  `conversation-nodes/turn-process.ts` and
  `conversation-nodes/turn-process-presentation.ts`. `src/store/turnProcess.ts`
  is now only the manual-expansion store plus the adapter that maps the reduced
  message list onto the rules' `TurnInput`. Cut from upstream: the cordis
  `ConversationNodeDefinition` (match/start/update/publication/
  buildLocationData/buildViewNode), the event stream it reduces
  (`assistant/live-chunk`, `assistant/attempt`, `step/start`, `llm/retry`), the
  Location-data store with its reference-preserving equality gates, and the
  `ChatTurnProcessProjector` memo class — this app has no event registry and
  React's `useMemo` covers the caching. Substrate mapping: upstream's event
  `seq` is the transcript row index and a turn's `step` is the assistant row's
  ordinal in its turn.

  The previous hand-written port had drifted from these rules on five points,
  all corrected this round: the answer boundary is upstream's `latestAnswer`,
  which reads the turn's **last step and only that step** (the old port scanned
  for the last *qualifying* row, so a turn ending in a reasoning-only step
  folded when upstream keeps it open); `toolCallCount`/`subagentCount` count
  the **whole turn** while `messageCount` counts only steps before the answer
  step; `inlineReasoning` makes the answer row hide its own thinking blocks
  (`MessageItem`'s `hideReasoning`); `compactAnswer` gates the 8px follow-gap,
  so an intervening independent input restores normal spacing; and
  `hasExternalProcess` gates whether the control shows at all. Rows hide with
  `hidden="until-found"` (never unmounted — stateful tool renderers keep state,
  browser find reveals them, and a `beforematch` on a member expands the group
  via `ChatView.tsx`'s native listener). Manual expansion lives in the
  non-persisted `useTurnProcess` store (absent = collapsed); transcriptView
  "normal" disables folding entirely; an open turn and a no-answer turn never
  fold. The vendored `ChatView.module.css` gap rules and
  `TurnProcessNodeView.module.css` are consumed as-is.

  Two deviations:

  - **`isSubagentDelegationTool` matches `Agent`/`Task`, not upstream's
    `subagent`/`subagent_*`.** This product's delegation tool registers as
    `Agent` with the `Task` alias (`claude-code-tools` `AgentTool`), and its
    control-plane siblings (`SendMessage`, `TaskList`) carry unrelated names,
    so the same delegation-vs-control split holds under different literals.
    (An earlier revision of this file claimed this gateway has no subagent
    delegation tool and the segment always reads zero — that was wrong.)
  - **Step boundaries come from the gateway, backend-first.** Upstream's
    `assistant/message` events carry step identity natively. This app's mirror
    fans one assistant message out into one frame per content block, which
    erased that boundary, so every reply-bearing turn reduced to a single row
    and the fold could never find an answer — the feature never fired on the
    live path even though its unit tests passed against hand-assembled
    multi-row transcripts. `MirrorHub.publishAssistant` now stamps
    `message_id` (the assistant message uuid, the same fact the snapshot path
    serves as its entry id; see `MirrorFrame` in `openapi.yaml`) on
    `output.text`/`output.thinking`/`tool.started`, and
    `conversations.ts` splits rows on it. A synthetic System projection has no
    step and folds as a `context` row, never as an answer candidate. A frame
    with no `message_id` (an older gateway) keeps the old single-row behavior
    and simply does not fold.
- **The turn tail is anchored per turn, not rendered per assistant row
  (fixed 2026-10-30).** Upstream renders the tail from `conversation-nodes/turn-tail.ts`
  — a separate node keyed by turn, one per turn, anchored at
  `closing = finalized.findLast(hasText)` (the turn's last text-bearing
  finalized step) and mounted by `TurnTailNodeView` in **every** transcript
  mode, independent of the fold. This app originally seated the tail inside
  `MessageItem`'s assistant branch behind a per-row fact test
  (`turnUsage`/`runMs`/`time` present). Because
  `GatewayMessagesSnapshotHandler.assistantEntry` deliberately stamps those
  facts on **every** assistant row of a turn (the same contract the TUI
  transcript row carries), the tail fanned out once per step: an N-step turn
  rendered N copy buttons, N usage pills and N clocks. `turnAnchor` (ported
  into `vendor/dsh-turn-process/turnProcessRules.ts` as `tailAnchor`) now
  reproduces upstream's `closing` selection — deliberately **weaker** than the
  fold's `latestAnswer`, since a turn that ends on a tool call still owes a
  tail anchored on its last text-bearing step — and `turnProcess.ts` exports
  the anchor set as `TurnProcessView.tailAnchors`, computed in both modes.
  `MessageItem` takes a `showTail` prop and renders the row only on the
  anchor. Two knock-on corrections: the live frame path now stamps the turn
  facts on every row of the turn like the snapshot path (previously only the
  closing row got them, which left the anchor factless on the live path while
  a reload showed the tail), and the `ContextJumpButton` seated in the tail
  no longer repeats per step.
- **No Inspect pill / trajectory-view jump.** Upstream's hover-revealed
  Inspect button on an expanded tool row jumps to a trajectory/replay view
  this app does not have; the button is not rendered.
- **`.visuallyHidden` merged into `ToolRow.module.css`, not its own file.**
  Upstream keeps this one utility class in a separate `accessibility.module.css`
  module shared by `ReasoningRow.tsx` and `ToolRow.tsx`. A single class does
  not warrant its own vendor file here; it lives in the already-vendored
  `ToolRow.module.css` and both `ReasoningRow.tsx` and `ToolCallRow.tsx`
  import it from there.

### `vendor/dsh-user-questions/` — the `AskUserQuestion` answer card

The gateway's `AskUserQuestionTool` was already projecting `questions`
(`question`/`header`/`multi_select`/`options[].label/.description`) into the
`permission.asked` frame and already accepted `updated_input` on respond —
the webui simply had no renderer for it and fell through to the generic
`ApprovalCard`, which `JSON.stringify`s any non-command/path tool input.
Vendored from `packages/client/ui-user-questions/src/client/QuestionComposer.tsx`
+ `QuestionComposer.module.css`:

| File here | Upstream source | Notes |
|-----------|----------------|-------|
| `QuestionComposer.module.css` | `QuestionComposer.module.css` | Kept verbatim except three cuts: `.cardMinimized`/`.cardMinimized .header` (the minimize toggle is deferred, see below), `.detail` (`AskUserQuestion` never sends a `detail` field), and `.customBlock`/`.customBlock:focus-within` (the optionless-question block variant — `AskUserQuestionTool.parseQuestions()` always requires 2-4 options, so that branch never fires). All consumed `--dsw-*`/`--dsh-*` tokens resolve in the already-vendored `theme/styles/design-platform.css` — the same pair `ApprovalPanel.module.css` already draws from. |
| `src/views/QuestionCard.tsx` | `QuestionComposer.tsx`'s `QuestionFlow` | The pager state machine (index + per-question `{selected, custom, skipped}` drafts), single-select auto-advance, multi-select checkbox toggling, the inline auto-growing `AnswerField` (hidden mirror `<div>` + `textarea` sharing one grid cell), `parseRecommendedLabel()`'s `(recommended)`/`（推荐）` suffix parsing for the badge, the skip-per-question and cancel-whole-ask buttons, and the IME-aware (`isComposing`) Enter-to-continue handling are all ported line-for-line. |

Product-scope deviations (documented, not gaps):

- **No Cordis Slot store.** Upstream keeps drafts in a Session-scoped Slot
  store (`useStore`/`actions.replace`/`actions.clear`) so a strict-mode
  remount of the composer entry restores the in-flight draft. This app has
  no such session-level slot infrastructure and, at any time, at most one
  `PermissionAsk` is pending per session — `QuestionCard` keeps drafts in
  local `useState` instead, and `App.tsx` mounts it with
  `key={visibleAsk.request_id}` so a new ask (a different `request_id`)
  gets a fresh draft rather than reusing stale state.
- **No `PlanReviewPanel` routing.** Upstream's `QuestionComposer` router
  dispatches to a plan-review presentation when `planReviewOf(questions)`
  detects an `exit_plan_mode`-style single-decision contract. This
  project's `AskUserQuestionTool` has no such contract, so the router and
  `PlanReviewPanel` are not ported — every ask renders as `QuestionFlow`.
- **No composer-takeover global routing.** Upstream's `QuestionComposer` is
  registered into a cordis slot that takes over the whole composer seat.
  `QuestionCard` instead mounts at the exact spot `ApprovalCard` already
  occupies in `App.tsx`'s composer column, branching on whether
  `visibleAsk.questions` is non-empty.
- **No minimize/collapse toggle.** Upstream's header carries a
  minimize button that collapses the card to its title strip
  (`cardMinimized`, Session-persisted). Deferred for this pass — not
  required to fix the underlying bug (being unable to select/submit
  answers at all) and can be added later without touching the answer
  contract.
- **No `question.detail` / `MarkdownText` rendering.** `AskUserQuestionTool`
  never populates a `detail` field on a question, so that upstream branch
  (and its `MarkdownText` dependency) is not ported.
- **No i18n `t()` dictionary.** Upstream localizes every label through a
  `t()` function backed by a dictionary. This app hardcodes the (small,
  fixed) set of Chinese strings directly, matching the neighboring
  `ApprovalCard.tsx`, which does the same.
- **No option `preview`/design-variant rendering.** Upstream's design-variant
  card (`isDesignVariant`) shows a preview pane fed by `option.preview`.
  `GatewayInteractionPresenter.putQuestions()` only ever projects
  `label`/`description` — `preview` is a TUI-only field — so the plain-list
  card is the only variant this project renders, and `annotations` in the
  submitted `updated_input` is always an empty object (there is never a
  `preview`/`notes` value to carry).
- **The recommended-suffix strip is applied to the submitted answer text,
  not just the badge.** Upstream's `choose()` stores the *raw* option label
  (including any `(recommended)`/`（推荐）` suffix) as the selected value, so
  the suffix can leak into its own submitted answer. `QuestionCard` tracks
  selection by option **index** instead of by label (avoiding any
  duplicate-label ambiguity) and formats the final answer text from
  `parseRecommendedLabel(...).label` — the badge and the submitted text
  both use the stripped label, so the model never receives its own
  redundant marker back.
- **Answer-string join rule mirrors the TUI, not upstream's structured
  payload.** Upstream's `pending.answer()` takes a structured
  `{answers: [{id, selected, custom?}]}` shape over its own RPC contract.
  This gateway's `AskUserQuestionTool.buildAnswerInput()` expects `answers`
  keyed by question text with a single joined string value (and always
  writes `annotations`, even empty) — `QuestionCard` builds that string
  with the same join rule as the TUI's `AnswerSubmission.listAnswer()`
  (selected labels joined by `, `, a custom answer appended after a comma
  if both are present, or standing alone if there is no selection), and
  a question that is neither answered nor explicitly skipped blocks
  submission (`completed()`), matching the TUI's requirement that every
  question resolve to either an answer or an explicit skip before the ask
  can go out.

### Product-scope deviations (settings & schedule)

These two features deviate from upstream in ways that are not gaps in the
port — upstream's real feature scope is narrower than what our backend
exposes, or shaped around a data model our backend does not have. Documented
here rather than silently improvised:

- **Permissions: raw allow/deny/ask rule CRUD, not the three named presets.**
  Upstream's `ui-permission-presets` `PermissionRow` picks between three fixed
  presets (Read Only / Workspace Write / Full access) that set the *default*
  mode for *future* sessions; a separate `/permission` slash-command popover
  switches the *current* session. Our backend (`SettingsEditor`) has no preset
  concept — only `writeDefaultPermissionMode` and
  `replacePermissionRules(behavior, rules, tier)` against raw rule arrays.
  `SettingsPanel.tsx` reuses `PermissionRow`'s row/selector *visual* language
  (via the local `SettingsRow`/`MenuSelect` helpers) for tier and mode
  pickers, but edits the raw allow/deny/ask arrays directly since that is the
  actual write surface available.
- **Schedule: full CRUD, not a read-only catalog.** Upstream's `ui-schedule`
  is explicitly read-only — "creating and deleting reminders remain with the
  Schedule tools" (its README) — a header popover bell with no id, no delete
  control, and no add form. Task #36 requires exposing `CronStore` create/
  delete to end users, so `SchedulePanel.tsx` keeps full CRUD (add-task form,
  per-row delete button) while adopting upstream's row visual language
  (`ScheduleCatalogAction.module.css`) for the task list itself. The add
  form's field rows reuse the same `SettingsRow`/`MenuSelect` helpers
  `SettingsPanel.tsx` uses (dsh's own `PermissionRow.module.css` row shape),
  so the form reads as part of the Settings family rather than a bespoke
  block.
- **Schedule: per-task model override.** Upstream's schedule records carry
  no model — a fired prompt rides the session's current model there. Our
  `CronStore` jobs accept an optional `model` field (POST `/api/schedule`
  `model`, persisted in `scheduled_tasks.json`, threaded `FiredTask` →
  `QueuedCommand.modelOverride` → `UserInput.modelOverride` at fire time),
  so the add form exposes a "执行模型" `MenuSelect` fed by the same
  `/api/session/context` model catalogue the composer's model seat reads
  ("跟随会话" = no override). A product-scope deviation with no upstream
  counterpart.
- **Plugins: Claude Code marketplace/plugin lifecycle inside Settings, not
  dsh's Cordis npm bundle page.** Upstream's `ui-plugin-manager` +
  `ui-plugin-market` manage Cordis npm bundles built by `pnpm` in a host
  profile. Our backend (`PluginMarketplacePort` over `~/.claude/plugins`)
  follows Claude Code's Git/URL/directory marketplace + `.claude-plugin`
  manifest model instead. `PluginsSection.tsx` mounts under `SettingsPanel.tsx`
  with the vendored `IconCordisPluginOutline14` nav glyph and reuses the
  already-vendored `@primitives` (`Button`, `Input`, `Switch`, `Pill`, `Menu`)
  plus `PermissionRow.module.css` (`SettingsRow`/`MenuSelect`) and
  `ModelsSection.module.css` card rows over `/api/plugins/**`.
- **Trigger placement: sidebar footer, not a header icon pair.** The settings
  panel is opened from `Sidebar.tsx`'s footer, reusing
  `SettingsRoot.module.css`'s own `triggerRow`/`trigger`/`triggerLabel`
  classes (uniform 42px-height labeled rows) rather than ad hoc small icon
  buttons in the session-list header. This matches upstream's actual trigger
  location — dsh's real Settings trigger lives in the sidebar foot. An
  earlier revision placed both panels' triggers as small icon-only buttons in
  the session-list header instead — the wrong location and a visual style
  with no upstream basis.
- **Schedule seat (moved 2026-09-13): settings nav section, not a foot
  trigger.** An earlier revision opened the schedule surface as its own
  sidebar-foot overlay occupying `SidebarRoot.module.css`'s `.footerActions`
  seat. The seat assignment was wrong twice over: upstream's own schedule
  surface is a read-only conversation-header catalog (`ui-schedule`), and
  upstream's `.footerActions` is an empty horizontal flex (`renderSlot(
  'sidebar.footer.action')` registers no default occupant) — its comment
  describes where third-party additive actions *would* go, not one it ships
  itself. The schedule mutation UI now lives as the settings dialog's
  "定时任务" nav section (`SchedulePanel.tsx` exports `ScheduleSection`
  instead of the old overlay), so the sidebar foot is Settings-only,
  matching upstream's foot. Recorded here and in both components' class
  Javadocs since neither seat has an upstream occupant to align against.

### Product-scope deviations (general settings)

dsh's real "通用设置" (`GeneralSection` slot) shows 7 rows: Language,
Appearance, Font size, Transcript view, Busy-Enter behavior, Restart
Runtime, Keepalive mode. Only the first 5 are candidates for this app;
Restart Runtime and Keepalive mode need real process control this webui has
no access to and are out of scope entirely.

- **Language: framework landed, Settings panel is the first adopter.**
  `webui/src/i18n/` ports upstream's real `translate`/lookup-chain semantics
  (verified against the installed `@deepseek-ai/dsh-client-locale` package's
  compiled `lib/client.js`, not the possibly-stale decompiled tree): a
  namespace's active-locale entry, then that namespace's `zh` fallback, then
  the shared `common` namespace (same two-step fallback), then the key
  itself as a last resort so missing copy stays visible instead of blank.
  `store/locale.ts` persists the preference and detects the browser locale
  (`navigator.languages`) before falling back to `zh`, matching upstream's
  `resolveInitialLocale()`. Deliberately not ported: upstream's cordis-DI
  `register()`/unsubscribe/revision-counter machinery, which exists to
  support runtime plugin mount/unmount — this app's namespace dictionaries
  are static compile-time imports with no such use case. `LanguageRow` is
  the first real consumer (`i18n/dictionaries/settings.ts`'s `settings`
  namespace); the other ~44 files with hardcoded Chinese copy are left for
  incremental adoption in their own future tasks, matching upstream's own
  per-feature namespace-registration convention — this is a deliberate,
  scoped decision, not a silent gap.
- **Appearance, Font size: fully ported.** Both are genuinely pure frontend
  and already had complete persistence/DOM-apply logic in `theme.ts` (used
  by `index.html`'s pre-paint bootstrap) that was simply never wired to a
  control. `store/theme.ts` is a thin reactive wrapper around it; the row
  components are direct ports of upstream's `AppearanceRow`/`FontSizeRow`.
- **Transcript view (normal/compact): re-scoped semantic.** Upstream derives
  this from its own `ChatNode`/turn-process anchor model
  (`turn-process-presentation.ts`), which has no equivalent in this app's
  message schema. `store/transcriptView.ts` keeps only the portable part —
  a persisted preference — and uses it solely to set the *initial*
  open/closed state of thinking blocks and tool-call rows on newly rendered
  messages (`MessageItem.tsx`, `ToolCallRow.tsx`'s new `defaultOpen` prop).
  It does not retroactively re-collapse/expand already-rendered messages.
- **Busy-Enter behavior (queue/steer): `steer` has no backend hook.**
  Upstream's `steer` injects the new message into the agent's *currently
  running* turn; this gateway has no route for that (confirmed: no
  interrupt/injection endpoint exists). `queue` is implemented for real —
  `InputBar.tsx` holds the built content in `queuedContent` while
  `conversation.turnRunning` is true and flushes it via `onSubmit` on the
  `true → false` transition. `steer` falls through to today's immediate-send
  behavior; picking it does not change anything functionally yet.

### Product-scope deviations (models)

- **Flat `CustomModelConfig` list, not provider-grouped.** Upstream's real
  `ModelsSection` (578 lines) groups models under provider cards, each with
  an inline `ProviderEditor`, a first-use setup card that auto-expands, and
  separate Add/Add-custom actions. Our backend (`CustomModelCatalog`) has no
  provider grouping concept — one record is one `modelName` + `protocol` +
  `baseUrl` + `apiKey` + `headers` + `contextWindow` combination — so
  `ModelsSection.tsx` renders one flat list, one row per model, matching the
  data model instead of inventing a grouping the backend cannot express.
- **No delete-confirm modal.** Deletion is immediate on click, consistent
  with the existing rule/directory rows in `SettingsPanel.tsx`'s permissions
  and directories sections (neither confirms today) rather than adding
  upstream's `Modal`-based confirm only for this one section.
- **API key never echoed back.** `GatewayModelsPort.ModelEntry` carries
  `hasApiKey: boolean`, never the real secret; the webui shows a "已配置
  密钥/未配置密钥" pill instead of a masked value. Editing an entry leaves
  the API key field blank with a "留空则保留原值" placeholder — submitting
  without touching it omits `api_key` from the request (kept via the same
  missing/null/string tri-state `GatewaySettingsHandler.applyUserValue`
  already established for user-tier settings), matching the TUI's
  `CustomModelDialog` masked-bullet convention.
- **Shared backend, not a separate store.** `CliInteractiveSessionRunner`'s
  `gatewayModels(CustomModelCatalog)` factory wraps the exact
  `CustomModelJsonStore` instance the `/model` slash command already writes
  to (`~/.claude/model.json`), so edits from the webui's Models section and
  edits from `/model add-custom-model` are the same file under the same JVM
  lock — not two catalogs that need reconciling.
- **Field order and headers format mirror the TUI form.** `ModelsSection.tsx`
  uses the same field order as `CustomModelDialog.java` (name → protocol →
  base URL → API key → context window → headers) and the same single-line
  `"Name: Value; Name2: Value2"` headers text format (parsed with the same
  split-on-`;`-then-first-`:` rule), so the two surfaces feel identical even
  though neither ports the other's code.

### `vendor/dsh-context/` — context insight (Context tab, `/context`, Dashboard, jump)

Vendored from [bowenliang123/dsh-context](https://github.com/bowenliang123/dsh-context)
(Apache-2.0, **not** deepseek-harness), pinned at commit
`c463620b71426ea9b19ceb9f5c85b2ee55ab04c8` (package version `0.53.0`,
2026-09-16). The directory carries its own `LICENSE` and `NOTICE`. It is a
DeepSeek Harness plugin whose host half (`src/host/*`, an event-driven
projection fold) is **re-implemented in Java** (`claude-code-gateway`
`ContextTimelineFold` / `ContextTimelineLedger` / `GatewayContextTimelineHandler`)
and whose client half is vendored here minus the cordis plugin shell.

**Wire-shape exception.** The four new gateway routes
(`GET /api/session/context/{timeline,detail,content,overview}`) emit
dsh-context's `shared/types.ts` camelCase records (`ContextTimeline`,
`ContextTimelineDetail`, `ContextHeaders`, `ContextActivity`) verbatim so
`assemble.ts`, `categories.ts`, `headline.ts`, and the `DetailStore` run
unmodified. This is a deliberate exception to the gateway's snake_case
convention, recorded in the handler Javadoc and `openapi.yaml`. Two
extensions ride the detail payload: `agents: AgentRecord[]` (this session's
`Task`/`Agent` tool calls — our subagents are in-session calls, not child
sessions) and `headers: ContextHeaders` (one GET serves both). The existing
`GET /api/session/context` is untouched; `client/adapters.ts` maps it to
dsh's `ContextPressure` / `ContextBreakdown` / `TokenUsage`.

**Data source: live sessions only.** The ledger folds the process's active
TUI session and open headless sessions; a cold session yields `timeline:
null` and the tab shows the `shell.cold` note. The Dashboard lists only
those live sessions.

**Tailwind, scoped.** dsh-context's JSX is utility-class heavy, so
`tailwindcss@4` + `@tailwindcss/vite` compile **only** `vendor/dsh-context/**`
(`styles/tailwind.css`: `source(none)` + `@source "../client"`, no preflight,
no theme import — a hand-picked `@theme static` palette). No app markup can
pick up a utility class.

| File here | Upstream source | Notes |
|-----------|-----------------|-------|
| `shared/{types,estimate,fileOps,imageTokens,days,providers}.ts` | `src/shared/*` | Kept verbatim except `types.ts`: the cordis `declare module` augmentations are cut; `AgentRecord` and `ContextTimelineDetail.agents`/`.headers` are added (the claude-code-java extensions above). `shared/version.ts` is not vendored (no baseline gate). |
| `client/{categories,headline,assemble,brief,callSummary,format,dna,fileActivity,viewkit,i18n,icon,overscroll}.ts(x)` | same names | Pure helpers, kept verbatim (primitive imports repointed to `@primitives`). `i18n.ts` keys are re-exported through `src/i18n/dictionaries/context.ts` (ns `dsh-context`) with the shell's own `shell.*` keys appended. |
| `client/narrow.ts` | `src/client/services.ts` (extract) | Only the narrowing/sanitizing half (`asRecord`, `numOf`, `objectsOf`, `timelineOf`, `headersOf`, `detailOf`, `activityOf`, `ConversationNodeLike`…). Cut: `ClientCtx`, slots, remotes, `SessionsFace`, `useProjection` bindings. |
| `client/timelineSource.ts` | same | `DetailStore` rev cursor kept; `makeDetailFetcher` (harness remote) is cut and the fetcher is injected (`src/store/contextTimeline.ts` supplies `GET /detail`). `detailOf` also lifts `agents` and `headers`. |
| `client/overview.ts` | same | The pure pipeline (`filterRows`/`sortRows`/`pageOf`/`kpisOf`/`aggregateDays`/`relativeTime`) kept; `rowsOfSnapshot` and the workspace grouping (`sessionGroupsOf`/`groupCountsOf`/`inGroup`/`archivedSetOf`) are replaced by `rowsOfOverview` over the `/overview` payload. `usageTotalsOf` tolerates a null provider/model/bucket (the sanitizer's fast path leaves the cost tree unproven below two levels). |
| `client/agentTree.ts` | same | Layout half kept; the data half now consumes `AgentRecord[]` (`agentForestOf(agents, currentId, self)`, `subagentCostOf(agents)`) instead of the harness session list + `agentHeads`. |
| `client/cost.ts` | same | Verbatim plus one lookup patch: Anthropic dated snapshot ids (`claude-sonnet-4-5-20250929`) strip the `-YYYYMMDD` suffix before the price-book lookup. |
| `client/modelPrices.ts` | same | The models.dev fetch is replaced by a static Anthropic list-price table; unknown models render no cost cell. |
| `client/settings.ts` | same | `ctx.settingsScope` persistence replaced by `localStorage` (`dsh-context.settings`); `attach`/binder faces cut. `SettingsField` names are unchanged. |
| `client/workspacePath.ts` | `@deepseek-ai/dsh-util-workspace-path` | 2-function shim (`workspaceTitleOf`, `fileAddressFor`). |
| `client/adapters.ts` | new | `pressureOf` / `breakdownOf` / `usageOf`: the existing `/api/session/context` answer → dsh's meter types. |
| `client/components/{stackedBar,donut,sliceList,trendChart,requestDetail,browser,currentComposition,fileCard,statsTokens,statsTiming,events,richText,images,heatmap,overviewCard,detailNote,fetchOnMiss,errorBoundary,nodes}.tsx` | same | Pure-props cards, kept verbatim apart from `@primitives` imports and `exactOptionalPropertyTypes` widening (`?: T \| undefined`, function-typed optionals parenthesized). |
| `client/components/escapeClose.ts` | same | Overlays stack: only the newest active hook owns Escape (`stopImmediatePropagation`), so the `/context` modal and the Context Dashboard open together close one per press. |
| `client/components/agentGraph.tsx` | same | Props take `agents: AgentRecord[]`; the `useSessionsSnapshot`/`refreshSubagents`/session-switch plumbing is cut (open/keyOpen only pin the inspector). |
| `client/components/statsContext.tsx` | same | `subUsage` arrives as a prop (from `subagentCostOf(detail.agents)`) instead of the cordis subagent cost fold. |
| `styles/*.css` | `src/client/styles/*.css` | Verbatim; `tailwind.css` re-authored as described above. Imported once from `vendor/dsh-context/index.ts` in upstream cascade order. |
| **not vendored** | `contextView.tsx`, `contextModal.tsx`, `contextJump.tsx`, `overviewPanel.tsx`, `overviewButton.tsx`, `settingsCard.tsx`, `pluginInfo.tsx`, `upgradeGate.tsx`, `services.ts`, `command.ts`, `sidebar.ts`, `placement.ts`, `historyPage.ts`, `latestVersion.ts`, `meta.ts`, `agentHeads.ts`, `dockMeasure.ts`, `settingsJump.ts`, `modalStore.ts`, `viewFocus.ts`, `overviewStore.ts` | Cordis plugin shell, slot registrations, harness remotes, module stores. Re-assembled in `src/views/context/*` (`ContextView`, `ContextModal`, `ContextDashboard`, `ContextJumpButton`, `ContextSettingsSection`, `jump.ts`) over zustand stores (`src/store/{contextTimeline,contextOverview,conversationView}.ts`). |

**Cut points / deviations (deliberate):**
- **`/context` is a client-side command.** `InputBar` offers the trimmed draft
  to `onClientCommand`; `/context` opens the modal and never becomes a turn,
  exactly as dsh's slash-source registration does. No `TokenSpan` consume
  guard (our composer clears the draft itself).
- **Chat→Context jump resolves by time/turn.** dsh reads the request seq off
  its conversation-node seat; our chat rows carry the transcript timestamp
  and 1-based turn, so the relay carries those and `jump.ts` resolves the
  seq against the request ledger (exact seq → nearest time within 60s →
  last request of the turn → tab switch without a pin).
- **Agent Network is a one-level family.** Nodes are this session's
  `Task`/`Agent` tool calls settled from their `toolUseResult`; the ring is
  the subagent's own billed input/output split. No cross-session navigation.
- **No placement / right-sidebar surface, no Settings fold-out card.** The
  Context preferences render as rows of the host Settings dialog
  (`ContextSettingsSection`, "上下文" nav section); `defaultPlacement` is
  kept in storage but not offered.
- **No models.dev pricing, no DeepSeek peak/off-peak, no PTC `run_code`
  nested fileOps, no plugin-info / upgrade-gate cards.** The static
  `client/modelPrices.ts` book stands in for models.dev; it carries the
  Claude 3/4/5/5.5 list prices. **Deviation:** Anthropic prices Claude
  Haiku 5.5 by prompt length ($0.10/$0.50 up to 100k tokens, $0.50/$2.50
  above), and a `PriceTriple` is a single static rate, so the book can only
  hold the short-prompt tier. A Haiku 5.5 request over 100k therefore prices
  low in this panel; the TUI's `CostCalculator` applies the real tiering
  (see `LengthTieredCostCalculator`). No Haiku 5.5 tiering is reproduced in
  the web layer.
- **Dashboard has no workspace group chips** (no `useWorkspaces` seat); a card
  click selects the session through `useSessions.select`.
- **User-approved local extension: `ContextCapabilitiesCard` (`src/views/context/ContextCapabilitiesCard.tsx`).**
  Mounted inside `ContextView` and `ContextModal` (`/context`) using vendored
  `@dsh-context` card/category/section classes (`lc-card`, `lc-gran`,
  `lc-br-cats`, `lc-br-cat`, `lc-ts-card`, `lc-ts-param-row`) and `@primitives`
  atoms (`Switch`, `Tag`, `Input`), backed by `GET/POST /api/session/capabilities`
  (`src/store/capabilities.ts`). Recognizes all 4 wire protocols (`anthropic`,
  `chat`, `responses`, `gemini`), aggregates `Tool`, `Skill`, and `MCP` into
  3 collapsible groups with a right-hand Description + JSONSchema parameter
  inspector. Every switch is saved for the project (`skillOverrides` in
  `.claude/settings.local.json`, `disabledMcpServers` and friends in
  `~/.claude.json`) and applied to the requesting session without mutating its
  cached `tools[]` or `system[]` prefixes; the former session-only/default
  scope picker (`lc-gran`) is gone, since Claude Code has no session-only mode.
  Skills and MCP servers are listed in one lane per config scope (writable
  lanes always shown as drop targets, read-only sources only when populated);
  dragging a row onto another lane, or the detail pane's "Move to" buttons,
  opens `CapabilityMoveModal` (`@primitives` `Modal` + `Button`), which shows
  the server's dry-run file plan from `POST /api/session/capabilities/move`
  and writes nothing until confirmed. dsh has no capability panel, scopes, or
  drag-and-drop to vendor from, so lanes, drop styling and the modal body are
  local CSS built only from `--dsw-*` tokens.

### `vendor/dsh-running-status/` — the running-turn indicator

The row upstream's `ChatFlow` mounts as the flow's last row while the session
runs: an animated whale tail, then `深度求索中，用时 N 秒 ···` under a text
shimmer, with a live whole-second clock and a visually hidden `role=status`
that announces only the static label (never the ticks). It replaces this
app's earlier bare `…` row, which gave no sign of progress when a turn was
driven from the TUI. Read via `gh api` at **`ce7073d51254c26cd63b22a60835b8f948deb447`**
— newer than the tree pin above, because the component postdates `5dda764`.

| File here | Upstream source | Notes |
|-----------|-----------------|-------|
| `RunningStatus.tsx` | `ui-chat/src/client/chat/RunningStatus.tsx` | Kept: the `memo` wrapper, the `startTime`/`paused`/`holding` props, the one-second interval allocated only while a start is known and the clock is neither paused nor holding, the `Math.max(1000, now - startTime)` floor, the `data-chat-running`/`data-holding` attributes and the hidden status. Local: `TextShimmer` from `@primitives`, the styles from `@chat-styles/ChatView.module.css` (upstream keeps the `.running*` rules in `ChatView.module.css` too), upstream's `ChatViewSlotProps['t']` becomes a local `RunningStatusTranslate`. Subtracted: the `<RunningWhaleTail />` child. Added: an optional `verb` prop — the shimmer reads `{verb}… ({duration})` (TUI spinner wording) instead of `深度求索中，用时 N ···`; the hidden status announces the static `chat.running`. See Local modification below. |
| `run-duration.ts` | `ui-chat/src/client/chat/message-chrome.ts` | Just `LIVE_RUN_CLOCK_INTERVAL_MS`, `RunDurationPart` and the parts-based `formatRunDuration` (`1小时0分0秒`; minutes from 60s, hours from 60min, no leading zeros). The older whole-string formatter in `dsh-stats-pills/message-chrome-runtime.ts` stays: the settled turn-time pill is still on the `5dda764` copy. |
| `accessibility.module.css` | `ui-chat/src/client/chat/accessibility.module.css` | Verbatim (`.visuallyHidden`). |

Not vendored (removed after the first import): `RunningWhaleTail.tsx` and
`ui-chat/src/client/assets/running-whale@2x.png` — the whale is DeepSeek's
brand mark (see Local modification below).

Also from the same commit:

- `vendor/ui-primitives/TextShimmer.tsx` + `TextShimmer.module.css` —
  verbatim (`ui-primitives/src/TextShimmer.*`, not in the `5dda764` tree);
  exported from `index.ts`.
- `vendor/chat-styles/ChatView.module.css` — the `.running`,
  `.running[data-holding]`, divider, `.runningContent` and `.runningText`
  rules copied verbatim. The `.runningIcon`/`.runningWhale*` rules and their
  `@supports` mask block are not carried (no icon). The local `.turnStatus`/
  `.turnStatusClock` loader rules and `@keyframes dsh-turn-status-shimmer`
  they replace are deleted.
- Three tokens added to `vendor/theme/styles/design-platform.css` from the
  same commit's file, in both the light and dark alias blocks:
  `--dsw-alias-label-deep-diving`, `--dsw-alias-label-deep-diving-shimmer`,
  `--dsw-alias-label-shimmer`. Every `--dsw-*` token the new CSS consumes was
  grepped and resolves.
- Locale: `duration.secondUnit`/`minuteUnit`/`hourUnit` in
  `src/i18n/dictionaries/stats.ts` (the `chat` namespace), copied from
  `ui-chat/src/client/locale.ts`. Upstream's `chat.deepDiving`/
  `chat.deepDivingFor` are replaced by local `chat.running` (运行中 / Working —
  the fallback verb and the a11y announcement), `chat.runningVerb`
  (`{verb}…`) and `chat.runningVerbFor` (`{verb}… ({duration})`).

Backend surface: the frame path takes the start clock from `turn.started`'s
`time`; the snapshot path needed a new fact, since a page opened mid-turn
used to reset `turnRunning` to false. `GET /api/sessions/{id}/messages` now
carries `running_since` (epoch ms, present exactly while a turn runs —
`MirrorHub.runningSince`, the same clock `turn.completed`'s `elapsed_ms` is
measured from), documented in `openapi.yaml`'s `MessageSnapshot`. The store
seeds `turnRunning`/`turnStartedAt` from it, so the indicator and its clock
resume where the TUI's turn actually started.

Product-scope deviations (documented, not gaps):

- **No `holding` phase.** Upstream's running bit and the turn's end arrive
  separately, so the status holds its slot hidden until the actions row
  replaces it. Here `turn.completed` clears `turnRunning` and stamps the
  tail in the same reduce, so there is no interval to hold; `holding` is
  never passed (the prop and its CSS stay for parity).
- **`paused` is always false.** Upstream freezes the clock while the
  connection is `disconnected`/`connecting`. This app has no connection-state
  store (the `EventSource` reconnects on its own); add one before wiring it.
- **Divider selector adapted.** Upstream's `:nth-last-child(2 of …)` rule
  excludes its trailing steering/Inbox echoes and keys on
  `data-chat-flow-kind`. Here the trailing chrome is `.openError` and
  `.toBottomSlot`, which the selector excludes instead, and `ChatView` now
  stamps `data-chat-flow-kind` (`user` / `assistant` / `turn-process`) on its
  rows. The `turn-tail + .running` and steering-entrance rules are not
  copied: this app's tail renders inside the message row, and it has no
  steering echoes.

Local modification — TUI spinner verbs instead of the DeepSeek voice
(product decision, 2026-10-31): the whale mark and the "深度求索中" label are
DeepSeek's brand voice, the same family Local modification 1 removed from the
brand row. The icon is dropped outright (component, asset, CSS). The label
reuses the TUI spinner's vocabulary and selection rule instead of a fixed
string:

- `GET /api/spinner-verbs` (`GatewaySpinnerVerbsHandler` over the
  `GatewaySpinnerVerbsPort`; the CLI projects `SpinnerVerbs.activeVerbs()` —
  the packaged list spliced with the `spinnerVerbs` setting — and
  `SpinnerVerbs.toolVerbs()`), documented in `openapi.yaml` as `SpinnerVerbs`.
  The gateway does not depend on claude-code-ui; the composition root wires it.
- `src/store/spinnerVerbs.ts` loads it once per page; until it loads (or if it
  fails) the row reads `运行中…`.
- `src/views/runningVerb.ts` mirrors `SpinnerComponent`/`SpinnerStateMachine`:
  a random active verb when the turn opens; once a tool starts, that tool's
  fixed verb (`Read` → `Reading`), or a random active verb for an unmapped
  tool; it holds until the next tool. "Random" is an FNV-1a hash of the turn
  start or the tool-use id, so re-renders, remounts and a second tab agree on
  the word rather than flickering.

The `--dsw-alias-label-deep-diving*` tokens stay: they are the row's text and
shimmer colours, independent of the wording.

### Live block streaming (2026-10-31)

Not a vendored tree — the transport behind upstream's streamed assistant
text. Upstream streams each block into the open message as live, cursorless
frames and lets the settled block replace the draft; the mirror used to drop
the runtime's `content_block_delta`/`thinking_delta` stream events, so the web
only ever saw whole blocks (the TUI printed them as they streamed).

- Gateway: `MirrorHub` fans the deltas out as `output.text.delta` /
  `output.thinking.delta` frames carrying `{content, offset}` — transient, no
  `id:` line, never journaled or replayed — and keeps the block's draft so
  `GET /api/sessions/{id}/messages` serves it as `streaming` for a page opened
  mid-block. Documented in `openapi.yaml` (`FrameOutputDelta`,
  `StreamingDraft`).
- `src/api/events.ts` forwards the delta frames with id 0 (EventSource would
  otherwise report the previous frame's id and the dedupe would drop them).
- `src/store/streamingDraft.ts` merges slices by offset (append / restart /
  ignore a gap); `conversations.ts` holds the draft beside the rows and clears
  it when the settled block, a tool call or the turn's end arrives.
- `ChatView` renders the draft through the same `MessageItem` (open, so the
  vendored `MarkdownText` streaming mode and the running reasoning row apply).
  Deltas carry no step id, so the draft joins the open step while it has no
  tool call yet, else stands in its own row until its block settles.

### `vendor/ui-conversation/skeleton/TodoPanel` — the composer to-do dock

The current to-do plan, rendered as a collapsible dock above the input bar.
Nothing in this app showed the plan before: the TUI's `Task*` calls reached
the web only as tool-call rows, so "what is this turn working through" was
invisible. Upstream seats this panel at the `conversation.input.dock` slot;
this app has no slot registry, so `App.tsx` mounts it directly.

| File here | Upstream source | Notes |
|-----------|----------------|-------|
| `src/views/todo/TodoPanel.tsx` | `ui-conversation/src/client/skeleton/TodoPanel.tsx` | Kept: the collapsed-by-default fold, `aria-expanded` on the header button, `null` when there are no tasks, the `[done · active · pending]` progress label listing only non-zero segments joined by `\u2002·\u2002`, the per-row `StateDot` (`completed→done` / `in_progress→ongoing` / `pending→idle`) with its `aria-label`, the 180px scrolling `.list`, and the single-line ellipsis on each row. Cut: the cordis `ctx.slots.inject/register` plumbing (no slot registry here — see the mount deviation below), `useProjection` (the task list arrives as one plain `tasks` prop), and `PropsLocale` `t` injection (replaced by this app's `useTranslate(ns, dicts)`, the `todo.*` strings lifted verbatim into `src/i18n/dictionaries/todos.ts`). One field mapping: upstream's `TodoItem.content` is this project's board entry `subject`; the panel renders only the title, so `description`/`activeForm`/`owner` are not shown. Rows key on `item.id` (upstream keyed on `content`). |
| `src/views/todo/TodoPanel.module.css` | `ui-conversation/src/client/skeleton/TodoPanel.module.css` | Verbatim: `.root` (the `--dsh-composer-side-clearance` / `--dsh-composer-dock-inset` / `--dsh-composer-card-max-width` width formula), `.body`, `.header`, `.lead`, `.title`, `.progress`, `.chevron`, `.list` (`max-height: 180px`), `.item`, `.glyph`, `.content`. No block was cut. All consumed `--dsw-*` tokens resolve in the vendored `theme/styles/`; the three `--dsh-composer-*` inputs are the ones `ConversationRoot.module.css` already declares. |

Wiring (this app's half): `GET /api/session/tasks` for the cold load, plus the
`task_board` mirror frame for pushes. Both carry the identical `tasks` shape and
are declared together in `openapi.yaml`; the panel does not branch on the
transport, only `store/taskBoard.ts` folds whichever arrived (whole-snapshot
replace, never item-wise merge — a revision is the complete list).

**Deviation — mount point.** Upstream registers this panel at the
`conversation.input.dock` slot, a cordis seat this app has no equivalent of.
The panel is instead mounted by `App.tsx` inside the same
`display: flex; flex-direction: column` wrapper that holds `<InputBar>`,
directly above it. The visual relationship is upstream's (a dock sitting on top
of the input box); only the registration mechanism differs. Do not "fix" this
into a slot registry — there isn't one.

**Deviation — data source.** Upstream's panel reads the client-side projection
of the host's to-do list. This app projects the runtime's own
`TaskBoardPort.Snapshot` (the v2 `TodoStore` path, which is the live one here;
v1 `TodoWrite` is gated off). `Snapshot.hidden()` maps onto upstream's "no
visible tasks → render nothing", and `Snapshot.revision` is the change token.

### The changed-files review pin (`fcc0ad462172`) and `vendor/ui-deliverables/`

The turn-tail row naming the files a turn produced, plus the review system an
individual row opens. Before this, a turn's writes were visible only as
tool-call rows; nothing summed them up, and no file's diff could be read back.

**This is the one tree in this directory pinned to a second commit, and the
reason is a falsified premise that must not be re-falsified the other way.**
An earlier revision of this file recorded "there is no diff viewer upstream to
port" and built a `DiffBlock`-wrapped modal instead. That was true *of the
`5dda764` base* and false of upstream: the review system landed upstream
2026-09-17 → 09-23, after `5dda764` (2026-09-08). Verified directly:

```
gh api repos/deepseek-ai/deepseek-harness/git/trees/5dda764...?recursive=1 \
  | jq -r '.tree[].path' | grep ui-deliverables/src
#   ProducedFiles.tsx, ProducedFiles.module.css, index.ts, locales.ts,
#   turn-deliverables.ts        ← four files; no ChangedFiles, no FileDiff,
#                                 no ReviewTab, no changes.ts
```

So the reviews were built by **bumping the pin for this feature only**, to
master HEAD `fcc0ad462172` (2026-11-04). `5dda764` still governs every other
tree here.

**Which pin each file came from is a load-bearing fact, and mixing them is the
hazard this section exists to prevent.** Two of the vendored files are
deliberately *not* from the review pin:

- `vendor/ui-layout/columns.ts` and `stores.ts` are the `5dda764` shape, kept
  because this project's `AppFrame.module.css` is itself the pinned revision.
  The review pin's versions carry `SIDEBAR_DRAWER_BREAKPOINT` (768),
  `MainPanelId`/`panelInfo`/`selectPanel`/`retainMainPanels` and two extra
  `computeColumns` parameters, all of which describe frame CSS this app does not
  have. **The two files are internally consistent as a pair** — `stores.ts` reads
  `SIDEBAR_DRAWER_BREAKPOINT` from `columns.ts`, and both are the flat form — so
  they bump together or not at all.

- Everything else under the review pin (`vendor/ui-deliverables/`,
  `vendor/resources/`, `vendor/store/`, `vendor/workspace-path/`, and the
  `HoverCard`/`PathLabel`/product-icon additions) is from `fcc0ad462172`.

This was learned the hard way: `vendor/workspace-path/` was first taken from
`5dda764`, where `fileAddressFor` falls back to `absoluteFileAddress` and
`pathPartsOf` does not exist at all. The review pin changed that fallback to a
`session`-scoped address and added `pathPartsOf`/`relativizeToCwd`/
`fileMediaUrl`. The stale half produced addresses the newer `PathLabel` could not
read. When re-fetching anything here, fetch at the pin named in the file's own
header, not at whichever pin a neighbouring file uses.

Every other vendored file is either byte-identical to its pin or carries a header
naming its seam. The pure ports were diffed against `fcc0ad462172` and are
verbatim: `HoverCard.tsx`, `HoverCard.module.css`, `HoverCardGroup.tsx`,
`overlay-top-margin.ts`, `PathLabel.module.css`.

**Cut — everything that is not the review system.** Upstream's `Deliverables.tsx`
(2-column turn card), `PresentRow.tsx`/`PresentedFileCard.tsx`/`present-open.ts`
(the presented-file/open-in-host system), `file-actions.ts`,
`review-definition.ts`, and `index.ts` are not vendored: this backend has no
presented-file concept and no desktop open host, so they would be pure
scaffolding. `turn-deliverables.ts` is not vendored as a module — its one
needed helper (`basename`, four lines) is inlined into `ChangedFiles.tsx`
because the rest of the file is the conversation-node definition this app has no
seat for.

| File here | Upstream source | Notes |
|-----------|----------------|-------|
| `vendor/ui-deliverables/ChangedFiles.tsx` + `.module.css` | `src/client/ChangedFiles.tsx` + `.module.css` | The conversation-area card. CSS verbatim (every one of its 17 `--dsw-*` tokens resolves in `vendor/theme/styles/`). Kept: `COLLAPSED_ROWS = 4`, the `Intl.NumberFormat` grouping, the hidden `aria-describedby` path descriptions, `data-single`, the lazily-mounted 500ms hover preview. Bindings replaced: cordis `PropsLocale`/`InjectFace` → explicit props; `resolveWorkspacePath(cwd, …)` → the gateway-served `display` (so no `cwd` prop); `(sessionId, seq, index)` → `(sessionId, path)`; `FileTypeIcon` → the vendored `classifyLinkPath` + `LinkIcon` (deviation below). |
| `vendor/ui-deliverables/FileDiff.tsx` + `.module.css` | `src/client/FileDiff.tsx` + `.module.css` | The reviewer: `hunkRows`/`splitRows`/`renderedHunks`/`noteOf` kept. Local seam: the grammar/highlight imports come from `@primitives`. |
| `vendor/ui-deliverables/ReviewTab.tsx` + `.module.css` | `src/client/ReviewTab.tsx` + `.module.css` | The right-column reviewer. Insertion-props replaced by explicit props; the `deliverables.review.file.actions` slot and the presented-open plumbing are cut with the rest of that system. |
| `vendor/ui-deliverables/review-store.ts` | `src/client/review-store.ts` | Kept verbatim in behaviour — `byTab`, the asymmetric `navigated` seeding, the throwing `bucket()`. Seams: `@vendor/store` import, `TabId` → `string`. |
| `vendor/ui-deliverables/changes.ts` | `src/changes.ts` | Address/URL/validation helpers. Kept; three URL builders added (`changesDiffUrl`/`changesSummaryUrl`/`changesOpenUrl`) — see the addressing deviation below. |
| `vendor/ui-deliverables/changes-diff.ts`, `changes-summary.ts`, `host-read-store.ts` | same names | The fetch-once caches, kept; the store import is repointed and the summary's failure states are widened — see the auth deviation below. |
| `vendor/resources/` | `packages/client/resources/src/client/` | `RESOURCE_SCHEME`, `protocolOf` (with its opaque-host case-folding), the `holders` refcount, `idle`/`attach`/`detach`/`consume` — all kept. The one cordis seam (`ctx.effect` around `register`) became direct loops that keep the same behaviour: registering a protocol attaches its already-recorded addresses, disposing detaches them. |
| `vendor/ui-layout/` | `packages/client/ui-layout/src/client/` | `columns.ts` (pure geometry — `clampWidth`/`computeColumns` and every `*_MIN`/`*_MAX`/`*_DEFAULT`) kept verbatim. `stores.ts`: the `rightbar*` state machine and clamps kept; the `ctx.layout` service is not ported, so the store is the whole surface. |
| `vendor/store/` | `packages/client/store/src/` | `createSnapshotStore` kept verbatim (immer `produce`, whole-value `set`, `subscribeWithSelector`, the `flush: 'raf'` branch, the hand-rolled localStorage persistence). Cut: the slot-registration types (`PropsStore`/`StoreDecl`/`HandleOf`/`StoreFactory`) — with no slots nothing declares one. One seam: `process.env.NODE_ENV` → `import.meta.env.PROD` (see below). |
| `vendor/workspace-path/` | `packages/util/workspace-path/src/` | Whole module, verbatim apart from its `@module` docblock. `fileAddressFor` is what the reviewer's open-file control addresses; `resolveWorkspacePath` matches the gateway's own projection. |
| `vendor/ui-primitives/HoverCard.tsx` + `.module.css`, `HoverCardGroup.tsx`, `overlay-top-margin.ts`, `PathLabel.tsx` + `.module.css` | `packages/client/ui-primitives/src/` | All verbatim. The pinned `HoverCard` had no `variant` at all; the preview variant, the `closing` phase, the `widthAnchorRef` sizing and `overlayTopMargin` arrive with the bump. `PathLabel`'s only seam is importing `pathPartsOf` from `@vendor/workspace-path`. |
| `vendor/ui-primitives/icons/` (additions) | `src/icons/artwork.ts` | Five glyphs that only the reviewer needs, ported into the existing `index.tsx`: `chevron-down-outline`, `compare-split-outline`, `wrap-fill`, `nowrap-fill`, `inspect-outline`. Upstream renders them through a `<use href="#dsw-icon-…">` sprite this app does not inject, so the same path data is inlined per glyph — which is what every other icon here already does. Upstream's weight split (1px `Regular` / 1.3px `Medium`, `size` as a prop with the glyph's own default) is kept in `ProductIconWeight`; see that type's docblock. |
| `src/views/RightPanel.tsx` + `.module.css` | *(no upstream counterpart)* | The app's half of the right column: the seat that reads `store/review.ts` and mounts the vendored `ReviewTab`. Upstream's column is a dock whose occupant is whatever tab the route's `dsh-resource://` address resolves to, and a review is one registered tab type among many; this app's column hosts exactly one surface, so the seat is a plain conditional over a store rather than a tab registry. The panel reports its own presence to the layout store (`layoutActions.openRightbar`), which is upstream's arrangement — whether the surface is expanded is a fact the surface owns. The two facts upstream keeps apart are kept apart here too: the *opening* is the surface's report, the *room* is the frame's (`canShow`, solved with the panel counted as open), and the panel shows only while both hold. A frame too narrow for a 300px panel therefore reports the opening and renders nothing — mounting at zero width was the earlier bug, which blamed the panel for a geometry the frame had already ruled out. |
| `vendor/ui-open-in-app/OpenTargetButton.tsx` + `.module.css` | `ui-open-in-app/src/client/OpenTargetButton.tsx` + `.module.css` (at `fcc0ad462172`) | The delivered-file open control: a 24px hairline split button whose main half opens with the named application and whose chevron half opens the application menu, with reveal as the menu's footer. Kept: the `preferred`/`revealDefault`/`hasMenu` resolution, the `data-open-target`/`data-size`/`data-state` attributes, the `-1`/`+1` chevron sizing, and the whole `OpenTargetButton.module.css` (every one of its 9 `--dsw-*` tokens resolves). Subtractions: the cordis/slot imports and the `shortcut`/`shortcutKeys` keycap (no session command catalog here) become a `labels` prop; `Menu`'s `autoFocus` is dropped, a second-pin prop the vendored pin-1 `Menu` lacks (the menu is pointer-opened from the chevron, and the vendored `Menu` still handles Escape and outside-pointerdown). `FileRouteAction.tsx` is **not** vendored: its `useFileApplications` is a cordis face over the file route, and this app's query is the same `GET /api/workspace-open` through `useHostApplications`. |
| `src/views/DeliverablesRow.tsx` | *(no upstream counterpart)* | The app's seat for the delivery cards — upstream's is `Deliverables.tsx`, which is cut because this backend has no `workspace/changes` event and no turn-tail node to seat it on. What this file owns is only the seam: it maps a message's tool calls to paths, mounts the vendored card CSS, and hands each card the vendored `OpenTargetButton`. The card markup (`cardPreview` overlay, 40px `fileIcon`, `fileBody`, hover `secondaryText`↔`previewHint` swap) is the vendored `Deliverables.module.css`, not re-derived here. |
| `src/views/useHostApplications.ts` | *(no upstream counterpart)* | The query behind the split button's menu, wrapping `GET /api/workspace-open`. Upstream injects this as `PresentedOpenController` state through cordis; here it is one hook per card, reading once per path because an association only changes by acting outside the app. |

**Deviation — the delivered-file card carries no `data-*` turn coordinates.**
Upstream addresses each file as `present.open?sessionId=&seq=&index=`, because it
replays durable `deliverables/presented` events out of the session log. This
product's card reads the message's own tool-call results instead and addresses by
`path`, exactly as its diff endpoints already do — see the `path`-vs-`(seq,
index)` deviation below, which is the same decision. A `seq` this app cannot
derive is not invented.

**Correction — the open endpoint is not workspace-bounded.** An earlier revision
of this file recorded workspace containment on `openInHost` as a deliberate
deviation. It was not a deviation; it was a mistake, and it is fixed. Upstream's
rule is a *backend* property, not a universal one: `fs-local` maps host paths
straight through, and only `fs-sandbox` refuses them — and even that backend's
scope is "workspace **and temp roots**", so a `/tmp` scratch file is inside it.
This gateway had applied the *content* endpoints' containment rule (correct for
`/api/workspace-file`, which streams bytes to a remote client) to the
*desktop-open* endpoint, which grants the caller nothing new: the file is
consumed by the user's own applications on the user's own machine. Reusing
`GatewayWorkspaceFiles.read`'s rule here is what made a delivered row for
`/tmp/inspect_head2.py` report a workspace problem it did not have. `openInHost`
and `hostApplications` now resolve an absolute path as written and use the
workspace only to resolve a relative one; `read` and `list` keep their
containment, and `GatewayWorkspaceFilesOpenTest` pins both halves.

**Deviation — `openInHost` distinguishes an unresolvable path from a failed
launcher.** `422` means no openable regular file exists at the path (removed
since the tool recorded it, or never a regular file); `500` means it exists but
the launcher would not start. The old shape answered a bare `404` for both.
Upstream draws the same line with its own `nativeUnavailable` status.

**Deviation — the host-application query is a gateway endpoint, not a client
fetch of the serving document.** Upstream's `FileRouteAction` `fetch`es the same
`present.open` URL with `action=open` to get `SessionWorkspacePathApplication[]`.
That needs a session-log address this product does not have, so the query is a
`GET` on the gateway's own `/api/workspace-open`, taking `path` — the same
addressing as the `POST` beside it. The enumeration itself is the host desktop's
(see `GatewayHostApplications`); nothing about the list is derived here.

**Fixed — `Deliverables.module.css` had been edited off its pin.** The file was
not verbatim: `.root` had been rewritten from upstream's `--dsw-static-neutral-50`
/ `-100` to two invented names (`--dsw-alias-card-fill`,
`--dsw-alias-card-fill-hover`), `.fileIcon`'s `color-mix(… --dsw-static-neutral-00
50%, transparent)` to a third (`--dsw-alias-card-tile-fill`), and both
`body[data-ds-dark-theme]` overrides were deleted. None of the three tokens is
defined anywhere in this project, so the card rendered with **no fill and no dark
variant** — the "does not belong here" look. Restored byte-for-byte from
`fcc0ad462172`; all 16 of its tokens now resolve. Every vendored `*.module.css`
was then swept for `--dsw-alias-*` names with no definition and none remain, so
this class of edit is not hiding elsewhere. This is the failure mode the
alignment rule names: an invented name looks plausible and fails silently, which
is exactly why token resolution has to be checked rather than eyeballed.

**Back-ported — `Tooltip` gained `portal` (vendored at the first pin).** The
`Tooltip` under `vendor/ui-primitives/` is byte-identical to `5dda764`, whose
header claims fixed positioning is enough to "escape ancestor overflow clipping
without a portal". That claim is false for the seat these cards need: `.file` is
`overflow: hidden` and opens a stacking context (`.fileBody` is
`position: relative; z-index: 2`), so a fixed bubble that is still a DOM
descendant of `.file` is clipped by it. Upstream's second-pin `Tooltip` says so
outright — *"an optional body portal escapes clipping containers and stacking
contexts that cap the bubble's z-index"* — and its call site passes `portal`. The
`portal` prop and its `data-portal { z-index: 1100 }` rule are back-ported here;
the rest of the second-pin `Tooltip` (its `ShortcutKeys` / `tooltip-placement` /
`useDismissOnOutsidePointer` rewrite and its `openOnClick` pinning) is **not**
taken, because the pin-1 interaction model is what every other tooltip in this
app was vendored against and re-vendoring it is a separate, wider change.

| `src/views/AppFrame.tsx` | *(forked)* | Upstream's frame CSS is kept verbatim; the component is this app's. It was two columns and became three by *calling* the vendored `computeColumns` rather than re-deriving the geometry. Two deliberate non-implementations, both visible in the file's header: the drag handles (no pointer geometry is wired) and the fullscreen presentation (no route can reach it). The grid template follows upstream's shape rather than only its numbers: three tracks always, the centre's `minmax(<floor>px, 1fr)` where the floor is `CENTER_MIN` exactly while the right track exists, and the third track a clamped *bid* up to which the grid resolves the squeeze natively. Solving the squeeze in JS made the centre absorb each resize whole and correct two frames later — the jitter upstream's comment in `AppFrame.tsx` warns about. |

**Deviation — the diff is addressed by `path`, not `(seq, index)`.** Upstream
keys a comparison by `dsh-resource://changes-review/session/<id>/<seq>` and
inside it by file index, because it aggregates per turn off a `workspace/changes`
event. This product's transcript has no such event, and its
`/api/changes.diff` already addressed one file by `path`; keeping `path` avoids
re-deriving turn membership on the server. Turn-addressed data therefore lives
in a **separate** endpoint, `/api/changes.summary?session_id=&turn=`, which is
what feeds the card's `+N -M` and its folded list. Both are described in
`openapi.yaml`. This is a deliberate divergence from upstream's addressing, not
an unfinished port.

**Deviation — the open-file control opens a whole-file preview tab, not a host open.**
Upstream's control hands the file to a desktop host (`presented` file actions),
which this browser client cannot do. This project instead opens the whole file
in its own sidebar: `RightPanel` mounts `FilePreview`, which reads
`GET /api/workspace-file?session_id=&path=` (see `openapi.yaml`). The endpoint
serves text as `{kind:"text", text}`, and refuses binary and over-1 MiB files
with a notice kind rather than content. Upstream's per-application menu and
`presented.*` dispatch remain cut.

**Deviation — the file tile uses `LinkIcon`, not upstream's `FileTypeIcon`.**
`FileTypeIcon` is not vendored: it pulls its own artwork tree, its own CSS and
the code-file classifier. The card's tile instead uses the vendored
`classifyLinkPath` + `LinkIcon`, which carry the same category vocabulary
(`code`/`image`/`document`/`folder`/`url`/`other`) at the size the card needs.
The visible difference is the glyph set, not the classification. Follow-up if
pixel parity is wanted: vendor `FileTypeIcon` + its artwork and swap the tile.

**Deviation — an unauthenticated read is retryable, not a kept `missing`.**
Upstream's Host authorizes a read with credentials the browser already carries,
so its summary policy can be `failed: 'missing'` with `retryable: () => false`:
a failed read is final. This project's gateway authorizes every API route with
the launch token the tab captured from its landing URL
(`http://127.0.0.1:<port>/?token=<hex>`), and the CLI mints a **new token on
every launch**. A tab left open across a restart therefore carries the previous
launch's token, every `/api/changes.summary` answers `401`, and upstream's
policy turned that into a kept `'missing'` — indistinguishable from "this turn
changed no files", so the card stayed absent until the tab was reloaded from
the new URL. `changes-summary.ts` therefore decodes a `401` to `'error'` and
keeps upstream's rule for everything else (a `404`/non-OK answer is still the
kept `'missing'`), and `ReviewTab` re-reads on `'error'` instead of sitting on
its loading text. `changes-diff.ts` already had this asymmetry (`failed:
'error'`, `retryable: state => state === 'error'`) and needed no change. Pinned
by `src/store/changes.test.ts`.

**Deviation — `import.meta.env.PROD` for upstream's `process.env.NODE_ENV`.**
In `vendor/store/index.ts`'s `devFreeze`. This project builds through Vite and
carries no node type definitions; Vite substitutes the constant at build time
and it is `false` under vitest, so a mutation of published state throws in tests
exactly as it does upstream. The behaviour is identical; only the spelling of
the environment probe differs.

Wiring (this app's half): `GET /api/changes.diff` reads one path's recorded
change out of the session transcript — from the mutating call's own tool result,
not from disk, so the diff reports what the session did rather than whatever the
file holds now. The turn-scoped aggregation lives in
`src/views/turnDeliverables.ts` (`collectTurnDeliverables`); a failed or
still-running call contributes nothing, because it wrote nothing.

**The chain, end to end.** `ChatView` derives which turns produced deliverables
and passes a `changesTurn` down to `MessageItem`, which mounts the vendored
`ChangedFiles` card on the turn-tail anchor. The card reads the summary through
the vendored `ChangesSummaryStore` (addressed by `(sessionId, turn)`); its
`+N -M` header and folded file list come from that one read. Hovering a row
mounts `ChangedFiles`'s own `HoverCard variant="preview"`, which shows that
file's comparison from the vendored `ChangesDiffStore`. Clicking a row (or the
header) opens a review via `store/review.ts`'s seat, and `AppFrame`'s third
column renders `RightPanel` → the vendored `ReviewTab`. The per-tab view state
(shown file, split, wrap) is the vendored `review-store.ts` untouched.

**Two app-side modules stand in for upstream plumbing, and neither invents
logic.** `src/store/changes.ts` is a `useSyncExternalStore` binding over the two
vendored stores — the reads themselves, their caching and their decode guards
are all vendored; only the React subscription is local. `src/store/review.ts`
holds the seat (which review is open) as a plain store: upstream pushes a
`dsh-resource://changes-review/session/…` address onto its dock, and with one
right-column surface there is no dock to push onto, so the address collapses
into a store. The address builder itself survives in the vendored `changes.ts`.

**Deleted in this pass:** `src/views/ProducedFiles.tsx` + `.module.css`,
`src/views/ChangesModal.tsx` + `.module.css` + `.test.tsx`, and
`src/store/changesViewer.ts`, plus the now-unreferenced
`fetchChangesSummary`/`fetchWorkspaceFileDiff` wrappers in `src/api/client.ts`
and the duplicated wire types in `src/api/types.ts` (the vendored `changes.ts`
is the single source of truth for those shapes). The modal's twelve
host-lifecycle tests were **not** dropped: they are repointed at the surface
that replaced it in `src/views/ReviewTab.test.tsx`, which drives the real
vendored stores over a stubbed `fetch` — so the decode guards that the
white-screen regression came through are inside the test's path rather than
mocked out of it.

### `vendor/ui-attachment/` — chat-history image gallery + lightbox

Real image previews for pasted-image user turns, replacing the plain
`[Image #N]` text placeholder that was the only rendering before this
package existed. From `ui-attachment/src/client/MessageImage.tsx`
(single/tile layout) and `ui-attachment/src/client/ImageLightbox.tsx`
(click-to-enlarge), read via `gh api` before porting anything.

| File here | Upstream source | Notes |
|-----------|-----------------|-------|
| `MessageImages.tsx` (`ImageGallery`) | `client/MessageImage.tsx` | The `single`/`tile` variant split is ported (one image renders large and uncropped; two or more render as a fixed square row). The click-opens-lightbox interaction is ported. `thumbnail` (upstream's third, 48px uncropped variant) is not needed here and is not ported. |
| lightbox | `client/ImageLightbox.tsx` | Not re-ported: this app already has an adapted line-for-line port of the same upstream component at `vendor/dsh-context/client/components/images.tsx`'s `AttachmentLightbox` (portal to `document.body`, blurred mask, Escape/mask/close-button dismiss, focus restored to the opener), consuming the already-vendored `.lc-att-lightbox*` classes in `vendor/dsh-context/styles/attachments.css`. `AttachmentLightbox` was exported (it was previously private to that file) and is imported directly here so both call sites share one implementation and one set of tokens instead of a duplicate copy. |

Product-scope deviations (documented, not gaps):

- **Inline base64, not a durable attachment reference.** Upstream's
  multimodal pipeline stores a normalized reference per image and loads
  bytes lazily through an `ImageLoader` (an async `(attachment) =>
  Promise<string>` the harness backend serves). This app has no such
  store: the gateway projects the same base64 `{media_type, data}` shape
  the client already submits attachments in, straight into the
  `messages[]` snapshot row (`GatewayMessagesSnapshotHandler.userEntry`)
  and the `turn.started` mirror frame (`MirrorHub.onTurnStart`). Images
  are bounded by `ImageResizer`'s existing pre-send compression
  (2000×2000px, ~3.75MB raw / 5MB base64 cap), so snapshot payload growth
  stays bounded without a lazy-load path. `ImageLoader`, its `peek`
  prefetch, and all loading/error/retry UI states are cut — the bytes are
  already in hand when the row renders, so there is no load to await or
  retry.
- **`singleFit()`'s precomputed bounding box is not ported.** Upstream
  computes a scaled box from stored width/height *before* the image
  loads, so an async `ImageLoader` fetch has a jank-free placeholder to
  grow into. This app's images arrive already inline (no async load, no
  placeholder to reserve), and the wire payload carries no width/height
  metadata at all (only `media_type`/`data`) — so sizing is plain CSS
  (`max-width`/`max-height` + `object-fit: contain` for `single`,
  `object-fit: cover` on a fixed 64px box for `tile`) instead of a ported
  layout formula. The visual outcome (never upscale past the natural
  size, cap the long edge, crop multi-image tiles to a square) is the
  same; only the mechanism (CSS vs. precomputed JS box) differs.

### `vendor/ui-subagent/` — the header subagent catalog

**Ported 2026-11-04.** Upstream `packages/client/ui-subagent/src/client/`, at
the pinned commit.

| Upstream file | Disposition |
|---|---|
| `SubagentHeaderLineage.tsx` | **rewritten** → `SubagentCatalogMenu.tsx`. The row vocabulary, the counts, the metric column and the a11y structure are upstream's; everything that assumed upstream's session model is replaced |
| `SubagentHeaderLineage.module.css` | **kept, cut** → `SubagentCatalogMenu.module.css`. Same class names; two blocks removed (below) |
| `locales.ts` | **mapped** → `src/i18n/dictionaries/subagent.ts`. Upstream ships 8 locales; this shell is zh/en only (the `stats.ts` status quo), so 6 are cut |
| `IconUsersOutline` (`ui-primitives` sprite) | **rewritten** → `IconUsersOutline.tsx` (see Deviations) |
| `src/index.ts`, `src/client/index.ts` | **cut** — cordis `apply(ctx)` plugin entry; the component is imported directly here |
| `src/client/slots.ts` | **cut** — pure cordis slot declarations; this webui has no slot plumbing |
| `SubagentReadOnlyComposer.tsx` | **cut** — a composer for a child conversation, which this product has none of |
| `src/client/sidebar-chat/*` | **cut** — `ctx.effect`/`ctx.resources.register`/`ctx.sidebarRightTabs.register` wiring for a child-session sidebar pane this product has no seat for |
| `locale/*.json` ×8, `package.json`, `tsconfig.json`, `tsdown.config.ts`, `css-modules.d.ts`, `tests/*` | **cut** — build scaffolding and locales; the tests are re-written for vitest |

#### The structural fact that drives every cut

Upstream's catalog is a **session tree**: it browses *child sessions* from a
`subagentCatalog` projection, one entry per child, recursed with
`toggleBranch` + breadcrumbs, addressable as
`dsh-resource://subagentchat/session/<child>?parent=<parent>&mode=<mode>`, and
continuable through `subagents/prompt`.

This product's subagents are **in-session `Task`/`Agent` tool calls** — the
same split the `vendor/dsh-turn-process/` section records under
**`isSubagentDelegationTool` matches `Agent`/`Task`, not upstream's
`subagent`/`subagent_*`**; that section is the authority on the delegation
rule and the turn-level count. There is no child to expand into. So:

| Upstream construct | Here |
|---|---|
| `CatalogRows` recursion, `toggleBranch`, `expandedBranches` | **cut** — every row is a leaf; the list is flat |
| Breadcrumb switcher (`.switcherRoot`/`.switcherTrigger`/`.ancestorSwitcherTrigger`/`.switcherTitle`) | **cut** — no parent/child to switch between |
| Disclosure gutter, tree left/right collapse-and-descend keys | **cut** — nothing to disclose. *List* navigation survives the flattening: `ArrowDown` on the trigger opens onto the first row, and `Home`/`End`/`ArrowUp`/`ArrowDown` walk the rows (see the keyboard note below — upstream's own binding is why the trigger is the key that matters) |
| External-task leaves, shared-task footer | **cut** — this product has no shared/external task sessions |
| `subagentCatalog` projection reads + loading/migration state machine | **replaced** — rows come from `AgentRecord[]`, this gateway's extension on `/api/session/context/detail`. There is no projection to migrate, so only two states remain: records arrived, or they have not |
| Live child activity (upstream's projection updates as a child session runs) | **re-derived** — a record opens `running` at the `Agent`/`Task` `tool_use` and the client re-reads the head on `tool.started`, so a running call is listed while it runs, not after it returns. Its `agentId` (the sidechain key) comes from the first `agent_progress` frame naming it (`ContextTimelineFold.agentStarted`; the client re-reads once when such a frame names an id its copy lacks). A background launch's `async_launched` result keeps the record running; the `<task-notification>` naming its `<tool-use-id>` settles it (`completed` → done, `failed`/`killed` → failed, totals from `<usage>`) |
| "Open in sidebar" row action | **reserved empty** (`.sidebarSpace`) — no right-side pane for a subagent conversation. The slot keeps the metric column aligned; the current-row check uses it when applicable |
| `openChild` / `refreshProjection` | **replaced** by the `onOpen(agentId)` / `onRetry` props |
| `@position-try` blocks + `.menu`'s CSS anchor positioning | **cut** — the menu portals through React and positions itself; the surface's own look (6px padding, 360px card capped to the viewport, 560px height cap, prominent elevation + hairline, l2 scrollbar thumbs) is kept |

**Kept verbatim in behaviour**: the 500ms hover tooltip; the 150ms hover-open
dwell and 120ms hover-close grace; the click-to-pin rule (a click on an
already-pinned menu dismisses, a hover-opened one pins); the click's focus
hand-off into the menu and `changeOpen`'s `restoreFocus` on dismissal;
outside-pointer and Escape dismissal; the trigger's `aria-haspopup="dialog"`/`aria-expanded`/
`aria-describedby` wiring with the running count as the accessible
description; the running-indicator slot; the two-line metric column
(tokens over duration, with the exact duration on the cell's `title`); the
current-row check; and the label formatters (`formatTokens`'s one-decimal-
under-100 rule, `formatDuration`'s month/year branches, `tokenTotal`'s
four-bucket sum).

**Where the trigger seats**: the chat header's actions band
(`ConversationRoot`'s `headerActions` → `.headerActions`), the position
upstream gives it — after the title cluster, facing the background-task
control. The count hides under the container query upstream declares
(`@container (max-width: 460px)`), collapsing the trigger to a 28px icon.

#### Deviations

1. **`IconUsersOutline.tsx` is new.** Upstream resolves the glyph through a
   `ui-theme` document `<symbol>` sprite (`productIcon('users-outline',
   'regular')` → `<use href="#dsw-icon-users-outline-regular">`). The vendored
   `ui-primitives` here carries hand-written inline-`<svg>` icons and no
   sprite, so porting the catalog for one glyph would mean porting the whole
   artwork pipeline. The paths are copied from that sprite's symbol and drawn
   inline in the local convention. Recorded in-file.
2. **Six locales cut.** Upstream ships `en`/`zh-Hans`/`zh-Hant`/`ja`/`ko`/`ru`/
   `fr`/`de`; this shell is zh/en (`stats.ts` precedent). The key domain is
   `SubagentKey`, typed off the zh dictionary so the two can never drift.
3. **`readonly.*` composer keys not carried over.** They belong to the cut
   `SubagentReadOnlyComposer`. Recorded in the dictionary's header comment.
4. **The `--dsh-frame-overlay-top` reference was removed with the block that
   used it.** It is a desktop-shell token (`ui-layout/AppFrame.module.css`,
   darwin/windows titlebars only) that this webui never defines; it appeared
   solely inside the cut `@position-try` block, so nothing consumes it.
5. **Token audit.** Every `--dsw-*` name the vendored stylesheet consumes
   resolves in `vendor/theme/styles/` (`design-platform.css` for the aliases,
   `base.css` for the radii, `gradient-shadow-text.css` for
   `--dsw-elevation-prominent`). `--dsh-scrollbar-thumb{,-hover}`,
   `--dsh-scrollbar-width` and `--dsh-scrollbar-track-margin` are the shared
   scrollbar sheet's rebind points (the same pattern
   `dsh-composer-menu/ComposerMenu.module.css` uses). `--branch-anchor-y` and
   `--dsw-elevation-stroke-color` are defined by the file itself.

#### Keyboard reach, and an upstream bug worth stating

Upstream declares list navigation twice over: `focusAt`/`navigate` at
`SubagentHeaderLineage.tsx:673-699`, bound once as `onKeyDown={navigate}` on the
**wrapper** (`:705`), and an `ArrowDown` handler on the trigger itself (`:750-754`)
that opens the menu and focuses row 0.

Only the trigger handler is reachable. Upstream portals the menu to the body
(`createPortal(...)`, `:772`), so the menu sits **outside** the wrapper — a key
pressed inside the menu never bubbles to the wrapper's handler, and `navigate`
only ever runs for events originating on the trigger. Measured directly: a
keydown inside the portalled menu fires a listener on the wrapper **0** times, a
keydown on the trigger fires it **1** time.

So this port reproduces upstream's *code* key for key (`focusAt`, `navigate`
with its `closest('[role="tree"]')` guard, `Home`/`End`/`ArrowDown`/`ArrowUp`,
the trigger's `ArrowDown`, the click's `queueMicrotask(menuRef.focus())`,
`changeOpen`'s `restoreFocus`) without inventing the menu-level handler upstream
does not have — adding one would silently diverge. What actually works here, as
upstream: `ArrowDown` on the trigger opens onto the first row, after which the
rows are ordinary tab stops. What does not, in upstream *or* here: arrows pressed
once focus is already on a row. Recorded rather than patched, because a fix
belongs upstream (bind `navigate` on the menu surface, or stop portalling) and
guessing at it here would be the kind of divergence this file exists to prevent.

#### The relay to the transcript

The catalog lists every subagent a session launched, but only the ones whose
launching call is currently rendered have a row to expand, and the row owns
its own expansion state. `src/store/subagentFocus.ts` is the one-shot,
session-scoped address between them: the catalog publishes `open(sessionId,
agentId)`; the addressed `SubagentRow` claims it (destructively, guarded by
the id) and opens both its body and its transcript. A request for an agent
whose row is not rendered simply expires. A session switch drops a request
addressed elsewhere, so an id that recurs in another session cannot expand an
unrelated row.

#### The live activity line (`SubagentRow`)

The catalog indexes subagents; the **row** in the transcript is where a running
one is watched. Its live region is fed by the gateway's `tool.progress` frames,
keyed by the launching tool-use id. Three contract points, all of them places a
plausible-looking implementation goes wrong:

1. **One line per activity, de-duplicated at the store.** The producer re-sends
   the current activity as the child works, so the same line arrives on more
   than one frame. `src/store/conversations.ts` drops a frame whose text equals
   the line already on screen — the same rule the TUI applies through
   `AgentProgressPresenter.agentActivity`'s observed-id set. A *repeat after a
   different line* is kept (the child really did return to it); only the
   redundant re-send is collapsed. A frame carrying neither `content` nor
   `message` stores nothing, rather than a blank line.
2. **The line renders as itself.** It is not a file: no gutter label and no line
   numbers. Rendering it through the shared `ReadBlock` put the agent id and a
   line number in front of every activity (`a13b3868 复制 1 Copy(...)`), when the
   agent id is the *row's* identity and one activity is not a numbered document.
   The `.progressBlock` card style is still used for the **settled result**,
   which genuinely is a body of output.
3. **`content` is the child's activity, not its transcript.** What the subagent
   produced in full lives in its sidechain, which the row loads separately via
   the transcript endpoint. The frame carries one line on purpose.

#### Header switching, continuation & background shells

Picking a subagent from `SubagentCatalogMenu` now switches the conversation
column into `SubagentChatView` with a parent/child breadcrumb in
`ConversationRoot` (`Parent / Subagent`) and a bottom `InputBar` wired to
`POST /api/sessions/{id}/agents/{agentId}/prompt` (queuing onto a running
`LocalAgentTask` or resuming via `AgentContinuationService`) and
`POST /api/sessions/{id}/agents/{agentId}/stop`. Live runs serve
`LocalAgentTask.displayTranscript()` through `GET /api/sessions/{id}/agents/{agentId}/transcript`
with a `running` flag for polling.

Background shells (`TaskType.LOCAL_BASH` in `TaskRegistry`) sit beside the
subagent catalog in the same header band (`ShellCatalogMenu`, reusing
`SubagentCatalogMenu.module.css`) and switch into `ShellDetailView` (backed by
`GET /api/shells`, `GET /api/shells/{id}`, `POST /api/shells/{id}/stop`, and
vendored `TerminalBlock`).

### `SessionCollaborationControl` — the per-session IM seat (2026-11-30)

`src/views/SessionCollaborationControl.tsx` is an **app-layer extension with no
upstream counterpart** — dsh has no IM collaboration surface, so there is
nothing to vendor and no upstream file to subtract from. It renders into
`ConversationRoot`'s `headerActions` (upstream's
`conversation.session.header.actions` slot) as a `Pill` + vendored `Switch`
pair, and is the second half of a deliberate move: the same attach/detach
action previously existed only in `SettingsPanel` → 外部协作, where choosing a
target meant picking a session out of a list keyed by pid.

Two things drove the move, both backend facts rather than styling preferences:

- **A headless session the Web UI opened is now its own target.** Each opened
  headless session publishes its own Session Link endpoint and registers a
  per-session discovery record (`<pid>-<sessionId>.json`), so the collaboration
  list shows it beside the TUIs instead of omitting it. See
  `docs/session-host-im.md`.
- **A target is an endpoint, not a process.** Because one gateway process now
  hosts several endpoints, a pid no longer identifies a target: the client keys
  busy flags and loaded logs by `ccTargetKey(pid, sessionId)`
  (`src/store/ccConnect.ts`) and sends `session_id` on
  `GET /api/cc-connect/logs` (openapi.yaml). The Settings panel keeps the same
  controls for cross-process management; the header seat is the in-context one.

The control hides itself entirely (rather than disabling) when this session is
not a published target or collaboration is unconfigured — a switch that cannot
be turned on is noise in a header. Styling is local
(`SessionCollaborationControl.module.css`), consuming only tokens that exist in
`vendor/theme/styles/design-platform.css`.

## Local modifications

Keep this list complete; each entry needs a reason.

1. `vendor/ui-primitives/index.ts` — the `FishLogo` and `BrandWordmark`
   exports were **removed**, along with `FishLogo.tsx` and
   `BrandWordmark.tsx` themselves (2026-09-20). Both were upstream *brand*
   assets — the DeepSeek whale mark and the `deepseek` + `HARNESS` wordmark —
   not reusable primitives, and this product ships its own brand. Vendoring
   another project's brand art it can never render was the mistake; they had
   sat unused since the initial pass. The brand row now renders
   `src/views/brand/*` (see the "sidebar brand row" section above). Only the
   `HARNESS` badge geometry survives, copied verbatim into
   `PocoWordmark.tsx` and recorded there.
2. `webui/src/global.css` — `body { --dsw-alias-separator-primary:
   var(--dsw-alias-label-caption); }` shims a token that is **dangling
   upstream itself** (`StatsPills.module.css` consumes it but the whole
   upstream tree never defines it — verified at the pinned commit). Local
   convention: separator accents reuse the label-caption token. Delete
   this shim once upstream defines the token.
3. Vendored files must not be edited in place except through a recorded
   entry here. Prefer adapting at the app layer (extra `className`,
   wrapper) over patching vendored code.
4. `vendor/dsh-context/**` — every file that departs from upstream carries a
   `claude-code-java` note at the change; the per-file table in the
   `vendor/dsh-context/` section above is the ledger. Refresh from
   `https://raw.githubusercontent.com/bowenliang123/dsh-context/<commit>/src/<path>`
   (a different upstream from the deepseek-harness pin above).
5. `vendor/theme/styles/design-platform.css` and `vendor/ui-primitives/` —
   partially refreshed from `ce7073d` (three alias tokens; `TextShimmer`)
   ahead of a full pin bump, for the running-turn indicator. See the
   `vendor/dsh-running-status/` section. A full bump to `ce7073d` subsumes
   this entry.

## Refresh procedure

```bash
# Re-fetch one file at the pinned commit (never track master blindly):
curl -sfL "https://raw.githubusercontent.com/deepseek-ai/deepseek-harness/<commit>/<upstream-path>" -o <local-path>
# Then re-apply any local modifications recorded above and re-run:
#   cd webui && pnpm build && pnpm test
```

Bump the pinned commit only as a deliberate step: update this file, re-copy
the trees, re-apply the recorded modifications, and visually diff the
rendered UI against the previous build.
