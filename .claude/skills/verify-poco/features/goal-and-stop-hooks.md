# Goal and stop hooks

A user sets an active session goal with `/goal` or configures `Stop` and `SubagentStop` hooks in `settings.json` so a turn keeps working until its exit condition is satisfied, or stops cleanly when the condition is met, impossible, or capped. Both the TUI and Web UI expose `/goal`, while `Stop` and `SubagentStop` hooks observe the turn-ending state and either allow termination or feed blocking instructions back into the conversation.

## Sub-features

- `goal-set-and-achieve` — `/goal <condition>` registers an active goal, evaluates the transcript at turn end, blocks while unmet, and reports completion when satisfied.
- `goal-dialog-and-clear` — `/goal` with no arguments opens the status dialog (or reports the latest completed goal), and `/goal clear` removes an active goal.
- `stop-hook-command` — a `Stop` command hook receives the turn JSON on stdin (`stop_hook_active`, `last_assistant_message`, `background_tasks`) and either allows turn end (`exit 0`) or blocks with feedback (`exit 2` or JSON `decision: "block"`).
- `stop-hook-context` — a `Stop` hook returning structured `hookSpecificOutput.additionalContext` delivers follow-up feedback, while plain `exit 0` stdout stays out of conversation history.
- `subagent-stop-hook` — `SubagentStop` prompt and agent hooks evaluate subagent completion without triggering recursive hook loops.
- `bounded-loop-capture` — non-terminating or multi-iteration Stop/Goal loops are observed deterministically through hook side-effect files (`wait.file`) and live PTY screenshots before interrupting with `ctrl-c`.

## How to get to it (user POV)

- In the TUI, type `/goal <condition>` and press Enter to set a stopping condition, then send a task prompt; type `/goal` to inspect progress or `/goal clear` to cancel.
- In the Web UI, type `/goal <condition>` or `/goal clear` in `[contenteditable][aria-label="消息输入框"]` and press Enter.
- For `Stop` or `SubagentStop` hooks, declare `"hooks": {"Stop": [...], "SubagentStop": [...]}` in the run's isolated `settings.json` before launching the TUI or Web gateway.

## Driving it with tui_drive.py and web_drive.py

Preconditions:

- An LLM endpoint (`$LLM_BASE_URL`, `$LLM_API_KEY`, `$LLM_MODEL`, `$LLM_PROTOCOL`) is reachable and injected into `$RUN/config` (and `$WEB_CONFIG` for web runs) via `helpers/llm_config.py` or top-level `"llm"` and `"settings"` in `steps.json`.
- `doctor.py` passes for `$RUN` with `--base-url "$LLM_BASE_URL"` (add `--web --web-config "$WEB_CONFIG"` for web runs).

- **Drive a `/goal` lifecycle in the TUI.** Write `$RUN/steps-goal.json` with injected `"llm"` coordinates and steps that set a goal, run a turn, and inspect `/goal`:

  ```json
  {
    "jar": "$RUN/poco.jar",
    "workspace": "$RUN/workspace",
    "config": "$RUN/config",
    "evidence": "$RUN/evidence",
    "args": ["--strict-mcp-config"],
    "llm": {
      "base_url": "$LLM_BASE_URL",
      "api_key": "$LLM_API_KEY",
      "model": "$LLM_MODEL",
      "protocol": "anthropic"
    },
    "steps": [
      {"wait": {"prompt_empty": true, "timeout": 30}},
      {"send": "/goal Reply with GOAL_DONE"},
      {"key": "enter"},
      {"wait": {"text": "Goal set", "timeout": 20}},
      {"screenshot": "goal-set.png"},
      {"send": "Complete the goal now"},
      {"key": "enter"},
      {"wait": {"text": "GOAL_DONE", "timeout": 30}},
      {"wait": {"prompt_empty": true, "timeout": 30}},
      {"dump": "goal-achieved.txt"},
      {"screenshot": "goal-achieved.png"}
    ]
  }
  ```

  Run `python3 .claude/skills/verify-poco/helpers/tui_drive.py --steps "$RUN/steps-goal.json"`. Cross-check the session `.jsonl` under `$RUN/config/projects/` for `goal_status` entries.

- **Observe a `Stop` hook or non-terminating loop with bounded evidence.** Configure a `Stop` command hook in `"settings"` that appends its stdin JSON line to `$RUN/workspace/stop-events.jsonl`, then wait on `{"wait": {"file": "$RUN/workspace/stop-events.jsonl", "min_lines": 3, "timeout": 30}}`, capture `{"screenshot": "stop-loop.png"}` and `{"dump": "stop-loop.txt"}`, and send `{"key": "ctrl-c"}` to stop cleanly with full visual and disk proof.

- **Drive `/goal` in the Web UI.** Seed `$WEB_CONFIG` with `helpers/llm_config.py`, start `java -jar "$RUN/poco.jar" web -d`, open the launch URL with `web_drive.py start`, type `/goal <condition>` into `[contenteditable][aria-label="消息输入框"]`, press `Enter`, capture `web_drive.py screenshot --path "$RUN/evidence/web-goal.png"`, and verify whether the backend session transcript and LLM endpoint received the goal evaluation turn.

## Gotchas

- `tui_drive.py` preserves existing `$RUN/config/settings.json` and `$RUN/config/model.json`; never overwrite `$RUN/config/settings.json` with `{}` after seeding hooks.
- `/goal` requires workspace trust (`hasTrustDialogAccepted: true` in `.claude.json`, written automatically by `llm_config.py` and `tui_drive.py --prepare`). Without workspace trust, goal hooks are suppressed.
- When reproducing a non-terminating Stop or Goal loop, never wait unconditionally on `prompt_empty` without `"allow_timeout": true` or a bounded `wait.file` predicate (`min_lines`), because an infinite loop by definition never returns to an empty prompt.
- Custom model names (non-`claude-*` IDs) require `$RUN/config/model.json` so both the main conversation turn and one-shot `StopConditionEvaluator` side queries route to the injected `$LLM_BASE_URL`.
