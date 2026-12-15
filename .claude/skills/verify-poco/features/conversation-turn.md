# Conversation turn with a tool call

A user asks the assistant to do something that needs a tool. The TUI shows the tool call, asks for permission, and — after approval — renders the answer the model produced from the tool result. This is the core loop: prompt in, tool call out, approval, result, answer back.

## Sub-features

- `turn-text` — a plain prompt is answered as a text turn.
- `turn-tool` — a prompt whose scripted answer is a `tool_use` renders the tool call with its input.
- `turn-readonly` — a read-only Bash command (`echo`, `ls`, `cat`, …) runs without a permission prompt.
- `turn-approve` — a mutating command asks `Do you want to proceed?` with `1. Yes` preselected; Enter approves and the tool runs.
- `turn-deny` — Escape at the permission prompt denies the tool and the turn reports it.
- `turn-followup` — the request carrying the `tool_result` is answered by `--done-text`, and that text is rendered.

## How to get to it (user POV)

- Launch the TUI in the run workspace and type a prompt at the `❯` prompt.
- Press Enter to submit; the turn begins immediately.
- For a command that changes something, approve with Enter at `Do you want to proceed?` (option `1. Yes` is preselected), or deny with Escape.

## Driving it with tui_drive.py

Preconditions:

- `doctor.py` passes for `$RUN` with `--base-url "$BASE_URL"`.
- The fake model was started with `--tool-name Bash` and a `--tool-input` command; a text-only fake cannot drive the tool sub-features. The permission sub-features need a mutating command: `--tool-input '{"command":"touch POCO_WRITE_PROBE.txt"}'`.
- `$RUN/workspace` exists and `$RUN/config/.claude.json` marks it trusted (`tui_drive.py --prepare` writes that file).

- **Ask for a write.** Against the `touch` fake, write `$RUN/steps-turn.json` with these steps:

  ```json
  [
    {"wait": {"prompt_empty": true, "timeout": 60}},
    {"send": "make the probe file"},
    {"key": "enter"},
    {"wait": {"text": "Do you want to proceed?", "timeout": 60}},
    {"dump": "turn-permission.txt"},
    {"screenshot": "turn-permission.png"},
    {"key": "enter"},
    {"wait": {"text": "FAKE_MODEL_TOOL_DONE", "timeout": 60}},
    {"dump": "turn-done.txt"},
    {"screenshot": "turn-done.png"}
  ]
  ```

  Run `python3 .claude/skills/verify-poco/helpers/tui_drive.py --steps "$RUN/steps-turn.json"`. `turn-permission.txt` shows `touch POCO_WRITE_PROBE.txt`, `Do you want to proceed?`, and the three numbered options; `turn-done.txt` shows `Ran 1 shell command` and `FAKE_MODEL_TOOL_DONE`.

- **Prove the tool actually ran.** `$RUN/workspace/POCO_WRITE_PROBE.txt` now exists. Run `ls "$RUN/requests"` and read the last `request-NN.json`: its `messages` end with the assistant `tool_use` and a user `tool_result` for the same id. The presence of `tool_result` is what makes the answer turn a follow-up rather than the first tool turn.

- **Read-only command.** Against a second fake started with `--tool-input '{"command":"echo POCO_PROBE"}'`, run the same steps without the `Do you want to proceed?` wait and its approval key. The screen goes straight from the prompt to `POCO_PROBE` and `FAKE_MODEL_TOOL_DONE`; dump `turn-readonly-done.txt`.

- **Deny instead.** Repeat the write recipe with `{"key": "escape"}` where the approval step is. The screen must show that the tool was not run, and `$RUN/workspace/POCO_WRITE_PROBE.txt` must not exist. Dump `turn-denied.txt`.

- **Text-only turn.** Start a fake model without `--tool-name`, update `env.ANTHROPIC_BASE_URL`, and run a steps file that waits for `FAKE_MODEL_TURN_OK`. This proves the plain path is not gated on the permission prompt.

- **Proof.** Keep `turn-permission.txt`, `turn-permission.png`, `turn-done.txt`, `turn-done.png`, `turn-readonly-done.txt`, and the request JSONs in `$RUN/evidence` (copy each fake's `--requests-dir` there before cleanup).

## Gotchas

- Read-only Bash commands never prompt. A recipe that scripts `echo` and waits for `Do you want to proceed?` times out on correct behavior; script `touch` for the permission path.
- The fake model's tool turn answers *every* request that lacks a `tool_result` with the same `tool_use`. If the app retries, the screen shows the tool call again instead of answering — check the request count before calling it a failure.
- Each fake model scripts one command. Use one fake per command, each with its own `--requests-dir`, and point the steps file at the matching `ANTHROPIC_BASE_URL`.
- The option list depends on the tool and the target. A Bash write in the workspace offers `1. Yes`, `2. Yes, and always allow access to <dir>/ from this project`, `3. No`; Enter still picks `1. Yes`.
- Approving option 2 persists a rule into the run config. Later runs against the same `$RUN/config` then skip the prompt; use a fresh config for each permission recipe.
- Do not wait for a fixed sleep after Enter; wait for the target string. Rendering is progressive and a dump taken too early shows a partial turn.
- The prompt must be typed with `send` (literal bytes). Bracketed paste changes how the app folds long text and is not how a user types a short prompt.
- A denial is a legitimate outcome to record; do not quietly re-run with approval and report only the passing path.
