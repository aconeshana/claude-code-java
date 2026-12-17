---
name: verify-poco
description: "Drive the poco (claude-code-java) app the way a user does and prove behavior with evidence: the TUI through a real PTY, the Web UI through headless Chrome, both against a loopback fake model. Use when verifying a TUI or web feature, reproducing a user-visible bug, or checking that a change actually works end to end."
---

# Verify poco

poco has two user surfaces. This skill drives both:

- **TUI** — `java -jar poco.jar` in a real PTY, with an isolated config.
- **Web UI** — `java -jar poco.jar web` serving the bundled webui, driven by headless Chrome over CDP.

Both talk to the same loopback fake Anthropic server, so a proof is deterministic and never spends real tokens. The feature recipes live in [`features/README.md`](features/README.md); read that index before driving.

**Platform scope:** the helpers assume a POSIX shell and a real PTY (pexpect, PTY-backed TUI). Linux and macOS are covered; Windows needs WSL or an equivalent PTY layer. Everything machine-specific is passed through environment variables — `JAVA`/`JAVA_HOME`, `CHROME`, `CCJ_PERF_PYDEPS` — so a different setup overrides them instead of editing this file.

## Run directory

Every run owns one directory and nothing else. Never drive the user's own `~/.claude` instance.

```
$RUN=/tmp/poco-verify-$RUN_ID        # e.g. /tmp/poco-verify-0ac3
$RUN/poco.jar                        # copy of the built jar
$RUN/workspace/                      # scratch project both surfaces open
$RUN/config/                         # TUI CLAUDE_CONFIG_DIR (and the gateway's in cross-surface runs)
$RUN/web-config/                     # Web gateway CLAUDE_CONFIG_DIR (web-only runs)
$RUN/requests/                       # fake model request bodies (request-NN.json)
$RUN/evidence/                       # proof artifacts; survives cleanup
```

```bash
export RUN_ID=$(date +%H%M%S)
export RUN=/tmp/poco-verify-$RUN_ID
mkdir -p "$RUN/workspace" "$RUN/config" "$RUN/web-config" \
         "$RUN/requests" "$RUN/evidence"
printf 'plugins { java }\n' > "$RUN/workspace/build.gradle.kts"
```

## Launch

### Build once, copy the jar

```bash
# JAVA_HOME must point at a JDK 25 (the toolchain in build.gradle.kts); doctor checks it.
./gradlew :claude-code-app:shadowJar
cp "$(ls -t claude-code-app/build/libs/poco-*.jar | head -1)" "$RUN/poco.jar"
unzip -tq "$RUN/poco.jar"            # "No errors detected" or the copy is truncated
```

The copy is not cosmetic: rebuilding the jar in place while a JVM runs from it makes the running process fail lazily with `NoClassDefFoundError`, and the TUI freezes without a deadlock.

- Copy only after the Gradle build has returned. A copy taken while shadowJar is still writing is a fraction of the size and fails with `Invalid or corrupt jarfile`.
- The helpers launch `$JAVA`, then `$JAVA_HOME/bin/java`, then `java` on `PATH`. A `java` on `PATH` older than 25 fails with `UnsupportedClassVersionError` (class file 69).

### Fake model

```bash
nohup python3 "$PWD/.claude/skills/verify-poco/helpers/fake_model.py" \
  --port 0 --requests-dir "$RUN/requests" \
  --text "FAKE_MODEL_TURN_OK" > "$RUN/fake-model.log" 2>&1 &
export FAKE_PID=$!
for _ in $(seq 1 50); do grep -q '^READY ' "$RUN/fake-model.log" && break; sleep 0.1; done
BASE_URL=$(awk '/^READY /{print $2}' "$RUN/fake-model.log")
```

- Text turn: every request answers `FAKE_MODEL_TURN_OK`.
- Tool turn: add `--tool-name Bash --tool-input '{"command":"touch POCO_WRITE_PROBE.txt"}'`. The first request gets a `tool_use`; the request carrying its `tool_result` gets `--done-text` (default `FAKE_MODEL_TOOL_DONE`).
- Read-only Bash commands (`echo`, `ls`, `cat`, `grep`, `git status`, …) run without a permission prompt. Script a mutating command such as `touch` when the journey needs `Do you want to proceed?`.
- One fake server scripts one tool call. For a second script, start a second server with its own `--requests-dir` and point the steps file's `ANTHROPIC_BASE_URL` at it.
- The server records every body as `$RUN/requests/request-NN.json`. That is the wire-level cross-check.

### Injected LLM endpoint (multi-turn, custom models, or hooks)

When a journey needs multi-turn interactions, custom protocols (`anthropic`, `chat`, `responses`, `gemini`), or pre-configured `settings.json` hooks (`Stop`, `SubagentStop`, `SessionStart`, …), inject any standard LLM server by its `base_url`, `api_key`, `model`, and `protocol` via `helpers/llm_config.py` (or directly in `tui-steps.json` under `"llm"` and `"settings"`). The skill treats every injected endpoint uniformly as a standard LLM provider:

```bash
python3 .claude/skills/verify-poco/helpers/llm_config.py \
  --config "$RUN/config" --workspace "$RUN/workspace" \
  --base-url "$LLM_BASE_URL" --api-key "$LLM_API_KEY" \
  --model "${LLM_MODEL:-claude-sonnet-4-5}" --protocol "${LLM_PROTOCOL:-anthropic}" \
  --settings-file "$RUN/hooks-settings.json"
```

This writes `$RUN/config/.claude.json` (trust + onboarding), `$RUN/config/model.json` (routing both main turns and side queries to the injected server), and merges `$RUN/config/settings.json` without clobbering existing hooks. Pass `--shell-exports` to emit `ANTHROPIC_BASE_URL`, `ANTHROPIC_API_KEY`, `ANTHROPIC_MODEL`, and `JAVA_HOME` for `poco.jar web -d` or CLI invocations.

### TUI

There is no long-lived server. Each drive launches its own PTY process through the helper, which always stops its child. The isolated config (`$RUN/config/.claude.json`, which trusts the workspace and skips onboarding) is written on launch. Run the helper once with `--prepare` to write it without launching, so doctor can pass before the first drive:

```bash
cat > "$RUN/tui-steps.json" <<JSON
{
  "jar": "$RUN/poco.jar",
  "workspace": "$RUN/workspace",
  "config": "$RUN/config",
  "evidence": "$RUN/evidence",
  "args": ["--strict-mcp-config"],
  "env": {
    "ANTHROPIC_BASE_URL": "$BASE_URL",
    "ANTHROPIC_API_KEY": "poco-verify-key",
    "DISABLE_AUTOUPDATER": "1"
  },
  "steps": [
    {"wait": {"prompt_empty": true, "timeout": 20}},
    {"send": "hello"},
    {"key": "enter"},
    {"wait": {"text": "FAKE_MODEL_TURN_OK", "timeout": 20}},
    {"dump": "tui-hello.txt"},
    {"screenshot": "tui-hello.png"}
  ]
}
JSON
PYTHONPATH=/tmp/ccj-perf/pydeps \
  python3 .claude/skills/verify-poco/helpers/tui_drive.py --steps "$RUN/tui-steps.json" --prepare
# doctor here, then:
PYTHONPATH=/tmp/ccj-perf/pydeps \
  python3 .claude/skills/verify-poco/helpers/tui_drive.py --steps "$RUN/tui-steps.json"
```

Ready means the empty `❯` prompt is rendered, not merely that the process answers.

### Web UI

The gateway is a detached process with its own config, record file, log, and port. `WEB_CONFIG` is `$RUN/web-config` for a web-only run and `$RUN/config` for a cross-surface run, where the TUI must see the sessions the web creates:

```bash
export WEB_CONFIG="$RUN/web-config"   # or "$RUN/config" for cross-surface recipes
export WEB_PORT=$(python3 -c 'import socket;s=socket.socket();s.bind(("127.0.0.1",0));print(s.getsockname()[1])')
CLAUDE_CONFIG_DIR="$WEB_CONFIG" CLAUDE_WEB_PORT="$WEB_PORT" \
ANTHROPIC_BASE_URL="$BASE_URL" ANTHROPIC_API_KEY="poco-verify-key" \
DISABLE_AUTOUPDATER=1 \
  "$JAVA_HOME/bin/java" -jar "$RUN/poco.jar" web -d
```

Wait for the record, then read the browsable URL (it embeds the launch token). The daemon logs to `$WEB_CONFIG/web-gateway.log`:

```bash
for _ in $(seq 1 100); do [ -f "$WEB_CONFIG/web-gateway.json" ] && break; sleep 0.1; done
WEB_URL=$(python3 -c "import json;print(json.load(open('$WEB_CONFIG/web-gateway.json'))['url'])")
echo "$WEB_URL"   # do not paste this into a report; it carries a live token
```

Drive it headlessly:

```bash
python3 .claude/skills/verify-poco/helpers/web_drive.py --state "$RUN/web.json" \
  start --url "$WEB_URL" --profile "$RUN/chrome"
python3 .claude/skills/verify-poco/helpers/web_drive.py --state "$RUN/web.json" \
  wait --selector '[contenteditable][aria-label="消息输入框"]' --timeout 30
```

`start` waits up to 30 s for Chrome's page target. Chrome also lists background pages and service workers on its debug port; the helper attaches only to a `page`.

## Doctor

Run this first whenever anything looks off. It is read-only and exits non-zero on failure:

```bash
python3 .claude/skills/verify-poco/helpers/doctor.py --run-dir "$RUN" \
  --base-url "$BASE_URL" [--web --web-config "$WEB_CONFIG"]
```

It checks: JDK 25 (resolved the same way `tui_drive.py` resolves it), the copied jar, the TUI config/workspace, the fake model port, the web gateway pid and port (`--web`), `websocket-client`, Chrome, the PTY deps under `/tmp/ccj-perf/pydeps`, and `Pillow` (`PIL.Image` for TUI PNG screenshots). The PTY check asserts `pexpect.spawn` and `pyte.Screen` exist: an install that left only `__pycache__` still imports as an empty namespace package. Doctor never starts or stops anything.

## Drive

### TUI (PTY helper)

`tui_drive.py` takes a step list and executes it in one process. Each step is one object:

| Step | Meaning |
|------|---------|
| `{"wait": {"prompt_empty": true, "timeout": 20}}` | Ready: empty `❯` prompt at the bottom |
| `{"wait": {"text": "..."}}` | Substring appears anywhere on the rendered screen |
| `{"wait": {"prompt": "/config"}}` | Substring appears in the bottom prompt line (menu filtering) |
| `{"wait": {"file": "/path", "min_lines": 3, "contains": "..."}}` | Wait for an observable workspace or hook side-effect file; add `"allow_timeout": true` on any `wait` step to capture mid-loop screenshots without aborting |
| `{"send": "text"}` | Literal typing; `"paste": true` wraps it in bracketed paste |
| `{"key": "enter"}` | Named key: `enter`, `escape`, `tab`, `shift-tab`, `backspace`, `up`, `down`, `left`, `right`, `pageup`, `pagedown`, `home`, `end`, `ctrl-home`, `ctrl-end`, `ctrl-c`, `ctrl-d`, `ctrl-o`; `"repeat": n` |
| `{"sleep": 1.5}` | Seconds |
| `{"dump": "name.txt"}` | Write the rendered screen text to `$RUN/evidence/name.txt` |
| `{"screenshot": "name.png"}` | Render the full colored/styled `pyte` terminal buffer (ANSI/256/truecolor, CJK, box borders, cursor) to `$RUN/evidence/name.png`. Also accepts `{"path": "name.png", "title": "...", "cursor": true, "theme": "dark"}` |
| `{"print": true}` | Print the rendered screen |

The default screen is a 40×120 emulated terminal; pass top-level `"rows"` and `"cols"` in `steps.json` when verifying wide tables or compact viewports. Wait on rendered text, never on a fixed sleep.

To combine two before/after PNGs (from either TUI or Web UI) into a single comparison image, or to render a raw ANSI capture file to PNG:

```bash
python3 .claude/skills/verify-poco/helpers/tui_screenshot.py \
  --compare "$RUN/evidence/before.png" "$RUN/evidence/after.png" \
  --labels "Before" "After" --out "$RUN/evidence/compare.png"
```

To approve a permission prompt, wait for `"Do you want to proceed?"`, then send `{"key": "enter"}` (the first option, `1. Yes`, is preselected) and wait for the tool's output. Deny with `{"key": "escape"}`.

Do not start the app with `tmux` and `send-keys`: a program started that way as a pane command lands in an orphaned process group, and `SIGTSTP` is discarded. The PTY helper owns its child directly.

### Web UI (CDP helper)

Every command takes `--state "$RUN/web.json"` and reconnects to the same headless Chrome. `--timeout` may go before or after the subcommand:

```bash
H=.claude/skills/verify-poco/helpers/web_drive.py
python3 $H --state "$RUN/web.json" wait --text "会话" --timeout 30
python3 $H --state "$RUN/web.json" click --selector '<css>'
python3 $H --state "$RUN/web.json" type  --selector '<css>' --text "hello"
python3 $H --state "$RUN/web.json" key   --key Enter
python3 $H --state "$RUN/web.json" text  --selector '<css>'   # every match, joined by newlines
python3 $H --state "$RUN/web.json" eval  'document.title'
python3 $H --state "$RUN/web.json" screenshot --path "$RUN/evidence/web.png" [--full-page]
python3 $H --state "$RUN/web.json" goto --url 'http://127.0.0.1:<port>/'
```

`start` defaults to `--window-size 1440,900` for crisp desktop screenshots; pass `--full-page` on `screenshot` when the feature spans beyond the viewport.

`click` and `type` take CSS selectors only (`find --role` does not exist here). Known-stable handles in the bundled webui:

- Composer: `[contenteditable][aria-label="消息输入框"]`
- Send button: `button[aria-label="发送"]` (becomes `停止` while a turn runs)
- Command menu button: `button[aria-label="命令与技能菜单"]`
- Model and effort menu: `button[aria-label="模型与推理等级"]`
- Message rows: `[data-chat-flow-kind="user"]` / `[data-chat-flow-kind="assistant"]`; `[data-chat-flow-kind]` alone also matches the tool-process rows

The token enters through the `?token=` launch URL and is stored in `sessionStorage`. `goto` to the same origin keeps it; a fresh profile must use the full launch URL.

`type` focuses the element and inserts text at the caret. For the Lexical composer this is enough; do not set `.value` directly.

## Evidence

A proof is the user action plus the resulting state, captured so a later reader can check it without rerunning:

- **TUI** — PNG screenshots from `{"screenshot": ...}` (required for visual/interactive verification, capturing key states and before/after where applicable) **plus** text screen dumps from `{"dump": ...}` showing the typed prompt, permission dialog, and final state.
- **Web** — `web_drive.py screenshot --path ...` PNGs (required for key states / open menus / final state) **plus** `text` dumps of the region you assert on.
- **Wire** — `$RUN/requests/request-NN.json` shows what the app sent: the prompt is in `messages`, the tool catalogue is in `tools`.
- **Disk** — for session features, the transcript under `$RUN/config/projects/<slug>/*.jsonl` (or under `$WEB_CONFIG` for a web-only run).

Proof standards:

- Exercise the real user path. Do not call internal setters or test-only endpoints.
- Capture the action and the resulting state with both PNG screenshots and text dumps, not only the last screen or text alone. Visually inspect generated screenshots before reporting a pass, and present/embed the key PNGs in your verification report (for Antigravity, copy PNGs into the session artifact directory before embedding).
- Verify the side effect on the wire or on disk alongside the visible UI.
- The fake model is allowed because the model endpoint is already a production boundary.
- Never weaken a journey to make it pass. Report the failure and the unmet precondition in the feature's Gotchas.

## Cleanup

Kill only what this run started, and never by process name. Copy the proof out of scratch state first: the request bodies, transcripts, and gateway log live in directories the last step deletes.

```bash
# 1. Evidence first
cp -R "$RUN/requests" "$RUN/evidence/requests"
cp "$RUN/fake-model.log" "$RUN/evidence/"
cp "$WEB_CONFIG/web-gateway.log" "$RUN/evidence/" 2>/dev/null
# plus any transcript .jsonl the recipe names, from $RUN/config/projects/<slug>/
# 2. Web gateway (detached, records its own pid)
CLAUDE_CONFIG_DIR="$WEB_CONFIG" "$JAVA_HOME/bin/java" -jar "$RUN/poco.jar" web stop
# 3. Headless Chrome
python3 .claude/skills/verify-poco/helpers/web_drive.py --state "$RUN/web.json" stop
# 4. Fake model(s): $FAKE_PID, or the exact run-scoped pattern
kill "$FAKE_PID" 2>/dev/null
pgrep -f "requests-dir $RUN" | xargs kill 2>/dev/null
# 5. Scratch state, never evidence
rm -rf "$RUN/config" "$RUN/web-config" "$RUN/workspace" "$RUN/chrome" "$RUN/web.json" \
       "$RUN/requests" "$RUN/poco.jar"
```

The TUI helper stops its child in `finally`, including after a failed step. After cleanup, confirm nothing run-scoped survives (`pgrep -f "$RUN"` prints nothing) and that `$RUN/evidence/` still holds the artifacts; a cleanup that eats the proof fails the run.

## Helpers

All helpers are Python 3 with no install beyond the two documented prerequisites.

| Helper | Requires | Purpose |
|--------|----------|---------|
| `helpers/fake_model.py` | stdlib | Anthropic Messages server: text or scripted tool_use, records requests |
| `helpers/llm_config.py` | stdlib | Seed `.claude.json`, `model.json`, and merged `settings.json` for any injected standard LLM endpoint (`base_url`, `api_key`, `model`, `protocol`) |
| `helpers/tui_drive.py` | pexpect, pyte, psutil, pillow from `/tmp/ccj-perf/pydeps` | Launch the TUI in a PTY, run a step list (including `"llm"`/`"settings"` injection and `wait.file` bounded loop observation), dump text and render PNG screenshots |
| `helpers/tui_screenshot.py` | pillow (and pyte for `--ansi`) | Render a `pyte.Screen` buffer or raw ANSI capture to PNG, and stack before/after comparison PNGs |
| `helpers/web_drive.py` | `websocket-client` | Headless Chrome CDP driver for the Web UI (includes `screenshot [--full-page]`) |
| `helpers/doctor.py` | stdlib | Read-only readiness check for a run directory (`--web-config` for cross-surface) |

One-time dependency setup:

```bash
python3 -m pip install --target /tmp/ccj-perf/pydeps pexpect pyte psutil pillow
python3 -m pip install websocket-client     # if not already importable
```

## Feature map

[`features/README.md`](features/README.md) is the maintained index of user-facing features with baseline preconditions, driving conventions, and proof reporting. Read the matching feature file before driving; add a file when a new user-facing feature appears. `VerificationMapStructureTest` fails the build if an entry breaks the contract or the index falls out of sync with the directory.
