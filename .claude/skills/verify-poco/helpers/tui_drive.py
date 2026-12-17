#!/usr/bin/env python3
"""Drive the poco TUI through a real PTY with a scripted step list.

Reuses ``scripts/pty_ui_benchmark.py`` (PtySession, screen predicates) so
verification and the latency benchmark see the same terminal. One invocation
owns one process: it launches, runs every step, dumps the requested screens,
and always stops the child.

Supports standard dependency-injected LLM endpoints via top-level ``"llm"``
(``{"base_url": "...", "api_key": "...", "model": "...", "protocol": "anthropic"}``)
and non-destructive ``"settings"`` overlays (preserving pre-seeded ``settings.json``
and ``model.json`` files under ``config``).

Step keys (one per object):

* ``send`` — literal text. Add ``"paste": true`` to use bracketed paste.
* ``key`` — ``enter``, ``escape``, ``tab``, ``shift-tab``, ``backspace``,
  ``up``, ``down``, ``left``, ``right``, ``pageup``, ``pagedown``, ``home``,
  ``end``, ``ctrl-end``, ``ctrl-home``, ``ctrl-c``, ``ctrl-d``, ``ctrl-o``,
  or any single character. ``"repeat"`` sends it more than once.
* ``wait`` — ``text`` (whole screen), ``prompt`` (bottom prompt contains),
  ``prompt_empty``, or ``file`` (side-effect path, with optional ``min_lines``
  and ``contains``), with ``timeout`` seconds (default 5) and optional
  ``allow_timeout: true`` for bounded observation of non-terminating loops.
* ``sleep`` — seconds.
* ``dump`` — write the rendered screen text to ``<evidence>/<name>``.
* ``screenshot`` — render the current colored terminal buffer (via
  ``tui_screenshot.py``) to ``<evidence>/<name.png>``. Pass either a filename
  string or ``{"path": "name.png", "title": "...", "cursor": true, "theme": "dark"}``.
* ``print`` — print the rendered screen to stdout.

Optional top-level ``steps.json`` keys: ``"rows"`` (default 40), ``"cols"`` (default 120),
``"llm"`` (standard LLM server object), ``"settings"`` (merged into ``settings.json``).
"""

from __future__ import annotations

import argparse
import json
import os
from pathlib import Path
import subprocess
import sys
import time


REPO = Path(__file__).resolve().parents[4]
HELPERS = Path(__file__).resolve().parent
sys.path.insert(0, str(REPO / "scripts"))
sys.path.insert(0, str(HELPERS))
DEFAULT_PYDEPS = Path(os.environ.get("CCJ_PERF_PYDEPS", "/tmp/ccj-perf/pydeps"))
if DEFAULT_PYDEPS.is_dir():
    sys.path.insert(0, str(DEFAULT_PYDEPS))

from llm_config import apply_llm_and_settings  # noqa: E402
from pty_ui_benchmark import (  # noqa: E402 - path setup must run first
    COLS,
    ROWS,
    PtySession,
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


def file_predicate(path: Path, min_lines: int, contains: str | None) -> bool:
    if not path.is_file():
        return False
    try:
        content = path.read_text(encoding="utf-8", errors="replace")
    except OSError:
        return False
    if min_lines > 0:
        non_empty = [ln for ln in content.splitlines() if ln.strip()]
        if len(non_empty) < min_lines:
            return False
    if contains is not None and contains not in content:
        return False
    return True


def run(wait_fn, session: PtySession, step: dict[str, object]) -> None:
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
        if not isinstance(spec, dict):
            raise SystemExit(f"wait step must be an object: {spec}")
        timeout = float(spec.get("timeout", 5.0))
        allow_timeout = bool(spec.get("allow_timeout", False))
        if spec.get("prompt_empty"):
            wait_fn(session, prompt_is_empty, timeout,
                    f"prompt_empty after {timeout}s", allow_timeout)
        elif "prompt" in spec:
            needle = str(spec["prompt"])
            wait_fn(session, lambda c: needle in c.bottom_prompt(), timeout,
                    f"prompt containing {needle!r} after {timeout}s", allow_timeout)
        elif "text" in spec:
            needle = str(spec["text"])
            wait_fn(session, lambda c: needle in c.text(), timeout,
                    f"screen containing {needle!r} after {timeout}s", allow_timeout)
        elif "file" in spec:
            target_file = Path(str(spec["file"]))
            min_lines = int(spec.get("min_lines", 1))
            contains = str(spec["contains"]) if "contains" in spec else None
            wait_fn(
                session,
                lambda _c: file_predicate(target_file, min_lines, contains),
                timeout,
                f"file {target_file} (min_lines={min_lines}, contains={contains!r}) after {timeout}s",
                allow_timeout,
            )
        else:
            raise SystemExit(f"wait step needs text, prompt, prompt_empty, or file: {spec}")
        return
    if "dump" in step or "screenshot" in step or "print" in step:
        return
    raise SystemExit(f"unknown step: {step}")


def wait_for(
    session: PtySession,
    predicate,
    timeout: float,
    detail: str,
    allow_timeout: bool = False,
) -> None:
    try:
        session.wait_for(predicate, timeout)
    except TimeoutError as error:
        if allow_timeout:
            print(f"WAIT_TIMEOUT_ALLOWED: {detail}", flush=True)
            return
        screen = " | ".join(line for line in session.capture.lines() if line)
        raise SystemExit(f"timed out waiting for {detail}\nlast screen:\n{screen[-2000:]}") from error


def java_executable() -> str:
    """Honor JAVA and JAVA_HOME first, then auto-resolve JDK 25 on macOS if available."""
    override = os.environ.get("JAVA")
    if override:
        return override
    home = os.environ.get("JAVA_HOME")
    if home:
        candidate = Path(home) / "bin" / "java"
        if candidate.is_file():
            return str(candidate)
    java_home_tool = Path("/usr/libexec/java_home")
    if java_home_tool.is_file():
        proc = subprocess.run([str(java_home_tool), "-v", "25"],
                              capture_output=True, text=True, check=False)
        resolved = proc.stdout.strip()
        if proc.returncode == 0 and resolved and (Path(resolved) / "bin" / "java").is_file():
            return str(Path(resolved) / "bin" / "java")
    return "java"


def seed_config(spec: dict[str, object]) -> dict[str, str]:
    workspace = Path(str(spec["workspace"]))
    config = Path(str(spec["config"]))
    llm = spec.get("llm") if isinstance(spec.get("llm"), dict) else None
    settings_overlay = spec.get("settings") if isinstance(spec.get("settings"), dict) else None
    return apply_llm_and_settings(
        config_dir=config,
        workspace=workspace,
        llm=llm,
        settings_overlay=settings_overlay,
    )


def prepare(spec: dict[str, object]) -> None:
    """Write or merge the isolated config without launching, so doctor can pass first."""
    seed_config(spec)
    print(f"prepared config {spec['config']} for workspace {spec['workspace']}", flush=True)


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

    raw_jar = Path(str(spec["jar"])).expanduser()
    jar = raw_jar if raw_jar.is_absolute() else (REPO / raw_jar)
    if not jar.is_file():
        raise SystemExit(f"jar not found: {jar} (build it first, see SKILL.md Launch)")
    workspace = Path(str(spec["workspace"]))
    config = Path(str(spec["config"]))
    evidence = Path(str(spec.get("evidence", workspace.parent / "evidence")))
    evidence.mkdir(parents=True, exist_ok=True)
    injected_env = seed_config(spec)

    env = dict(injected_env)
    env.update(dict(spec.get("env", {})))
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
