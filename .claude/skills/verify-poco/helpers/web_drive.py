#!/usr/bin/env python3
"""Drive the poco Web UI through a headless Chrome DevTools session.

No Playwright or Puppeteer: the ``websocket-client`` package (set up in the
Helpers section of SKILL.md) speaks CDP directly, and Chrome is launched with
a throwaway profile so the run cannot touch the user's browser state.

The first command is ``start``; it launches Chrome, opens the gateway URL,
and writes the connection state. Every later command reconnects from that
state file, so each step is a separate shell invocation::

    python3 web_drive.py --state /tmp/run/web.json start \\
      --url "http://127.0.0.1:<port>/?token=<token>" --profile /tmp/run/chrome
    python3 web_drive.py --state /tmp/run/web.json wait --selector 'textarea' --timeout 20
    python3 web_drive.py --state /tmp/run/web.json type \\
      --selector '[contenteditable][aria-label="消息输入框"]' --text "hello"
    python3 web_drive.py --state /tmp/run/web.json key --key Enter
    python3 web_drive.py --state /tmp/run/web.json wait --text "FAKE_MODEL_TURN_OK"
    python3 web_drive.py --state /tmp/run/web.json screenshot --path evidence/web.png
    python3 web_drive.py --state /tmp/run/web.json stop

Selectors are CSS. Prefer stable ones: ARIA labels, roles inside the page,
and purpose-named ``data-*`` attributes. Never use hashed CSS-module classes.
"""

from __future__ import annotations

import argparse
import base64
import json
import os
from pathlib import Path
import socket
import subprocess
import sys
import time
import urllib.request

import websocket  # type: ignore


CHROME_CANDIDATES = [
    "/Applications/Google Chrome.app/Contents/MacOS/Google Chrome",
    "/usr/bin/google-chrome",
    "/usr/bin/chromium",
]


def chrome_binary() -> str:
    override = os.environ.get("CHROME")
    for candidate in [override, *CHROME_CANDIDATES]:
        if candidate and Path(candidate).is_file():
            return candidate
    raise SystemExit("Chrome not found; set CHROME to its executable path")


def free_port() -> int:
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        return sock.getsockname()[1]


class Cdp:
    def __init__(self, ws_url: str) -> None:
        self.ws = websocket.create_connection(ws_url, timeout=30)
        self.next_id = 0

    def send(self, method: str, **params: object) -> dict[str, object]:
        self.next_id += 1
        message_id = self.next_id
        self.ws.send(json.dumps({"id": message_id, "method": method, "params": params}))
        deadline = time.monotonic() + 30
        while time.monotonic() < deadline:
            raw = self.ws.recv()
            message = json.loads(raw)
            if message.get("id") == message_id:
                if "error" in message:
                    raise SystemExit(f"{method} failed: {message['error']}")
                return message.get("result", {})
        raise SystemExit(f"{method} timed out")

    def evaluate(self, expression: str):
        result = self.send("Runtime.evaluate", expression=expression,
                           returnByValue=True, awaitPromise=True)
        if result.get("exceptionDetails"):
            raise SystemExit(f"JS threw: {result['exceptionDetails']}")
        return result.get("result", {}).get("value")

    def close(self) -> None:
        try:
            self.ws.close()
        except Exception:  # noqa: BLE001 - closing a dead socket is fine
            pass


def page_target(port: int, timeout: float = 30.0) -> dict[str, object]:
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        try:
            with urllib.request.urlopen(f"http://127.0.0.1:{port}/json/list", timeout=1) as reply:
                targets = json.load(reply)
            for target in targets:
                if target.get("type") == "page":
                    return target
        except (OSError, ValueError):
            pass
        time.sleep(0.2)
    raise SystemExit(f"no Chrome page target on port {port}")


def load_state(path: Path) -> dict[str, object]:
    if not path.is_file():
        raise SystemExit(f"no web session state at {path}; run 'start' first")
    return json.loads(path.read_text(encoding="utf-8"))


def connect(state: dict[str, object]) -> Cdp:
    target = page_target(int(state["port"]))
    return Cdp(str(target["webSocketDebuggerUrl"]))


def wait_ready(cdp: Cdp, timeout: float) -> None:
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        if cdp.evaluate("document.readyState") == "complete":
            return
        time.sleep(0.2)
    raise SystemExit("page never reached readyState=complete")


def start(options: argparse.Namespace) -> int:
    profile = Path(options.profile)
    profile.mkdir(parents=True, exist_ok=True)
    port = free_port()
    process = subprocess.Popen(
        [chrome_binary(), "--headless=new", "--disable-gpu", "--no-first-run",
         "--no-default-browser-check", "--disable-background-networking",
         f"--window-size={options.window_size}",
         f"--user-data-dir={profile}", f"--remote-debugging-port={port}",
         "about:blank"],
        stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, start_new_session=True)
    target = page_target(port)
    state_path = Path(options.state)
    state_path.parent.mkdir(parents=True, exist_ok=True)
    state_path.write_text(json.dumps({
        "pid": process.pid, "port": port,
        "page": target.get("id"), "url": options.url,
    }), encoding="utf-8")
    cdp = Cdp(str(target["webSocketDebuggerUrl"]))
    try:
        cdp.send("Page.enable")
        cdp.send("Page.navigate", url=options.url)
        wait_ready(cdp, options.timeout)
    finally:
        cdp.close()
    print(f"started pid={process.pid} port={port}", flush=True)
    return 0


def poll(cdp: Cdp, expression: str, timeout: float, detail: str) -> int:
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        try:
            if cdp.evaluate(expression):
                return 0
        except SystemExit:
            pass
        time.sleep(0.2)
    body = cdp.evaluate("document.body == null ? '' : document.body.innerText.slice(-2000)")
    raise SystemExit(f"timed out waiting for {detail}\npage text tail:\n{body}")


def do(args: argparse.Namespace, cdp: Cdp) -> int:
    if args.command == "goto":
        cdp.send("Page.enable")
        cdp.send("Page.navigate", url=args.url)
        wait_ready(cdp, args.timeout)
        return 0
    if args.command == "wait":
        if args.text is not None:
            needle = json.dumps(args.text)
            return poll(cdp,
                        f"document.body != null && document.body.innerText.includes({needle})",
                        args.timeout, f"text {args.text!r}")
        return poll(cdp, f"document.querySelector({json.dumps(args.selector)}) !== null",
                    args.timeout, f"selector {args.selector}")
    if args.command == "click":
        cdp.evaluate(
            "(() => { const el = document.querySelector(" + json.dumps(args.selector) + ");"
            " if (!el) throw new Error('no element'); el.scrollIntoView({block:'center'});"
            " el.click(); return true })()")
        return 0
    if args.command == "type":
        cdp.evaluate(
            "(() => { const el = document.querySelector(" + json.dumps(args.selector) + ");"
            " if (!el) throw new Error('no element'); el.focus(); return true })()")
        cdp.send("Input.insertText", text=args.text)
        return 0
    if args.command == "key":
        send_key(cdp, args.key)
        return 0
    if args.command == "text":
        selector = json.dumps(args.selector) if args.selector else "null"
        # Every match, in document order: one selector usually names a list of rows.
        value = cdp.evaluate(
            f"(() => {{ const els = {selector} ? Array.from(document.querySelectorAll({selector}))"
            " : [document.body];"
            " return els.map(el => el.innerText).join('\\n') })()")
        print(value if value is not None else "", flush=True)
        return 0
    if args.command == "eval":
        print(json.dumps(cdp.evaluate(args.expression), ensure_ascii=False), flush=True)
        return 0
    if args.command == "screenshot":
        params: dict[str, object] = {"format": "png"}
        if getattr(args, "full_page", False):
            params["captureBeyondViewport"] = True
        result = cdp.send("Page.captureScreenshot", **params)
        target = Path(args.path)
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_bytes(base64.b64decode(result["data"]))
        print(f"wrote {target}", flush=True)
        return 0
    if args.command == "stop":
        state = load_state(Path(args.state))
        try:
            os.kill(int(state["pid"]), 15)
        except ProcessLookupError:
            pass
        Path(args.state).unlink(missing_ok=True)
        return 0
    raise SystemExit(f"unknown command {args.command}")


KEY_CODES = {
    "Enter": (13, "\r"),
    "Escape": (27, ""),
    "Tab": (9, "\t"),
    "Backspace": (8, ""),
    "ArrowUp": (38, ""),
    "ArrowDown": (40, ""),
}


def send_key(cdp: Cdp, key: str) -> None:
    code, text = KEY_CODES.get(key, (0, key))
    base = {"key": key, "code": key, "windowsVirtualKeyCode": code,
            "nativeVirtualKeyCode": code}
    cdp.send("Input.dispatchKeyEvent", type="keyDown", **base)
    if text:
        cdp.send("Input.dispatchKeyEvent", type="char", text=text, **base)
    cdp.send("Input.dispatchKeyEvent", type="keyUp", **base)


def parse_args() -> argparse.Namespace:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--state", required=True, type=Path)
    parser.add_argument("--timeout", type=float, default=20.0)
    sub = parser.add_subparsers(dest="command", required=True)

    start_parser = sub.add_parser("start")
    start_parser.add_argument("--url", required=True)
    start_parser.add_argument("--profile", required=True)
    start_parser.add_argument("--window-size", default="1440,900",
                              help="viewport W,H for headless Chrome (default 1440,900)")

    goto = sub.add_parser("goto")
    goto.add_argument("--url", required=True)
    # Accept --timeout after the subcommand too; SUPPRESS keeps the parent value when absent.
    goto.add_argument("--timeout", type=float, default=argparse.SUPPRESS)

    wait = sub.add_parser("wait")
    wait.add_argument("--selector")
    wait.add_argument("--text")
    wait.add_argument("--timeout", type=float, default=argparse.SUPPRESS)

    click = sub.add_parser("click")
    click.add_argument("--selector", required=True)

    type_parser = sub.add_parser("type")
    type_parser.add_argument("--selector", required=True)
    type_parser.add_argument("--text", required=True)

    key = sub.add_parser("key")
    key.add_argument("--key", required=True)

    text = sub.add_parser("text")
    text.add_argument("--selector")

    evaluate = sub.add_parser("eval")
    evaluate.add_argument("expression")

    screenshot = sub.add_parser("screenshot")
    screenshot.add_argument("--path", required=True)
    screenshot.add_argument("--full-page", action="store_true",
                            help="capture beyond viewport (full scrollable page)")

    sub.add_parser("stop")
    return parser.parse_args()


def main() -> int:
    options = parse_args()
    if options.command == "start":
        return start(options)
    if options.command == "stop":
        # Never connect: the point of stop is to work when the page is wedged.
        state = load_state(options.state)
        try:
            os.kill(int(state["pid"]), 15)
        except ProcessLookupError:
            pass
        options.state.unlink(missing_ok=True)
        return 0
    cdp = connect(load_state(options.state))
    try:
        return do(options, cdp)
    finally:
        cdp.close()


if __name__ == "__main__":
    sys.exit(main())
