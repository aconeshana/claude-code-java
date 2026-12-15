# The web turn reaches the TUI

A user sends a prompt from the Web UI. That turn belongs to the same project the TUI serves, so the TUI's `/resume` picker lists it with the prompt as its title, and resuming it shows the same exchange. This is the cross-surface promise: the two surfaces are views of one conversation history, not separate products.

## Sub-features

- `web-send` — a prompt typed in the Web UI composer is answered and rendered in the conversation view.
- `web-persist` — the exchange is written to the shared config's transcript for the workspace.
- `tui-sees` — the TUI `/resume` picker lists that session in the same project.
- `tui-resumes` — resuming it in the TUI shows the same user prompt and the same assistant text.

## How to get to it (user POV)

- Open the gateway URL printed by `poco web` in a browser, choose the run workspace, type a prompt, press the send button (or Enter).
- In the TUI, type `/resume`, find the session whose title is that prompt, press Enter.

## Driving it with tui_drive.py and web_drive.py

Preconditions:

- `doctor.py` passes for `$RUN` with `--web --web-config "$RUN/config"`.
- The TUI and the Web daemon use the same `CLAUDE_CONFIG_DIR` (`$RUN/config`, so `WEB_CONFIG="$RUN/config"` when starting the gateway) and open the same workspace. Different config homes is the one way to make this recipe "fail" without a real bug.
- The fake model answers both surfaces. A read-only tool script (`echo`) keeps the web turn free of an approval card.

- **Send from the web.** With Chrome started against the gateway URL, wait for `[contenteditable][aria-label="消息输入框"]`, then:

  ```bash
  H=.claude/skills/verify-poco/helpers/web_drive.py
  python3 $H --state "$RUN/web.json" type \
    --selector '[contenteditable][aria-label="消息输入框"]' --text "web-to-tui probe"
  python3 $H --state "$RUN/web.json" key --key Enter
  python3 $H --state "$RUN/web.json" wait --text "FAKE_MODEL_TOOL_DONE" --timeout 60
  python3 $H --state "$RUN/web.json" screenshot --path "$RUN/evidence/web-send.png"
  python3 $H --state "$RUN/web.json" text --selector '[data-chat-flow-kind]' > "$RUN/evidence/web-send.txt"
  ```

  `web-send.txt` contains the user prompt, the tool-call summary (`1 次工具调用`), and the assistant answer.

- **Prove persistence.** Run `grep -l "web-to-tui probe" -r "$RUN/config/projects"`; exactly one transcript matches. Its basename is the session id the web sidebar shows in short form. Copy it to `$RUN/evidence/web-session.jsonl` before cleanup.

- **Find it in the TUI.** Start the TUI against `$RUN/config` and `$RUN/workspace` with these steps, then dump `tui-resume-list.txt`:

  ```json
  [
    {"wait": {"prompt_empty": true, "timeout": 60}},
    {"send": "/resume"},
    {"sleep": 0.5},
    {"key": "enter"},
    {"wait": {"text": "Resume Session", "timeout": 20}},
    {"wait": {"text": "web-to-tui probe", "timeout": 20}},
    {"dump": "tui-resume-list.txt"},
    {"screenshot": "tui-resume-list.png"}
  ]
  ```

  The web session is the newest row, highlighted with `❯`, titled `web-to-tui probe`.

- **Resume it.** Append `{"key": "enter"}`, `{"wait": {"text": "FAKE_MODEL_TOOL_DONE", "timeout": 30}}`, `{"dump": "tui-resumed.txt"}`, and `{"screenshot": "tui-resumed.png"}`. The screen shows `[Resumed session <id> — N messages loaded]`, the prompt, the settled tool row, and the answer.

- **Proof.** `web-send.png`, `web-send.txt`, `web-session.jsonl`, `tui-resume-list.txt`, `tui-resume-list.png`, `tui-resumed.txt`, `tui-resumed.png`. Never screenshot the address bar into evidence without redacting the token.

## Gotchas

- The web turn creates its session under the daemon's config home. If the daemon and the TUI disagree on `CLAUDE_CONFIG_DIR`, the TUI picker is empty and the recipe failed for the right reason — say so and fix the setup, do not add a workaround.
- The picker titles a session from its first prompt. A turn that was answered but produced no stored first prompt shows a blank or generic title; match on the transcript file instead of the title in that case.
- The send button's accessible name flips from `发送` to `停止` while the turn runs. Clicking by label mid-turn stops it.
- A fresh browser profile must open the full launch URL (with `?token=`); navigating to the bare origin drops the credential and the page shows no composer.
- The conversation view is virtualized. The text of a long turn may not all be in the DOM at once; assert on a short distinctive string.
- The composer accepts input only when focused. `web_drive.py type` focuses first; simulated keystrokes without focus send the characters nowhere.
- Sessions the TUI created earlier in the same config also appear in the web sidebar under the workspace. That is the reverse direction of this promise, and a quick sanity check that the two surfaces share a config.
