#!/usr/bin/env python3
"""Read-only readiness check for one poco verification run directory.

Answers "is this instance worth driving?" and nothing else: it never starts,
stops, or mutates anything. Exit status 0 means every check passed.

Usage::

    python3 helpers/doctor.py --run-dir /tmp/poco-verify-$RUN_ID \\
        [--base-url http://127.0.0.1:<port>] [--web [--web-config <dir>]]

``--web`` additionally requires ``web-gateway.json`` under ``--web-config``
(default ``<run-dir>/web-config``; pass ``<run-dir>/config`` for cross-surface runs).
"""

from __future__ import annotations

import argparse
import json
import os
from pathlib import Path
import socket
import subprocess
import sys


# Same lookup order as web_drive.py, which cannot be imported without websocket-client.
CHROME_CANDIDATES = [
    "/Applications/Google Chrome.app/Contents/MacOS/Google Chrome",
    "/usr/bin/google-chrome",
    "/usr/bin/chromium",
]


def say(ok: bool, name: str, detail: str) -> bool:
    print(f"{'PASS' if ok else 'FAIL'} {name}: {detail}", flush=True)
    return ok


def port_open(host: str, port: int) -> bool:
    with socket.socket() as sock:
        sock.settimeout(1.0)
        return sock.connect_ex((host, port)) == 0


def live(pid: int) -> bool:
    if pid <= 0:
        return False
    try:
        os.kill(pid, 0)
    except ProcessLookupError:
        return False
    except PermissionError:
        return True
    return True


def java_executable() -> str:
    """Same resolution as tui_drive.py, so doctor checks the JDK the drive will launch."""
    override = os.environ.get("JAVA")
    if override:
        return override
    home = os.environ.get("JAVA_HOME")
    if home and (Path(home) / "bin" / "java").is_file():
        return str(Path(home) / "bin" / "java")
    java_home_tool = Path("/usr/libexec/java_home")
    if java_home_tool.is_file():
        proc = subprocess.run([str(java_home_tool), "-v", "25"],
                              capture_output=True, text=True, check=False)
        candidate = proc.stdout.strip()
        if proc.returncode == 0 and candidate and (Path(candidate) / "bin" / "java").is_file():
            return str(Path(candidate) / "bin" / "java")
    return "java"


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--run-dir", required=True, type=Path)
    parser.add_argument("--base-url")
    parser.add_argument("--web", action="store_true")
    parser.add_argument("--web-config", type=Path,
                        help="gateway CLAUDE_CONFIG_DIR; defaults to <run-dir>/web-config")
    parser.add_argument("--jar", type=Path,
                        help="defaults to <run-dir>/poco.jar")
    options = parser.parse_args()
    run = options.run_dir
    checks: list[bool] = []

    jar = options.jar or run / "poco.jar"
    checks.append(say(jar.is_file(), "jar", str(jar) if jar.is_file() else f"missing {jar}"))
    java = java_executable()
    try:
        version = subprocess.run([java, "-version"], capture_output=True, text=True,
                                 timeout=20).stderr.splitlines()[0]
        checks.append(say("25" in version, "java", version))
    except (OSError, subprocess.SubprocessError) as error:
        checks.append(say(False, "java", f"{java}: {error}"))

    config = run / "config"
    checks.append(say((config / ".claude.json").is_file(), "tui-config",
                      str(config / ".claude.json")))
    checks.append(say((run / "workspace").is_dir(), "workspace", str(run / "workspace")))

    if options.base_url:
        host_port = options.base_url.split("//", 1)[-1].split("/", 1)[0]
        host, _, port = host_port.partition(":")
        checks.append(say(port_open(host, int(port or "80")), "fake-model", options.base_url))

    if options.web:
        record_path = (options.web_config or run / "web-config") / "web-gateway.json"
        if not record_path.is_file():
            checks.append(say(False, "web-gateway", f"missing {record_path}"))
        else:
            record = json.loads(record_path.read_text(encoding="utf-8"))
            pid = int(record.get("pid", 0))
            url = str(record.get("url", ""))
            checks.append(say(live(pid), "web-gateway-pid", f"pid {pid} alive={live(pid)}"))
            host_port = url.split("//", 1)[-1].split("/", 1)[0].split("?", 1)[0]
            host, _, port = host_port.partition(":")
            reachable = port_open(host, int(port or "80"))
            checks.append(say(reachable, "web-gateway-port", f"{host}:{port} open={reachable}"))

    try:
        import websocket  # noqa: F401
        checks.append(say(True, "websocket-client", "importable"))
    except ModuleNotFoundError:
        checks.append(say(False, "websocket-client", "missing (pip install websocket-client)"))
    chrome = next((c for c in [os.environ.get("CHROME"), *CHROME_CANDIDATES]
                   if c and Path(c).is_file()), None)
    checks.append(say(chrome is not None, "chrome",
                      chrome or "not found; set CHROME to its executable path"))

    py_deps = Path(os.environ.get("CCJ_PERF_PYDEPS", "/tmp/ccj-perf/pydeps"))
    sys.path.insert(0, str(py_deps))
    try:
        import pexpect
        import pyte
        # An empty package directory still imports as a namespace package, so
        # the attributes the helpers call are the real check.
        needed = (hasattr(pexpect, "spawn") and hasattr(pyte, "Screen")
                  and hasattr(pyte, "Stream"))
        checks.append(say(needed, "pty-deps",
                          f"pexpect+pyte from {py_deps}"
                          if needed else f"incomplete install under {py_deps}"))
    except ModuleNotFoundError as error:
        checks.append(say(False, "pty-deps", f"missing {error.name} under {py_deps}"))

    try:
        from PIL import Image  # noqa: F401
        checks.append(say(True, "pillow", "PIL.Image importable (TUI PNG screenshots ready)"))
    except ModuleNotFoundError:
        checks.append(say(False, "pillow",
                          f"missing Pillow (pip install --target {py_deps} pillow)"))

    failed = checks.count(False)
    print(f"{len(checks) - failed}/{len(checks)} checks passed", flush=True)
    return 1 if failed else 0


if __name__ == "__main__":
    raise SystemExit(main())
