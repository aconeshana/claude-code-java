# Slash menu

Typing `/` at the start of the prompt opens the command menu. Typing narrows it, Tab fills the highlighted command into the prompt, Enter on a command runs it, Escape closes the menu, and a query that matches nothing shows a one-row notice instead of an empty box. Mid-input, a `/command` completes as dim ghost text that Tab accepts in place.

## Sub-features

- `menu-open` — a leading `/` opens the dropdown listing available commands with descriptions.
- `menu-filter` — further typed characters narrow the list to matching commands.
- `menu-tab` — Tab fills the highlighted command (with a trailing space) into the prompt without running it.
- `menu-enter` — Enter with the menu open runs the highlighted command.
- `menu-escape` — Escape closes the menu and leaves the typed text in place.
- `menu-empty` — a query with no matches shows `No commands match "<query>"` as a dim one-row notice.
- `ghost-inline` — `/command` typed after other text shows dim ghost completion, and Tab splices it in.

## How to get to it (user POV)

- Type `/` as the first character of an empty prompt.
- Keep typing after the `/` to filter.
- Press Tab to complete, Enter to run the highlighted row, Escape to dismiss.
- Type text, then ` /` and a command name, to see the inline ghost.

## Driving it with tui_drive.py

Preconditions:

- `doctor.py` passes for `$RUN`.
- The TUI starts at an empty `❯` prompt (no turn in flight).
- The workspace has at least one file so `@`-file and command suggestions both have a source; a bare directory is fine.

- **Open the menu.** Send `{"send": "/"}` after the prompt is empty. Run `tui_drive.py --steps` with a steps file containing `{"wait": {"prompt": "/", "timeout": 15}}`, `{"dump": "menu-open.txt"}`, and `{"screenshot": "menu-open.png"}`. The screen shows a list of commands under the prompt.

- **Filter.** Send `{"send": "res"}` and wait for a line containing `resume`. Dump `menu-filter.txt`. Only rows matching `res` remain.

- **Tab completion.** Send `{"key": "tab"}` and wait for the prompt line to read `/resume `. Dump `menu-tab.txt`. The prompt now holds the filled command and no turn has started.

- **Run a command.** With `/cost`-style commands, clear the prompt (`{"key": "backspace", "repeat": n}`), type `/cost`, press Enter, and wait for the word `Total cost`. Dump `menu-run.txt`. The menu closes and the command's output is appended to the transcript.

- **Escape.** Open the menu, press `{"key": "escape"}`, and wait for the command list to disappear from the screen while `❯ /` stays in the prompt.

- **No-match notice.** Clear the prompt, type `/zzz` (a token that cannot match), and wait for `No commands match "/zzz"`. Dump `menu-empty.txt` and capture `{"screenshot": "menu-empty.png"}`.

- **Inline ghost.** Type `hello ` then `/res`, wait for the dim ghost, press Tab, and wait for the prompt to hold the completed command. Dump `menu-ghost.txt`. The earlier text `hello ` must survive the splice.

- **Proof.** Keep `menu-open.txt`, `menu-open.png`, `menu-filter.txt`, `menu-tab.txt`, `menu-empty.txt`, `menu-empty.png`, and `menu-ghost.txt` in `$RUN/evidence`. The wire does not change for menu-only steps: a request file appearing before Enter is a failure, not proof.

## Gotchas

- While the dropdown is open, Up/Down move the highlight and Escape hides the menu; those keys do not reach the editor. A recipe that types text and immediately presses Escape proves the dismissal, not the editor behavior.
- Tab on an empty prompt is not the same as Tab with the menu open: with no suggestions, Tab may be consumed by an empty-dropdown path and leave the prompt unchanged. Assert the prompt line, not just "no crash".
- The empty-result notice needs at least two characters after `/`. A single unmatched character leaves the menu in its prior state rather than showing the notice.
- A row whose primary text starts with `* ` is a skill, not a command. Its `* ` prefix is not part of the value that gets filled.
- The notice row is not a selectable suggestion: `isVisible` is false for it, so Tab there does nothing.
- If a skill or MCP server is slow to register, the menu can open with fewer rows on the first frame. Wait for a row you expect, not for the list to stop changing.
