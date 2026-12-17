# poco verification map

This directory is the maintained source for verifying the user-facing behavior of poco. Read the index before driving the app, then use the matching feature file as the recipe. [`../SKILL.md`](../SKILL.md) owns launching, doctor, evidence, and cleanup; this map owns what to drive and what counts as proof.

## Baseline preconditions

- One run directory per run: `RUN=/tmp/poco-verify-$RUN_ID`, created and laid out as `SKILL.md` describes.
- The app is the copied `$RUN/poco.jar`, never a jar rebuilt in place while a JVM runs from it.
- The model endpoint is the loopback fake server; no recipe spends real tokens.
- `$RUN/config` is the TUI `CLAUDE_CONFIG_DIR`; `$RUN/web-config` is the Web gateway's. A cross-surface recipe starts the gateway with `CLAUDE_CONFIG_DIR="$RUN/config"` so both surfaces share one history.
- `$RUN/workspace` is the scratch project both surfaces open.
- Run `python3 .claude/skills/verify-poco/helpers/doctor.py --run-dir "$RUN" --base-url "$BASE_URL"` (add `--web --web-config <gateway config>` for web recipes) and require every check to pass before driving.
- Never drive an instance this run did not start.

## Driving conventions

- Start every recipe from the baseline state unless its preconditions say otherwise.
- Prefer rendered text and ARIA labels over CSS-module classes and DOM position.
- Treat every command and every quoted UI string as literal. `send` types exactly the bytes given.
- Wait on a rendered observable (`{"wait": {"text": ...}}`, `--text`, `--selector`), never on a fixed sleep.
- Run TUI actions through `helpers/tui_drive.py --steps <file>`; run web actions through `helpers/web_drive.py`.
- Dump every screen or screenshot the recipe names into `$RUN/evidence`.
- The fake model's scripted tool turn answers the same way on every run, so a recipe that expects a tool call must be run against a fake server started with `--tool-name`.

## Proof and skip reporting

- Capture the user action and the resulting state, not only the final screen.
- TUI proof is both PNG screenshots (`{"screenshot": ...}`) and text screen dumps (`{"dump": ...}`) showing the typed prompt, key interactive states, and resulting turn; web proof is PNG screenshots (`web_drive.py screenshot`) plus text dumps of the asserted region. Visually inspect the PNGs and include them in the report.
- Cross-check the wire: `$RUN/requests/request-NN.json` shows the prompt in `messages` and the tool catalogue in `tools`.
- Cross-check disk where the feature persists: the transcript under `$RUN/config/projects/<slug>/*.jsonl`.
- Record the feature ID and the entry point used with every artifact.
- Report an unreachable path with the attempted step and the unmet precondition. Do not report a skipped entry point as verified through a different path.
- Never weaken a journey to make it pass. A failing recipe is reported as failing, with the screen or request that shows it.
- Never paste the gateway URL: it carries the launch token. Describe the surface, not the credential.

## Feature entry contract

Each feature file starts with an H1 title and one paragraph describing the user-visible behavior. It then uses exactly four H2 sections in this order.

1. `Sub-features` lists short IDs with one line for each behavior.
2. `How to get to it (user POV)` lists every user entry point.
3. `Driving it with <harness>` starts with `Preconditions:` and uses labeled bullets that pair each user action with an exact command and an observable result.
4. `Gotchas` lists traps that can waste or invalidate a verification run.

Keep implementation details out of the map. Name only user paths, stable handles, required state, commands, and observable proof.

## Features

- [Conversation turn with a tool call](./conversation-turn.md) — ask for something that runs a tool, approve the permission prompt, and read the answer back.
- [Slash menu](./slash-menu.md) — open the menu, filter it, accept a command with Tab, and see the no-match notice.
- [Resume and rewind](./resume-rewind.md) — resume a saved session from the command line and from inside the TUI, then rewind to an earlier message.
- [The web turn reaches the TUI](./web-to-tui.md) — send from the Web UI, then find and resume that same session in the TUI.
- [Web composer controls](./web-composer.md) — switch model, reasoning effort, and permission mode from the composer chips.
- [Goal and stop hooks](./goal-and-stop-hooks.md) — set `/goal` stopping conditions, run `Stop` and `SubagentStop` hooks, and capture bounded loop evidence across TUI and Web UI.
