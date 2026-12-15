# Resume and rewind

A saved conversation can be picked up again: from the command line with `--resume`, from inside the TUI with `/resume`, or rewound to an earlier user message with `/rewind`. The visible promise is the same in all three: the conversation comes back with its transcript and you can continue from it.

## Sub-features

- `resume-flag` — `--resume` reopens a named session by id and shows its prior turns.
- `resume-picker-flag` — `--resume` with no id opens the startup picker.
- `resume-command` — `/resume` opens the in-TUI picker and Enter resumes the highlighted session.
- `rewind-picker` — `/rewind` opens the message selector over the current conversation.
- `rewind-restore` — confirming a rewind truncates the conversation at the chosen message on screen and on disk; the picker states plainly that files edited outside the app are not restored.

## How to get to it (user POV)

- Start the TUI with `--resume <session-id>`; the transcript is shown immediately.
- Start the TUI with `--resume` and choose a row in the startup picker.
- Inside the TUI, type `/resume`, choose a row, press Enter.
- Inside the TUI, type `/rewind` and choose a message, then confirm.

## Driving it with tui_drive.py

Preconditions:

- `doctor.py` passes for `$RUN`.
- A conversation already exists on disk under `$RUN/config/projects/<workspace-slug>/` (run the conversation-turn recipe once against the same `$RUN/config` and `$RUN/workspace`).
- You know the session id: it is the transcript file's basename without `.jsonl`.

- **Resume by id.** Set the steps file's `args` to `["--strict-mcp-config", "--resume", "<session-id>"]`, start the TUI, wait for a string from the earlier turn (for example `FAKE_MODEL_TOOL_DONE`), dump `resume-by-id.txt`, and capture `{"screenshot": "resume-by-id.png"}`. The screen shows `[Resumed session <id> — N messages loaded]` and the prior transcript at the prompt, before any new input.

- **Resume picker.** Put `["--resume"]` in `args`, wait for `Resume Session`, dump `resume-picker.txt`, and capture `{"screenshot": "resume-picker.png"}`. The prior session is a row; press Enter to accept it and wait for its prior text to appear.

- **`/resume`.** In a fresh TUI (no `--resume`), send `/resume`, press Enter, wait for `Resume Session`, and wait for the prior session's first prompt as a row (the newest session is highlighted with `❯`). Press Enter and wait for the prior transcript text. Dump `resume-command.txt`.

- **`/rewind`.** In a resumed conversation with at least two user messages, type `/rewind`, press Enter, wait for `Rewind`, choose the earlier message, press Enter, and wait for the confirmation screen. Dump `rewind-confirm.txt`. Confirm; the transcript now ends at that message.

- **Prove the side effect.** Before cleanup, copy the transcript `.jsonl` from `$RUN/config/projects/` into `$RUN/evidence/rewind-after.jsonl` and confirm it no longer contains the truncated turns.

- **Proof.** Keep `resume-by-id.txt`, `resume-by-id.png`, `resume-picker.txt`, `resume-picker.png`, `resume-command.txt`, `rewind-confirm.txt`, and the transcript copies.

## Gotchas

- `--resume` takes an optional value. `--resume` alone means "open the picker"; `--resume <id>` means "open that id". A recipe that passes a stray next token will be read as the id.
- The picker is full-screen and covers the transcript. Dumping after Enter but before it closes captures the picker, not the resumed conversation; wait for transcript text instead.
- `--resume` only sees sessions under the same `CLAUDE_CONFIG_DIR`. Pointing the second run at a different config directory truthfully finds nothing.
- A session can only be resumed from the project it belongs to. Launching in a different workspace and resuming it is expected to be refused; record the refusal rather than working around it.
- Rewind restores messages and, where snapshotted, file contents. It explicitly does not restore files changed outside the app. The confirmation screen says so; quote it rather than claiming a full file restore.
- If the prior conversation had a tool call, the resumed screen shows the settled tool row, not a permission prompt. Do not wait for a prompt that will not come.
