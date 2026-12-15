#!/usr/bin/env python3
"""Drive the poco TUI through a real PTY with a scripted step list.

Reuses ``scripts/pty_ui_benchmark.py`` (PtySession, isolated_config, screen
predicates) so verification and the latency benchmark see the same terminal.
One invocation owns one process: it launches, runs every step, dumps the
requested screens, and always stops the child.

Setup (one-time, outside the repository)::

    python3 -m pip install --target /tmp/ccj-perf/pydeps pexpect pyte psutil

Usage::

    python3 .claude/skills/verify-poco/helpers/tui_drive.py --steps steps.json

``steps.json``::

    {
      "jar": "claude-code-app/build/libs/poco-<version>.jar",
      "workspace": "/tmp/poco-verify-run/workspace",
      "config": "/tmp/poco-verify-run/config",
      "evidence": "/tmp/poco-verify-run/evidence",
      "args": ["--strict-mcp-config"],
      "env": {
        "ANTHROPIC_BASE_URL": "http://127.0.0.1:<port>",
        "ANTHROPIC_API_KEY": "poco-verify-key"
      },
      "steps": [
        {"wait": {"prompt_empty": true, "timeout": 15}},
        {"send": "hello"},
        {"key": "enter"},
        {"wait": {"text": "FAKE_MODEL_TURN_OK", "timeout": 15}},
        {"dump": "tui-turn.txt"}
      ]
    }

Step keys (one per object):

* ``send`` — literal text. Add ``"paste": true`` to use bracketed paste.
* ``key`` — ``enter``, ``escape``, ``tab``, ``shift-tab``, ``backspace``,
  ``up``, ``down``, ``left``, ``right``, ``pageup``, ``pagedown``, ``home``,
  ``end``, ``ctrl-end``, ``ctrl-home``, ``ctrl-c``, ``ctrl-d``, ``ctrl-o``,
  or any single character. ``"repeat"`` sends it more than once.
* ``wait`` — ``text`` (whole screen), ``prompt`` (bottom prompt contains),
  ``prompt_empty``, with ``timeout`` seconds (default 5).
* ``sleep`` — seconds.
* ``dump`` — write the rendered screen text to ``<evidence>/<name>``.
* ``screenshot`` — render the current colored terminal buffer (via
  ``tui_screenshot.py``) to ``<evidence>/<name.png>``. Pass either a filename
  string or ``{"path": "name.png", "title": "...", "cursor": true, "theme": "dark"}``.
* ``print`` — print the rendered screen to stdout.

Optional top-level ``steps.json`` keys: ``"rows"`` (default 40), ``"cols"`` (default 120).
"""

from __future__ import annotations

import argparse
import json
import os
from pathlib import Path
import sys
import time


REPO = Path(__file__).resolve().parents[4]
HELPERS = Path(__file__).resolve().parent
sys.path.insert(0, str(REPO / "scripts"))
sys.path.insert(0, str(HELPERS))
DEFAULT_PYDEPS = Path(os.environ.get("CCJ_PERF_PYDEPS", "/tmp/ccj-perf/pydeps"))
if DEFAULT_PYDEPS.is_dir():
    sys.path.insert(0, str(DEFAULT_PYDEPS))

from pty_ui_benchmark import (  # noqa: E402 - path setup must run first
    COLS,
    ROWS,
    PtySession,
    isolated_config,
    prompt_is_empty,
)

KEYS = {
    "enter": b"\r",
    "escape": b"\x1b",
    "tab": b"\t",
    "shift-tab": b"\x1b[Z",
    "backspace": b"\x7f",
    "up": b"\x1b[A",
    "down": b"\x1b[B",
    "left": b"\x1b[D",
    "right": b"\x1b[C",
    "pageup": b"\x1b[5~",
    "pagedown": b"\x1b[6~",
    "home": b"\x1b[H",
    "end": b"\x1b[F",
    "ctrl-home": b"\x1b[1;5H",
    "ctrl-end": b"\x1b[1;5F",
    "ctrl-c": b"\x03",
    "ctrl-d": b"\x04",
    "ctrl-o": b"\x0f",
}


def run(wait_for, session: PtySession, step: dict[str, object]) -> None:
    if "send" in step:
        text = str(step["send"]).encode()
        if step.get("paste"):
            session.child.send(b"\x1b[200~" + text + b"\x1b[201~")
        else:
            session.child.send(text)
        return
    if "key" in step:
        name = str(step["key"])
        payload = KEYS.get(name, name.encode())
        session.child.send(payload * int(step.get("repeat", 1)))
        return
    if "sleep" in step:
        time.sleep(float(step["sleep"]))
        return
    if "wait" in step:
        spec = step["wait"]
        timeout = float(spec.get("timeout", 5.0))
        if spec.get("prompt_empty"):
            wait_for(session, prompt_is_empty, timeout, f"prompt_empty after {timeout}s")
        elif "prompt" in spec:
            needle = str(spec["prompt"])
            wait_for(session, lambda c: needle in c.bottom_prompt(), timeout,
                     f"prompt containing {needle!r} after {timeout}s")
        elif "text" in spec:
            needle = str(spec["text"])
            wait_for(session, lambda c: needle in c.text(), timeout,
                     f"screen containing {needle!r} after {timeout}s")
        else:
            raise SystemExit(f"wait step needs text, prompt, or prompt_empty: {spec}")
        return
    if "dump" in step or "screenshot" in step or "print" in step:
        return
    raise SystemExit(f"unknown step: {step}")


def wait_for(session: PtySession, predicate, timeout: float, detail: str) -> None:
    try:
        session.wait_for(predicate, timeout)
    except TimeoutError as error:
        screen = " | ".join(line for line in session.capture.lines() if line)
        raise SystemExit(f"timed out waiting for {detail}\nlast screen:\n{screen[-2000:]}") from error


def java_executable() -> str:
    """Honor JAVA_HOME first: a `java` on PATH can be older than the JDK 25 toolchain."""
    override = os.environ.get("JAVA")
    if override:
        return override
    home = os.environ.get("JAVA_HOME")
    if home:
        candidate = Path(home) / "bin" / "java"
        if candidate.is_file():
            return str(candidate)
    return "java"


def prepare(spec: dict[str, object]) -> None:
    """Write the isolated config without launching, so doctor can pass first."""
    workspace = Path(str(spec["workspace"]))
    config = Path(str(spec["config"]))
    workspace.mkdir(parents=True, exist_ok=True)
    isolated_config(config, workspace)
    print(f"prepared config {config} for workspace {workspace}", flush=True)


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--steps", required=True, type=Path)
    parser.add_argument("--prepare", action="store_true",
                        help="write the isolated config and exit without launching")
    options = parser.parse_args()
    spec = json.loads(options.steps.read_text(encoding="utf-8"))
    if options.prepare:
        prepare(spec)
        return 0

    jar = REPO / spec["jar"]
    if not jar.is_file():
        raise SystemExit(f"jar not found: {jar} (build it first, see SKILL.md Launch)")
    workspace = Path(spec["workspace"])
    config = Path(spec["config"])
    evidence = Path(spec.get("evidence", workspace.parent / "evidence"))
    workspace.mkdir(parents=True, exist_ok=True)
    evidence.mkdir(parents=True, exist_ok=True)
    isolated_config(config, workspace)

    env = dict(spec.get("env", {}))
    env.setdefault("DISABLE_AUTOUPDATER", "1")
    rows = int(spec.get("rows", ROWS))
    cols = int(spec.get("cols", COLS))
    session = PtySession(
        "poco",
        java_executable(),
        ["-jar", str(jar), *spec.get("args", [])],
        config,
        cwd=workspace,
        extra_env=env,
        rows=rows,
        cols=cols,
    )
    try:
        for step in spec["steps"]:
            run(wait_for, session, step)
            if "dump" in step:
                session.pump()
                target = evidence / str(step["dump"])
                target.parent.mkdir(parents=True, exist_ok=True)
                target.write_text(session.capture.text() + "\n", encoding="utf-8")
                print(f"wrote {target}", flush=True)
            if "screenshot" in step:
                session.pump()
                from tui_screenshot import render_pyte_screen

                shot = step["screenshot"]
                if isinstance(shot, dict):
                    rel = str(shot["path"])
                    title = shot.get("title")
                    show_cursor = bool(shot.get("cursor", True))
                    theme = str(shot.get("theme", "dark"))
                else:
                    rel = str(shot)
                    title = None
                    show_cursor = True
                    theme = "dark"
                target = evidence / rel
                render_pyte_screen(
                    session.capture.screen,
                    target,
                    title=title,
                    show_cursor=show_cursor,
                    theme=theme,
                )
                print(f"wrote {target}", flush=True)
            if "print" in step:
                print(session.capture.text(), flush=True)
    finally:
        session.close()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
